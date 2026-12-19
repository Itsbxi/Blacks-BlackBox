package top.niunaijun.blackbox.core.tor;

import android.content.Context;
import android.content.SharedPreferences;
import android.text.TextUtils;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.URL;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.util.Locale;
import java.util.Properties;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.utils.Slog;

/**
 * Built-in Tor routing: runs the embedded {@code libtor.so} (Guardian
 * Project tor-android, BSD-3-Clause) as a child process of the BlackBox
 * host and exposes a SOCKS5 proxy on 127.0.0.1:{@link #SOCKS_PORT}.
 * Guest processes route through it via
 * {@link top.niunaijun.blackbox.fake.device.NetworkSpoofManager} when the
 * Tor toggle is on; Tor takes precedence over the manual proxy and is
 * always fail-closed (fixed port, so guests point at it even before
 * bootstrap finishes and connections simply fail while Tor is down
 * instead of leaking the real IP).
 *
 * Ownership: only the host main process or the :black server process may
 * run Tor. A file lock elects a single owner across those processes; the
 * owner publishes state/bootstrap progress to a small status file that
 * the settings UI polls. A watchdog thread in each eligible process
 * reconciles the process with the persisted toggle every few seconds, so
 * toggling in the UI starts/stops Tor even when the server process owns
 * it, and a crashed Tor is restarted with backoff.
 *
 * Privacy: SafeLogging on, no destination logging anywhere, Tor data dir
 * is private app storage, exit IPs are never persisted.
 */
public final class TorManager {
    private static final String TAG = "TorManager";
    private static final String PREFS_NAME = "DeviceSpoofProfiles";
    private static final String KEY_TOR_ENABLED = "tor_enabled";
    private static final String KEY_TOR_EXIT_COUNTRY = "tor_exit_country";

    public static final int SOCKS_PORT = 19050;
    private static final int CONTROL_PORT = 19051;
    private static final String GEOIP_URL =
            "https://gitlab.torproject.org/tpo/core/tor/-/raw/main/src/config/geoip";
    private static final long GEOIP_MAX_AGE_MS = 30L * 24 * 60 * 60 * 1000;
    private static final Pattern BOOTSTRAP_PATTERN =
            Pattern.compile("Bootstrapped (\\d+)%");
    private static final int MAX_RESTARTS = 5;

    public enum State {OFF, STARTING, ON, ERROR}

    public static final class Status {
        public final State state;
        public final int bootstrapPercent;
        public final String error;

        Status(State state, int bootstrapPercent, String error) {
            this.state = state;
            this.bootstrapPercent = bootstrapPercent;
            this.error = error == null ? "" : error;
        }
    }

    private static final Object LOCK = new Object();
    private static volatile boolean watchdogStarted;
    private static Process torProcess;
    private static FileChannel lockChannel;
    private static FileLock ownerLock;
    private static volatile State ownState = State.OFF;
    private static volatile int ownBootstrap;
    private static volatile String ownError = "";
    private static volatile boolean stopping;
    private static int restartCount;
    private static long nextRestartAt;

    private TorManager() {
    }

