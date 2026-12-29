package top.niunaijun.blackbox.core.patch;

import android.app.Application;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import dalvik.system.DexClassLoader;
import top.niunaijun.blackbox.BlackBoxCore;

/**
 * STABLE host-side hot updater for the LainPatch engine.
 *
 * CI publishes {@code lainpatch-engine-v<N>.dex} (+ .sha256) as a
 * GitHub release asset next to the APKs. This class checks the
 * latest release, downloads a newer engine dex, verifies its
 * sha256, and loads it child-first so its patch-package classes
 * shadow the bundled ones. Any failure (bad hash, load error,
 * version mismatch, linkage error at call time) rolls back to
 * the bundled engine and marks that download bad.
 *
 * Storage: {@code <host files>/lainpatch-engine/}
 *   engine-v<N>.dex      downloaded engine (read-only)
 *   engine.properties    version, sha256, source, badVersion,
 *                        autoUpdate, lastCheckMs
 *   engine-script.txt    user script (Engine Editor)
 *
 * This class and {@link PatchEngine} are excluded from the
 * engine dex and from child-first loading; changing them needs
 * an APK. Everything else in the patch package updates hot.
 */
public final class PatchEngineUpdater {

    private static final String TAG = "LainPatch";
    private static final String LATEST_RELEASE_API =
            "https://api.github.com/repos/Itsbxi/Blacks-BlackBox"
                    + "/releases/latest";
    private static final Pattern ENGINE_ASSET = Pattern.compile(
            "lainpatch-engine-v(\\d+)\\.dex");
    private static final long MAX_ENGINE_BYTES = 32L * 1024 * 1024;
    private static final long AUTO_CHECK_INTERVAL_MS =
            24L * 60 * 60 * 1000;
    private static final String PATCH_PACKAGE =
            "top.niunaijun.blackbox.core.patch.";

    private static volatile PatchEngine cachedEngine;
    private static volatile String cachedSource = "bundled";
    private static volatile boolean reloadPending;

    private PatchEngineUpdater() {
    }

    // ---- Storage --------------------------------------------------

    public static File engineDir(Context context) {
        Context host = hostContext(context);
        File dir = new File(host.getFilesDir(), "lainpatch-engine");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        return dir;
    }

    private static Context hostContext(Context context) {
        try {
            Context host = BlackBoxCore.getContext();
            if (host != null) return host;
        } catch (Throwable ignored) {
        }
        return context;
    }

    private static File propsFile(Context context) {
        return new File(engineDir(context), "engine.properties");
    }

    private static synchronized Properties loadProps(Context context) {
        Properties props = new Properties();
        File file = propsFile(context);
        if (file.isFile()) {
            try (InputStream in = new FileInputStream(file)) {
                props.load(in);
            } catch (Throwable t) {
                Log.w(TAG, "engine properties unreadable", t);
            }
        }
        return props;
    }

    private static synchronized void saveProps(Context context,
                                               Properties props) {
        try (FileOutputStream out =
                     new FileOutputStream(propsFile(context))) {
            props.store(out, "LainPatch engine updater");
        } catch (Throwable t) {
            Log.w(TAG, "engine properties save failed", t);
        }
    }

    public static int bundledVersion() {
        return DexOverlayBuilder.ENGINE_VERSION;
    }

    /** Downloaded engine version on disk, or 0 if none. */
    public static int downloadedVersion(Context context) {
        try {
            return Integer.parseInt(loadProps(context)
                    .getProperty("version", "0"));
        } catch (Throwable t) {
            return 0;
        }
    }

    public static boolean autoUpdateEnabled(Context context) {
        return !"false".equals(loadProps(context)
                .getProperty("autoUpdate", "true"));
    }

    public static void setAutoUpdateEnabled(Context context,
                                            boolean enabled) {
        Properties props = loadProps(context);
        props.setProperty("autoUpdate", String.valueOf(enabled));
        saveProps(context, props);
    }

