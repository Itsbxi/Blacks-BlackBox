package top.niunaijun.blackbox.core.patch;

import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import org.jf.baksmali.Baksmali;
import org.jf.baksmali.BaksmaliOptions;
import org.jf.dexlib2.DexFileFactory;
import org.jf.dexlib2.Opcodes;
import org.jf.dexlib2.iface.DexFile;
import org.jf.smali.Smali;
import org.jf.smali.SmaliOptions;

import top.niunaijun.blackbox.core.xposed.VirtualRootManager;

/**
 * LainPatch phase 2: dex overlay for arbitrary smali MATCH_REPLACE.
 *
 * The guest APK is never modified, rebuilt or re-signed. Instead:
 *   1. Guest classes*.dex entries are extracted (read-only) from the
 *      clone's APK/splits.
 *   2. Dex files containing targeted classes are disassembled with
 *      baksmali into a cache directory (once per guest dex identity).
 *   3. Each OVERLAY rule's MATCH/REPLACE (literal or regex, with
 *      ${GROUPn} capture refs) is applied to the targeted .smali
 *      files.
 *   4. Only the modified .smali files are assembled with smali into a
 *      small overlay dex, cached keyed by guest dex identity + patch
 *      contents.
 *   5. The overlay dex is prepended to the guest classloader before
 *      makeApplication, so patched classes shadow the originals.
 *
 * Removing/disabling the patch and restarting fully reverts, because
 * the original dex in the APK was never touched.
 */
public final class DexOverlayBuilder {
    private static final String TAG = "LainPatch";

    private DexOverlayBuilder() {
    }

    /**
     * Called from BActivityThread before makeApplication, when the
     * guest classloader exists but no guest class has loaded yet.
     * No-op (baseline startup) unless the app has enabled patches with
     * overlay rules and Virtual Root opted in.
     */
    public static void installIfEnabled(ApplicationInfo info,
                                        String packageName, int userId,
                                        ClassLoader guestClassLoader,
                                        android.content.Context context) {
        List<String> report = new ArrayList<>();
        try {
            List<PatchStore.PatchInfo> enabled = new ArrayList<>();
            List<LainPatch.Rule> overlayRules = new ArrayList<>();
            for (PatchStore.PatchInfo patchInfo
                    : PatchStore.list(userId, packageName)) {
                if (!patchInfo.enabled) continue;
                LainPatch patch = PatchStore.loadPatch(patchInfo);
                boolean hasOverlay = false;
                for (LainPatch.Rule rule : patch.rules) {
                    if (rule.kind == LainPatch.Kind.OVERLAY) {
                        overlayRules.add(rule);
                        hasOverlay = true;
                    }
                }
                if (hasOverlay) enabled.add(patchInfo);
            }
            if (overlayRules.isEmpty()) return;

            report.add("LainPatch overlay for " + packageName + " (user "
                    + userId + "): " + overlayRules.size() + " rule(s)");
            if (!VirtualRootManager.isEnabledSafe(userId, packageName)) {
                report.add("SKIPPED overlay: Virtual Root not enabled");
                finish(userId, packageName, report);
                return;
            }

            File appDir = PatchStore.appDir(userId, packageName);
            String cacheKey = cacheKey(info, enabled, overlayRules);
            File overlayDex = new File(appDir, "overlay-" + cacheKey + ".dex");
            if (overlayDex.isFile() && overlayDex.length() > 0) {
                report.add("Overlay cache hit: " + overlayDex.getName());
            } else {
                buildOverlay(info, appDir, cacheKey, overlayRules,
                        overlayDex, report);
            }
            if (overlayDex.isFile() && overlayDex.length() > 0) {
                RuntimePatchEngine.injectDexFile(context, guestClassLoader,
                        overlayDex);
                report.add("Overlay dex prepended to guest classloader ("
                        + overlayDex.length() + " bytes)");
            } else {
                report.add("No overlay dex produced (no rule matched?)");
            }
        } catch (Throwable t) {
            Log.e(TAG, "Dex overlay failed for " + packageName, t);
            report.add("Overlay FAILED: " + t.getClass().getSimpleName()
                    + ": " + t.getMessage());
        }
        finish(userId, packageName, report);
    }

    private static void finish(int userId, String packageName,
                               List<String> report) {
        if (report.isEmpty()) return;
        StringBuilder text = new StringBuilder();
        for (String line : report) {
            Log.i(TAG, line);
            text.append(line).append('\n');
        }
        PatchStore.writeOverlayLog(userId, packageName, text.toString());
    }

