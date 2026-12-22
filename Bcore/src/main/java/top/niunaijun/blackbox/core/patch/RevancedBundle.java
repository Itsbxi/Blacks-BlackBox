package top.niunaijun.blackbox.core.patch;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Morphe (.mpp) / ReVanced (.rvp) patch-bundle importer.
 *
 * A bundle is a zip/jar: {@code patches.json} /
 * {@code patches-list.json} metadata (name, description,
 * compatiblePackages, use), compiled Kotlin patch classes
 * ({@code classes*.dex} / {@code .class}), optional extension
 * dexes ({@code .rve} / {@code extensions/}) and resource files.
 *
 * What LainPatch can honestly do with one, without embedding the
 * upstream patcher (GPL-3.0, and its fingerprint/bytecode API is a
 * whole runtime, not a file format):
 * - read the metadata and list every patch it declares;
 * - translate the declarative parts into LainPatch steps:
 *   extension dexes become ADD_DEX (injected into the guest
 *   classloader, exactly how extensions are meant to ship),
 *   bundled res/assets files become ADD_FILES, an embedded
 *   patch.txt is used as-is;
 * - report each compiled bytecode/resource patch as unsupported
 *   with the reason, in the generated patch.txt comments and the
 *   preview, instead of silently dropping it. Those patches are
 *   arbitrary Kotlin code against the ReVanced/Morphe patcher API
 *   (fingerprints, instruction rewriting); running them needs
 *   that patcher, which we do not copy. The equivalent LainPatch
 *   route is an engine-script universal / matchReplace rule.
 *
 * No upstream code is copied; this is a clean-room reader for the
 * documented bundle container + metadata shape.
 */
public final class RevancedBundle {

    public static final class Converted {
        public String patchText = "";
        public String name = "";
        public String author = "";
        /** Extra pack files: path -> bytes. */
        public final Map<String, byte[]> files = new LinkedHashMap<>();
        public final List<String> patches = new ArrayList<>();
        public final List<String> compatiblePackages = new ArrayList<>();
        public int translatedSteps;
        public int unsupportedPatches;
        /** Per-patch unsupported explanation for the UI. */
        public String explanation = "";
        /** Fingerprint strings found in compiled patch dex. */
        public final List<String> fingerprintStrings =
                new ArrayList<>();
    }

    private RevancedBundle() {
    }

    /** True if the zip looks like a Morphe/ReVanced bundle. */
    public static boolean isBundle(byte[] bytes, String sourceName) {
        if (!PatchStore.isZipPack(bytes)) return false;
        String lower = sourceName == null ? ""
                : sourceName.toLowerCase(Locale.ROOT);
        if (lower.endsWith(".mpp") || lower.endsWith(".rvp")) {
            return true;
        }
        try {
            for (String entry : entryNames(bytes)) {
                String base = base(entry).toLowerCase(Locale.ROOT);
                if (base.equals("patches.json")
                        || base.equals("patches-list.json")
                        || base.equals("patches-bundle.json")) {
                    return true;
                }
            }
        } catch (IOException ignored) {
        }
        return false;
    }

    private static List<String> entryNames(byte[] bytes)
            throws IOException {
        List<String> names = new ArrayList<>();
        try (ZipInputStream zip = new ZipInputStream(
                new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            int count = 0;
            while ((entry = zip.getNextEntry()) != null) {
                if (++count > 2048) break;
                if (!entry.isDirectory()) {
                    names.add(entry.getName().replace('\\', '/'));
                }
            }
        }
        return names;
    }

    private static String base(String path) {
        int slash = path.lastIndexOf('/');
        return slash < 0 ? path : path.substring(slash + 1);
    }

    /**
     * Convert a bundle to a LainPatch patch.txt + pack files.
     * {@code guestPackage} is only used for the compatibility note.
     */
    public static Converted convert(byte[] bytes, String sourceName,
                                    String guestPackage)
            throws IOException {
        Converted out = new Converted();
        String metadataJson = null;
        String embeddedPatchText = null;
        List<String> extensionDexes = new ArrayList<>();
        List<String> resourceFiles = new ArrayList<>();
        boolean hasCompiledPatches = false;
        List<byte[]> compiledDexes = new ArrayList<>();
        long total = 0;
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                if (++count > 2048) {
                    throw new IOException("Bundle has too many files");
                }
                String name = entry.getName().replace('\\', '/');
                byte[] data = readAll(zip);
                total += data.length;
                if (total > 64L * 1024 * 1024) {
                    throw new IOException("Bundle too large unpacked");
                }
                String lower = name.toLowerCase(Locale.ROOT);
                String base = base(lower);
                if (base.equals("patches.json")
                        || base.equals("patches-list.json")) {
                    metadataJson = new String(data,
                            StandardCharsets.UTF_8);
                    out.files.put(name, data);
                } else if (base.equals("patch.txt")) {
                    embeddedPatchText = PatchStore.decodeTextImport(
                            data, "patch.txt");
                } else if (base.endsWith(".rve")
                        || (lower.contains("extension")
                                && base.endsWith(".dex"))) {
                    // Extension dex: meant to be merged into the
                    // guest. Keep under a stable pack name.
                    String stored = "extensions/" + base(name);
                    if (!stored.endsWith(".dex")) stored += ".dex";
                    out.files.put(stored, data);
                    extensionDexes.add(stored);
                } else if (lower.startsWith("res/")
                        || lower.startsWith("assets/")
                        || lower.contains("/res/")
                        || lower.contains("/assets/")) {
                    String target = lower.contains("/res/")
                            ? name.substring(lower.indexOf("/res/") + 1)
                            : lower.contains("/assets/")
                                    ? name.substring(
                                            lower.indexOf("/assets/") + 1)
                                    : name;
                    out.files.put(target, data);
                    resourceFiles.add(target);
                } else if (base.matches("classes\\d*\\.dex")
                        || base.endsWith(".class")) {
                    hasCompiledPatches = true;
                    if (base.endsWith(".dex")) compiledDexes.add(data);
                    // Keep for inspection; never executed.
                    out.files.put("bundle/" + name, data);
                } else if (base.endsWith(".dex")) {
                    String stored = "extensions/" + base(name);
                    out.files.put(stored, data);
                    extensionDexes.add(stored);
                } else {
                    out.files.put(name, data);
                }
            }
        }