    /** "Engine v16 (bundled)" / "Engine v17 (downloaded, build-77)". */
    public static String describe(Context context) {
        PatchEngine engine = engine(context);
        return "Engine v" + engine.version() + " (" + cachedSource
                + (engine.version() == bundledVersion()
                        && !"bundled".equals(cachedSource)
                        ? "" : ", bundled v" + bundledVersion())
                + ")";
    }

    // ---- Engine loading -------------------------------------------

    /**
     * The active engine for this process: downloaded dex when a
     * verified newer one is on disk, bundled otherwise. Guarded:
     * linkage failures from a downloaded engine roll back to
     * bundled and retry once.
     */
    public static PatchEngine engine(Context context) {
        PatchEngine engine = cachedEngine;
        if (engine != null && !reloadPending) return engine;
        synchronized (PatchEngineUpdater.class) {
            if (cachedEngine != null && !reloadPending) {
                return cachedEngine;
            }
            // Do not swap engines mid-overlay-build; progress and
            // cancel belong to the running builder instance.
            if (reloadPending && cachedEngine != null
                    && "building".equals(
                            cachedEngine.progress().state)) {
                return cachedEngine;
            }
            reloadPending = false;
            cachedEngine = loadEngine(context);
            return cachedEngine;
        }
    }

    private static PatchEngine loadEngine(Context context) {
        Properties props = loadProps(context);
        int version = 0;
        try {
            version = Integer.parseInt(
                    props.getProperty("version", "0"));
        } catch (Throwable ignored) {
        }
        int badVersion = 0;
        try {
            badVersion = Integer.parseInt(
                    props.getProperty("badVersion", "0"));
        } catch (Throwable ignored) {
        }
        if (version > bundledVersion() && version != badVersion) {
            File dex = new File(engineDir(context),
                    "engine-v" + version + ".dex");
            String expectedSha = props.getProperty("sha256", "");
            try {
                if (!dex.isFile()) {
                    throw new IllegalStateException("dex missing");
                }
                String actualSha = sha256(dex);
                if (!expectedSha.isEmpty()
                        && !expectedSha.equalsIgnoreCase(actualSha)) {
                    throw new IllegalStateException(
                            "sha256 mismatch");
                }
                // Android 14+ requires dynamically loaded code
                // files to be read-only.
                //noinspection ResultOfMethodCallIgnored
                dex.setReadOnly();
                ClassLoader loader = new ChildFirstLoader(
                        dex.getAbsolutePath(),
                        PatchEngineUpdater.class.getClassLoader());
                Class<?> impl = Class.forName(
                        PATCH_PACKAGE + "PatchEngineImpl", true, loader);
                PatchEngine engine = (PatchEngine) impl
                        .getDeclaredConstructor().newInstance();
                if (engine.version() != version) {
                    throw new IllegalStateException(
                            "engine reports v" + engine.version()
                                    + ", expected v" + version);
                }
                cachedSource = props.getProperty("source",
                        "downloaded");
                Log.i(TAG, "LainPatch engine v" + version
                        + " loaded from downloaded dex");
                return new GuardedEngine(context, engine, version);
            } catch (Throwable t) {
                Log.w(TAG, "Downloaded engine v" + version
                        + " failed to load, rolling back to bundled v"
                        + bundledVersion(), t);
                markBad(context, version);
            }
        }
        cachedSource = "bundled";
        return new PatchEngineImpl();
    }

    private static void markBad(Context context, int version) {
        Properties props = loadProps(context);
        props.setProperty("badVersion", String.valueOf(version));
        saveProps(context, props);
        synchronized (PatchEngineUpdater.class) {
            cachedEngine = null;
            cachedSource = "bundled";
        }
    }

    /** Child-first for patch-package classes except stable host API. */
    private static final class ChildFirstLoader extends DexClassLoader {
        // Android ClassLoader has no getClassLoadingLock; per-name locks.
        private final ConcurrentHashMap<String, Object> classLocks =
                new ConcurrentHashMap<>();

        ChildFirstLoader(String dexPath, ClassLoader parent) {
            super(dexPath, null, null, parent);
        }