    private static void buildOverlay(ApplicationInfo info, File appDir,
                                     String cacheKey,
                                     List<LainPatch.Rule> rules,
                                     File overlayDex,
                                     List<String> report) throws Exception {
        File workDir = new File(appDir, "overlay-work-" + cacheKey);
        File smaliRoot = new File(workDir, "smali");
        smaliRoot.mkdirs();

        // Which class paths do rules target? A rule target is a smali
        // file, a directory prefix, or a glob like smali/com/foo/*.smali.
        List<File> guestDexFiles = extractGuestDex(info, workDir, report);
        Set<String> disassembledDex = new LinkedHashSet<>();
        for (File dexFile : guestDexFiles) {
            DexFile dex = DexFileFactory.loadDexFile(dexFile,
                    Opcodes.forApi(28));
            boolean needed = false;
            for (org.jf.dexlib2.iface.ClassDef classDef : dex.getClasses()) {
                String classPath = classDef.getType()
                        .substring(1, classDef.getType().length() - 1);
                for (LainPatch.Rule rule : rules) {
                    if (targetMatchesClass(rule.overlayTarget, classPath)) {
                        needed = true;
                        break;
                    }
                }
                if (needed) break;
            }
            if (!needed) continue;
            BaksmaliOptions options = new BaksmaliOptions();
            options.deodex = false;
            options.implicitReferences = false;
            options.parameterRegisters = true;
            options.localsDirective = true;
            options.sequentialLabels = true;
            options.debugInfo = false;
            options.codeOffsets = false;
            options.accessorComments = false;
            options.registerInfo = 0;
            options.inlineResolver = null;
            boolean ok = Baksmali.disassembleDexFile(dex, smaliRoot, 2,
                    options);
            report.add("Disassembled " + dexFile.getName() + ": " + ok);
            disassembledDex.add(dexFile.getName());
        }
        if (disassembledDex.isEmpty()) {
            report.add("No guest dex contains the targeted classes");
            return;
        }

        // Apply rules to targeted smali files.
        Map<File, String> modified = new LinkedHashMap<>();
        for (LainPatch.Rule rule : rules) {
            List<File> targets = resolveTargetFiles(smaliRoot,
                    rule.overlayTarget);
            int replacements = 0;
            for (File target : targets) {
                String content = modified.containsKey(target)
                        ? modified.get(target)
                        : readText(target);
                ApplyResult result = applyMatchReplace(content, rule);
                if (result.count > 0) {
                    modified.put(target, result.text);
                    replacements += result.count;
                }
            }
            report.add("  " + rule.describe() + ": " + replacements
                    + " replacement(s) in " + targets.size() + " file(s)"
                    + (replacements == 0 ? "  <-- NO MATCH" : ""));
        }
        if (modified.isEmpty()) return;

        List<String> inputs = new ArrayList<>();
        for (Map.Entry<File, String> entry : modified.entrySet()) {
            writeText(entry.getKey(), entry.getValue());
            inputs.add(entry.getKey().getAbsolutePath());
        }
        SmaliOptions smaliOptions = new SmaliOptions();
        smaliOptions.outputDexFile = overlayDex.getAbsolutePath();
        smaliOptions.apiLevel = 28;
        smaliOptions.verboseErrors = true;
        boolean assembled = Smali.assemble(smaliOptions, inputs);
        report.add("Assembled overlay dex from " + inputs.size()
                + " patched class(es): " + assembled);
        if (!assembled && overlayDex.exists()) {
            // Do not cache a broken overlay.
            overlayDex.delete();
        }
    }

    private static final class ApplyResult {
        String text;
        int count;
    }

    static ApplyResult applyMatchReplace(String content,
                                         LainPatch.Rule rule) {
        ApplyResult result = new ApplyResult();
        result.text = content;
        String match = rule.overlayMatch == null ? "" : rule.overlayMatch;
        String replace = rule.overlayReplace == null
                ? "" : rule.overlayReplace;
        if (match.isEmpty()) return result;
        if (!rule.overlayRegex) {
            int count = 0;
            int index = 0;
            while ((index = content.indexOf(match, index)) >= 0) {
                count++;
                index += match.length();
            }
            if (count > 0) {
                result.text = content.replace(match, replace);
                result.count = count;
            }
            return result;
        }
        Pattern pattern = Pattern.compile(match, Pattern.DOTALL);
        Matcher matcher = pattern.matcher(content);
        StringBuffer buffer = new StringBuffer();
        int count = 0;
        while (matcher.find()) {
            count++;
            matcher.appendReplacement(buffer,
                    Matcher.quoteReplacement(expandGroups(replace, matcher)));
        }
        matcher.appendTail(buffer);
        if (count > 0) {
            result.text = buffer.toString();
            result.count = count;
        }
        return result;
    }

    /** Expand APK Editor ${GROUPn} and $n refs against the match. */
    private static String expandGroups(String replace, Matcher matcher) {
        String expanded = replace;
        for (int group = matcher.groupCount(); group >= 0; group--) {
            String value = matcher.group(group) == null
                    ? "" : matcher.group(group);
            expanded = expanded.replace("${GROUP" + group + "}", value);
            expanded = expanded.replace("$" + group, value);
        }
        return expanded.replace("\\n", "\n").replace("\\t", "\t");
    }

