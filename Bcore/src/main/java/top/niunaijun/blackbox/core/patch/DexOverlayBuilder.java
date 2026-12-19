package top.niunaijun.blackbox.core.patch;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import com.android.tools.smali.baksmali.Baksmali;
import com.android.tools.smali.baksmali.BaksmaliOptions;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.smali.Smali;
import com.android.tools.smali.smali.SmaliOptions;

import top.niunaijun.blackbox.core.xposed.VirtualRootManager;

/**
 * LainPatch phase 2+3: run APK Editor patch scripts at runtime.
 *
 * The guest APK is never modified, rebuilt or re-signed. Script steps
 * execute in order (with MATCH_ASSIGN variables and MATCH_GOTO/GOTO/
 * DUMMY branching) against overlays:
 *   - Smali MATCH_REPLACE / ADD_FILES .smali / MERGE smali: targeted
 *     guest classes are disassembled (baksmali, cached), edited, and
 *     only patched/added classes are assembled (smali) into an
 *     overlay dex prepended to the guest classloader before
 *     makeApplication, shadowing originals.
 *   - ADD_FILES / MERGE dex: injected into the guest classloader.
 *   - ADD_FILES / REMOVE_FILES / MERGE / text MATCH_REPLACE on
 *     assets/res entries: collected into an overlay zip registered
 *     with the guest AssetManager via addAssetPath. Removal is an
 *     empty shadow entry (best effort; original entry still exists
 *     in the APK).
 *   - ADD_FILES lib/*.so: extracted and prepended to the guest
 *     classloader native library directories.
 * Binary AndroidManifest.xml / resources.arsc editing is not done
 * (phase 4) and is reported in the log.
 */
public final class DexOverlayBuilder {
    private static final String TAG = "LainPatch";
    private static final int MAX_STEPS = 10000;

    private DexOverlayBuilder() {
    }

    private static final class PatchSteps {
        PatchStore.PatchInfo info;
        List<LainPatch.Step> steps;
    }

    public static void installIfEnabled(ApplicationInfo info,
                                        String packageName, int userId,
                                        ClassLoader guestClassLoader,
                                        Context context) {
        run(info, packageName, userId, guestClassLoader, context, true);
    }

    /** Build (or rebuild) the overlay without launching the guest. */
    public static void buildOnly(ApplicationInfo info,
                                 String packageName, int userId,
                                 Context context) {
        run(info, packageName, userId, null, context, false);
    }

    private static void run(ApplicationInfo info,
                            String packageName, int userId,
                            ClassLoader guestClassLoader,
                            Context context, boolean apply) {
        List<String> report = new ArrayList<>();
        try {
            List<PatchSteps> patches = new ArrayList<>();
            int stepCount = 0;
            for (PatchStore.PatchInfo patchInfo
                    : PatchStore.list(userId, packageName)) {
                if (!patchInfo.enabled) continue;
                LainPatch patch = PatchStore.loadPatch(patchInfo);
                if (patch.steps.isEmpty()) continue;
                PatchSteps entry = new PatchSteps();
                entry.info = patchInfo;
                entry.steps = patch.steps;
                patches.add(entry);
                stepCount += patch.steps.size();
            }
            if (patches.isEmpty()) return;

            report.add("LainPatch script for " + packageName + " (user "
                    + userId + "): " + stepCount + " step(s) from "
                    + patches.size() + " patch(es)");
            // Write early so a crash/hang during overlay build still
            // leaves a visible log instead of "Nothing yet".
            PatchStore.writeOverlayLog(userId, packageName,
                    String.join("\n", report) + "\nBuilding overlay (first launch"
                    + " can take a while)...");
            if (!VirtualRootManager.isEnabledSafe(userId, packageName)) {
                report.add("SKIPPED script: Virtual Root not enabled");
                finish(userId, packageName, report);
                return;
            }

            File appDir = PatchStore.appDir(userId, packageName);
            String cacheKey = cacheKey(info, patches);
            File cacheDir = new File(appDir, "overlay-" + cacheKey);
            File marker = new File(cacheDir, "done.marker");
            File building = new File(cacheDir, "building.marker");
            if (marker.isFile()) {
                report.add("Overlay cache hit: " + cacheDir.getName());
            } else if (building.isFile() && apply) {
                // A previous launch died mid-build (OOM/crash). Do not
                // loop crashing the guest: launch unpatched and say so.
                // "Build overlay now" in Patch Files clears this.
                report.add("SKIPPED overlay: previous build crashed;"
                        + " launching unpatched. Use Build overlay now"
                        + " in Patch Files to retry with a visible log.");
                finish(userId, packageName, report);
                return;
            } else {
                cacheDir.mkdirs();
                writeText(building, "building");
                build(info, appDir, cacheDir, patches, report, packageName);
                writeText(marker, "ok");
                building.delete();
            }
            if (apply) {
                applyOutputs(cacheDir, guestClassLoader, context, report);
            } else {
                report.add("Overlay built only (not applied);"
                        + " launch the app to use it.");
            }
        } catch (Throwable t) {
            Log.e(TAG, "Patch script failed for " + packageName, t);
            report.add("Script FAILED: " + t.getClass().getSimpleName()
                    + ": " + t.getMessage());
        }
        finish(userId, packageName, report);
    }