    // ---- settings (global, not per virtual user) ----

    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs() {
        return BlackBoxCore.getContext()
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static boolean isEnabled() {
        try {
            return prefs().getBoolean(KEY_TOR_ENABLED, false);
        } catch (Throwable e) {
            return false;
        }
    }

    /** Two-letter ISO country code for the exit relay, or "" for any. */
    public static String getExitCountry() {
        try {
            return prefs().getString(KEY_TOR_EXIT_COUNTRY, "");
        } catch (Throwable e) {
            return "";
        }
    }

    public static boolean isValidExitCountry(String value) {
        return value != null && (value.isEmpty() || value.matches("(?i)[a-z]{2}"));
    }

    /** Persist toggle + exit country and reconcile the Tor process now. */
    public static void setSettings(boolean enabled, String exitCountry) {
        String country = exitCountry == null ? "" : exitCountry.trim().toLowerCase(Locale.US);
        if (!isValidExitCountry(country)) {
            country = "";
        }
        boolean countryChanged = !country.equals(getExitCountry());
        prefs().edit()
                .putBoolean(KEY_TOR_ENABLED, enabled)
                .putString(KEY_TOR_EXIT_COUNTRY, country)
                .commit();
        if (!enabled) {
            restartCount = 0;
        }
        if (enabled && countryChanged) {
            // Force a restart so the new ExitNodes takes effect; the
            // watchdog in the owning process picks it up within seconds.
            requestRestart();
        }
        refresh();
    }

    private static void requestRestart() {
        synchronized (LOCK) {
            if (torProcess != null) {
                stopping = true;
                torProcess.destroy();
                // Reader thread sees exit, clears state; watchdog restarts
                // because the toggle is still on. Reset the stop flag so
                // that restart is allowed.
                stopping = false;
                restartCount = 0;
                nextRestartAt = 0;
            }
        }
        writeRestartMarker();
    }

    // Cross-process restart signal: owner compares marker mtime each poll.
    private static volatile long seenRestartMarker;

    private static File restartMarkerFile() {
        return new File(torDir(), "restart-requested");
    }

    private static void writeRestartMarker() {
        try {
            File dir = torDir();
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            File marker = restartMarkerFile();
            try (FileOutputStream out = new FileOutputStream(marker)) {
                out.write(String.valueOf(System.currentTimeMillis()).getBytes("UTF-8"));
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- lifecycle ----

    /**
     * Call from host Application.onCreate. No-op in guest processes and
     * when the toggle is off (watchdog still runs in eligible processes so
     * a later toggle-on is picked up even if this process owns Tor).
     */
    public static void startIfEnabled() {
        try {
            BlackBoxCore core = BlackBoxCore.get();
            if (!core.isMainProcess() && !core.isServerProcess()) {
                return;
            }
        } catch (Throwable e) {
            return;
        }
        refresh();
    }

    /** Start the watchdog (idempotent) and reconcile immediately. */
    public static void refresh() {
        synchronized (LOCK) {
            if (!watchdogStarted) {
                watchdogStarted = true;
                Thread watchdog = new Thread(TorManager::watchdogLoop, "blackbox-tor-watchdog");
                watchdog.setDaemon(true);
                watchdog.start();
            }
        }
        reconcile();
    }

    private static void watchdogLoop() {
        while (true) {
            try {
                Thread.sleep(3000);
            } catch (InterruptedException e) {
                return;
            }
            try {
                reconcile();
            } catch (Throwable e) {
                Slog.w(TAG, "Tor watchdog reconcile failed: " + e);
            }
        }
    }

    private static void reconcile() {
        boolean enabled = isEnabled();
        synchronized (LOCK) {
            boolean running = torProcess != null && isAlive(torProcess);
            if (!enabled) {
                if (running) {
                    stopLocked();
                }
                return;
            }
            // Exit-country change requested from another process.
            long marker = restartMarkerFile().lastModified();
            if (running && marker > seenRestartMarker && seenRestartMarker != 0) {
                seenRestartMarker = marker;
                stopping = true;
                torProcess.destroy();
                stopping = false;
                restartCount = 0;
                nextRestartAt = 0;
                return; // next poll restarts with fresh torrc
            }
            seenRestartMarker = Math.max(seenRestartMarker, marker);
            if (running) {
                return;
            }
            if (System.currentTimeMillis() < nextRestartAt) {
                return;
            }
            if (!acquireOwnerLockLocked()) {
                return; // another host process owns Tor
            }
            startLocked();
        }
    }

    private static boolean acquireOwnerLockLocked() {
        if (ownerLock != null && ownerLock.isValid()) {
            return true;
        }
        try {
            File dir = torDir();
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            lockChannel = new FileOutputStream(new File(dir, "owner.lock"), true).getChannel();
            ownerLock = lockChannel.tryLock();
            return ownerLock != null;
        } catch (Throwable e) {
            Slog.w(TAG, "Tor owner lock failed: " + e);
            return false;
        }
    }

    private static void releaseOwnerLockLocked() {
        try {
            if (ownerLock != null) {
                ownerLock.release();
            }
        } catch (Throwable ignored) {
        }
        ownerLock = null;
        try {
            if (lockChannel != null) {
                lockChannel.close();
            }
        } catch (Throwable ignored) {
        }
        lockChannel = null;
    }

    private static File torDir() {
        return new File(BlackBoxCore.getContext().getFilesDir(), "tor");
    }

    private static void startLocked() {
        ownState = State.STARTING;
        ownBootstrap = 0;
        ownError = "";
        publishStatusLocked();
        Thread starter = new Thread(() -> {
            try {
                startTorProcess();
            } catch (Throwable e) {
                synchronized (LOCK) {
                    ownState = State.ERROR;
                    ownError = String.valueOf(e.getMessage());
                    publishStatusLocked();
                    scheduleRestartLocked();
                }
                Slog.w(TAG, "Tor start failed: " + e);
            }
        }, "blackbox-tor-start");
        starter.setDaemon(true);
        starter.start();
    }

    private static void startTorProcess() throws IOException {
        Context context = BlackBoxCore.getContext();
        File nativeDir = new File(context.getApplicationInfo().nativeLibraryDir);
        File torBinary = new File(nativeDir, "libtor.so");
        if (!torBinary.exists()) {
            throw new IOException("libtor.so not found in " + nativeDir);
        }
        File dir = torDir();
        File dataDir = new File(dir, "data");
        //noinspection ResultOfMethodCallIgnored
        dataDir.mkdirs();

        String exitCountry = getExitCountry();
        File geoip = null;
        if (!exitCountry.isEmpty()) {
            geoip = ensureGeoIp(dir);
            if (geoip == null) {
                Slog.w(TAG, "GeoIP unavailable; exit country " + exitCountry
                        + " cannot be enforced, Tor will pick any exit");
            }
        }

        File torrc = new File(dir, "torrc");
        StringBuilder rc = new StringBuilder();
        rc.append("DataDirectory ").append(dataDir.getAbsolutePath()).append('\n');
        rc.append("SocksPort 127.0.0.1:").append(SOCKS_PORT).append('\n');
        rc.append("ControlPort 127.0.0.1:").append(CONTROL_PORT).append('\n');
        rc.append("CookieAuthentication 1\n");
        rc.append("ClientOnly 1\n");
        rc.append("SafeLogging 1\n");
        rc.append("Log notice stdout\n");
        rc.append("HardwareAccel 0\n");
        rc.append("AutomapHostsOnResolve 1\n");
        rc.append("VirtualAddrNetworkIPv4 10.192.0.0/10\n");
        if (geoip != null && !exitCountry.isEmpty()) {
            rc.append("GeoIPFile ").append(geoip.getAbsolutePath()).append('\n');
            rc.append("ExitNodes {").append(exitCountry).append("}\n");
            rc.append("StrictNodes 1\n");
        }
        try (FileOutputStream out = new FileOutputStream(torrc)) {
            out.write(rc.toString().getBytes("UTF-8"));
        }

        ProcessBuilder builder = new ProcessBuilder(
                torBinary.getAbsolutePath(), "-f", torrc.getAbsolutePath());
        builder.directory(dir);
        builder.redirectErrorStream(true);
        builder.environment().put("HOME", dir.getAbsolutePath());
        builder.environment().put("LD_LIBRARY_PATH", nativeDir.getAbsolutePath());
        Process process = builder.start();
        synchronized (LOCK) {
            torProcess = process;
            stopping = false;
        }
        Slog.i(TAG, "Tor process started, SOCKS 127.0.0.1:" + SOCKS_PORT);
        readTorOutput(process);
    }

    private static void readTorOutput(Process process) {
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(process.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher matcher = BOOTSTRAP_PATTERN.matcher(line);
                if (matcher.find()) {
                    int percent = Integer.parseInt(matcher.group(1));
                    synchronized (LOCK) {
                        ownBootstrap = percent;
                        ownState = percent >= 100 ? State.ON : State.STARTING;
                        if (percent >= 100) {
                            restartCount = 0;
                        }
                        publishStatusLocked();
                    }
                } else if (line.contains("[err]") || line.contains("[warn]")) {
                    // SafeLogging scrubs addresses; keep only the level
                    // summary in our log, never destinations.
                    Slog.w(TAG, "tor: " + line);
                    synchronized (LOCK) {
                        if (ownState != State.ON) {
                            ownError = line;
                            publishStatusLocked();
                        }
                    }
                }
            }
        } catch (Throwable ignored) {
        }
        int exitCode = -1;
        try {
            exitCode = process.waitFor();
        } catch (Throwable ignored) {
        }
        synchronized (LOCK) {
            if (torProcess == process) {
                torProcess = null;
            }
            if (stopping || !isEnabled()) {
                ownState = State.OFF;
                ownBootstrap = 0;
                releaseOwnerLockLocked();
            } else {
                ownState = State.ERROR;
                ownError = "Tor exited (code " + exitCode + ")";
                scheduleRestartLocked();
            }
            publishStatusLocked();
        }
        Slog.w(TAG, "Tor process exited, code " + exitCode);
    }

    private static void scheduleRestartLocked() {
        restartCount++;
        if (restartCount > MAX_RESTARTS) {
            ownError = ownError + " (giving up after " + MAX_RESTARTS + " restarts; toggle Tor off/on to retry)";
            releaseOwnerLockLocked();
            return;
        }
        long backoffMs = Math.min(30000L, 2000L << Math.min(restartCount, 4));
        nextRestartAt = System.currentTimeMillis() + backoffMs;
    }

    private static void stopLocked() {
        stopping = true;
        restartCount = 0;
        nextRestartAt = 0;
        if (torProcess != null) {
            torProcess.destroy();
            torProcess = null;
        }
        ownState = State.OFF;
        ownBootstrap = 0;
        ownError = "";
        publishStatusLocked();
        releaseOwnerLockLocked();
    }

    private static boolean isAlive(Process process) {
        try {
            process.exitValue();
            return false;
        } catch (IllegalThreadStateException e) {
            return true;
        }
    }

    /**
     * GeoIP (IPv4) is required for ExitNodes country selection and is not
     * bundled (9.9 MB). Downloaded once from the Tor Project when the user
     * sets an exit country, cached privately, refreshed monthly.
     * Returns null on failure; Tor then runs without country enforcement.
     */
    private static File ensureGeoIp(File dir) {
        File geoip = new File(dir, "geoip");
        if (geoip.exists() && geoip.length() > 0
                && System.currentTimeMillis() - geoip.lastModified() < GEOIP_MAX_AGE_MS) {
            return geoip;
        }
        File tmp = new File(dir, "geoip.tmp");
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(GEOIP_URL).openConnection(Proxy.NO_PROXY);
            conn.setConnectTimeout(15000);
            conn.setReadTimeout(60000);
            if (conn.getResponseCode() != 200) {
                return geoip.exists() ? geoip : null;
            }
            try (InputStream in = conn.getInputStream();
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    out.write(buffer, 0, read);
                }
            }
            if (tmp.length() < 1024 * 1024) { // sanity: real geoip is ~10 MB
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return geoip.exists() ? geoip : null;
            }
            //noinspection ResultOfMethodCallIgnored
            tmp.renameTo(geoip);
            return geoip;
        } catch (Throwable e) {
            Slog.w(TAG, "GeoIP download failed: " + e);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return geoip.exists() && geoip.length() > 0 ? geoip : null;
        } finally {
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    // ---- status for UI (own state, or owner's published status file) ----

    private static File statusFile() {
        return new File(torDir(), "status.properties");
    }

    private static void publishStatusLocked() {
        try {
            File dir = torDir();
            //noinspection ResultOfMethodCallIgnored
            dir.mkdirs();
            Properties props = new Properties();
            props.setProperty("state", ownState.name());
            props.setProperty("bootstrap", String.valueOf(ownBootstrap));
            props.setProperty("error", ownError);
            props.setProperty("updatedAt", String.valueOf(System.currentTimeMillis()));
            try (FileOutputStream out = new FileOutputStream(statusFile())) {
                props.store(out, null);
            }
        } catch (Throwable ignored) {
        }
    }

    public static Status getStatus() {
        if (!isEnabled()) {
            return new Status(State.OFF, 0, "");
        }
        synchronized (LOCK) {
            if (torProcess != null && isAlive(torProcess)) {
                return new Status(ownState, ownBootstrap, ownError);
            }
            if (ownState == State.ERROR) {
                return new Status(State.ERROR, ownBootstrap, ownError);
            }
        }
        // Another process owns Tor: read its published status.
        try {
            Properties props = new Properties();
            try (FileInputStream in = new FileInputStream(statusFile())) {
                props.load(in);
            }
            long updatedAt = Long.parseLong(props.getProperty("updatedAt", "0"));
            State state = State.valueOf(props.getProperty("state", "STARTING"));
            int bootstrap = Integer.parseInt(props.getProperty("bootstrap", "0"));
            String error = props.getProperty("error", "");
            if (state == State.ON && System.currentTimeMillis() - updatedAt > 120000) {
                // Owner may have died without updating; watchdog restarts.
                return new Status(State.STARTING, bootstrap, error);
            }
            return new Status(state, bootstrap, error);
        } catch (Throwable e) {
            return new Status(State.STARTING, 0, "");
        }
    }

    /**
     * Fetch the public IP through Tor's SOCKS port (blocking; call off the
     * UI thread). Returns the IP, or throws with a readable reason. The
     * result is shown to the user only and never stored.
     */
    public static String fetchExitIp() throws IOException {
        Proxy proxy = new Proxy(Proxy.Type.SOCKS,
                new InetSocketAddress("127.0.0.1", SOCKS_PORT));
        HttpURLConnection conn =
                (HttpURLConnection) new URL("https://api.ipify.org").openConnection(proxy);
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(30000);
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(conn.getInputStream(), "UTF-8"))) {
            String ip = reader.readLine();
            if (TextUtils.isEmpty(ip)) {
                throw new IOException("empty response");
            }
            return ip.trim();
        } finally {
            conn.disconnect();
        }
    }
}