    /** Does a rule TARGET cover this class path (com/foo/Bar)? */
    static boolean targetMatchesClass(String target, String classPath) {
        String path = normalizeTarget(target);
        if (path.isEmpty()) return false;
        if (path.endsWith(".smali")) {
            return path.equals(classPath + ".smali")
                    || path.endsWith("/" + classPath + ".smali");
        }
        String prefix = path.endsWith("/") ? path : path + "/";
        return (classPath + "/").startsWith(prefix)
                || classPath.startsWith(prefix);
    }

    private static String normalizeTarget(String target) {
        if (target == null) return "";
        String path = target.trim().replace('\\', '/');
        int smaliIndex = path.indexOf("smali");
        if (smaliIndex >= 0) {
            int slash = path.indexOf('/', smaliIndex);
            if (slash >= 0) path = path.substring(slash + 1);
        }
        return path;
    }

    private static List<File> resolveTargetFiles(File smaliRoot,
                                                 String target) {
        List<File> result = new ArrayList<>();
        String path = normalizeTarget(target);
        if (path.contains("*")) {
            String prefix = path.substring(0, path.indexOf('*'));
            File dir = new File(smaliRoot, prefix);
            collectSmali(dir.isDirectory() ? dir : dir.getParentFile(),
                    result);
            return result;
        }
        File file = new File(smaliRoot, path);
        if (file.isFile()) {
            result.add(file);
        } else if (file.isDirectory()) {
            collectSmali(file, result);
        }
        return result;
    }

    private static void collectSmali(File dir, List<File> out) {
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return;
        Arrays.sort(children);
        for (File child : children) {
            if (child.isDirectory()) {
                collectSmali(child, out);
            } else if (child.getName().endsWith(".smali")) {
                out.add(child);
            }
        }
    }

    private static List<File> extractGuestDex(ApplicationInfo info,
                                              File workDir,
                                              List<String> report)
            throws IOException {
        List<File> result = new ArrayList<>();
        LinkedHashSet<String> apkPaths = new LinkedHashSet<>();
        if (info.sourceDir != null) apkPaths.add(info.sourceDir);
        if (info.splitSourceDirs != null) {
            apkPaths.addAll(Arrays.asList(info.splitSourceDirs));
        }
        int index = 0;
        for (String apkPath : apkPaths) {
            File apk = new File(apkPath);
            if (!apk.isFile()) continue;
            try (ZipFile zip = new ZipFile(apk)) {
                java.util.Enumeration<? extends ZipEntry> entries =
                        zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!name.matches("classes\\d*\\.dex")) continue;
                    File out = new File(workDir,
                            "guest-" + (index++) + "-" + name);
                    if (!out.isFile() || out.length() != entry.getSize()) {
                        try (InputStream in = zip.getInputStream(entry);
                             FileOutputStream fos =
                                     new FileOutputStream(out)) {
                            byte[] buffer = new byte[8192];
                            int read;
                            while ((read = in.read(buffer)) != -1) {
                                fos.write(buffer, 0, read);
                            }
                        }
                    }
                    result.add(out);
                }
            } catch (IOException e) {
                report.add("Cannot read guest APK " + apkPath + ": "
                        + e.getMessage());
            }
        }
        return result;
    }

    private static String cacheKey(ApplicationInfo info,
                                   List<PatchStore.PatchInfo> patches,
                                   List<LainPatch.Rule> rules)
            throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        List<String> apkPaths = new ArrayList<>();
        if (info.sourceDir != null) apkPaths.add(info.sourceDir);
        if (info.splitSourceDirs != null) {
            apkPaths.addAll(Arrays.asList(info.splitSourceDirs));
        }
        for (String path : apkPaths) {
            File file = new File(path);
            digest.update((path + ":" + file.length() + ":"
                    + file.lastModified()).getBytes(StandardCharsets.UTF_8));
        }
        for (PatchStore.PatchInfo patch : patches) {
            File patchFile = new File(patch.dir, "patch.txt");
            try (InputStream in = new FileInputStream(patchFile)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        for (LainPatch.Rule rule : rules) {
            digest.update(rule.describe().getBytes(StandardCharsets.UTF_8));
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            hex.append(String.format("%02x", b));
        }
        return hex.substring(0, 16);
    }

    private static String readText(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            java.io.ByteArrayOutputStream out =
                    new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static void writeText(File file, String text) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    // Referenced so the Application import stays meaningful for callers
    // that pass an Application's info; kept minimal on purpose.
    @SuppressWarnings("unused")
    private static ApplicationInfo infoOf(Application application) {
        return application.getApplicationInfo();
    }
}