        if (metadataJson != null) {
            parseMetadata(metadataJson, out);
        }
        String bundleKind = sourceName != null
                && sourceName.toLowerCase(Locale.ROOT).endsWith(".mpp")
                ? "Morphe" : "ReVanced";
        out.name = stripExt(sourceName == null ? "bundle" : sourceName);
        out.author = bundleKind + " bundle";

        if (embeddedPatchText != null) {
            out.patchText = embeddedPatchText;
            out.translatedSteps = LainPatch.parse(embeddedPatchText)
                    .steps.size();
            return out;
        }

        StringBuilder text = new StringBuilder();
        text.append("[NAME]\n").append(out.name).append("\n\n");
        text.append("[AUTHOR]\n").append(out.author).append("\n\n");
        text.append("# Imported ").append(bundleKind)
                .append(" bundle by LainPatch engine v")
                .append(DexOverlayBuilder.ENGINE_VERSION).append('\n');
        if (!out.compatiblePackages.isEmpty()) {
            text.append("# Compatible packages: ")
                    .append(String.join(", ", out.compatiblePackages))
                    .append('\n');
            if (guestPackage != null && !guestPackage.isEmpty()
                    && !out.compatiblePackages.contains(guestPackage)) {
                text.append("# WARNING: this bundle does not list ")
                        .append(guestPackage)
                        .append(" as compatible\n");
            }
        }
        if (!out.patches.isEmpty()) {
            text.append("# Declared patches (")
                    .append(out.patches.size()).append("):\n");
            for (String patch : out.patches) {
                text.append("#  - ").append(patch).append('\n');
            }
        }
        if (hasCompiledPatches) {
            out.unsupportedPatches = Math.max(1, out.patches.size());
            analyzeCompiled(compiledDexes, out, text, bundleKind);
            text.append("# UNSUPPORTED: compiled bytecode/resource ")
                    .append("patches in this bundle are Kotlin code ")
                    .append("against the ").append(bundleKind)
                    .append(" patcher API (fingerprints / instruction ")
                    .append("rewriting). LainPatch does not embed that ")
                    .append("patcher, so those patches are listed above ")
                    .append("but not executed. Declarative parts below ")
                    .append("do apply; recreate a patch as an ")
                    .append("engine-script universal / matchReplace ")
                    .append("rule to run it here.\n");
        }
        text.append('\n');