        private Object lockFor(String name) {
            Object lock = classLocks.get(name);
            if (lock == null) {
                Object fresh = new Object();
                lock = classLocks.putIfAbsent(name, fresh);
                if (lock == null) lock = fresh;
            }
            return lock;
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve)
                throws ClassNotFoundException {
            if (name.startsWith(PATCH_PACKAGE)
                    && !name.equals(PATCH_PACKAGE + "PatchEngine")
                    && !name.startsWith(
                            PATCH_PACKAGE + "PatchEngine$")
                    && !name.startsWith(
                            PATCH_PACKAGE + "PatchEngineUpdater")
                    && !name.startsWith(
                            PATCH_PACKAGE + "MorpheBridge")) {
                synchronized (lockFor(name)) {
                    Class<?> loaded = findLoadedClass(name);
                    if (loaded == null) {
                        try {
                            loaded = findClass(name);
                        } catch (ClassNotFoundException e) {
                            loaded = super.loadClass(name, false);
                        }
                    }
                    if (resolve) resolveClass(loaded);
                    return loaded;
                }
            }
            return super.loadClass(name, resolve);
        }
    }

    /**
     * Wraps a downloaded engine: linkage/API errors mark it bad,
     * roll back to bundled, and retry the call once there.
     */
    private static final class GuardedEngine implements PatchEngine {
        private final Context context;
        private final PatchEngine delegate;
        private final int version;

        GuardedEngine(Context context, PatchEngine delegate,
                      int version) {
            this.context = context;
            this.delegate = delegate;
            this.version = version;
        }

        private interface Call<T> {
            T run(PatchEngine engine);
        }

        private <T> T guarded(Call<T> call) {
            try {
                return call.run(delegate);
            } catch (LinkageError e) {
                Log.w(TAG, "Downloaded engine v" + version
                        + " linkage failure, rolling back to bundled",
                        e);
                markBad(context, version);
                return call.run(new PatchEngineImpl());
            }
        }

        @Override public int version() { return delegate.version(); }

        @Override
        public void installOverlay(final ApplicationInfo info,
                                   final String packageName,
                                   final int userId,
                                   final ClassLoader guestClassLoader,
                                   final Context ctx) {
            guarded(engine -> {
                engine.installOverlay(info, packageName, userId,
                        guestClassLoader, ctx);
                return null;
            });
        }

        @Override
        public void buildOverlay(final ApplicationInfo info,
                                 final String packageName,
                                 final int userId, final Context ctx) {
            guarded(engine -> {
                engine.buildOverlay(info, packageName, userId, ctx);
                return null;
            });
        }

        @Override
        public void markGuestStarted(final int userId,
                                     final String packageName) {
            guarded(engine -> {
                engine.markGuestStarted(userId, packageName);
                return null;
            });
        }

        @Override
        public void requestCancelBuild() {
            delegate.requestCancelBuild();
        }

        @Override
        public Progress progress() {
            return delegate.progress();
        }

        @Override
        public String overlayGateState(
                final ApplicationInfo info,
                final String packageName, final int userId,
                final Context ctx, final boolean startBuild) {
            return guarded(engine -> engine.overlayGateState(info,
                    packageName, userId, ctx, startBuild));
        }

        @Override
        public Progress overlayGateProgress(final int userId,
                                            final String packageName) {
            return guarded(engine -> engine.overlayGateProgress(
                    userId, packageName));
        }

        @Override
        public void installRuntime(final Application application,
                                   final String packageName,
                                   final int userId) {
            guarded(engine -> {
                engine.installRuntime(application, packageName, userId);
                return null;
            });
        }

        @Override
        public void installUniversalEarly(final Context ctx,
                                          final String packageName,
                                          final int userId) {
            guarded(engine -> {
                engine.installUniversalEarly(ctx, packageName, userId);
                return null;
            });
        }

        @Override
        public List<String> previewLines(final File patchDir) {
            return guarded(engine -> engine.previewLines(patchDir));
        }

