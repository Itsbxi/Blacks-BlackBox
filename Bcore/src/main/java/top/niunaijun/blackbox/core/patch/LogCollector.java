package top.niunaijun.blackbox.core.patch;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.os.Build;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import top.niunaijun.blackbox.BlackBoxCore;

/**
 * Collects every LainPatch diagnostic into one shareable report so
 * the user can send it to Muse/developer in one tap instead of
 * screenshots: apply/overlay logs, per-patch meta + patch.txt +
 * selection + registry source, universal toggles, engine script,
 * recorded crash stack traces, a filtered logcat tail, and
 * device/build/engine/guest info.
 *
 * Privacy: collection is local. Nothing is uploaded here except
 * {@link #upload} which the UI only calls after an explicit
 * per-upload consent dialog with a user-entered https endpoint.
 * Secrets are redacted from every collected text.
 */
public final class LogCollector {
    private static final int MAX_FILE_BYTES = 512 * 1024;
    private static final int MAX_TOTAL_CHARS = 2 * 1024 * 1024;

    public static final class Report {
        public final String text;
        public final File zipFile;
        public final String summary;

        Report(String text, File zipFile, String summary) {
            this.text = text;
            this.zipFile = zipFile;
            this.summary = summary;
        }
    }

    private LogCollector() {
    }

    /** Record a crash stack trace for the next log collection. */
    public static void recordCrash(String where, Throwable t) {
        try {
            Context ctx = BlackBoxCore.getContext();
            if (ctx == null) return;
            File dir = new File(ctx.getFilesDir(), "lainpatch/crashes");
            dir.mkdirs();
            String name = "crash-" + System.currentTimeMillis() + ".log";
            StringWriter sw = new StringWriter();
            sw.write(new Date() + " " + where + " thread="
                    + Thread.currentThread().getName() + "\n");
            if (t != null) t.printStackTrace(new PrintWriter(sw));
            try (FileOutputStream out =
                         new FileOutputStream(new File(dir, name))) {
                out.write(redact(sw.toString())
                        .getBytes(StandardCharsets.UTF_8));
            }
            // Keep only the newest 10 crash files.
            File[] files = dir.listFiles();
            if (files != null && files.length > 10) {
                Arrays.sort(files,
                        Comparator.comparingLong(File::lastModified));
                for (int i = 0; i < files.length - 10; i++) {
                    files[i].delete();
                }
            }
        } catch (Throwable ignored) {
        }
    }