        for (String dex : extensionDexes) {
            text.append("[ADD_FILES]\nSOURCE:\n    ").append(dex)
                    .append("\nTARGET:\n    ").append(base(dex))
                    .append("\n[/ADD_FILES]\n\n");
            out.translatedSteps++;
        }
        for (String resource : resourceFiles) {
            text.append("[ADD_FILES]\nSOURCE:\n    ").append(resource)
                    .append("\nTARGET:\n    ").append(resource)
                    .append("\n[/ADD_FILES]\n\n");
            out.translatedSteps++;
        }
        if (out.translatedSteps == 0) {
            // A no-op marker step so the import is visible/editable
            // in the Patch screen instead of vanishing, with the
            // unsupported list above explaining why.
            text.append("[ADD_FILES]\nSOURCE:\n    lainbox-bundle.txt\n")
                    .append("TARGET:\n    assets/lainbox-bundle.txt\n")
                    .append("[/ADD_FILES]\n");
            out.files.put("lainbox-bundle.txt",
                    ("Imported " + bundleKind + " bundle " + out.name
                            + "\nDeclared patches: " + out.patches
                            + "\nCompiled patches unsupported; see "
                            + "patch.txt comments.\n")
                            .getBytes(StandardCharsets.UTF_8));
            out.translatedSteps = 1;
        }
        out.patchText = text.toString();
        return out;
    }


    /**
     * Inspect compiled patch dex string tables: fingerprint
     * strings, smali snippets and referenced classes are listed
     * per patch so the user sees exactly what the compiled patch
     * would look for. This is analysis, not execution: arbitrary
     * Kotlin patch code is never run or faked as translated.
     * Declarative parts (extensions/resources) already became
     * real steps; a patch whose name matches a LainPatch
     * universal gets that equivalent named.
     */
    private static void analyzeCompiled(List<byte[]> dexes,
                                        Converted out,
                                        StringBuilder text,
                                        String bundleKind) {
        List<String> strings = new ArrayList<>();
        for (byte[] dex : dexes) strings.addAll(dexStrings(dex));
        List<String> snippets = new ArrayList<>();
        for (String value : strings) {
            String v = value.trim();
            if (v.length() < 4 || v.length() > 300) continue;
            if (v.contains("invoke-") || v.contains("const/")
                    || v.contains("return-") || v.contains(".method")) {
                if (snippets.size() < 12) snippets.add(v);
                continue;
            }
            if (v.startsWith("L") && v.endsWith(";")) continue;
            if (v.startsWith("app.morphe") || v.startsWith("app.revanced")
                    || v.startsWith("kotlin") || v.startsWith("java/")
                    || v.contains("$") && !v.contains(" ")) continue;
            if (!out.fingerprintStrings.contains(v)
                    && out.fingerprintStrings.size() < 40) {
                out.fingerprintStrings.add(v);
            }
        }
        StringBuilder explain = new StringBuilder();
        text.append("# Compiled patch analysis: ")
                .append(dexes.size()).append(" dex file(s), ")
                .append(strings.size()).append(" strings, ")
                .append(out.fingerprintStrings.size())
                .append(" fingerprint-string hint(s)\n");
        List<String> names = out.patches.isEmpty()
                ? java.util.Collections.singletonList(
                        "(unnamed compiled patch)")
                : out.patches;
        for (String patch : names) {
            String universal = universalEquivalent(patch);
            text.append("#  - '").append(patch)
                    .append("': unsupported here - compiled ")
                    .append(bundleKind)
                    .append(" bytecode/resource patch (arbitrary")
                    .append(" Kotlin against the patcher API);")
                    .append(" not executed, not faked.");
            if (universal != null) {
                text.append(" Closest LainPatch equivalent: ")
                        .append("universal patch '").append(universal)
                        .append("' (Patch screen toggle, or ")
                        .append("enableUniversal(\"").append(universal)
                        .append("\") in Engine Editor).");
            }
            text.append('\n');
            if (explain.length() < 400) {
                if (explain.length() > 0) explain.append("; ");
                explain.append(patch).append(" unsupported")
                        .append(universal == null ? ""
                                : " (try universal " + universal + ")");
            }
        }
        if (!out.fingerprintStrings.isEmpty()) {
            text.append("# Fingerprint strings the compiled ")
                    .append("patch(es) search for:\n");
            for (String hint : out.fingerprintStrings) {
                text.append("#    \"")
                        .append(hint.replace("\n", " "))
                        .append("\"\n");
            }
        }
        for (String snippet : snippets) {
            text.append("# Smali snippet in compiled patch: ")
                    .append(snippet.replace("\n", " | "))
                    .append('\n');
        }
        out.explanation = explain.toString();
    }

    private static String universalEquivalent(String patch) {
        String n = patch.toLowerCase(Locale.ROOT);
        if (n.contains("ad")) return "remove_ads";
        if (n.contains("track") || n.contains("analytics")
                || n.contains("telemetry")) return "remove_tracking";
        if (n.contains("screenshot")) return "allow_screenshots";
        if (n.contains("license")) return "remove_license_check";
        if (n.contains("signature")) return "remove_signature_check";
        if (n.contains("root")) return "hide_root";
        if (n.contains("integrity") || n.contains("safetynet")) {
            return "remove_integrity_check";
        }
        if (n.contains("certificate") || n.contains("pinning")) {
            return "disable_cert_pinning";
        }
        if (n.contains("backup")) return "allow_backup";
        if (n.contains("debug")) return "debuggable";
        if (n.contains("vibrat")) return "block_vibration";
        if (n.contains("update")) return "block_update_prompts";
        return null;
    }

    /** String table of a dex file (header string_ids, MUTF-8). */
    static List<String> dexStrings(byte[] dex) {
        List<String> out = new ArrayList<>();
        if (dex == null || dex.length < 0x70
                || dex[0] != 'd' || dex[1] != 'e' || dex[2] != 'x') {
            return out;
        }
        int count = le32(dex, 0x38);
        int offset = le32(dex, 0x3c);
        if (count < 0 || count > 200000 || offset < 0) return out;
        for (int i = 0; i < count; i++) {
            int pos = offset + i * 4;
            if (pos + 4 > dex.length) break;
            int dataOff = le32(dex, pos);
            if (dataOff < 0 || dataOff >= dex.length) continue;
            int[] cursor = {dataOff};
            readUleb128(dex, cursor); // utf16 length
            StringBuilder value = new StringBuilder();
            while (cursor[0] < dex.length) {
                int b = dex[cursor[0]++] & 0xff;
                if (b == 0) break;
                if (b < 0x80) {
                    value.append((char) b);
                } else if ((b & 0xe0) == 0xc0
                        && cursor[0] < dex.length) {
                    int b2 = dex[cursor[0]++] & 0xff;
                    value.append((char) (((b & 0x1f) << 6)
                            | (b2 & 0x3f)));
                } else if ((b & 0xf0) == 0xe0
                        && cursor[0] + 1 < dex.length) {
                    int b2 = dex[cursor[0]++] & 0xff;
                    int b3 = dex[cursor[0]++] & 0xff;
                    value.append((char) (((b & 0x0f) << 12)
                            | ((b2 & 0x3f) << 6) | (b3 & 0x3f)));
                } else {
                    break;
                }
                if (value.length() > 2000) break;
            }
            if (value.length() > 0) out.add(value.toString());
        }
        return out;
    }

    private static int le32(byte[] data, int offset) {
        if (offset + 4 > data.length) return -1;
        return (data[offset] & 0xff)
                | ((data[offset + 1] & 0xff) << 8)
                | ((data[offset + 2] & 0xff) << 16)
                | ((data[offset + 3] & 0xff) << 24);
    }

    private static void readUleb128(byte[] data, int[] cursor) {
        while (cursor[0] < data.length) {
            int b = data[cursor[0]++] & 0xff;
            if ((b & 0x80) == 0) break;
        }
    }

    private static String stripExt(String name) {
        String base = base(name);
        int dot = base.lastIndexOf('.');
        return dot > 0 ? base.substring(0, dot) : base;
    }

    private static byte[] readAll(ZipInputStream zip) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = zip.read(buffer)) != -1) {
            out.write(buffer, 0, read);
            if (out.size() > 64L * 1024 * 1024) {
                throw new IOException("Bundle entry too large");
            }
        }
        return out.toByteArray();
    }

    // ---- Metadata (tiny tolerant JSON field extraction) ----------
    // patches.json shape (ReVanced/Morphe): array of objects with
    // name, description, use, compatiblePackages[{name, versions}]
    // or compatiblePackages as strings; patches-list.json wraps it
    // as {patches: [...]} / {version, patches:[...]}. We only need
    // names + compatible package names, so extract those fields
    // without a JSON dependency (unit tests run on plain JVM).

    private static void parseMetadata(String json, Converted out) {
        // Patch names: "name": "..." but compatiblePackages entries
        // also use "name" for the package. Split roughly by patch
        // objects: names that look like packages go to compatible.
        Matcher names = Pattern.compile(
                "\"name\"\\s*:\\s*\"([^\"]+)\"").matcher(json);
        while (names.find()) {
            String value = unescape(names.group(1)).trim();
            if (value.isEmpty()) continue;
            if (looksLikePackage(value)) {
                if (!out.compatiblePackages.contains(value)) {
                    out.compatiblePackages.add(value);
                }
            } else if (!out.patches.contains(value)) {
                out.patches.add(value);
            }
        }
        Matcher compat = Pattern.compile(
                "\"compatiblePackages\"\\s*:\\s*\\[([^\\]]*)\\]")
                .matcher(json);
        while (compat.find()) {
            Matcher strings = Pattern.compile("\"([^\"]+)\"")
                    .matcher(compat.group(1));
            while (strings.find()) {
                String value = unescape(strings.group(1)).trim();
                if (looksLikePackage(value)
                        && !out.compatiblePackages.contains(value)) {
                    out.compatiblePackages.add(value);
                }
            }
        }
        // A patch named like a package would be misfiled above;
        // acceptable for a listing, and compatible list is the
        // safety-relevant one.
    }

    private static boolean looksLikePackage(String value) {
        return value.matches("[a-z][a-z0-9_]*(\\.[a-z0-9_]+){2,}");
    }

    private static String unescape(String value) {
        return value.replace("\\\"", "\"").replace("\\\\", "\\")
                .replace("\\/", "/").replace("\\n", " ");
    }
}