    private static void applyOutputs(File cacheDir, ClassLoader loader,
                                     Context context,
                                     List<String> report) throws Exception {
        File overlayDex = new File(cacheDir, "overlay.dex");
        if (overlayDex.isFile() && overlayDex.length() > 0) {
            RuntimePatchEngine.injectDexFile(context, loader, overlayDex);
            report.add("Overlay dex prepended (" + overlayDex.length()
                    + " bytes)");
        }
        File extraDexDir = new File(cacheDir, "dex");
        File[] extraDex = extraDexDir.listFiles();
        if (extraDex != null) {
            Arrays.sort(extraDex);
            for (File dex : extraDex) {
                if (dex.getName().endsWith(".dex")) {
                    RuntimePatchEngine.injectDexFile(context, loader, dex);
                    report.add("Injected dex " + dex.getName());
                }
            }
        }
        File assetsZip = new File(cacheDir, "overlay-assets.zip");
        if (assetsZip.isFile() && assetsZip.length() > 0) {
            int result = addAssetPath(context, assetsZip);
            report.add("Overlay assets zip registered via addAssetPath"
                    + " (result=" + result + ", " + assetsZip.length()
                    + " bytes)");
        }
        File libDir = new File(cacheDir, "lib");
        if (libDir.isDirectory()) {
            boolean ok = prependNativeLibraryDir(loader, libDir);
            report.add("Native lib overlay dir prepended: " + ok);
        }
    }

    private static int addAssetPath(Context context, File zip) {
        try {
            Object assets = context.getAssets();
            Method method = assets.getClass()
                    .getMethod("addAssetPath", String.class);
            method.setAccessible(true);
            Object result = method.invoke(assets, zip.getAbsolutePath());
            return result instanceof Integer ? (Integer) result : -1;
        } catch (Throwable t) {
            Log.w(TAG, "addAssetPath failed", t);
            return -1;
        }
    }

    private static boolean prependNativeLibraryDir(ClassLoader loader,
                                                   File libDir) {
        try {
            Field pathListField = findField(loader.getClass(), "pathList");
            pathListField.setAccessible(true);
            Object pathList = pathListField.get(loader);
            Field dirsField = findField(pathList.getClass(),
                    "nativeLibraryDirectories");
            dirsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<File> dirs = (List<File>) dirsField.get(pathList);
            List<File> merged = new ArrayList<>();
            merged.add(libDir);
            if (dirs != null) merged.addAll(dirs);
            dirsField.set(pathList, merged);
            // Clear cached native library path elements if present.
            try {
                Field elementsField = findField(pathList.getClass(),
                        "nativeLibraryPathElements");
                elementsField.setAccessible(true);
                Method make = findMethod(pathList.getClass(),
                        "makePathElements", List.class);
                make.setAccessible(true);
                elementsField.set(pathList, make.invoke(pathList, merged));
            } catch (Throwable ignored) {
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "prependNativeLibraryDir failed", t);
            return false;
        }
    }