        @Override
        public List<String> validateScript(final String text) {
            return guarded(engine -> engine.validateScript(text));
        }

        @Override
        public String defaultScript() {
            return delegate.defaultScript();
        }
    }

    // ---- Update check / download ----------------------------------

    public static final class UpdateResult {
        public final boolean updated;
        public final String message;

        UpdateResult(boolean updated, String message) {
            this.updated = updated;
            this.message = message;
        }
    }

    /**
     * Check GitHub latest release for a newer engine dex and
     * install it. Network: call off the main thread. Applies to
     * the next overlay build / guest launch (this process reloads
     * when no build is running).
     */
    public static UpdateResult checkForUpdate(Context context) {
        Properties props = loadProps(context);
        props.setProperty("lastCheckMs",
                String.valueOf(System.currentTimeMillis()));
        saveProps(context, props);
        try {
            JSONObject release = new JSONObject(
                    httpGetString(LATEST_RELEASE_API));
            String tag = release.optString("tag_name", "");
            JSONArray assets = release.optJSONArray("assets");
            if (assets == null) {
                return new UpdateResult(false,
                        "No assets in latest release " + tag);
            }
            int bestVersion = 0;
            String dexUrl = null;
            String shaUrl = null;
            for (int i = 0; i < assets.length(); i++) {
                JSONObject asset = assets.optJSONObject(i);
                if (asset == null) continue;
                String name = asset.optString("name", "");
                Matcher matcher = ENGINE_ASSET.matcher(name);
                if (matcher.matches()) {
                    int version = Integer.parseInt(matcher.group(1));
                    if (version > bestVersion) {
                        bestVersion = version;
                        dexUrl = asset.optString(
                                "browser_download_url", null);
                        shaUrl = null;
                    }
                } else if (bestVersion > 0 && name.equals(
                        "lainpatch-engine-v" + bestVersion
                                + ".dex.sha256")) {
                    shaUrl = asset.optString(
                            "browser_download_url", null);
                }
            }
            // sha asset may precede the dex in the list; rescan.
            if (bestVersion > 0 && shaUrl == null) {
                String wanted = "lainpatch-engine-v" + bestVersion
                        + ".dex.sha256";
                for (int i = 0; i < assets.length(); i++) {
                    JSONObject asset = assets.optJSONObject(i);
                    if (asset != null && wanted.equals(
                            asset.optString("name", ""))) {
                        shaUrl = asset.optString(
                                "browser_download_url", null);
                    }
                }
            }
            if (bestVersion == 0 || dexUrl == null) {
                return new UpdateResult(false,
                        "Latest release " + tag
                                + " has no engine dex yet");
            }
            int current = Math.max(bundledVersion(),
                    downloadedVersion(context));
            if (bestVersion <= current) {
                return new UpdateResult(false,
                        "Engine up to date (v" + current + ")");
            }
            if (shaUrl == null) {
                return new UpdateResult(false,
                        "Engine v" + bestVersion
                                + " has no .sha256 asset; not installing");
            }
            String expectedSha = httpGetString(shaUrl).trim()
                    .split("\\s+")[0].toLowerCase();
            File dir = engineDir(context);
            File tmp = new File(dir,
                    "engine-v" + bestVersion + ".dex.tmp");
            download(dexUrl, tmp);
            String actualSha = sha256(tmp);
            if (!expectedSha.equals(actualSha)) {
                //noinspection ResultOfMethodCallIgnored
                tmp.delete();
                return new UpdateResult(false,
                        "Engine v" + bestVersion
                                + " sha256 mismatch; not installing");
            }
            File dest = new File(dir,
                    "engine-v" + bestVersion + ".dex");
            if (dest.exists()) {
                //noinspection ResultOfMethodCallIgnored
                dest.setWritable(true);
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
            }
            if (!tmp.renameTo(dest)) {
                throw new IllegalStateException(
                        "cannot install engine dex");
            }
            //noinspection ResultOfMethodCallIgnored
            dest.setReadOnly();
            Properties updated = loadProps(context);
            updated.setProperty("version",
                    String.valueOf(bestVersion));
            updated.setProperty("sha256", actualSha);
            updated.setProperty("source", "downloaded " + tag);
            updated.remove("badVersion");
            saveProps(context, updated);
            synchronized (PatchEngineUpdater.class) {
                reloadPending = true;
            }
            // Validate it loads now (rolls back + marks bad if not),
            // so the user hears about it here, not at guest launch.
            PatchEngine loaded = engine(context);
            if (loaded.version() != bestVersion) {
                return new UpdateResult(false,
                        "Engine v" + bestVersion
                                + " downloaded but failed to load; "
                                + "rolled back to bundled v"
                                + bundledVersion());
            }
            return new UpdateResult(true,
                    "Engine updated to v" + bestVersion + " (" + tag
                            + "); applies on next build/launch");
        } catch (Throwable t) {
            Log.w(TAG, "Engine update check failed", t);
            return new UpdateResult(false,
                    "Engine update check failed: " + t.getMessage());
        }
    }

