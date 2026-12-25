package top.niunaijun.blackbox.core.patch;

import android.util.Log;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.security.MessageDigest;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import top.niunaijun.blackbox.BlackBoxCore;

/**
 * On-disk store for runtime patch files, scoped per virtual user and
 * guest package:
 *
 *   &lt;host files&gt;/lainpatch/&lt;userId&gt;/&lt;package&gt;/&lt;patchId&gt;/
 *       patch.txt        the script
 *       meta.properties  name/author/target/enabled/...
 *       files/           extra files from a .zip pack (kept for a
 *                        future dex-overlay phase; not applied yet)
 *   &lt;host files&gt;/lainpatch/&lt;userId&gt;/&lt;package&gt;/apply.log
 *
 * The guest process runs under the host UID, so it can read its own
 * patches at launch without any IPC. Nothing here touches the guest
 * APK file.
 */
public final class PatchStore {
    private static final String TAG = "LainPatch";
    private static final int MAX_PATCH_TEXT_BYTES = 1024 * 1024;
    // 64 MB: large multi-app Morphe bundles (600+ patches) exceed
    // the old 20 MB cap; bundle import streams entries and does
    // not extract them, so only the original file is kept.
    private static final long MAX_PACK_BYTES = 64L * 1024 * 1024;

    public static final class PatchInfo {
        public String id = "";
        public String name = "";
        public String author = "";
        public String description = "";
        public String version = "";
        public String targetPackage = "";
        public String sourceName = "";
        public boolean enabled = true;
        public int ruleCount;
        public int unsupportedCount;
        public int errorCount;
        public long importedAt;
        public File dir;
        /** Original .mpp/.rvp bundle file name in files/, or "". */
        public String bundleFile = "";
        /** Compiled patches the bundle declares (selection UI). */
        public final List<String> declaredPatches = new ArrayList<>();
        /** User-selected compiled patches; empty = bundle defaults. */
        public final List<String> selectedPatches = new ArrayList<>();
        /** Auto-repair outcome for a corrupted patch.txt, or "". */
        public String repairStatus = "";
        /** True when patch.txt was quarantined; user must re-import. */
        public boolean needsReimport;
        /** Packages this patch/bundle applies to; empty = universal. */
        public final List<String> compatiblePackages = new ArrayList<>();
        /** Central library id this per-app copy came from, or "". */
        public String libraryId = "";
        public long sizeBytes;
    }


    /** Result of decoding a file picked in the Engine Editor. */
    public static final class EditorImport {
        public final String text;
        public final boolean fromZipPack;
        public final List<String> packFiles;

        EditorImport(String text, boolean fromZipPack,
                     List<String> packFiles) {
            this.text = text;
            this.fromZipPack = fromZipPack;
            this.packFiles = packFiles;
        }
    }

    /** True for a real zip container (local header / empty / spanned). */
    public static boolean isZipPack(byte[] bytes) {
        return bytes != null && bytes.length >= 4
                && bytes[0] == 'P' && bytes[1] == 'K'
                && ((bytes[2] == 3 && bytes[3] == 4)
                || (bytes[2] == 5 && bytes[3] == 6)
                || (bytes[2] == 7 && bytes[3] == 8));
    }