    // ---- Script execution ------------------------------------------------

    private static final class Work {
        ApplicationInfo info;
        File cacheDir;
        File smaliRoot;
        Map<File, String> modifiedSmali = new LinkedHashMap<>();
        List<File> addedSmali = new ArrayList<>();
        Map<String, byte[]> overlayEntries = new LinkedHashMap<>();
        Map<String, String> variables = new HashMap<>();
        Set<String> disassembled = new LinkedHashSet<>();
        List<File> guestDexFiles;
        List<String> report;
        String manifestOriginal;
        String manifestPatched;
        File appDir;
        String packageName;
    }

    private static void build(ApplicationInfo info, File appDir,
                              File cacheDir, List<PatchSteps> patches,
                              List<String> report, String packageName)
            throws Exception {
        Work work = new Work();
        work.info = info;
        work.cacheDir = cacheDir;
        work.report = report;
        work.appDir = appDir;
        work.packageName = packageName;
        File workDir = new File(cacheDir, "work");
        work.smaliRoot = new File(workDir, "smali");
        work.smaliRoot.mkdirs();
        work.guestDexFiles = extractGuestDex(info, workDir, report);

        for (PatchSteps patch : patches) {
            report.add("Patch '" + patch.info.name + "':");
            executeSteps(work, patch);
        }
        if (work.manifestPatched != null) {
            report.add("  " + ManifestPatch.storeDiff(appDir, packageName,
                    work.manifestOriginal, work.manifestPatched));
        } else {
            new File(appDir, ManifestPatch.FILE_NAME).delete();
        }

        // Assemble patched + added smali into overlay dex.
        List<String> inputs = new ArrayList<>();
        for (Map.Entry<File, String> entry : work.modifiedSmali.entrySet()) {
            writeText(entry.getKey(), entry.getValue());
            inputs.add(entry.getKey().getAbsolutePath());
        }
        for (File added : work.addedSmali) {
            inputs.add(added.getAbsolutePath());
        }
        if (!inputs.isEmpty()) {
            cacheDir.mkdirs();
            File overlayDex = new File(cacheDir, "overlay.dex");
            SmaliOptions options = new SmaliOptions();
            options.outputDexFile = overlayDex.getAbsolutePath();
            options.apiLevel = 28;
            options.verboseErrors = true;
            boolean ok = Smali.assemble(options, inputs);
            report.add("Assembled overlay dex from " + inputs.size()
                    + " class(es): " + ok);
            if (!ok && overlayDex.exists()) overlayDex.delete();
        }

        if (!work.overlayEntries.isEmpty()) {
            cacheDir.mkdirs();
            File assetsZip = new File(cacheDir, "overlay-assets.zip");
            try (ZipOutputStream zip = new ZipOutputStream(
                    new FileOutputStream(assetsZip))) {
                for (Map.Entry<String, byte[]> entry
                        : work.overlayEntries.entrySet()) {
                    zip.putNextEntry(new ZipEntry(entry.getKey()));
                    zip.write(entry.getValue());
                    zip.closeEntry();
                }
            }
            report.add("Overlay assets zip: " + work.overlayEntries.size()
                    + " entr(ies)");
        }
    }