    /** Daily auto-check, background thread, if toggle is on. */
    public static void maybeAutoUpdate(final Context context) {
        try {
            if (!autoUpdateEnabled(context)) return;
            long lastCheck = 0;
            try {
                lastCheck = Long.parseLong(loadProps(context)
                        .getProperty("lastCheckMs", "0"));
            } catch (Throwable ignored) {
            }
            if (System.currentTimeMillis() - lastCheck
                    < AUTO_CHECK_INTERVAL_MS) {
                return;
            }
            Thread thread = new Thread(() -> {
                UpdateResult result = checkForUpdate(context);
                Log.i(TAG, "Engine auto-update: " + result.message);
            }, "lainpatch-engine-update");
            thread.setDaemon(true);
            thread.start();
        } catch (Throwable t) {
            Log.w(TAG, "Engine auto-update scheduling failed", t);
        }
    }

    /** Remove downloaded engine; back to bundled on next load. */
    public static void resetToBundled(Context context) {
        Properties props = loadProps(context);
        props.remove("version");
        props.remove("sha256");
        props.remove("source");
        props.remove("badVersion");
        saveProps(context, props);
        synchronized (PatchEngineUpdater.class) {
            reloadPending = true;
            cachedEngine = null;
            cachedSource = "bundled";
        }
    }

    // ---- HTTP / hash helpers --------------------------------------

    private static HttpURLConnection open(String url)
            throws Exception {
        HttpURLConnection connection =
                (HttpURLConnection) new URL(url).openConnection();
        connection.setConnectTimeout(15000);
        connection.setReadTimeout(60000);
        connection.setRequestProperty("User-Agent", "LainBoxVirtual");
        connection.setRequestProperty("Accept",
                "application/vnd.github+json");
        return connection;
    }

    private static String httpGetString(String url) throws Exception {
        HttpURLConnection connection = open(url);
        try (InputStream in = connection.getInputStream()) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                out.write(buffer, 0, read);
                if (out.size() > 4 * 1024 * 1024) {
                    throw new IllegalStateException("response too big");
                }
            }
            return new String(out.toByteArray(),
                    StandardCharsets.UTF_8);
        } finally {
            connection.disconnect();
        }
    }

    private static void download(String url, File dest)
            throws Exception {
        HttpURLConnection connection = open(url);
        try (InputStream in = connection.getInputStream();
             FileOutputStream out = new FileOutputStream(dest)) {
            byte[] buffer = new byte[65536];
            int read;
            long total = 0;
            while ((read = in.read(buffer)) > 0) {
                total += read;
                if (total > MAX_ENGINE_BYTES) {
                    throw new IllegalStateException(
                            "engine dex too big");
                }
                out.write(buffer, 0, read);
            }
        } finally {
            connection.disconnect();
        }
    }

    static String sha256(File file) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        try (InputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) > 0) {
                digest.update(buffer, 0, read);
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            hex.append(String.format("%02x", b));
        }
        return hex.toString();
    }
}
