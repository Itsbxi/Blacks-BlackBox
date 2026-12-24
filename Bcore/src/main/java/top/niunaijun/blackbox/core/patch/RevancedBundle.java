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

    // Large multi-app bundles (e.g. 607 patches / 100+ apps) carry
    // tens of thousands of .class/resource entries. Import streams
    // the zip and keeps only metadata, an embedded patch.txt, and
    // a bounded declarative fallback (extensions + res/assets);
    // compiled classes and everything else are counted and
    // discarded, never extracted. The original bundle file is
    // stored as-is by PatchStore and is what the embedded Morphe
    // Patcher actually runs, so nothing needed is lost by not
    // unpacking it here. Zip-bomb guards stay: entry count and
    // total uncompressed bytes scanned are both capped.
    private static final int MAX_ENTRIES = 65536;
    private static final long MAX_SCANNED_BYTES = 256L * 1024 * 1024;
    private static final long MAX_METADATA_BYTES = 16L * 1024 * 1024;
    private static final long MAX_ANALYSIS_DEX_BYTES = 12L * 1024 * 1024;
    private static final int MAX_DECLARATIVE_FILES = 128;
    private static final long MAX_DECLARATIVE_BYTES = 16L * 1024 * 1024;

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
        /** Entries streamed past, kept only in original bundle. */
        public int skippedEntries;
        /** Declarative fallback dropped (large multi-app bundle). */
        public boolean declarativeSkipped;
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
        try (ZipInputStream zip = new ZipInputStream(
                new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            int count = 0;
            while ((entry = zip.getNextEntry()) != null) {
                if (++count > MAX_ENTRIES) break;
                if (!entry.isDirectory() && isMetadataName(
                        base(entry.getName().replace('\\', '/'))
                                .toLowerCase(Locale.ROOT))) {
                    return true;
                }
            }
        } catch (IOException ignored) {
        }
        return false;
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
        List<String> metadataJsons = new ArrayList<>();
        String embeddedPatchText = null;
        List<String> extensionDexes = new ArrayList<>();
        List<String> resourceFiles = new ArrayList<>();
        boolean hasCompiledPatches = false;
        List<byte[]> compiledDexes = new ArrayList<>();
        long[] scanned = {0};
        long analysisDexBytes = 0;
        long declarativeBytes = 0;
        int declarativeFiles = 0;
        int skippedEntries = 0;
        boolean declarativeOverflow = false;
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new ByteArrayInputStream(bytes))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                if (++count > MAX_ENTRIES) {
                    throw new IOException("Bundle has too many files ("
                            + count + " entries, limit " + MAX_ENTRIES
                            + ")");
                }
                String name = entry.getName().replace('\\', '/');
                String lower = name.toLowerCase(Locale.ROOT);
                String base = base(lower);
                if (isMetadataName(base)) {
                    byte[] data = readCapped(zip, MAX_METADATA_BYTES,
                            scanned);
                    if (data == null) {
                        skippedEntries++;
                        continue;
                    }
                    String json = new String(data,
                            StandardCharsets.UTF_8);
                    if (metadataJson == null
                            || base.contains("list")
                            || base.equals("patches.json")) {
                        metadataJson = json;
                    }
                    metadataJsons.add(json);
                    out.files.put(name, data);
                } else if (base.equals("patch.txt")) {
                    byte[] data = readCapped(zip, 1024 * 1024, scanned);
                    if (data != null) {
                        embeddedPatchText =
                                PatchStore.decodeTextImport(
                                        data, "patch.txt");
                    } else {
                        skippedEntries++;
                    }
                } else if (base.endsWith(".class")) {
                    // Compiled patch class: runs from the original
                    // bundle via Morphe; never extracted.
                    hasCompiledPatches = true;
                    skippedEntries++;
                    discard(zip, scanned);
                } else if (base.matches("classes\\d*\\.dex")) {
                    hasCompiledPatches = true;
                    if (analysisDexBytes < MAX_ANALYSIS_DEX_BYTES) {
                        byte[] data = readCapped(zip,
                                MAX_ANALYSIS_DEX_BYTES
                                        - analysisDexBytes, scanned);
                        if (data != null) {
                            compiledDexes.add(data);
                            analysisDexBytes += data.length;
                        } else {
                            skippedEntries++;
                        }
                    } else {
                        skippedEntries++;
                        discard(zip, scanned);
                    }
                } else if (base.endsWith(".rve")
                        || base.endsWith(".dex")) {
                    // Extension dex (declarative fallback only).
                    if (declarativeOverflow
                            || declarativeFiles
                                    >= MAX_DECLARATIVE_FILES) {
                        declarativeOverflow = true;
                        skippedEntries++;
                        discard(zip, scanned);
                        continue;
                    }
                    byte[] data = readCapped(zip,
                            MAX_DECLARATIVE_BYTES - declarativeBytes,
                            scanned);
                    if (data == null) {
                        declarativeOverflow = true;
                        skippedEntries++;
                        continue;
                    }
                    String stored = "extensions/" + base(name);
                    if (!stored.endsWith(".dex")) stored += ".dex";
                    out.files.put(stored, data);
                    extensionDexes.add(stored);
                    declarativeFiles++;
                    declarativeBytes += data.length;
                } else if (lower.startsWith("res/")
                        || lower.startsWith("assets/")
                        || lower.contains("/res/")
                        || lower.contains("/assets/")) {
                    if (declarativeOverflow
                            || declarativeFiles
                                    >= MAX_DECLARATIVE_FILES) {
                        declarativeOverflow = true;
                        skippedEntries++;
                        discard(zip, scanned);
                        continue;
                    }
                    byte[] data = readCapped(zip,
                            MAX_DECLARATIVE_BYTES - declarativeBytes,
                            scanned);
                    if (data == null) {
                        declarativeOverflow = true;
                        skippedEntries++;
                        continue;
                    }
                    String target = lower.contains("/res/")
                            ? name.substring(lower.indexOf("/res/") + 1)
                            : lower.contains("/assets/")
                                    ? name.substring(
                                            lower.indexOf("/assets/")
                                                    + 1)
                                    : name;
                    out.files.put(target, data);
                    resourceFiles.add(target);
                    declarativeFiles++;
                    declarativeBytes += data.length;
                } else {
                    // Unknown entry: original bundle keeps it.
                    skippedEntries++;
                    discard(zip, scanned);
                }
                if (scanned[0] > MAX_SCANNED_BYTES) {
                    throw new IOException("Bundle too large unpacked ("
                            + (scanned[0] / (1024 * 1024))
                            + " MB scanned, limit "
                            + (MAX_SCANNED_BYTES / (1024 * 1024))
                            + " MB)");
                }
            }
        }
        if (declarativeOverflow) {
            // A partial declarative fallback from a huge multi-app
            // bundle would inject other apps' extensions/resources
            // into this guest if Morphe failed. Drop it whole; the
            // compiled patches run from the original bundle.
            for (String dex : extensionDexes) out.files.remove(dex);
            for (String res : resourceFiles) out.files.remove(res);
            extensionDexes.clear();
            resourceFiles.clear();
        }
        out.skippedEntries = skippedEntries;
        out.declarativeSkipped = declarativeOverflow;

        for (String json : metadataJsons) {
            parseMetadata(json, out);
        }
        if (out.patches.isEmpty() && hasCompiledPatches) {
            // Many .mpp bundles carry no patches-list.json inside
            // (it lives in the source repo); derive display names
            // from compiled patch class names in the dex.
            out.patches.addAll(patchNamesFromDex(compiledDexes));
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
        if (out.skippedEntries > 0) {
            text.append("# ").append(out.skippedEntries)
                    .append(" bundle entr(ies) not extracted; ")
                    .append("compiled patches run from the stored ")
                    .append("original bundle file.\n");
        }
        if (out.declarativeSkipped) {
            text.append("# Declarative extension/resource fallback ")
                    .append("skipped: large multi-app bundle, ")
                    .append("injecting every app's files into this ")
                    .append("guest would be wrong.\n");
        }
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
            out.unsupportedPatches = 0;
            analyzeCompiled(compiledDexes, out, text, bundleKind);
            text.append("# Compiled bytecode/resource ")
                    .append("patches in this bundle are Kotlin code ")
                    .append("for ").append(bundleKind)
                    .append(" bundles (fingerprints / instruction ")
                    .append("rewriting) at overlay build. ")
                    .append("Selected patches are listed above; ")
                    .append("empty selection = bundle defaults. Declarative parts below ")
                    .append("are the fallback if the engine cannot run; ")
                    .append("failures are logged in the overlay log, ")
                    .append("never faked as success.\n");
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
                            + "\nCompiled patches run via embedded Morphe Patcher; see "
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
                        "(compiled patch; name not in bundle metadata — open Patch screen after import for Morphe loader names)")
                : out.patches;
        for (String patch : names) {
            String universal = universalEquivalent(patch);
            text.append("#  - '").append(patch)
                    .append("': runs via embedded Morphe Patcher - compiled ")
                    .append(bundleKind)
                    .append(" bytecode/resource patch (arbitrary")
                    .append(" Kotlin against the patcher API);")
                    .append(" executed at overlay build.");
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
                explain.append(patch).append(" via Morphe Patcher")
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

    /**
     * Read one entry keeping at most {@code cap} bytes; returns
     * null (entry fully discarded) when it is larger. Every byte
     * read counts toward the scanned total for the zip-bomb cap.
     */
    private static byte[] readCapped(ZipInputStream zip, long cap,
                                     long[] scanned)
            throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        boolean over = cap <= 0;
        int read;
        while ((read = zip.read(buffer)) != -1) {
            scanned[0] += read;
            if (scanned[0] > MAX_SCANNED_BYTES) {
                throw new IOException("Bundle too large unpacked");
            }
            if (!over) {
                if (out.size() + read > cap) {
                    over = true;
                    out = null;
                } else {
                    out.write(buffer, 0, read);
                }
            }
        }
        return over ? null : out.toByteArray();
    }

    /** Stream past one entry without keeping it. */
    private static void discard(ZipInputStream zip, long[] scanned)
            throws IOException {
        byte[] buffer = new byte[8192];
        int read;
        while ((read = zip.read(buffer)) != -1) {
            scanned[0] += read;
            if (scanned[0] > MAX_SCANNED_BYTES) {
                throw new IOException("Bundle too large unpacked");
            }
        }
    }

    // ---- Metadata (tolerant JSON extraction) --------------------
    // Shapes seen in the wild:
    //  patches.json:      [{name, description, use,
    //                       compatiblePackages:[{name: pkg, versions}]}]
    //  patches-list.json: {version, patches:[{name, description,
    //                       default, category, compatiblePackages:
    //                       [{packageName, name: "YouTube", targets}],
    //                       options:[{key, title}]}]}
    //  patches-bundle.json: {version, download_url, ...} (no names)
    // A tiny JSON parser walks the real structure so compatible
    // app names / option titles are never mistaken for patches.

    private static boolean isMetadataName(String base) {
        return base.equals("patches.json")
                || base.equals("patches-list.json")
                || base.equals("patches-bundle.json")
                || base.equals("patch-list.json")
                || base.equals("patches_list.json")
                || base.equals("bundle.json")
                || base.equals("metadata.json");
    }

    private static void parseMetadata(String json, Converted out) {
        Object root;
        try {
            root = new JsonParser(json).parseValue();
        } catch (Throwable t) {
            return;
        }
        List<Object> patchObjects = new ArrayList<>();
        collectPatchObjects(root, patchObjects);
        for (Object item : patchObjects) {
            if (!(item instanceof Map)) continue;
            Map<?, ?> patch = (Map<?, ?>) item;
            Object name = patch.get("name");
            if (name == null) name = patch.get("patchName");
            if (name == null) name = patch.get("title");
            if (name instanceof String) {
                String value = ((String) name).trim();
                if (!value.isEmpty() && !looksLikePackage(value)
                        && !out.patches.contains(value)) {
                    out.patches.add(value);
                }
            }
            Object compat = patch.get("compatiblePackages");
            if (compat == null) compat = patch.get("compatibility");
            collectCompatible(compat, out);
        }
        // Root-level compatible list (some bundle metadata).
        if (root instanceof Map) {
            collectCompatible(
                    ((Map<?, ?>) root).get("compatiblePackages"), out);
        }
    }

    private static void collectPatchObjects(Object node,
                                            List<Object> out) {
        if (node instanceof List) {
            for (Object item : (List<?>) node) {
                if (item instanceof Map) {
                    Map<?, ?> map = (Map<?, ?>) item;
                    if (map.containsKey("name")
                            || map.containsKey("patchName")
                            || map.containsKey("compatiblePackages")
                            || map.containsKey("compatibility")) {
                        out.add(item);
                    } else {
                        collectPatchObjects(item, out);
                    }
                }
            }
        } else if (node instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) node;
            Object patches = map.get("patches");
            if (patches != null) {
                collectPatchObjects(patches, out);
            } else if (map.containsKey("name")
                    && (map.containsKey("description")
                    || map.containsKey("compatiblePackages")
                    || map.containsKey("compatibility")
                    || map.containsKey("default")
                    || map.containsKey("use"))) {
                out.add(node);
            }
        }
    }

    private static void collectCompatible(Object compat,
                                          Converted out) {
        if (compat instanceof List) {
            for (Object item : (List<?>) compat) {
                collectCompatible(item, out);
            }
        } else if (compat instanceof Map) {
            Map<?, ?> map = (Map<?, ?>) compat;
            Object pkg = map.get("packageName");
            if (pkg == null) pkg = map.get("package");
            if (pkg == null) {
                Object name = map.get("name");
                if (name instanceof String
                        && looksLikePackage((String) name)) {
                    pkg = name;
                }
            }
            if (pkg instanceof String) {
                String value = ((String) pkg).trim();
                if (looksLikePackage(value)
                        && !out.compatiblePackages.contains(value)) {
                    out.compatiblePackages.add(value);
                }
            }
        } else if (compat instanceof String) {
            String value = ((String) compat).trim();
            if (looksLikePackage(value)
                    && !out.compatiblePackages.contains(value)) {
                out.compatiblePackages.add(value);
            }
        }
    }

    private static boolean looksLikePackage(String value) {
        return value != null && value.matches(
                "[a-z][a-z0-9_]*(\\.[a-z0-9_]+){2,}");
    }

    /**
     * Display names from compiled patch classes, e.g.
     * Lapp/.../HideAdsPatch; -> "Hide ads". Selection matching in
     * the runner is normalized, and the Patch screen replaces
     * these with the Morphe loader's real names when available.
     */
    static List<String> patchNamesFromDex(List<byte[]> dexes) {
        List<String> names = new ArrayList<>();
        for (byte[] dex : dexes) {
            for (String value : dexStrings(dex)) {
                if (!value.startsWith("L") || !value.endsWith(";")
                        || value.contains("$")) {
                    continue;
                }
                String simple = value.substring(
                        value.lastIndexOf('/') + 1,
                        value.length() - 1);
                if (!simple.endsWith("Patch")
                        || simple.length() <= "Patch".length()) {
                    continue;
                }
                String lower = simple.toLowerCase(Locale.ROOT);
                if (lower.contains("abstract")
                        || lower.contains("base")
                        || lower.contains("shared")
                        || lower.contains("library")
                        || lower.contains("util")
                        || lower.contains("fingerprint")
                        || lower.equals("patch")
                        || lower.equals("bytecodepatch")
                        || lower.equals("resourcepatch")
                        || lower.equals("rawresourcepatch")) {
                    continue;
                }
                String display = humanize(simple.substring(0,
                        simple.length() - "Patch".length()));
                if (!display.isEmpty() && !names.contains(display)) {
                    names.add(display);
                }
                if (names.size() >= 200) return names;
            }
        }
        java.util.Collections.sort(names);
        return names;
    }

    private static String humanize(String camel) {
        String spaced = camel
                .replaceAll("(?<=[a-z0-9])(?=[A-Z])", " ")
                .replaceAll("(?<=[A-Z])(?=[A-Z][a-z])", " ")
                .replace('_', ' ').trim();
        if (spaced.isEmpty()) return "";
        // Sentence case, keeping acronyms (e.g. "Hide ADS" -> ads
        // only when the whole word is not a known acronym length).
        String[] words = spaced.split(" ");
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < words.length; i++) {
            String word = words[i];
            if (i == 0) {
                out.append(Character.toUpperCase(word.charAt(0)));
                if (word.length() > 1) {
                    out.append(word.substring(1));
                }
            } else if (word.length() <= 3
                    && word.equals(word.toUpperCase(Locale.ROOT))) {
                out.append(' ').append(word);
            } else {
                out.append(' ')
                        .append(Character.toLowerCase(word.charAt(0)));
                if (word.length() > 1) {
                    out.append(word.substring(1));
                }
            }
        }
        return out.toString();
    }

    /** Minimal JSON parser: Map/List/String/Boolean/Double/null. */
    private static final class JsonParser {
        private final String text;
        private int pos;

        JsonParser(String text) {
            this.text = text == null ? "" : text;
        }

        Object parseValue() {
            skipWs();
            Object value = readValue();
            return value;
        }

        private void skipWs() {
            while (pos < text.length()
                    && Character.isWhitespace(text.charAt(pos))) {
                pos++;
            }
        }

        private Object readValue() {
            skipWs();
            if (pos >= text.length()) return null;
            char c = text.charAt(pos);
            if (c == '{') return readObject();
            if (c == '[') return readArray();
            if (c == '"') return readString();
            if (text.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (text.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (text.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            int start = pos;
            while (pos < text.length()
                    && "-+0123456789.eE".indexOf(text.charAt(pos)) >= 0) {
                pos++;
            }
            try {
                return Double.parseDouble(text.substring(start, pos));
            } catch (NumberFormatException e) {
                return null;
            }
        }

        private Map<String, Object> readObject() {
            Map<String, Object> map = new LinkedHashMap<>();
            pos++; // {
            skipWs();
            if (pos < text.length() && text.charAt(pos) == '}') {
                pos++;
                return map;
            }
            while (pos < text.length()) {
                skipWs();
                String key = readString();
                skipWs();
                if (pos < text.length() && text.charAt(pos) == ':') {
                    pos++;
                }
                map.put(key, readValue());
                skipWs();
                if (pos < text.length() && text.charAt(pos) == ',') {
                    pos++;
                } else {
                    if (pos < text.length()
                            && text.charAt(pos) == '}') pos++;
                    break;
                }
            }
            return map;
        }

        private List<Object> readArray() {
            List<Object> list = new ArrayList<>();
            pos++; // [
            skipWs();
            if (pos < text.length() && text.charAt(pos) == ']') {
                pos++;
                return list;
            }
            while (pos < text.length()) {
                list.add(readValue());
                skipWs();
                if (pos < text.length() && text.charAt(pos) == ',') {
                    pos++;
                } else {
                    if (pos < text.length()
                            && text.charAt(pos) == ']') pos++;
                    break;
                }
            }
            return list;
        }

        private String readString() {
            if (pos >= text.length() || text.charAt(pos) != '"') {
                return "";
            }
            pos++;
            StringBuilder out = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') break;
                if (c == '\\' && pos < text.length()) {
                    char esc = text.charAt(pos++);
                    switch (esc) {
                        case 'n': out.append('\n'); break;
                        case 't': out.append('\t'); break;
                        case 'r': out.append('\r'); break;
                        case 'b': out.append('\b'); break;
                        case 'f': out.append('\f'); break;
                        case 'u':
                            if (pos + 4 <= text.length()) {
                                try {
                                    out.append((char) Integer.parseInt(
                                            text.substring(pos, pos + 4),
                                            16));
                                } catch (NumberFormatException ignored) {
                                }
                                pos += 4;
                            }
                            break;
                        default: out.append(esc); break;
                    }
                } else {
                    out.append(c);
                }
            }
            return out.toString();
        }
    }
}