    private static void executeSteps(Work work, PatchSteps patch)
            throws Exception {
        List<LainPatch.Step> steps = patch.steps;
        Map<String, Integer> labels = new HashMap<>();
        for (int i = 0; i < steps.size(); i++) {
            if (!steps.get(i).name.isEmpty()
                    && !labels.containsKey(steps.get(i).name)) {
                labels.put(steps.get(i).name, i);
            }
        }
        int pc = 0;
        int executed = 0;
        while (pc >= 0 && pc < steps.size()) {
            if (++executed > MAX_STEPS) {
                work.report.add("  step limit reached, stopping script");
                break;
            }
            LainPatch.Step step = steps.get(pc);
            int next = pc + 1;
            switch (step.type) {
                case "DUMMY":
                    break;
                case "GOTO": {
                    Integer target = labels.get(substitute(work, step.gotoName));
                    if (target == null) {
                        work.report.add("  GOTO unknown label "
                                + step.gotoName);
                    } else {
                        next = target;
                    }
                    break;
                }
                case "MATCH_GOTO": {
                    if (matchExists(work, step)) {
                        Integer target = labels.get(
                                substitute(work, step.gotoName));
                        if (target != null) next = target;
                        work.report.add("  MATCH_GOTO " + step.name
                                + ": matched -> " + step.gotoName);
                    } else {
                        work.report.add("  MATCH_GOTO " + step.name
                                + ": no match, continuing");
                    }
                    break;
                }
                case "MATCH_ASSIGN":
                    matchAssign(work, step);
                    break;
                case "LAUNCHER_ACTIVITIES":
                case "ACTIVITIES":
                    launcherActivities(work, step);
                    break;
                case "MATCH_REPLACE":
                    matchReplace(work, patch, step);
                    break;
                case "ADD_FILES":
                    addFiles(work, patch, step);
                    break;
                case "REMOVE_FILES":
                    removeFiles(work, step);
                    break;
                case "MERGE":
                    merge(work, patch, step);
                    break;
                default:
                    work.report.add("  unknown step " + step.describe());
                    break;
            }
            pc = next;
        }
    }

    private static String substitute(Work work, String text) {
        if (text == null) return "";
        String result = text;
        for (Map.Entry<String, String> var : work.variables.entrySet()) {
            result = result.replace("${" + var.getKey() + "}", var.getValue());
        }
        return result;
    }

    private static String targetContent(Work work, LainPatch.Step step)
            throws Exception {
        String target = substitute(work, step.target).trim();
        String first = target.split("\n")[0].trim();
        if (first.replace('\\', '/').contains("smali")) {
            ensureDisassembled(work, first);
            List<File> files = resolveTargetFiles(work.smaliRoot, first);
            StringBuilder content = new StringBuilder();
            for (File file : files) {
                content.append(work.modifiedSmali.containsKey(file)
                        ? work.modifiedSmali.get(file) : readText(file));
                content.append('\n');
            }
            return content.toString();
        }
        byte[] bytes = readGuestEntry(work.info, first);
        return bytes == null ? "" : new String(bytes, StandardCharsets.UTF_8);
    }

    private static Matcher findMatch(Work work, LainPatch.Step step,
                                     String content) {
        String match = substitute(work, step.match);
        if (match.isEmpty()) return null;
        if (step.regex) {
            Matcher matcher = Pattern.compile(match, Pattern.DOTALL)
                    .matcher(content);
            return matcher.find() ? matcher : null;
        }
        int index = content.indexOf(match);
        if (index < 0) return null;
        // Wrap literal match in a Matcher over quoted pattern.
        Matcher matcher = Pattern.compile(Pattern.quote(match))
                .matcher(content);
        return matcher.find() ? matcher : null;
    }

    private static boolean matchExists(Work work, LainPatch.Step step)
            throws Exception {
        return findMatch(work, step, targetContent(work, step)) != null;
    }