    /**
     * Strictly decode imported text. Binary content (a zip picked
     * as text, an image, a dex, ...) is rejected with a clear
     * error instead of being loaded into the editor as garbage
     * replacement characters and later parsed as an empty patch.
     */
    public static String decodeTextImport(byte[] bytes, String what)
            throws IOException {
        if (bytes == null || bytes.length == 0) {
            throw new IOException(what + " is empty");
        }
        if (isZipPack(bytes)) {
            throw new IOException(what + " is a zip pack, not text");
        }
        String text;
        try {
            text = StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        } catch (CharacterCodingException e) {
            throw new IOException(what + " is not text (binary content); "
                    + "pick a patch .zip pack or a plain .txt file");
        }
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        int controls = 0;
        int replacements = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\uFFFD') replacements++;
            if ((c < 0x20 && c != '\n' && c != '\r' && c != '\t')
                    || c == 0x7F) {
                controls++;
            }
        }
        if (controls > 0 || replacements > Math.max(4, text.length() / 100)) {
            throw new IOException(what + " is not text (binary content); "
                    + "pick a patch .zip pack or a plain .txt file");
        }
        return text;
    }

    /** Same binary guard for text already in the editor. */
    public static void requireText(String text, String what)
            throws IOException {
        if (text == null || text.trim().isEmpty()) return;
        decodeTextImport(text.getBytes(StandardCharsets.UTF_8), what);
        if (text.trim().startsWith("PK\u0003\u0004")) {
            throw new IOException(what + " looks like a zip pack, not text");
        }
    }

    /**
     * Decode a file picked in the Engine Editor: a zip / APK
     * Editor pack yields its patch.txt plus the pack file list;
     * anything else must be plain text or it is rejected.
     */
    public static EditorImport extractEditorText(byte[] bytes)
            throws IOException {
        if (!isZipPack(bytes)) {
            return new EditorImport(
                    decodeTextImport(bytes, "Imported file"), false,
                    Collections.<String>emptyList());
        }
        // A Morphe/ReVanced bundle may hold tens of thousands of
        // entries; never scan it as a plain patch pack.
        if (RevancedBundle.isBundle(bytes, "")) {
            RevancedBundle.Converted converted =
                    RevancedBundle.convert(bytes, "bundle.mpp", "");
            List<String> files =
                    new ArrayList<>(converted.files.keySet());
            Collections.sort(files);
            return new EditorImport(converted.patchText, true, files);
        }
        String patchText = null;
        int patchDepth = Integer.MAX_VALUE;
        List<String> packFiles = new ArrayList<>();
        long total = 0;
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                if (++count > 8192) {
                    throw new IOException("Patch pack has too many files ("
                            + count + " entries, limit 8192)");
                }
                String name = entry.getName().replace('\\', '/');
                String base = name.substring(name.lastIndexOf('/') + 1);
                if (!base.equalsIgnoreCase("patch.txt")) {
                    // Stream past pack files; only names are listed.
                    total += discardEntry(zip);
                    if (total > MAX_PACK_BYTES) {
                        throw new IOException(
                                "Patch pack is too large when unpacked");
                    }
                    if (packFiles.size() < 512) packFiles.add(name);
                    continue;
                }
                byte[] entryBytes = readAll(zip, MAX_PACK_BYTES);
                total += entryBytes.length;
                if (total > MAX_PACK_BYTES) {
                    throw new IOException(
                            "Patch pack is too large when unpacked");
                }
                int depth = name.length() - name.replace("/", "").length();
                if (base.equalsIgnoreCase("patch.txt")
                        && depth < patchDepth) {
                    if (entryBytes.length > MAX_PATCH_TEXT_BYTES) {
                        throw new IOException("patch.txt is too large");
                    }
                    patchText = decodeTextImport(entryBytes, "patch.txt");
                    patchDepth = depth;
                }
            }
        }
        if (patchText == null && RevancedBundle.isBundle(bytes, "")) {
            RevancedBundle.Converted converted =
                    RevancedBundle.convert(bytes, "bundle.mpp", "");
            packFiles.addAll(converted.files.keySet());
            Collections.sort(packFiles);
            return new EditorImport(converted.patchText, true,
                    packFiles);
        }
        if (patchText == null) {
            throw new IOException("No patch.txt found in the zip pack "
                    + "(files: " + packFiles + ")");
        }
        Collections.sort(packFiles);
        return new EditorImport(patchText, true, packFiles);
    }

    private PatchStore() {
    }

    public static File appDir(int userId, String packageName) {
        File root = new File(BlackBoxCore.getContext().getFilesDir(), "lainpatch");
        return new File(new File(root, String.valueOf(userId)),
                sanitize(packageName));
    }

    private static String sanitize(String value) {
        if (value == null || value.isEmpty()) return "_";
        String cleaned = value.replaceAll("[^A-Za-z0-9._-]", "_");
        // Never let "." / ".." traverse out of the patch store.
        if (cleaned.equals(".") || cleaned.equals("..")) return "_";
        return cleaned;
    }

    public static List<PatchInfo> list(int userId, String packageName) {
        List<PatchInfo> result = new ArrayList<>();
        File dir = appDir(userId, packageName);
        File[] children = dir.listFiles();
        if (children == null) return result;
        for (File child : children) {
            if (!child.isDirectory()) continue;
            PatchInfo info = readInfo(child);
            if (info != null) result.add(info);
        }
        Collections.sort(result, new Comparator<PatchInfo>() {
            @Override
            public int compare(PatchInfo a, PatchInfo b) {
                return Long.compare(a.importedAt, b.importedAt);
            }
        });
        return result;
    }

    public static boolean hasEnabledPatches(int userId, String packageName) {
        for (PatchInfo info : list(userId, packageName)) {
            if (info.enabled && info.ruleCount > 0) return true;
        }
        return false;
    }

    private static PatchInfo readInfo(File patchDir) {
        File metaFile = new File(patchDir, "meta.properties");
        File patchFile = new File(patchDir, "patch.txt");
        if (!patchFile.isFile()) return null;
        PatchInfo info = new PatchInfo();
        info.id = patchDir.getName();
        info.dir = patchDir;
        Properties props = new Properties();
        if (metaFile.isFile()) {
            try (InputStream in = new FileInputStream(metaFile)) {
                props.load(in);
            } catch (IOException e) {
                Log.w(TAG, "Unreadable patch meta " + metaFile, e);
            }
        }
        info.name = props.getProperty("name", info.id);
        info.author = props.getProperty("author", "");
        info.description = props.getProperty("description", "");
        info.version = props.getProperty("version", "");
        info.targetPackage = props.getProperty("targetPackage", "");
        info.sourceName = props.getProperty("sourceName", "");
        info.enabled = Boolean.parseBoolean(props.getProperty("enabled", "true"));
        info.ruleCount = parseInt(props.getProperty("ruleCount"), 0);
        info.unsupportedCount = parseInt(props.getProperty("unsupportedCount"), 0);
        info.errorCount = parseInt(props.getProperty("errorCount"), 0);
        info.importedAt = parseLong(props.getProperty("importedAt"), 0L);
        info.bundleFile = props.getProperty("bundleFile", "");
        info.libraryId = props.getProperty("libraryId", "");
        for (String pkg : props.getProperty("compatiblePackages", "")
                .split("\n")) {
            if (!pkg.trim().isEmpty()) info.compatiblePackages.add(pkg.trim());
        }
        if (info.compatiblePackages.isEmpty()
                && !info.targetPackage.isEmpty()
                && !"*".equals(info.targetPackage)) {
            info.compatiblePackages.add(info.targetPackage);
        }
        info.sizeBytes = dirSize(patchDir);
        info.repairStatus = props.getProperty("repairStatus", "");
        info.needsReimport = Boolean.parseBoolean(
                props.getProperty("needsReimport", "false"));
        for (String name : props.getProperty("declaredPatches", "")
                .split("\n")) {
            if (!name.trim().isEmpty()) {
                info.declaredPatches.add(name.trim());
            }
        }
        File selection = new File(patchDir, "morphe-selection.txt");
        if (selection.isFile()) {
            try {
                String text = new String(readAll(
                        new FileInputStream(selection),
                        MAX_PATCH_TEXT_BYTES), StandardCharsets.UTF_8);
                for (String name : text.split("\n")) {
                    if (!name.trim().isEmpty()) {
                        info.selectedPatches.add(name.trim());
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return info;
    }

    private static int parseInt(String value, int fallback) {
        try {
            return value == null ? fallback : Integer.parseInt(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static long parseLong(String value, long fallback) {
        try {
            return value == null ? fallback : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /**
     * Import a .zip patch pack or plain patch.txt for one guest app.
     * Rejects packs whose [PACKAGE] names a different app, mirroring
     * APK Editor, so a patch cannot land on the wrong clone by accident.
     */
    public static PatchInfo importPatch(InputStream input, String sourceName,
                                        int userId, String packageName)
            throws IOException {
        byte[] all = readAll(input, MAX_PACK_BYTES);
        if (RevancedBundle.isBundle(all, sourceName)) {
            RevancedBundle.Converted converted = RevancedBundle
                    .convert(all, sourceName, packageName);
            return importConverted(converted, all, sourceName, userId,
                    packageName);
        }
        String patchText = null;
        List<String[]> extraFiles = new ArrayList<>(); // name, base64-less raw marker
        List<byte[]> extraBytes = new ArrayList<>();
        if (isZipPack(all)) {
            try (ZipInputStream zip = new ZipInputStream(
                    new ByteArrayInputStream(all))) {
                ZipEntry entry;
                long totalUncompressed = 0;
                int entryCount = 0;
                while ((entry = zip.getNextEntry()) != null) {
                    if (entry.isDirectory()) continue;
                    if (++entryCount > 8192) {
                        throw new IOException("Patch pack has too many files ("
                                + entryCount + " entries, limit 8192)");
                    }
                    String entryName = entry.getName().replace('\\', '/');
                    byte[] bytes = readAll(zip, MAX_PACK_BYTES);
                    totalUncompressed += bytes.length;
                    if (totalUncompressed > MAX_PACK_BYTES) {
                        throw new IOException(
                                "Patch pack is too large when unpacked");
                    }
                    String base = entryName.substring(
                            entryName.lastIndexOf('/') + 1);
                    if (base.equalsIgnoreCase("patch.txt")
                            && (patchText == null
                            || !entryName.contains("/"))) {
                        if (bytes.length > MAX_PATCH_TEXT_BYTES) {
                            throw new IOException("patch.txt is too large");
                        }
                        patchText = decodeTextImport(bytes, "patch.txt");
                    } else {
                        extraFiles.add(new String[]{entryName});
                        extraBytes.add(bytes);
                    }
                }
            }
            if (patchText == null) {
                throw new IOException("No patch.txt found in the zip pack");
            }
        } else {
            if (all.length > MAX_PATCH_TEXT_BYTES) {
                throw new IOException("Patch file is too large");
            }
            patchText = decodeTextImport(all, "Patch file");
        }

        if (patchText.trim().isEmpty()) {
            throw new IOException("Patch file is empty");
        }
        if (patchText.indexOf('\0') >= 0) {
            throw new IOException("File is not a patch pack or patch.txt "
                    + "(binary content)");
        }
        LainPatch parsed = LainPatch.parse(patchText);
        if (packageName != null && !packageName.isEmpty()
                && !parsed.targetsPackage(packageName)) {
            throw new IOException("Patch targets " + parsed.targetPackage
                    + ", not " + packageName);
        }
        if (parsed.rules.isEmpty() && parsed.steps.isEmpty()
                && parsed.unsupported.isEmpty()) {
            throw new IOException("No patch rules found in the file");
        }

        String displayName = !parsed.name.isEmpty() ? parsed.name
                : stripExtension(sourceName == null ? "patch" : sourceName);
        // Re-importing the same patch replaces it instead of stacking
        // duplicate enabled copies that double-apply.
        for (PatchInfo existing : list(userId, packageName)) {
            // Re-import also clears quarantined corrupted patches.
            if (existing.name.equals(displayName)
                    || existing.needsReimport) {
                deleteRecursively(existing.dir);
            }
        }
        String id = sanitize(displayName).toLowerCase(Locale.ROOT)
                + "-" + Long.toString(System.currentTimeMillis(), 36);
        File dir = new File(appDir(userId, packageName), id);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Cannot create patch directory");
        }
        writeBytes(new File(dir, "patch.txt"),
                patchText.getBytes(StandardCharsets.UTF_8));
        for (int i = 0; i < extraFiles.size(); i++) {
            File out = safeChild(new File(dir, "files"), extraFiles.get(i)[0]);
            if (out == null) continue; // zip-slip attempt; skip entry
            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            writeBytes(out, extraBytes.get(i));
        }

        Properties props = new Properties();
        props.setProperty("name", displayName);
        props.setProperty("author", parsed.author);
        props.setProperty("description", parsed.description);
        props.setProperty("version", parsed.version);
        props.setProperty("targetPackage", parsed.targetPackage);
        props.setProperty("compatiblePackages",
                parsed.targetPackage == null
                        || parsed.targetPackage.isEmpty()
                        || "*".equals(parsed.targetPackage)
                        ? "" : parsed.targetPackage);
        props.setProperty("sourceName", sourceName == null ? "" : sourceName);
        props.setProperty("enabled", "true");
        props.setProperty("ruleCount", String.valueOf(parsed.rules.size()));
        props.setProperty("unsupportedCount",
                String.valueOf(parsed.unsupported.size()));
        props.setProperty("errorCount", String.valueOf(parsed.errors.size()));
        props.setProperty("importedAt", String.valueOf(System.currentTimeMillis()));
        try (FileOutputStream out = new FileOutputStream(
                new File(dir, "meta.properties"))) {
            props.store(out, "LainPatch");
        }
        List<String> packNames = new ArrayList<>();
        for (String[] extra : extraFiles) packNames.add(extra[0]);
        List<PatchNeeds.Need> needs = PatchNeeds.analyze(parsed, packNames);
        Log.i(TAG, "Imported patch '" + displayName + "' for user " + userId
                + " " + packageName + ": " + parsed.rules.size() + " rules, "
                + parsed.unsupported.size() + " unsupported, "
                + parsed.errors.size() + " errors; "
                + PatchNeeds.summary(needs));
        for (PatchNeeds.Need need : needs) {
            Log.i(TAG, "  " + need.line());
        }
        PatchInfo imported = readInfo(dir);
        syncToLibrary(imported, packageName);
        return readInfo(dir);
    }

    /** Store a converted Morphe/ReVanced bundle as a patch. */
    private static PatchInfo importConverted(
            RevancedBundle.Converted converted, byte[] bundleBytes,
            String sourceName,
            int userId, String packageName) throws IOException {
        LainPatch parsed = LainPatch.parse(converted.patchText);
        String displayName = converted.name.isEmpty()
                ? stripExtension(sourceName == null ? "bundle"
                        : sourceName)
                : converted.name;
        for (PatchInfo existing : list(userId, packageName)) {
            // Re-import also clears quarantined corrupted patches.
            if (existing.name.equals(displayName)
                    || existing.needsReimport) {
                deleteRecursively(existing.dir);
            }
        }
        String id = sanitize(displayName).toLowerCase(Locale.ROOT)
                + "-" + Long.toString(System.currentTimeMillis(), 36);
        File dir = new File(appDir(userId, packageName), id);
        if (!dir.mkdirs() && !dir.isDirectory()) {
            throw new IOException("Cannot create patch directory");
        }
        writeBytes(new File(dir, "patch.txt"),
                converted.patchText.getBytes(StandardCharsets.UTF_8));
        // Keep the original bundle: the embedded Morphe Patcher
        // runs its compiled patches at overlay-build time.
        String bundleExt = sourceName != null && sourceName
                .toLowerCase(Locale.ROOT).endsWith(".rvp")
                ? ".rvp" : ".mpp";
        String bundleFile = "bundle" + bundleExt;
        File bundleOut = new File(new File(dir, "files"), bundleFile);
        bundleOut.getParentFile().mkdirs();
        writeBytes(bundleOut, bundleBytes);
        for (java.util.Map.Entry<String, byte[]> file
                : converted.files.entrySet()) {
            File out = safeChild(new File(dir, "files"), file.getKey());
            if (out == null) continue;
            File parent = out.getParentFile();
            if (parent != null) parent.mkdirs();
            writeBytes(out, file.getValue());
        }
        Properties props = new Properties();
        props.setProperty("name", displayName);
        props.setProperty("author", converted.author);
        props.setProperty("description",
                converted.patches.size() + " declared patch(es), "
                        + converted.translatedSteps
                        + " translated step(s), compiled patches run "
                        + "via embedded Morphe Patcher at overlay build"
                        + (converted.explanation.isEmpty() ? ""
                                : ": " + converted.explanation));
        props.setProperty("version", "");
        props.setProperty("targetPackage",
                converted.compatiblePackages.contains(packageName)
                        ? packageName : "");
        props.setProperty("compatiblePackages",
                String.join("\n", converted.compatiblePackages));
        props.setProperty("sourceName",
                sourceName == null ? "" : sourceName);
        props.setProperty("enabled", "true");
        props.setProperty("ruleCount",
                String.valueOf(parsed.rules.size()));
        props.setProperty("unsupportedCount", "0");
        props.setProperty("bundleFile", bundleFile);
        props.setProperty("declaredPatches",
                String.join("\n", converted.patches));
        props.setProperty("errorCount",
                String.valueOf(parsed.errors.size()));
        props.setProperty("importedAt",
                String.valueOf(System.currentTimeMillis()));
        try (FileOutputStream out = new FileOutputStream(
                new File(dir, "meta.properties"))) {
            props.store(out, "LainPatch Morphe/ReVanced bundle");
        }
        Log.i(TAG, "Imported bundle '" + displayName + "' for user "
                + userId + " " + packageName + ": "
                + converted.patches + ", "
                + converted.translatedSteps + " translated step(s), "
                + converted.unsupportedPatches + " unsupported");
        PatchInfo imported = readInfo(dir);
        syncToLibrary(imported, packageName);
        return readInfo(dir);
    }

    /** Relative paths of the extra files in a patch pack. */
    public static List<String> listPackFiles(PatchInfo info) {
        List<String> result = new ArrayList<>();
        if (info == null || info.dir == null) return result;
        collectPackFiles(new File(info.dir, "files"), "", result);
        Collections.sort(result);
        return result;
    }

    private static void collectPackFiles(File dir, String prefix,
                                         List<String> out) {
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return;
        for (File child : children) {
            String path = prefix.isEmpty() ? child.getName()
                    : prefix + "/" + child.getName();
            if (child.isDirectory()) {
                collectPackFiles(child, path, out);
            } else {
                out.add(path);
            }
        }
    }

    /**
     * Supply a file the patch is missing, picked by the user in
     * the Patch screen ("Add file" option on a missing need).
     *
     * kind "source": the pack lacked a file a step references
     * (e.g. ADD_FILES SOURCE frSplash.png); the picked bytes are
     * stored under that exact pack path so the existing step
     * works unchanged. kind "target": the guest lacked the
     * target file/class; the picked bytes are stored in the pack
     * and an ADD_FILES step supplying the target is appended to
     * patch.txt (once). Returns a user-facing status line.
     */
    public static String addSuppliedFile(File patchDir, String kind,
                                         String packPath,
                                         String targetPath,
                                         InputStream input,
                                         String pickedName)
            throws IOException {
        if (patchDir == null || !patchDir.isDirectory()) {
            throw new IOException("Patch not found");
        }
        String cleanPack = cleanRelativePath(packPath);
        if (cleanPack == null || cleanPack.isEmpty()
                || cleanPack.equalsIgnoreCase("patch.txt")
                || cleanPack.equalsIgnoreCase("meta.properties")) {
            throw new IOException("Bad pack file path: " + packPath);
        }
        boolean target = "target".equals(kind);
        String cleanTarget = target
                ? cleanRelativePath(targetPath) : null;
        if (target && (cleanTarget == null || cleanTarget.isEmpty()
                || cleanTarget.contains("*"))) {
            throw new IOException("Bad target path: " + targetPath);
        }
        byte[] bytes = readAll(input, MAX_PACK_BYTES);
        if (bytes.length == 0) {
            throw new IOException("Picked file is empty");
        }
        File out = safeChild(new File(patchDir, "files"), cleanPack);
        if (out == null) {
            throw new IOException("Bad pack file path: " + packPath);
        }
        File parent = out.getParentFile();
        if (parent != null) parent.mkdirs();
        writeBytes(out, bytes);
        String picked = pickedName == null || pickedName.isEmpty()
                ? cleanPack : pickedName;
        if (!target) {
            return "Added " + picked + " as " + cleanPack
                    + " — the step that needed it can now apply."
                    + " Build overlay / relaunch the clone.";
        }
        // Append the ADD_FILES step that supplies the missing
        // target, unless the patch already has one for it.
        File patchFile = new File(patchDir, "patch.txt");
        String text;
        try (InputStream in = new FileInputStream(patchFile)) {
            text = decodeTextImport(
                    readAll(in, MAX_PATCH_TEXT_BYTES), "Saved patch.txt");
        }
        LainPatch parsed = LainPatch.parse(text);
        for (LainPatch.Step step : parsed.steps) {
            if ("ADD_FILES".equals(step.type)
                    && cleanTarget.equals(
                            firstLineOf(step.target)
                                    .replace('\\', '/'))) {
                return "Added " + picked + " as " + cleanPack
                        + " for target " + cleanTarget
                        + " (ADD_FILES step already present)."
                        + " Build overlay / relaunch the clone.";
            }
        }
        StringBuilder updated = new StringBuilder(text);
        if (!text.endsWith("\n")) updated.append('\n');
        updated.append("\n[ADD_FILES]\nSOURCE:\n    ")
                .append(cleanPack)
                .append("\nTARGET:\n    ")
                .append(cleanTarget)
                .append("\n[/ADD_FILES]\n");
        writeBytes(patchFile,
                updated.toString().getBytes(StandardCharsets.UTF_8));
        return "Added " + picked + " as " + cleanPack
                + " and an ADD_FILES step for target " + cleanTarget
                + ". Build overlay / relaunch the clone.";
    }

    /** Normalized relative path, or null if it escapes/is absolute. */
    private static String cleanRelativePath(String path) {
        if (path == null) return null;
        String clean = path.replace('\\', '/').trim();
        while (clean.startsWith("./")) clean = clean.substring(2);
        if (clean.startsWith("/") || clean.contains("..")
                || clean.indexOf('\0') >= 0) {
            return null;
        }
        return clean;
    }

    private static String firstLineOf(String value) {
        if (value == null) return "";
        int newline = value.indexOf('\n');
        return (newline < 0 ? value : value.substring(0, newline))
                .trim();
    }

    /** Original bundle file for a Morphe/ReVanced patch, or null. */
    public static File bundleFile(PatchInfo info) {
        if (info == null || info.dir == null
                || info.bundleFile == null
                || info.bundleFile.isEmpty()) {
            return null;
        }
        File file = safeChild(new File(info.dir, "files"),
                info.bundleFile);
        return file != null && file.isFile() ? file : null;
    }

    /** Persist compiled-patch selection (empty = bundle defaults). */
    public static void setSelectedPatches(File patchDir,
                                          List<String> names)
            throws IOException {
        File file = new File(patchDir, "morphe-selection.txt");
        if (names == null || names.isEmpty()) {
            file.delete();
            return;
        }
        writeBytes(file, (String.join("\n", names) + "\n")
                .getBytes(StandardCharsets.UTF_8));
    }

    /** Persist real declared patch names (from Morphe loader). */
    public static void setDeclaredPatches(File patchDir,
                                          List<String> names) {
        if (patchDir == null || names == null || names.isEmpty()) {
            return;
        }
        try {
            Properties props = loadMeta(patchDir);
            props.setProperty("declaredPatches",
                    String.join("\n", names));
            storeMeta(patchDir, props);
        } catch (Throwable ignored) {
        }
    }

    private static Properties loadMeta(File patchDir) {
        Properties props = new Properties();
        File metaFile = new File(patchDir, "meta.properties");
        if (metaFile.isFile()) {
            try (InputStream in = new FileInputStream(metaFile)) {
                props.load(in);
            } catch (IOException ignored) {
            }
        }
        return props;
    }

    private static void storeMeta(File patchDir, Properties props)
            throws IOException {
        try (FileOutputStream out = new FileOutputStream(
                new File(patchDir, "meta.properties"))) {
            props.store(out, "LainPatch");
        }
    }

    /** Fill empty info fields from meta (preview passes bare info). */
    private static void fillFromMeta(PatchInfo info) {
        if (info == null || info.dir == null) return;
        Properties props = loadMeta(info.dir);
        if (info.name == null || info.name.isEmpty()) {
            info.name = props.getProperty("name", info.dir.getName());
        }
        if (info.author == null || info.author.isEmpty()) {
            info.author = props.getProperty("author", "");
        }
        if (info.description == null || info.description.isEmpty()) {
            info.description = props.getProperty("description", "");
        }
        if (info.sourceName == null || info.sourceName.isEmpty()) {
            info.sourceName = props.getProperty("sourceName", "");
        }
        if (info.targetPackage == null
                || info.targetPackage.isEmpty()) {
            info.targetPackage =
                    props.getProperty("targetPackage", "");
        }
        if (info.bundleFile == null || info.bundleFile.isEmpty()) {
            info.bundleFile = props.getProperty("bundleFile", "");
        }
        if (info.libraryId == null || info.libraryId.isEmpty()) {
            info.libraryId = props.getProperty("libraryId", "");
        }
        if (info.compatiblePackages.isEmpty()) {
            for (String pkg : props.getProperty("compatiblePackages", "")
                    .split("\n")) {
                if (!pkg.trim().isEmpty()) {
                    info.compatiblePackages.add(pkg.trim());
                }
            }
        }
        if (info.compatiblePackages.isEmpty()
                && info.targetPackage != null
                && !info.targetPackage.isEmpty()
                && !"*".equals(info.targetPackage)) {
            info.compatiblePackages.add(info.targetPackage);
        }
        if (info.sizeBytes == 0) {
            info.sizeBytes = dirSize(info.dir);
        }
        if (info.declaredPatches.isEmpty()) {
            for (String name : props.getProperty(
                    "declaredPatches", "").split("\n")) {
                if (!name.trim().isEmpty()) {
                    info.declaredPatches.add(name.trim());
                }
            }
        }
        if (info.repairStatus == null
                || info.repairStatus.isEmpty()) {
            info.repairStatus =
                    props.getProperty("repairStatus", "");
        }
        info.needsReimport = info.needsReimport
                || Boolean.parseBoolean(
                        props.getProperty("needsReimport", "false"));
    }

    private static String guestPackageOf(PatchInfo info) {
        if (info.targetPackage != null
                && !info.targetPackage.isEmpty()
                && !"*".equals(info.targetPackage)) {
            return info.targetPackage;
        }
        // dir = lainpatch/<userId>/<package>/<patchId>
        try {
            File parent = info.dir.getParentFile();
            return parent == null ? "" : parent.getName();
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * Auto-repair a corrupted (binary) patch.txt — e.g. an old
     * zip-as-text import saved the whole pack as patch.txt.
     * Regenerates from, in order: the binary bytes themselves if
     * they are a zip pack / Morphe bundle, the stored original
     * bundle in files/, or any bundle-like file in files/.
     * If nothing can regenerate it, the binary is quarantined to
     * patch.txt.corrupt-* and a safe placeholder is written with
     * needsReimport set, so the patch is skipped with a clear
     * prompt instead of failing the whole script. Returns the
     * repaired/placeholder text; never throws for binary input.
     */
    private static String repairBinaryPatch(PatchInfo info,
                                            byte[] corrupt) {
        String guest = guestPackageOf(info);
        String regenerated = null;
        String how = "";
        RevancedBundle.Converted converted = null;
        // 1) The corrupt bytes are themselves a pack/bundle.
        try {
            if (RevancedBundle.isBundle(corrupt, info.sourceName)) {
                converted = RevancedBundle.convert(corrupt,
                        info.sourceName == null
                                || info.sourceName.isEmpty()
                                ? "bundle.mpp" : info.sourceName,
                        guest);
                regenerated = converted.patchText;
                how = "regenerated from the bundle saved as patch.txt";
                // Keep the original bundle for the Morphe runner.
                String ext = info.sourceName != null
                        && info.sourceName.toLowerCase(Locale.ROOT)
                                .endsWith(".rvp") ? ".rvp" : ".mpp";
                File bundleOut = new File(new File(info.dir, "files"),
                        "bundle" + ext);
                bundleOut.getParentFile().mkdirs();
                writeBytes(bundleOut, corrupt);
                info.bundleFile = "bundle" + ext;
            } else if (isZipPack(corrupt)) {
                regenerated = extractEditorText(corrupt).text;
                how = "extracted patch.txt from the zip pack saved"
                        + " as patch.txt";
            }
        } catch (Throwable ignored) {
            regenerated = null;
        }
        // 2) Stored original bundle / bundle-like pack file.
        if (regenerated == null) {
            List<File> candidates = new ArrayList<>();
            File stored = bundleFile(info);
            if (stored != null) candidates.add(stored);
            File filesDir = new File(info.dir, "files");
            List<String> packFiles = new ArrayList<>();
            collectPackFiles(filesDir, "", packFiles);
            for (String rel : packFiles) {
                String lower = rel.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".mpp") || lower.endsWith(".rvp")
                        || lower.endsWith(".zip")) {
                    File f = safeChild(filesDir, rel);
                    if (f != null && f.isFile()
                            && !candidates.contains(f)) {
                        candidates.add(f);
                    }
                }
            }
            for (File candidate : candidates) {
                try {
                    byte[] bytes;
                    try (InputStream in =
                                 new FileInputStream(candidate)) {
                        bytes = readAll(in, MAX_PACK_BYTES);
                    }
                    if (RevancedBundle.isBundle(bytes,
                            candidate.getName())) {
                        converted = RevancedBundle.convert(bytes,
                                candidate.getName(), guest);
                        regenerated = converted.patchText;
                        how = "regenerated from stored bundle "
                                + candidate.getName();
                        if (info.bundleFile == null
                                || info.bundleFile.isEmpty()) {
                            info.bundleFile = candidate.getName()
                                    .startsWith("bundle.")
                                    ? candidate.getName() : "";
                        }
                        break;
                    }
                    if (isZipPack(bytes)) {
                        regenerated = extractEditorText(bytes).text;
                        how = "extracted patch.txt from stored pack "
                                + candidate.getName();
                        break;
                    }
                } catch (Throwable ignored) {
                }
            }
        }
        // Quarantine the corrupt bytes either way (never delete).
        String quarantineName = "patch.txt.corrupt-"
                + Long.toString(System.currentTimeMillis(), 36);
        try {
            writeBytes(new File(info.dir, quarantineName), corrupt);
        } catch (Throwable ignored) {
        }
        boolean repaired = regenerated != null
                && !regenerated.trim().isEmpty();
        String text = repaired ? regenerated
                : "# LainPatch: this patch.txt was corrupted"
                        + " (binary content) and could not be"
                        + " regenerated.\n"
                        + "# Original quarantined as "
                        + quarantineName + ".\n"
                        + "# Re-import the patch file from the"
                        + " Patch screen to restore it.\n"
                        + "[NAME]\n" + info.name + "\n";
        info.needsReimport = !repaired;
        info.repairStatus = repaired
                ? "⚠ patch.txt was corrupted (binary); auto-repaired: "
                        + how + ". Original quarantined as "
                        + quarantineName + "."
                : "⚠ patch.txt was corrupted (binary) and could not"
                        + " be regenerated; quarantined as "
                        + quarantineName
                        + ". Tap Re-import patch file to restore it."
                        + " This patch is skipped; others still apply.";
        try {
            writeBytes(new File(info.dir, "patch.txt"),
                    text.getBytes(StandardCharsets.UTF_8));
            Properties props = loadMeta(info.dir);
            props.setProperty("repairStatus", info.repairStatus);
            props.setProperty("needsReimport",
                    String.valueOf(info.needsReimport));
            if (info.bundleFile != null
                    && !info.bundleFile.isEmpty()) {
                props.setProperty("bundleFile", info.bundleFile);
            }
            if (converted != null) {
                if (!converted.patches.isEmpty()) {
                    info.declaredPatches.clear();
                    info.declaredPatches.addAll(converted.patches);
                    props.setProperty("declaredPatches",
                            String.join("\n", converted.patches));
                }
                info.description = converted.patches.size()
                        + " declared patch(es), "
                        + converted.translatedSteps
                        + " translated step(s), compiled patches run"
                        + " via embedded Morphe Patcher at overlay"
                        + " build"
                        + (converted.explanation.isEmpty() ? ""
                                : ": " + converted.explanation);
                props.setProperty("description", info.description);
                if (info.author == null || info.author.isEmpty()) {
                    info.author = converted.author;
                    props.setProperty("author", info.author);
                }
            }
            LainPatch parsed = LainPatch.parse(text);
            info.ruleCount = parsed.rules.size();
            props.setProperty("ruleCount",
                    String.valueOf(parsed.rules.size()));
            storeMeta(info.dir, props);
        } catch (Throwable t) {
            Log.w(TAG, "Patch auto-repair write failed", t);
        }
        Log.w(TAG, "Patch '" + info.name + "': " + info.repairStatus);
        return text;
    }

    public static LainPatch loadPatch(PatchInfo info) throws IOException {
        fillFromMeta(info);
        File patchFile = new File(info.dir, "patch.txt");
        byte[] bytes;
        try (InputStream in = new FileInputStream(patchFile)) {
            // Read up to pack size: a corrupted patch.txt may be a
            // whole zip/bundle saved as text, which repair needs.
            bytes = readAll(in, MAX_PACK_BYTES);
        }
        String text;
        try {
            if (bytes.length > MAX_PATCH_TEXT_BYTES) {
                throw new IOException("Saved patch.txt is too large"
                        + " (binary content?)");
            }
            text = decodeTextImport(bytes, "Saved patch.txt");
            // A previously quarantined placeholder stays flagged
            // until the user re-imports a real patch file.
            if (!info.needsReimport
                    && info.repairStatus != null
                    && info.repairStatus.contains("auto-repaired")) {
                // Keep the repair note visible in preview/log.
            }
        } catch (IOException binary) {
            text = repairBinaryPatch(info, bytes);
        }
        return LainPatch.parse(text);
    }

    public static void setEnabled(int userId, String packageName,
                                  String patchId, boolean enabled)
            throws IOException {
        File dir = new File(appDir(userId, packageName), sanitize(patchId));
        File metaFile = new File(dir, "meta.properties");
        Properties props = new Properties();
        if (metaFile.isFile()) {
            try (InputStream in = new FileInputStream(metaFile)) {
                props.load(in);
            }
        }
        props.setProperty("enabled", String.valueOf(enabled));
        try (FileOutputStream out = new FileOutputStream(metaFile)) {
            props.store(out, "LainPatch");
        }
        // Manifest activities are rebuilt on next overlay build.
        new File(appDir(userId, packageName),
                ManifestPatch.FILE_NAME).delete();
    }

    public static boolean delete(int userId, String packageName, String patchId) {
        File dir = new File(appDir(userId, packageName), sanitize(patchId));
        new File(appDir(userId, packageName),
                ManifestPatch.FILE_NAME).delete();
        return deleteRecursively(dir);
    }

    private static boolean deleteRecursively(File file) {
        if (file == null || !file.exists()) return false;
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        return file.delete();
    }

    public static void writeApplyLog(int userId, String packageName, String log) {
        try {
            File dir = appDir(userId, packageName);
            dir.mkdirs();
            writeBytes(new File(dir, "apply.log"),
                    log.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "Cannot write patch apply log", t);
        }
    }

    /**
     * Append one runtime event (e.g. a blocked ad load/show/activity)
     * to apply.log so the Patch Files screen proves which layer
     * caught it, long after the install-time log was written.
     * Bounded: stops appending past ~200 KB.
     */
    public static synchronized void appendApplyLog(int userId,
                                                   String packageName,
                                                   String line) {
        try {
            File dir = appDir(userId, packageName);
            dir.mkdirs();
            File file = new File(dir, "apply.log");
            if (file.isFile() && file.length() > 200 * 1024) return;
            try (FileOutputStream out = new FileOutputStream(file, true)) {
                out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Cannot append patch apply log", t);
        }
    }

    public static void writeOverlayLog(int userId, String packageName,
                                       String log) {
        try {
            File dir = appDir(userId, packageName);
            dir.mkdirs();
            // Preserve the crashed build's log: a SKIPPED launch
            // overwriting overlay.log erased the only evidence of
            // where the Morphe build died (HushFeed v39 log had
            // only the skip line, no build lines at all).
            File overlayLog = new File(dir, "overlay.log");
            if (log.contains("SKIPPED overlay")
                    && overlayLog.isFile()) {
                String previous = readLogTail(overlayLog);
                if (previous.contains("Building overlay")
                        || previous.contains("Morphe")) {
                    writeBytes(new File(dir, "overlay-crashed.log"),
                            previous.getBytes(StandardCharsets.UTF_8));
                }
            }
            writeBytes(overlayLog,
                    log.getBytes(StandardCharsets.UTF_8));
        } catch (Throwable t) {
            Log.w(TAG, "Cannot write overlay log", t);
        }
    }

    public static String readOverlayLog(int userId, String packageName) {
        return readLogTail(new File(appDir(userId, packageName), "overlay.log"));
    }

    public static String readApplyLog(int userId, String packageName) {
        return readLogTail(new File(appDir(userId, packageName), "apply.log"));
    }

    /** Last 256 KB of a log; a huge log must not read back as empty. */
    private static String readLogTail(File logFile) {
        if (!logFile.isFile()) return "";
        try (java.io.RandomAccessFile raf =
                     new java.io.RandomAccessFile(logFile, "r")) {
            long length = raf.length();
            int cap = 256 * 1024;
            long start = Math.max(0, length - cap);
            raf.seek(start);
            byte[] bytes = new byte[(int) (length - start)];
            raf.readFully(bytes);
            String text = new String(bytes, StandardCharsets.UTF_8);
            return start > 0 ? "...(log truncated)...\n" + text : text;
        } catch (IOException e) {
            return "";
        }
    }

    private static File safeChild(File root, String relative) {
        try {
            File child = new File(root, relative);
            String rootPath = root.getCanonicalPath();
            String childPath = child.getCanonicalPath();
            if (!childPath.equals(rootPath)
                    && !childPath.startsWith(rootPath + File.separator)) {
                return null;
            }
            return child;
        } catch (IOException e) {
            return null;
        }
    }

    private static String stripExtension(String name) {
        String base = name.substring(name.lastIndexOf('/') + 1);
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    /** Stream past one zip entry, returning its byte count. */
    private static long discardEntry(ZipInputStream zip)
            throws IOException {
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = zip.read(buffer)) != -1) total += read;
        return total;
    }

    private static byte[] readAll(InputStream input, long maxBytes)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new IOException("File is too large (limit "
                        + (maxBytes / (1024 * 1024)) + " MB)");
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static void writeBytes(File file, byte[] bytes) throws IOException {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }


    // ---- Central Patches Manager library ----
    // lainpatch/library/<libraryId>/ same layout as per-app patch.
    // Every import/download is copied here; per-app copies link
    // back via meta libraryId, so one download serves every app.

    public static File libraryDir() {
        return new File(new File(BlackBoxCore.getContext().getFilesDir(),
                "lainpatch"), "library");
    }

    private static long dirSize(File dir) {
        long total = 0;
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return 0;
        for (File child : children) {
            total += child.isDirectory() ? dirSize(child) : child.length();
        }
        return total;
    }

    private static String contentKey(PatchInfo info) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            File patch = new File(info.dir, "patch.txt");
            if (patch.isFile()) {
                try (InputStream in = new FileInputStream(patch)) {
                    byte[] buf = new byte[8192]; int read;
                    while ((read = in.read(buf)) != -1) digest.update(buf, 0, read);
                }
            }
            File bundle = bundleFile(info);
            if (bundle != null) {
                digest.update((bundle.length() + ":" + info.name)
                        .getBytes(StandardCharsets.UTF_8));
                try (InputStream in = new FileInputStream(bundle)) {
                    byte[] buf = new byte[8192]; int read;
                    while ((read = in.read(buf)) != -1) digest.update(buf, 0, read);
                }
            }
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest()) hex.append(String.format("%02x", b));
            return hex.substring(0, 24);
        } catch (Throwable t) {
            return sanitize(info.name).toLowerCase(Locale.ROOT);
        }
    }

    private static void copyDir(File from, File to) throws IOException {
        if (!to.mkdirs() && !to.isDirectory()) {
            throw new IOException("Cannot create " + to);
        }
        File[] children = from.listFiles();
        if (children == null) return;
        for (File child : children) {
            // Per-app runtime state never travels with the patch.
            String name = child.getName();
            if (name.equals("apply.log") || name.equals("overlay.log")
                    || name.equals("universal.properties")
                    || name.equals(ManifestPatch.FILE_NAME)
                    || name.startsWith("patch.txt.corrupt-")) continue;
            File out = new File(to, name);
            if (child.isDirectory()) {
                copyDir(child, out);
            } else {
                try (InputStream in = new FileInputStream(child);
                     FileOutputStream os = new FileOutputStream(out)) {
                    byte[] buf = new byte[8192]; int read;
                    while ((read = in.read(buf)) != -1) os.write(buf, 0, read);
                }
                out.setLastModified(child.lastModified());
            }
        }
    }

    /** Copy an imported per-app patch into the central library. */
    public static synchronized PatchInfo syncToLibrary(PatchInfo info,
                                                       String guestPackage) {
        try {
            if (info == null || info.dir == null) return null;
            // Recover compatible packages from generated bundle text
            // for patches imported before the meta field existed.
            if (info.compatiblePackages.isEmpty()) {
                File patch = new File(info.dir, "patch.txt");
                if (patch.isFile() && patch.length() < MAX_PATCH_TEXT_BYTES) {
                    String text = new String(readAll(
                            new FileInputStream(patch), MAX_PATCH_TEXT_BYTES),
                            StandardCharsets.UTF_8);
                    for (String line : text.split("\n")) {
                        if (line.startsWith("# Compatible packages: ")) {
                            for (String pkg : line.substring(23).split(",")) {
                                if (!pkg.trim().isEmpty()) {
                                    info.compatiblePackages.add(pkg.trim());
                                }
                            }
                        }
                    }
                }
            }
            String key = contentKey(info);
            String libraryId = sanitize(info.name).toLowerCase(Locale.ROOT)
                    + "-" + key.substring(0, Math.min(12, key.length()));
            File dest = new File(libraryDir(), libraryId);
            // Same name, newer content = update: replace library copy
            // and refresh every per-app copy linked to the old one.
            String replacedId = "";
            for (PatchInfo existing : listLibraryRaw()) {
                if (existing.name.equals(info.name)
                        && !existing.id.equals(libraryId)) {
                    replacedId = existing.id;
                    deleteRecursively(existing.dir);
                }
            }
            if (!dest.isDirectory()) {
                File tmp = new File(libraryDir(), libraryId + ".tmp");
                deleteRecursively(tmp);
                copyDir(info.dir, tmp);
                Properties props = loadMeta(tmp);
                props.setProperty("libraryId", libraryId);
                props.setProperty("contentKey", key);
                props.setProperty("compatiblePackages",
                        String.join("\n", info.compatiblePackages));
                props.setProperty("enabled", "true");
                storeMeta(tmp, props);
                if (!tmp.renameTo(dest)) {
                    copyDir(tmp, dest);
                    deleteRecursively(tmp);
                }
            }
            // Link the per-app copy to the library entry.
            Properties props = loadMeta(info.dir);
            props.setProperty("libraryId", libraryId);
            props.setProperty("compatiblePackages",
                    String.join("\n", info.compatiblePackages));
            storeMeta(info.dir, props);
            info.libraryId = libraryId;
            if (!replacedId.isEmpty()) refreshLinkedCopies(replacedId, libraryId);
            Log.i(TAG, "Library: '" + info.name + "' stored as " + libraryId
                    + " compatible=" + info.compatiblePackages);
            return readInfo(dest);
        } catch (Throwable t) {
            Log.w(TAG, "Library sync failed for " + info.name, t);
            return null;
        }
    }

    private static List<PatchInfo> listLibraryRaw() {
        List<PatchInfo> result = new ArrayList<>();
        File[] children = libraryDir().listFiles();
        if (children == null) return result;
        for (File child : children) {
            if (!child.isDirectory() || child.getName().endsWith(".tmp")) continue;
            PatchInfo info = readInfo(child);
            if (info != null) result.add(info);
        }
        Collections.sort(result, (a, b) -> Long.compare(b.importedAt, a.importedAt));
        return result;
    }

    /** Library entries, migrating existing per-app patches first. */
    public static synchronized List<PatchInfo> listLibrary() {
        migrateExistingToLibrary();
        return listLibraryRaw();
    }

    /** One-time (idempotent) migration of per-app patches. */
    public static synchronized int migrateExistingToLibrary() {
        int migrated = 0;
        try {
            File root = new File(BlackBoxCore.getContext().getFilesDir(),
                    "lainpatch");
            File[] users = root.listFiles();
            if (users == null) return 0;
            for (File user : users) {
                if (!user.isDirectory() || user.getName().equals("library")) continue;
                File[] apps = user.listFiles();
                if (apps == null) continue;
                for (File app : apps) {
                    if (!app.isDirectory()) continue;
                    File[] patches = app.listFiles();
                    if (patches == null) continue;
                    for (File patchDir : patches) {
                        if (!patchDir.isDirectory()) continue;
                        PatchInfo info = readInfo(patchDir);
                        if (info == null) continue;
                        boolean known = false;
                        for (PatchInfo lib : listLibraryRaw()) {
                            if (lib.id.equals(info.libraryId)) { known = true; break; }
                        }
                        if (!known && syncToLibrary(info, app.getName()) != null) {
                            migrated++;
                        }
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "Library migration failed", t);
        }
        return migrated;
    }

    public static boolean libraryAppliesTo(PatchInfo info, String packageName) {
        return info.compatiblePackages.isEmpty()
                || info.compatiblePackages.contains(packageName);
    }

    /** Import straight into the library (Patches Manager). */
    public static synchronized PatchInfo importToLibrary(
            InputStream input, String sourceName) throws IOException {
        PatchInfo staged = importPatch(input, sourceName, -1, "");
        PatchInfo lib = null;
        for (PatchInfo candidate : listLibraryRaw()) {
            if (candidate.id.equals(staged.libraryId)) lib = candidate;
        }
        deleteRecursively(staged.dir);
        if (lib == null) throw new IOException("Library import failed");
        return lib;
    }

    /** Library patches available for one app (app-specific + universal). */
    public static List<PatchInfo> libraryForApp(String packageName) {
        List<PatchInfo> result = new ArrayList<>();
        for (PatchInfo info : listLibrary()) {
            if (libraryAppliesTo(info, packageName)) result.add(info);
        }
        return result;
    }

    /** Add a library patch to one app without redownloading. */
    public static synchronized PatchInfo addLibraryToApp(
            String libraryId, int userId, String packageName) throws IOException {
        PatchInfo lib = null;
        for (PatchInfo candidate : listLibrary()) {
            if (candidate.id.equals(libraryId)) { lib = candidate; break; }
        }
        if (lib == null) throw new IOException("Patch not in library");
        if (!libraryAppliesTo(lib, packageName)) {
            throw new IOException("'" + lib.name + "' is not for " + packageName);
        }
        for (PatchInfo existing : list(userId, packageName)) {
            if (libraryId.equals(existing.libraryId)
                    || existing.name.equals(lib.name)) {
                return existing;
            }
        }
        String id = sanitize(lib.name).toLowerCase(Locale.ROOT)
                + "-" + Long.toString(System.currentTimeMillis(), 36);
        File dest = new File(appDir(userId, packageName), id);
        copyDir(lib.dir, dest);
        Properties props = loadMeta(dest);
        props.setProperty("libraryId", libraryId);
        props.setProperty("enabled", "true");
        props.setProperty("importedAt", String.valueOf(System.currentTimeMillis()));
        storeMeta(dest, props);
        new File(appDir(userId, packageName), ManifestPatch.FILE_NAME).delete();
        return readInfo(dest);
    }

    /** Remove a patch from one app only; library copy stays. */
    public static boolean removeFromApp(int userId, String packageName,
                                        String patchId) {
        return delete(userId, packageName, patchId);
    }

    /** Delete from library and every app it was added to. */
    public static synchronized boolean deleteLibrary(String libraryId) {
        boolean removed = false;
        for (PatchInfo lib : listLibraryRaw()) {
            if (lib.id.equals(libraryId)) removed = deleteRecursively(lib.dir);
        }
        File root = new File(BlackBoxCore.getContext().getFilesDir(), "lainpatch");
        File[] users = root.listFiles();
        if (users != null) {
            for (File user : users) {
                if (!user.isDirectory() || user.getName().equals("library")) continue;
                int userId;
                try { userId = Integer.parseInt(user.getName()); }
                catch (NumberFormatException e) { continue; }
                File[] apps = user.listFiles();
                if (apps == null) continue;
                for (File app : apps) {
                    if (!app.isDirectory()) continue;
                    for (PatchInfo info : list(userId, app.getName())) {
                        if (libraryId.equals(info.libraryId)) {
                            delete(userId, app.getName(), info.id);
                        }
                    }
                }
            }
        }
        return removed;
    }

    /** Apps (user:package) a library patch is currently added to. */
    public static List<String> libraryUsage(String libraryId) {
        List<String> usage = new ArrayList<>();
        File root = new File(BlackBoxCore.getContext().getFilesDir(), "lainpatch");
        File[] users = root.listFiles();
        if (users == null) return usage;
        for (File user : users) {
            if (!user.isDirectory() || user.getName().equals("library")) continue;
            int userId;
            try { userId = Integer.parseInt(user.getName()); }
            catch (NumberFormatException e) { continue; }
            File[] apps = user.listFiles();
            if (apps == null) continue;
            for (File app : apps) {
                if (!app.isDirectory()) continue;
                for (PatchInfo info : list(userId, app.getName())) {
                    if (libraryId.equals(info.libraryId)) {
                        usage.add("User " + userId + " · " + app.getName());
                    }
                }
            }
        }
        return usage;
    }

    private static void refreshLinkedCopies(String oldId, String newId) {
        // Update flow: re-add refreshed library copy wherever the
        // old version was used, preserving enabled + selection.
        List<String[]> targets = new ArrayList<>();
        File root = new File(BlackBoxCore.getContext().getFilesDir(), "lainpatch");
        File[] users = root.listFiles();
        if (users == null) return;
        for (File user : users) {
            if (!user.isDirectory() || user.getName().equals("library")) continue;
            int userId;
            try { userId = Integer.parseInt(user.getName()); }
            catch (NumberFormatException e) { continue; }
            File[] apps = user.listFiles();
            if (apps == null) continue;
            for (File app : apps) {
                if (!app.isDirectory()) continue;
                for (PatchInfo info : list(userId, app.getName())) {
                    if (oldId.equals(info.libraryId)) {
                        targets.add(new String[]{String.valueOf(userId),
                                app.getName(), info.id,
                                String.valueOf(info.enabled),
                                String.join("\n", info.selectedPatches)});
                    }
                }
            }
        }
        for (String[] target : targets) {
            try {
                int userId = Integer.parseInt(target[0]);
                delete(userId, target[1], target[2]);
                PatchInfo added = addLibraryToApp(newId, userId, target[1]);
                setEnabled(userId, target[1], added.id,
                        Boolean.parseBoolean(target[3]));
                if (!target[4].isEmpty()) {
                    setSelectedPatches(added.dir,
                            Arrays.asList(target[4].split("\n")));
                }
            } catch (Throwable t) {
                Log.w(TAG, "Library update refresh failed", t);
            }
        }
    }

    // ---- Universal Patch tool toggles (built-in catalog) ----

    private static File universalFile(int userId, String packageName) {
        return new File(appDir(userId, packageName), "universal.properties");
    }

    private static Properties loadUniversal(int userId, String packageName) {
        Properties props = new Properties();
        File file = universalFile(userId, packageName);
        if (file.isFile()) {
            try (InputStream in = new FileInputStream(file)) {
                props.load(in);
            } catch (IOException e) {
                Log.w(TAG, "Unreadable universal patch toggles " + file, e);
            }
        }
        return props;
    }

    public static boolean isUniversalEnabled(int userId, String packageName,
                                             String patchId) {
        return Boolean.parseBoolean(
                loadUniversal(userId, packageName).getProperty(patchId, "false"));
    }

    /** Enabled universal patch ids for this app, in catalog order. */
    public static List<String> enabledUniversalPatches(int userId,
                                                       String packageName) {
        Properties props = loadUniversal(userId, packageName);
        List<String> enabled = new ArrayList<>();
        for (String id : UniversalPatch.catalogIds()) {
            if (Boolean.parseBoolean(props.getProperty(id, "false"))) {
                enabled.add(id);
            }
        }
        // Custom universals defined in the engine script.
        try {
            for (EngineScript.CustomUniversal custom
                    : EngineScript.load().customUniversals) {
                if (Boolean.parseBoolean(
                        props.getProperty(custom.id, "false"))
                        && !enabled.contains(custom.id)) {
                    enabled.add(custom.id);
                }
            }
        } catch (Throwable ignored) {
        }
        return enabled;
    }

    public static void setUniversalEnabled(int userId, String packageName,
                                           String patchId, boolean enabled)
            throws IOException {
        if (UniversalPatch.byId(patchId) == null
                && !EngineScript.isCustomUniversal(
                        EngineScript.load(), patchId)) {
            throw new IOException("Unknown universal patch: " + patchId);
        }
        Properties props = loadUniversal(userId, packageName);
        props.setProperty(patchId, String.valueOf(enabled));
        File file = universalFile(userId, packageName);
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            props.store(out, "LainBox universal patches");
        }
        // Overlay-need universal patches contribute to the manifest
        // diff / overlay cache. Drop the diff on toggle so turning
        // one off cannot leave its manifest changes behind when no
        // other patch remains to rebuild; the next overlay build
        // regenerates it from whatever is still enabled.
        UniversalPatch.Definition definition = UniversalPatch.byId(patchId);
        if (definition == null) {
            EngineScript.CustomUniversal custom = EngineScript
                    .customById(EngineScript.load(), patchId);
            if (custom != null) definition = custom.definition();
        }
        if (definition != null && definition.hasOverlayNeeds()) {
            new File(appDir(userId, packageName),
                    ManifestPatch.FILE_NAME).delete();
        }
    }

    // Kept for callers that prefer arrays over lists.
    static String[] describeAll(List<PatchInfo> infos) {
        String[] names = new String[infos.size()];
        for (int i = 0; i < infos.size(); i++) names[i] = infos.get(i).name;
        return Arrays.copyOf(names, names.length);
    }
}