    public static Report collect(Context context, int userId,
                                 String packageName, String appName)
            throws IOException {
        StringBuilder sb = new StringBuilder();
        List<String[]> entries = new ArrayList<>(); // zip name, text

        String header = header(context, userId, packageName, appName);
        sb.append(header);
        entries.add(new String[]{"00-info.txt", header});

        File appDir = PatchStore.appDir(userId, packageName);
        addFile(sb, entries, "apply.log",
                new File(appDir, "apply.log"));
        addFile(sb, entries, "overlay.log",
                new File(appDir, "overlay.log"));
        addFile(sb, entries, "overlay-crashed.log",
                new File(appDir, "overlay-crashed.log"));
        addFile(sb, entries, "universal.properties",
                new File(appDir, "universal.properties"));
        addFile(sb, entries, "manifest-patch.properties",
                new File(appDir, ManifestPatch.FILE_NAME));

        // Per-patch files.
        try {
            for (PatchStore.PatchInfo info
                    : PatchStore.list(userId, packageName)) {
                String base = "patches/" + safe(info.id) + "/";
                String meta = "name=" + info.name + "\nauthor="
                        + info.author + "\nenabled=" + info.enabled
                        + "\nrules=" + info.ruleCount
                        + "\nunsupported=" + info.unsupportedCount
                        + "\nerrors=" + info.errorCount
                        + "\nbundleFile=" + info.bundleFile
                        + "\ndeclaredPatches=" + info.declaredPatches
                        + "\nselectedPatches=" + info.selectedPatches
                        + "\nrepairStatus=" + info.repairStatus
                        + "\nneedsReimport=" + info.needsReimport
                        + "\ndescription=" + info.description + "\n";
                section(sb, base + "info.txt", meta);
                entries.add(new String[]{base + "info.txt", meta});
                addFile(sb, entries, base + "patch.txt",
                        new File(info.dir, "patch.txt"));
                addFile(sb, entries, base + "meta.properties",
                        new File(info.dir, "meta.properties"));
                addFile(sb, entries, base + "morphe-selection.txt",
                        new File(info.dir, "morphe-selection.txt"));
                addFile(sb, entries, base + "registry-source.txt",
                        new File(info.dir, "registry-source.txt"));
                // Pack file listing (names/sizes only, no binaries).
                try {
                    List<String> pack = PatchStore.listPackFiles(info);
                    if (!pack.isEmpty()) {
                        String listing = String.join("\n", pack) + "\n";
                        section(sb, base + "pack-files.txt", listing);
                        entries.add(new String[]{
                                base + "pack-files.txt", listing});
                    }
                } catch (Throwable ignored) {
                }
            }
        } catch (Throwable t) {
            section(sb, "patches-error.txt", String.valueOf(t));
        }

        // Engine script + downloaded engine state.
        try {
            File script = new File(context.getFilesDir(),
                    "lainpatch-engine/engine-script.txt");
            addFile(sb, entries, "engine-script.txt", script);
        } catch (Throwable ignored) {
        }

        // Recorded crashes (newest first, cap 5).
        try {
            File crashDir = new File(context.getFilesDir(),
                    "lainpatch/crashes");
            File[] crashes = crashDir.listFiles();
            if (crashes != null) {
                Arrays.sort(crashes, (a, b) -> Long.compare(
                        b.lastModified(), a.lastModified()));
                for (int i = 0; i < Math.min(5, crashes.length); i++) {
                    addFile(sb, entries,
                            "crashes/" + crashes[i].getName(),
                            crashes[i]);
                }
            }
        } catch (Throwable ignored) {
        }

        String logcat = logcatTail();
        if (!logcat.isEmpty()) {
            section(sb, "logcat.txt", logcat);
            entries.add(new String[]{"logcat.txt", logcat});
        }

        String text = sb.toString();
        if (text.length() > MAX_TOTAL_CHARS) {
            text = text.substring(0, MAX_TOTAL_CHARS)
                    + "\n...(report truncated)...\n";
        }
        text = redact(text);

        // Zip into cache/shared_logs (FileProvider path).
        File dir = new File(context.getCacheDir(), "shared_logs");
        dir.mkdirs();
        String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss",
                Locale.US).format(new Date());
        File zip = new File(dir, "lainbox-logs-" + safe(packageName)
                + "-" + stamp + ".zip");
        try (ZipOutputStream zos = new ZipOutputStream(
                new FileOutputStream(zip))) {
            for (String[] e : entries) {
                zos.putNextEntry(new ZipEntry(e[0]));
                zos.write(redact(e[1]).getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            zos.putNextEntry(new ZipEntry("full-report.txt"));
            zos.write(text.getBytes(StandardCharsets.UTF_8));
            zos.closeEntry();
        }
        String summary = "LainBox logs: " + appName + " (" + packageName
                + "), engine " + PatchEngineUpdater.describe(context)
                + ", " + entries.size() + " log file(s), "
                + (zip.length() / 1024) + " KB zip";
        return new Report(text, zip, summary);
    }

    /**
     * POST the zip to a user-configured https endpoint. The UI must
     * get explicit consent for this specific upload first; there is
     * no automatic/silent upload anywhere.
     */
    public static String upload(File zip, String endpoint)
            throws IOException {
        if (endpoint == null
                || !endpoint.toLowerCase(Locale.US).startsWith("https://")) {
            throw new IOException("Endpoint must be an https:// URL");
        }
        HttpURLConnection conn = (HttpURLConnection)
                new URL(endpoint).openConnection();
        conn.setConnectTimeout(15000);
        conn.setReadTimeout(60000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/zip");
        conn.setRequestProperty("X-LainBox-Logs", zip.getName());
        try (OutputStream out = conn.getOutputStream();
             FileInputStream in = new FileInputStream(zip)) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            throw new IOException("Upload failed: HTTP " + code);
        }
        return "Uploaded " + (zip.length() / 1024)
                + " KB (HTTP " + code + ")";
    }

    /** GitHub new-issue URL with a prefilled (truncated) draft. */
    public static String githubIssueUrl(String summary, String text) {
        String body = "## LainBox log report\n\n" + summary
                + "\n\nAttach the exported lainbox-logs zip if you can."
                + "\n\n```\n" + tail(text, 6000) + "\n```\n";
        return "https://github.com/Itsbxi/Blacks-BlackBox/issues/new"
                + "?title=" + encode("[LainPatch] " + summary)
                + "&body=" + encode(body);
    }

    /** Redact secrets/tokens from collected text. */
    public static String redact(String text) {
        if (text == null) return "";
        String out = text;
        out = out.replaceAll("(?i)(ghp|gho|ghu|ghs|ghr)_[A-Za-z0-9_]{20,}",
                "[REDACTED-TOKEN]");
        out = out.replaceAll("github_pat_[A-Za-z0-9_]{20,}",
                "[REDACTED-TOKEN]");
        out = out.replaceAll("(?i)Bearer\\s+[A-Za-z0-9._\\-]{12,}",
                "Bearer [REDACTED]");
        out = out.replaceAll(
                "(?i)(password|passwd|token|api[_-]?key|secret|"
                        + "authorization|cookie)\\s*[:=]\\s*\\S+",
                "$1=[REDACTED]");
        out = out.replaceAll("(?i)(https?://)[^/@\\s]+:[^/@\\s]+@",
                "$1[REDACTED]@");
        return out;
    }

    private static String header(Context context, int userId,
                                 String packageName, String appName) {
        StringBuilder sb = new StringBuilder();
        sb.append("=== LainBox Virtual log report ===\n");
        sb.append("time: ").append(new Date()).append('\n');
        sb.append("guest: ").append(appName).append(" (")
                .append(packageName).append(") user ").append(userId)
                .append('\n');
        try {
            PackageInfo host = context.getPackageManager()
                    .getPackageInfo(context.getPackageName(), 0);
            sb.append("host: ").append(context.getPackageName())
                    .append(' ').append(host.versionName)
                    .append(" (").append(host.versionCode).append(")\n");
        } catch (Throwable ignored) {
        }
        try {
            PackageInfo guest = context.getPackageManager()
                    .getPackageInfo(packageName, 0);
            sb.append("guest version: ").append(guest.versionName)
                    .append(" (").append(guest.versionCode).append(")\n");
        } catch (Throwable ignored) {
        }
        sb.append("engine: ")
                .append(PatchEngineUpdater.describe(context)).append('\n');
        sb.append("device: ").append(Build.MANUFACTURER).append(' ')
                .append(Build.MODEL).append(" (").append(Build.DEVICE)
                .append(")\n");
        sb.append("android: ").append(Build.VERSION.RELEASE)
                .append(" SDK ").append(Build.VERSION.SDK_INT).append('\n');
        sb.append("abis: ").append(Arrays.toString(Build.SUPPORTED_ABIS))
                .append('\n');
        Runtime rt = Runtime.getRuntime();
        sb.append("heap: max=").append(rt.maxMemory() / 1048576)
                .append("MB free=").append(rt.freeMemory() / 1048576)
                .append("MB\n");
        sb.append("Note: secrets/tokens are redacted. Nothing was "
                + "uploaded automatically; you chose to share this.\n");
        return sb.toString();
    }

    private static void addFile(StringBuilder sb, List<String[]> entries,
                                String name, File file) {
        if (file == null || !file.isFile()) return;
        String text = readCapped(file);
        if (text.isEmpty()) return;
        section(sb, name, text);
        entries.add(new String[]{name, text});
    }

    private static void section(StringBuilder sb, String name,
                                String text) {
        sb.append("\n----- ").append(name).append(" -----\n");
        sb.append(text);
        if (!text.endsWith("\n")) sb.append('\n');
    }

    private static String readCapped(File file) {
        try {
            long len = file.length();
            long skip = Math.max(0, len - MAX_FILE_BYTES);
            byte[] bytes = new byte[(int) Math.min(len, MAX_FILE_BYTES)];
            try (FileInputStream in = new FileInputStream(file)) {
                long skipped = 0;
                while (skipped < skip) {
                    long s = in.skip(skip - skipped);
                    if (s <= 0) break;
                    skipped += s;
                }
                int off = 0;
                int n;
                while (off < bytes.length
                        && (n = in.read(bytes, off,
                        bytes.length - off)) > 0) {
                    off += n;
                }
            }
            // Binary patch.txt etc: say so instead of dumping garbage.
            for (byte b : bytes) {
                if (b == 0) {
                    return "(binary file, " + len + " bytes, omitted)\n";
                }
            }
            String text = new String(bytes, StandardCharsets.UTF_8);
            return skip > 0
                    ? "...(earlier truncated)...\n" + text : text;
        } catch (Throwable t) {
            return "(could not read: " + t + ")\n";
        }
    }

    /** Filtered logcat tail: our tags + crashes only, capped. */
    private static String logcatTail() {
        try {
            Process process = Runtime.getRuntime().exec(
                    new String[]{"logcat", "-d", "-t", "3000",
                            "-v", "threadtime"});
            StringBuilder sb = new StringBuilder();
            try (BufferedReader reader = new BufferedReader(
                    new InputStreamReader(process.getInputStream(),
                            StandardCharsets.UTF_8))) {
                String line;
                while ((line = reader.readLine()) != null) {
                    String low = line.toLowerCase(Locale.US);
                    if (low.contains("lainpatch")
                            || low.contains("blackbox")
                            || low.contains("morphe")
                            || low.contains("androidruntime")
                            || low.contains("fatal exception")) {
                        sb.append(line).append('\n');
                        if (sb.length() > 256 * 1024) break;
                    }
                }
            }
            process.destroy();
            return sb.toString();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String tail(String text, int max) {
        return text.length() <= max
                ? text : text.substring(text.length() - max);
    }

    private static String safe(String s) {
        return s == null ? "app"
                : s.replaceAll("[^A-Za-z0-9._-]", "_");
    }

    private static String encode(String s) {
        try {
            return java.net.URLEncoder.encode(s, "UTF-8")
                    .replace("+", "%20");
        } catch (Throwable t) {
            return "";
        }
    }
}