    private static void matchAssign(Work work, LainPatch.Step step)
            throws Exception {
        Matcher matcher = findMatch(work, step, targetContent(work, step));
        if (matcher == null) {
            work.report.add("  MATCH_ASSIGN " + step.name + ": no match");
            return;
        }
        for (String line : step.assign.split("\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String name = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            value = expandGroups(value, matcher);
            work.variables.put(name, value);
            work.report.add("  MATCH_ASSIGN " + name + " = " + value);
        }
    }

    /**
     * [LAUNCHER_ACTIVITIES] / [ACTIVITIES]: APK Editor target alias.
     * Applies MATCH/REPLACE to every disassembled class whose superclass
     * is an Activity type (launcher activities included).
     */
    private static void launcherActivities(Work work, LainPatch.Step step)
            throws Exception {
        ensureDisassembled(work, "smali");
        LainPatch.Step effective = copyStep(step);
        effective.match = substitute(work, step.match);
        effective.replace = substitute(work, step.replace);
        List<File> smaliFiles = new ArrayList<>();
        collectSmali(work.smaliRoot, smaliFiles);
        int replacements = 0;
        int activities = 0;
        for (File file : smaliFiles) {
            String content = work.modifiedSmali.containsKey(file)
                    ? work.modifiedSmali.get(file) : readText(file);
            if (!isActivityClass(content)) continue;
            activities++;
            ApplyResult result = applyMatchReplace(content, effective);
            if (result.count > 0) {
                work.modifiedSmali.put(file, result.text);
                replacements += result.count;
            }
        }
        work.report.add("  " + step.describe() + ": " + replacements
                + " replacement(s) in " + activities + " activity class(es)"
                + (replacements == 0 ? "  <-- NO MATCH" : ""));
    }

    private static boolean isActivityClass(String smali) {
        for (String line : smali.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(".super ")) {
                String superClass = trimmed.substring(7).trim();
                return superClass.contains("Activity;")
                        || superClass.equals("Landroid/app/Activity;");
            }
            if (trimmed.startsWith(".method")) break;
        }
        return false;
    }

    private static void matchReplace(Work work, PatchSteps patch,
                                     LainPatch.Step step) throws Exception {
        String target = substitute(work, step.target).trim()
                .split("\n")[0].trim();
        LainPatch.Step effective = copyStep(step);
        effective.match = substitute(work, step.match);
        effective.replace = substitute(work, step.replace);
        if (target.replace('\\', '/').contains("smali")) {
            ensureDisassembled(work, target);
            List<File> files = resolveTargetFiles(work.smaliRoot, target);
            int replacements = 0;
            for (File file : files) {
                String content = work.modifiedSmali.containsKey(file)
                        ? work.modifiedSmali.get(file) : readText(file);
                ApplyResult result = applyMatchReplace(content, effective);
                if (result.count > 0) {
                    work.modifiedSmali.put(file, result.text);
                    replacements += result.count;
                }
            }
            work.report.add("  " + step.describe() + ": " + replacements
                    + " replacement(s) in " + files.size() + " file(s)"
                    + (replacements == 0 ? "  <-- NO MATCH" : ""));
            return;
        }
        if (target.contains("AndroidManifest")) {
            if (work.manifestPatched == null) {
                byte[] manifest = readGuestEntry(work.info,
                        "AndroidManifest.xml");
                if (manifest == null) {
                    work.report.add("  " + step.describe()
                            + ": AndroidManifest.xml not in guest APK");
                    return;
                }
                work.manifestOriginal = ManifestPatch.decodeAxml(manifest);
                work.manifestPatched = work.manifestOriginal;
            }
            ApplyResult result = applyMatchReplace(
                    work.manifestPatched, effective);
            if (result.count > 0) work.manifestPatched = result.text;
            work.report.add("  " + step.describe() + ": " + result.count
                    + " replacement(s) in decoded manifest"
                    + (result.count == 0 ? "  <-- NO MATCH" : ""));
            return;
        }
        if (target.endsWith(".arsc")) {
            work.report.add("  " + step.describe()
                    + ": resources.arsc editing not supported yet");
            return;
        }
        // Text entry inside the APK (assets/, res/raw/, ...).
        byte[] original = readGuestEntry(work.info, target);
        if (original == null) {
            work.report.add("  " + step.describe()
                    + ": entry not found in guest APK");
            return;
        }
        String content = new String(original, StandardCharsets.UTF_8);
        ApplyResult result = applyMatchReplace(content, effective);
        if (result.count > 0) {
            work.overlayEntries.put(target,
                    result.text.getBytes(StandardCharsets.UTF_8));
        }
        work.report.add("  " + step.describe() + ": " + result.count
                + " replacement(s)"
                + (result.count == 0 ? "  <-- NO MATCH" : ""));
    }

    private static LainPatch.Step copyStep(LainPatch.Step step) {
        LainPatch.Step copy = new LainPatch.Step();
        copy.type = step.type;
        copy.name = step.name;
        copy.target = step.target;
        copy.match = step.match;
        copy.replace = step.replace;
        copy.regex = step.regex;
        copy.source = step.source;
        copy.extract = step.extract;
        copy.assign = step.assign;
        copy.gotoName = step.gotoName;
        return copy;
    }

    private static void addFiles(Work work, PatchSteps patch,
                                 LainPatch.Step step) throws Exception {
        String source = substitute(work, step.source).trim()
                .split("\n")[0].trim();
        String target = substitute(work, step.target).trim()
                .split("\n")[0].trim();
        File sourceFile = findPatchFile(patch.info.dir, source);
        if (sourceFile == null) {
            work.report.add("  ADD_FILES source not in pack: " + source);
            return;
        }
        if (step.extract && source.toLowerCase().endsWith(".zip")) {
            int count = extractPackZip(work, sourceFile, target);
            work.report.add("  ADD_FILES extract " + source + " -> "
                    + target + ": " + count + " entr(ies)");
            return;
        }
        addSingleFile(work, source, readBytes(sourceFile), target);
    }

    private static void addSingleFile(Work work, String sourceName,
                                      byte[] bytes, String target)
            throws Exception {
        String lower = sourceName.toLowerCase();
        String dest = target;
        if (dest.isEmpty() || dest.endsWith("/")) {
            dest = dest + new File(sourceName).getName();
        }
        if (lower.endsWith(".dex")) {
            File dir = new File(work.cacheDir, "dex");
            dir.mkdirs();
            writeBytes(new File(dir, new File(sourceName).getName()), bytes);
            work.report.add("  ADD_FILES dex " + sourceName);
        } else if (lower.endsWith(".smali")) {
            File out = new File(work.cacheDir,
                    "added-smali/" + dest.replace("smali/", ""));
            out.getParentFile().mkdirs();
            writeBytes(out, bytes);
            work.addedSmali.add(out);
            work.report.add("  ADD_FILES smali " + dest);
        } else if (lower.endsWith(".so")) {
            File dir = new File(work.cacheDir, "lib");
            dir.mkdirs();
            writeBytes(new File(dir, new File(sourceName).getName()), bytes);
            work.report.add("  ADD_FILES native lib " + sourceName);
        } else {
            work.overlayEntries.put(dest, bytes);
            work.report.add("  ADD_FILES " + sourceName + " -> " + dest
                    + " (overlay assets)");
        }
    }

    private static int extractPackZip(Work work, File zipFile,
                                      String targetPrefix) throws Exception {
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new FileInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                byte[] bytes = readAll(zip);
                String name = entry.getName().replace('\\', '/');
                String dest = targetPrefix.isEmpty() ? name
                        : (targetPrefix.endsWith("/") ? targetPrefix
                        : targetPrefix + "/") + name;
                addSingleFile(work, name, bytes, dest);
                count++;
            }
        }
        return count;
    }

    private static void removeFiles(Work work, LainPatch.Step step)
            throws Exception {
        for (String line : substitute(work, step.target).split("\n")) {
            String target = line.trim();
            if (target.isEmpty()) continue;
            if (target.replace('\\', '/').contains("smali")) {
                work.report.add("  REMOVE_FILES " + target
                        + ": smali class removal cannot shadow-remove;"
                        + " skipped");
                continue;
            }
            if (target.endsWith("/")) {
                List<String> entries = listGuestEntries(work.info, target);
                for (String entry : entries) {
                    work.overlayEntries.put(entry, new byte[0]);
                }
                work.report.add("  REMOVE_FILES " + target + ": "
                        + entries.size() + " entr(ies) empty-shadowed"
                        + " (best effort)");
            } else {
                work.overlayEntries.put(target, new byte[0]);
                work.report.add("  REMOVE_FILES " + target
                        + ": empty-shadowed (best effort)");
            }
        }
    }

    private static void merge(Work work, PatchSteps patch,
                              LainPatch.Step step) throws Exception {
        String source = substitute(work, step.source).trim()
                .split("\n")[0].trim();
        File sourceFile = findPatchFile(patch.info.dir, source);
        if (sourceFile == null) {
            work.report.add("  MERGE source not in pack: " + source);
            return;
        }
        if (!source.toLowerCase().endsWith(".zip")) {
            work.report.add("  MERGE " + source
                    + ": only zip merge packs supported");
            return;
        }
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new FileInputStream(sourceFile))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                byte[] bytes = readAll(zip);
                String name = entry.getName().replace('\\', '/');
                if (name.equals("resources.arsc")) {
                    work.overlayEntries.put(name, bytes);
                    work.report.add("  MERGE resources.arsc overlayed"
                            + " (IDs may conflict; best effort)");
                } else {
                    addSingleFile(work, name, bytes, name);
                }
                count++;
            }
        }
        work.report.add("  MERGE " + source + ": " + count + " entr(ies)");
    }

    // ---- Smali disassembly ------------------------------------------------

    private static void ensureDisassembled(Work work, String target)
            throws Exception {
        for (File dexFile : work.guestDexFiles) {
            if (work.disassembled.contains(dexFile.getName())) continue;
            DexFile dex = DexFileFactory.loadDexFile(dexFile,
                    Opcodes.forApi(28));
            boolean needed = false;
            for (ClassDef classDef : dex.getClasses()) {
                String type = classDef.getType();
                String classPath = type.substring(1, type.length() - 1);
                if (targetMatchesClass(target, classPath)) {
                    needed = true;
                    break;
                }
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
            boolean ok = Baksmali.disassembleDexFile(dex, work.smaliRoot,
                    2, options);
            work.report.add("  Disassembled " + dexFile.getName()
                    + ": " + ok);
            work.disassembled.add(dexFile.getName());
        }
    }

    static boolean targetMatchesClass(String target, String classPath) {
        String path = normalizeTarget(target);
        if (path.isEmpty()) return false;
        if (path.contains("*")) {
            String prefix = path.substring(0, path.indexOf('*'));
            return classPath.startsWith(prefix);
        }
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

    // ---- MATCH/REPLACE ----------------------------------------------------

    private static final class ApplyResult {
        String text;
        int count;
    }

    static ApplyResult applyMatchReplace(String content,
                                         LainPatch.Step step) {
        ApplyResult result = new ApplyResult();
        result.text = content;
        String match = step.match == null ? "" : step.match;
        String replace = step.replace == null ? "" : step.replace;
        if (match.isEmpty()) return result;
        if (!step.regex) {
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
        Matcher matcher = Pattern.compile(match, Pattern.DOTALL)
                .matcher(content);
        StringBuffer buffer = new StringBuffer();
        int count = 0;
        while (matcher.find()) {
            count++;
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(
                    expandGroups(replace, matcher)));
        }
        matcher.appendTail(buffer);
        if (count > 0) {
            result.text = buffer.toString();
            result.count = count;
        }
        return result;
    }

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

    // ---- Guest APK / pack file access -------------------------------------

    private static List<String> apkPaths(ApplicationInfo info) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        if (info.sourceDir != null) paths.add(info.sourceDir);
        if (info.splitSourceDirs != null) {
            paths.addAll(Arrays.asList(info.splitSourceDirs));
        }
        return new ArrayList<>(paths);
    }

    private static byte[] readGuestEntry(ApplicationInfo info, String name) {
        for (String apkPath : apkPaths(info)) {
            File apk = new File(apkPath);
            if (!apk.isFile()) continue;
            try (ZipFile zip = new ZipFile(apk)) {
                ZipEntry entry = zip.getEntry(name);
                if (entry != null) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        return readAll(in);
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private static List<String> listGuestEntries(ApplicationInfo info,
                                                 String prefix) {
        List<String> result = new ArrayList<>();
        for (String apkPath : apkPaths(info)) {
            File apk = new File(apkPath);
            if (!apk.isFile()) continue;
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (!entry.isDirectory()
                            && entry.getName().startsWith(prefix)) {
                        result.add(entry.getName());
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return result;
    }

    private static List<File> extractGuestDex(ApplicationInfo info,
                                              File workDir,
                                              List<String> report)
            throws IOException {
        List<File> result = new ArrayList<>();
        workDir.mkdirs();
        int index = 0;
        for (String apkPath : apkPaths(info)) {
            File apk = new File(apkPath);
            if (!apk.isFile()) continue;
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!name.matches("classes\\d*\\.dex")) continue;
                    File out = new File(workDir,
                            "guest-" + (index++) + "-" + name);
                    if (!out.isFile() || out.length() != entry.getSize()) {
                        try (InputStream in = zip.getInputStream(entry)) {
                            writeBytes(out, readAll(in));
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

    private static File findPatchFile(File patchDir, String source) {
        File direct = new File(new File(patchDir, "files"), source);
        if (direct.isFile()) return direct;
        String base = source.substring(source.lastIndexOf('/') + 1);
        return findByName(new File(patchDir, "files"), base);
    }

    private static File findByName(File dir, String name) {
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return null;
        for (File child : children) {
            if (child.isDirectory()) {
                File found = findByName(child, name);
                if (found != null) return found;
            } else if (child.getName().equals(name)) {
                return child;
            }
        }
        return null;
    }

    // ---- Misc ---------------------------------------------------------------

    private static String cacheKey(ApplicationInfo info,
                                   List<PatchSteps> patches)
            throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        for (String path : apkPaths(info)) {
            File file = new File(path);
            digest.update((path + ":" + file.length() + ":"
                    + file.lastModified()).getBytes(StandardCharsets.UTF_8));
        }
        for (PatchSteps patch : patches) {
            File patchFile = new File(patch.info.dir, "patch.txt");
            digest.update(readBytes(patchFile));
            // Pack files affect output too.
            List<File> packFiles = new ArrayList<>();
            collectFiles(new File(patch.info.dir, "files"), packFiles);
            for (File file : packFiles) {
                digest.update((file.getName() + ":" + file.length())
                        .getBytes(StandardCharsets.UTF_8));
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            hex.append(String.format("%02x", b));
        }
        return hex.substring(0, 16);
    }

    private static void collectFiles(File dir, List<File> out) {
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return;
        Arrays.sort(children);
        for (File child : children) {
            if (child.isDirectory()) collectFiles(child, out);
            else out.add(child);
        }
    }

    private static Field findField(Class<?> clazz, String name)
            throws NoSuchFieldException {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static Method findMethod(Class<?> clazz, String name,
                                     Class<?>... params)
            throws NoSuchMethodException {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException e) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchMethodException(name);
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

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static byte[] readBytes(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return readAll(in);
        }
    }

    private static String readText(File file) throws IOException {
        return new String(readBytes(file), StandardCharsets.UTF_8);
    }

    private static void writeBytes(File file, byte[] bytes)
            throws IOException {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }

    private static void writeText(File file, String text) throws IOException {
        writeBytes(file, text.getBytes(StandardCharsets.UTF_8));
    }
}
