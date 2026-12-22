package top.niunaijun.blackbox.core.patch;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Needs detection for imported patch files.
 *
 * When a patch file is added, the engine analyzes its steps, rules
 * and pack files and works out everything the patch needs to work:
 * smali overlay targets in the guest, added smali/files, manifest
 * edits, dex, assets, native libs, launcher activities, resources,
 * runtime hooks. Each need says where it is supplied from (the pack
 * itself, the guest app, or the engine) so the Patch UI preview and
 * the apply log can show detected / supplied / missing / unsupported
 * before anything runs, instead of a step silently doing nothing.
 *
 * Pure Java (no Android types) so it is unit-testable; callers pass
 * the pack file list and, when known, the guest class/entry sets.
 */
public final class PatchNeeds {

    public enum Kind {
        SMALI_OVERLAY, ADDED_SMALI, ADDED_FILE, MANIFEST, DEX, ASSET,
        NATIVE_LIB, LAUNCHER_ACTIVITIES, RESOURCES, RUNTIME_HOOK,
        EXECUTE_DEX, REMOVE_FILES, MERGE, SCRIPT_CONTROL, UNSUPPORTED
    }

    public enum Status {
        /** Supplied by the pack or the engine; ready to apply. */
        SUPPLIED,
        /** Needs something in the guest app; checked at build time. */
        GUEST_CHECK,
        /** A file the patch references is not in the pack. */
        MISSING,
        /** The engine cannot do this part (e.g. resources.arsc). */
        UNSUPPORTED
    }

    public static final class Need {
        public final Kind kind;
        public final String description;
        public Status status;
        /** How the need is met, or why it cannot be. */
        public String detail = "";
        /** Exact guest class that must exist, or null. */
        public String guestClass;
        /** Guest APK entry that must exist, or null. */
        public String guestEntry;
        /** Guest APK entry glob that must match, or null. */
        public String guestEntryPattern;
        /** Pack file that supplies this need, or null. */
        public String packFile;
        /** Step this need came from (null for rule-only needs). */
        public LainPatch.Step step;
        /**
         * Add-file option when this need is missing: "source" (the
         * pack lacks a file a step references; the picked file is
         * stored under that exact source name) or "target" (the
         * guest lacks the target file/class; the picked file is
         * added to the pack and an ADD_FILES step supplies it).
         * Null when adding a file cannot help.
         */
        public String addFileKind;
        /** Pack-relative path the picked file is stored under. */
        public String addFilePackPath;
        /** Guest target path an added file supplies (target kind). */
        public String addFileTarget;

        /** Preview marker line the Patch UI turns into a button. */
        public String addFileLine() {
            if (status != Status.MISSING || addFileKind == null
                    || addFilePackPath == null
                    || addFilePackPath.isEmpty()) {
                return null;
            }
            String display = "target".equals(addFileKind)
                    && addFileTarget != null
                    && !addFileTarget.isEmpty()
                    ? addFileTarget : addFilePackPath;
            return "\u2795 Add missing file: " + clean(display)
                    + "\t" + addFileKind
                    + "\t" + clean(addFilePackPath)
                    + "\t" + clean(addFileTarget == null
                            ? "" : addFileTarget);
        }

        private static String clean(String value) {
            return value.replace('\t', ' ').replace('\n', ' ')
                    .replace('\r', ' ').trim();
        }

        Need(Kind kind, String description, Status status) {
            this.kind = kind;
            this.description = description;
            this.status = status;
        }

        public String icon() {
            switch (status) {
                case SUPPLIED:
                    return "✓";
                case GUEST_CHECK:
                    return "•";
                case MISSING:
                    return "✗";
                default:
                    return "⚠";
            }
        }

        public String line() {
            return icon() + " need " + kind.name().toLowerCase(Locale.ROOT)
                    + ": " + description
                    + (detail.isEmpty() ? "" : " — " + detail);
        }
    }

    private PatchNeeds() {
    }

    /**
     * Analyze a parsed patch plus the relative paths of the extra
     * files in its pack (under files/). Guest-dependent needs are
     * marked GUEST_CHECK; {@link #checkGuest} resolves them when the
     * guest class/entry sets are known.
     */
    public static List<Need> analyze(LainPatch patch,
                                     Collection<String> packFiles) {
        List<Need> needs = new ArrayList<>();
        if (patch == null) return needs;
        Set<String> pack = new LinkedHashSet<>();
        if (packFiles != null) {
            for (String file : packFiles) {
                if (file != null) pack.add(file.replace('\\', '/'));
            }
        }
        // Classes the pack itself adds (added smali / merge), so a
        // manifest need naming a new activity can be matched to its
        // supplier instead of looking missing.
        Set<String> addedClasses = new LinkedHashSet<>();
        for (String file : pack) {
            String className = classNameFromSmaliPath(file);
            if (className != null) addedClasses.add(className);
        }

        // Targets an ADD_FILES step in this same patch supplies, so
        // a MATCH_REPLACE on a file the guest lacks is supplied by
        // the pack instead of looking missing.
        Set<String> addedTargets = new LinkedHashSet<>();
        for (LainPatch.Step step : patch.steps) {
            if ("ADD_FILES".equals(step.type)) {
                String dest = firstLine(step.target);
                if (dest.isEmpty()) dest = firstLine(step.source);
                if (!dest.isEmpty()) {
                    addedTargets.add(dest.replace('\\', '/'));
                }
            }
        }
        for (LainPatch.Step step : patch.steps) {
            analyzeStep(step, pack, addedClasses, addedTargets,
                    needs);
        }
        for (LainPatch.Rule rule : patch.rules) {
            analyzeRule(rule, pack, needs);
        }
        for (String unsupported : patch.unsupported) {
            Need need = new Need(Kind.UNSUPPORTED, unsupported,
                    Status.UNSUPPORTED);
            need.detail = unsupportedDetail(unsupported);
            needs.add(need);
        }
        for (String error : patch.errors) {
            Need need = new Need(Kind.UNSUPPORTED, error, Status.MISSING);
            need.detail = "parse error; this rule cannot apply";
            needs.add(need);
        }
        return needs;
    }

    private static void analyzeStep(LainPatch.Step step, Set<String> pack,
                                    Set<String> addedClasses,
                                    Set<String> addedTargets,
                                    List<Need> needs) {
        String target = firstLine(step.target);
        String source = firstLine(step.source);
        switch (step.type) {
            case "MATCH_REPLACE":
                analyzeMatchReplace(step, target, addedClasses, addedTargets, needs);
                break;
            case "ADD_FILES": {
                String found = findPackFile(pack, source);
                if (found == null
                        && DexOverlayBuilder.isBareExtension(source)) {
                    // Template placeholder (".smali"): resolve to
                    // the pack's unique file with that extension.
                    String resolved = null;
                    boolean ambiguous = false;
                    for (String file : pack) {
                        if (file.toLowerCase(Locale.ROOT).endsWith(
                                source.toLowerCase(Locale.ROOT))) {
                            if (resolved != null) ambiguous = true;
                            resolved = file;
                        }
                    }
                    if (ambiguous) resolved = null;
                    found = resolved;
                    if (found != null) {
                        String dir = target.contains("/")
                                ? target.substring(0,
                                        target.lastIndexOf('/') + 1)
                                : "";
                        Need need = addFileNeed(step, found,
                                dir + found);
                        need.packFile = found;
                        need.detail = "source '" + source
                                + "' resolved to pack file " + found
                                + "; " + need.detail;
                        needs.add(need);
                        break;
                    }
                }
                Need need = addFileNeed(step, source, target);
                if (found == null && !source.isEmpty()) {
                    need.status = Status.MISSING;
                    need.detail = "source file '" + source
                            + "' is not in the patch pack; tap"
                            + " Add file in the Patch screen to"
                            + " pick it and store it as '" + source
                            + "'";
                    need.addFileKind = "source";
                    need.addFilePackPath = source;
                    need.addFileTarget = target;
                } else {
                    need.packFile = found;
                    if (need.detail.isEmpty()) {
                        need.detail = "supplied by pack file " + found;
                    }
                }
                needs.add(need);
                break;
            }
            case "REMOVE_FILES": {
                boolean smali = target.replace('\\', '/').contains("smali");
                Need need = new Need(Kind.REMOVE_FILES,
                        "remove " + target,
                        smali ? Status.UNSUPPORTED : Status.GUEST_CHECK);
                need.step = step;
                need.guestEntry = smali ? null : target;
                need.detail = smali
                        ? "smali classes cannot be shadow-removed; skipped"
                        : "engine empty-shadows the guest entry (best effort)";
                needs.add(need);
                break;
            }
            case "MERGE": {
                String found = findPackFile(pack, source);
                boolean zip = source.toLowerCase(Locale.ROOT)
                        .endsWith(".zip");
                Need need = new Need(Kind.MERGE, "merge pack " + source,
                        found == null ? Status.MISSING
                                : zip ? Status.SUPPLIED
                                : Status.UNSUPPORTED);
                need.step = step;
                need.packFile = found;
                if (found == null && !source.isEmpty()) {
                    need.addFileKind = "source";
                    need.addFilePackPath = source;
                    need.addFileTarget = target;
                }
                need.detail = found == null
                        ? "merge file '" + source + "' is not in the pack;"
                                + " tap Add file in the Patch screen"
                                + " to pick it"
                        : zip ? "engine routes each entry by type "
                                + "(smali/dex/lib/asset) automatically"
                        : "only zip merge packs are supported";
                needs.add(need);
                break;
            }
            case "LAUNCHER_ACTIVITIES":
            case "ACTIVITIES": {
                Need need = new Need(Kind.LAUNCHER_ACTIVITIES,
                        "edit launcher/activity classes ("
                                + step.type + ")", Status.GUEST_CHECK);
                need.step = step;
                need.detail = "engine disassembles the guest and applies "
                        + "to Activity subclasses; checked at build";
                needs.add(need);
                break;
            }
            case "MATCH_ASSIGN":
            case "MATCH_GOTO":
            case "GOTO":
            case "DUMMY": {
                Need need = new Need(Kind.SCRIPT_CONTROL,
                        step.type.toLowerCase(Locale.ROOT)
                                + (step.name.isEmpty() ? ""
                                        : " " + step.name),
                        Status.SUPPLIED);
                need.step = step;
                need.detail = "script variables/branching supplied "
                        + "by the engine";
                needs.add(need);
                break;
            }
            default:
                break;
        }
    }

    private static void analyzeMatchReplace(LainPatch.Step step,
                                            String target,
                                            Set<String> addedClasses,
                                            Set<String> addedTargets,
                                            List<Need> needs) {
        if (target.isEmpty()) {
            // Parser normally defaults this; treat a synthetic
            // empty target the same way instead of unsupported.
            target = LainPatch.DEFAULT_SMALI_TARGET;
            step.target = target;
            step.targetDefaulted = true;
        }
        String path = target.replace('\\', '/');
        if (path.contains("AndroidManifest")) {
            Need need = new Need(Kind.MANIFEST,
                    "edit AndroidManifest.xml", Status.GUEST_CHECK);
            need.step = step;
            need.guestEntry = "AndroidManifest.xml";
            need.detail = "engine decodes the binary manifest, applies "
                    + "the edit and merges activity/launcher/meta-data "
                    + "changes into the virtual package manager";
            needs.add(need);
            // Activities the replacement registers must exist: in the
            // guest, or supplied by added smali/dex in this pack.
            for (String activity : manifestActivityNames(step.replace)) {
                Need activityNeed = new Need(Kind.MANIFEST,
                        "activity class " + activity,
                        addedClasses.contains(activity)
                                ? Status.SUPPLIED : Status.GUEST_CHECK);
                activityNeed.step = step;
                activityNeed.guestClass = addedClasses.contains(activity)
                        ? null : activity;
                activityNeed.detail = addedClasses.contains(activity)
                        ? "supplied by added smali in the pack"
                        : "must exist in the guest or be added by this "
                                + "patch, or launching it will fail";
                if (!addedClasses.contains(activity)) {
                    String smaliTarget = "smali/"
                            + activity.replace('.', '/') + ".smali";
                    activityNeed.addFileKind = "target";
                    activityNeed.addFilePackPath = baseName(smaliTarget);
                    activityNeed.addFileTarget = smaliTarget;
                }
                needs.add(activityNeed);
            }
            addResourceReferenceNeeds(step, step.replace, needs);
            return;
        }
        if (ResourcePatch.isValuesTarget(path)) {
            Need need = new Need(Kind.RESOURCES,
                    "edit values " + target, Status.GUEST_CHECK);
            need.step = step;
            need.detail = "engine decodes simple values (string/"
                    + "color/dimen/bool/integer/fraction) from the"
                    + " guest resources.arsc, applies the edit and"
                    + " redefines changed entries in a generated"
                    + " overlay arsc; styles/arrays/plurals are"
                    + " reported and left untouched";
            needs.add(need);
            return;
        }
        if (ResourcePatch.isCompiledXmlTarget(path)) {
            boolean suppliedByPack = !path.contains("*")
                    && addedTargets.contains(path);
            Need need = new Need(Kind.RESOURCES,
                    "edit compiled resource " + target
                            + (step.regex ? " (regex)" : ""),
                    suppliedByPack ? Status.SUPPLIED
                            : Status.GUEST_CHECK);
            need.step = step;
            if (path.contains("*")) {
                need.guestEntryPattern = path;
            } else if (!suppliedByPack) {
                need.guestEntry = path;
                need.addFileKind = "target";
                need.addFilePackPath = baseName(path);
                need.addFileTarget = path;
            }
            need.detail = "engine decodes the binary XML, applies"
                    + " the edit, re-encodes it and redefines the"
                    + " entry in a generated overlay"
                    + " resources.arsc so guest Resources serves"
                    + " the edited file";
            needs.add(need);
            addResourceReferenceNeeds(step, step.replace, needs);
            return;
        }
        if (path.endsWith(".arsc") || isCompiledResource(path)) {
            Need need = new Need(Kind.RESOURCES,
                    "edit compiled resource " + target,
                    Status.UNSUPPORTED);
            need.step = step;
            need.detail = path.endsWith(".arsc")
                    ? "direct resources.arsc editing is not"
                            + " supported; target res/layout/*.xml"
                            + " or res/values/*.xml instead"
                    : "only compiled res XML and res/values can"
                            + " be edited; this binary resource"
                            + " step is skipped";
            needs.add(need);
            return;
        }
        if (path.contains("smali")) {
            String className = LainPatch.classNameFromSmaliTarget(target);
            boolean suppliedByPack = className != null
                    && (addedClasses.contains(className)
                            || addedTargets.contains(path));
            Need need = new Need(Kind.SMALI_OVERLAY,
                    className != null ? "edit guest class " + className
                            : "edit guest smali " + target
                                    + (step.regex ? " (regex)" : ""),
                    suppliedByPack ? Status.SUPPLIED
                            : Status.GUEST_CHECK);
            need.step = step;
            need.guestClass = suppliedByPack ? null : className;
            if (className != null && !suppliedByPack) {
                need.addFileKind = "target";
                need.addFilePackPath = baseName(path);
                need.addFileTarget = path;
            }
            need.detail = suppliedByPack
                    ? "supplied by added smali in the pack; the"
                            + " added class is assembled as-is"
                    : className != null
                    ? "engine disassembles that class and assembles an "
                            + "overlay dex shadowing it"
                    : "wildcard target: engine disassembles the guest "
                            + "dexes and applies to matching classes";
            if (step.targetDefaulted) {
                need.detail = "TARGET empty in patch; defaulted to "
                        + LainPatch.DEFAULT_SMALI_TARGET
                        + " (all smali); " + need.detail;
            }
            if (step.matchWholeFile) {
                need.detail = "MATCH empty in patch; whole target "
                        + "file replaced with REPLACE; "
                        + need.detail;
            }
            needs.add(need);
            return;
        }
        // Text entry inside the APK (assets/, res/raw/, ...).
        boolean suppliedByPack = !path.contains("*")
                && addedTargets.contains(path);
        Need need = new Need(path.startsWith("assets/")
                        ? Kind.ASSET : Kind.ADDED_FILE,
                "edit guest file " + target,
                suppliedByPack ? Status.SUPPLIED : Status.GUEST_CHECK);
        need.step = step;
        if (!suppliedByPack && !path.contains("*")) {
            need.guestEntry = target;
            need.addFileKind = "target";
            need.addFilePackPath = baseName(path);
            need.addFileTarget = path;
        } else if (path.contains("*")) {
            need.guestEntryPattern = path;
        }
        need.detail = suppliedByPack
                ? "supplied by an ADD_FILES step in this patch"
                : "engine overlays the edited entry via the "
                        + "guest AssetManager";
        needs.add(need);
    }

    private static Need addFileNeed(LainPatch.Step step, String source,
                                    String target) {
        String lower = source.toLowerCase(Locale.ROOT);
        String dest = target.isEmpty() ? source : target;
        Kind kind;
        String detail;
        if (lower.endsWith(".smali")) {
            kind = Kind.ADDED_SMALI;
            detail = "engine assembles it into the overlay dex";
        } else if (lower.endsWith(".dex")) {
            kind = Kind.DEX;
            detail = "engine injects the dex into the guest classloader";
        } else if (lower.endsWith(".so")) {
            kind = Kind.NATIVE_LIB;
            detail = "engine prepends it to the guest native library "
                    + "directories (ABI must match the guest)";
        } else if (lower.endsWith(".zip") && step.extract) {
            kind = Kind.MERGE;
            detail = "engine extracts and routes each entry by type";
        } else if (dest.startsWith("assets/")) {
            kind = Kind.ASSET;
            detail = "engine overlays it via the guest AssetManager";
        } else if (ResourcePatch.isValuesTarget(dest)) {
            kind = Kind.RESOURCES;
            detail = "engine redefines matching simple values"
                    + " entries in a generated overlay arsc";
        } else if (ResourcePatch.isCompiledXmlTarget(dest)) {
            kind = Kind.RESOURCES;
            detail = "engine encodes it to binary XML and"
                    + " redefines the guest arsc entry for this"
                    + " path (new paths cannot resolve)";
        } else if (dest.startsWith("res/")
                && !dest.startsWith("res/raw/")) {
            kind = Kind.RESOURCES;
            detail = "binary res file: guest Resources cannot "
                    + "resolve it without resources.arsc entries; "
                    + "overlaid as a file only";
        } else {
            kind = Kind.ADDED_FILE;
            detail = "engine overlays it via the guest AssetManager";
        }
        boolean editableRes = ResourcePatch.isValuesTarget(dest)
                || ResourcePatch.isCompiledXmlTarget(dest);
        Need need = new Need(kind, "add " + source + " -> " + dest,
                kind == Kind.RESOURCES && !editableRes
                        ? Status.UNSUPPORTED : Status.SUPPLIED);
        need.step = step;
        need.detail = detail;
        return need;
    }

    private static void analyzeRule(LainPatch.Rule rule, Set<String> pack,
                                    List<Need> needs) {
        switch (rule.kind) {
            case OVERLAY:
            case ADD_DEX:
                // Already covered by the matching script step.
                return;
            case EXECUTE_DEX: {
                String found = findPackFile(pack, rule.memberName);
                Need need = new Need(Kind.EXECUTE_DEX,
                        "run script dex " + rule.memberName + " ("
                                + rule.className + "#" + rule.descriptor
                                + ")",
                        found == null ? Status.MISSING : Status.SUPPLIED);
                need.packFile = found;
                if (found == null && rule.memberName != null
                        && !rule.memberName.isEmpty()) {
                    need.addFileKind = "source";
                    need.addFilePackPath = rule.memberName;
                    need.addFileTarget = "";
                }
                need.detail = found == null
                        ? "script dex '" + rule.memberName
                                + "' is not in the patch pack; tap"
                                + " Add file in the Patch screen"
                                + " to pick it"
                        : "engine loads it and calls the entrance";
                needs.add(need);
                return;
            }
            default: {
                Need need = new Need(Kind.RUNTIME_HOOK,
                        rule.describe(), Status.GUEST_CHECK);
                need.guestClass = rule.className == null
                        || rule.className.isEmpty() ? null : rule.className;
                need.detail = "runtime hook; guest class checked at launch";
                needs.add(need);
            }
        }
    }

    private static final Pattern RESOURCE_REF = Pattern.compile(
            "@(drawable|layout|color|string|style|mipmap|raw|xml)/"
                    + "([A-Za-z0-9_]+)");

    private static void addResourceReferenceNeeds(LainPatch.Step step,
                                                  String text,
                                                  List<Need> needs) {
        if (text == null) return;
        Matcher matcher = RESOURCE_REF.matcher(text);
        Set<String> seen = new LinkedHashSet<>();
        while (matcher.find()) {
            String ref = "@" + matcher.group(1) + "/" + matcher.group(2);
            if (!seen.add(ref)) continue;
            Need need = new Need(Kind.RESOURCES,
                    "resource reference " + ref, Status.UNSUPPORTED);
            need.step = step;
            need.detail = "only resolves if the guest already has"
                    + " this resource; brand-new resources cannot"
                    + " be created (no ID to allocate)";
            needs.add(need);
        }
    }

    /**
     * Resolve GUEST_CHECK needs against the guest. Any set may be
     * null when unknown (preview); those needs stay GUEST_CHECK.
     * Returns one log line per need, detected/supplied/missing/
     * unsupported, in analysis order.
     */
    public static List<String> checkGuest(List<Need> needs,
                                          Set<String> guestClasses,
                                          Set<String> guestEntries) {
        List<String> lines = new ArrayList<>();
        for (Need need : needs) {
            if (need.status == Status.GUEST_CHECK) {
                if (need.guestClass != null && guestClasses != null) {
                    if (guestClasses.contains(need.guestClass)) {
                        need.status = Status.SUPPLIED;
                        need.detail = "guest has " + need.guestClass
                                + "; " + need.detail;
                    } else {
                        need.status = Status.MISSING;
                        need.detail = "guest has no class "
                                + need.guestClass + "; step skipped"
                                + addFileHint(need);
                    }
                } else if (need.guestEntryPattern != null
                        && guestEntries != null) {
                    boolean present = false;
                    for (String entry : guestEntries) {
                        if (ResourcePatch.globMatches(
                                need.guestEntryPattern, entry)) {
                            present = true;
                            break;
                        }
                    }
                    if (present) {
                        need.status = Status.SUPPLIED;
                        need.detail = "guest has entries matching "
                                + need.guestEntryPattern + "; "
                                + need.detail;
                    } else {
                        need.status = Status.MISSING;
                        need.detail = "guest APK has no entry"
                                + " matching "
                                + need.guestEntryPattern
                                + "; step skipped" + addFileHint(need);
                    }
                } else if (need.guestEntry != null
                        && guestEntries != null) {
                    boolean present = guestEntries.contains(need.guestEntry)
                            || hasEntryPrefix(guestEntries,
                                    need.guestEntry);
                    if (present) {
                        need.status = Status.SUPPLIED;
                        need.detail = "guest has " + need.guestEntry
                                + "; " + need.detail;
                    } else {
                        need.status = Status.MISSING;
                        need.detail = "guest APK has no entry "
                                + need.guestEntry + "; step skipped"
                                + addFileHint(need);
                    }
                }
            }
            lines.add("  " + need.line());
        }
        return lines;
    }

    /** Steps whose needs proved impossible/unsupported, to skip. */
    public static Set<LainPatch.Step> stepsToSkip(List<Need> needs) {
        Set<LainPatch.Step> skip = new LinkedHashSet<>();
        for (Need need : needs) {
            if (need.step == null) continue;
            if (need.status == Status.UNSUPPORTED
                    && (need.kind != Kind.RESOURCES
                            || need.description.startsWith(
                                    "edit compiled resource"))) {
                // Resource references / added res files are warnings:
                // the step still runs, only resolution may fail.
                skip.add(need.step);
            } else if (need.status == Status.MISSING
                    && need.kind != Kind.MANIFEST) {
                // A missing manifest activity class is a warning:
                // the manifest edit itself can still apply. Other
                // missing needs make their step a no-op at best.
                skip.add(need.step);
            }
        }
        return skip;
    }

    private static String addFileHint(Need need) {
        return need.addFileKind == null ? ""
                : "; tap Add file in the Patch screen to supply '"
                        + ("target".equals(need.addFileKind)
                                ? need.addFileTarget
                                : need.addFilePackPath) + "'";
    }

    /**
     * Add-file options for every missing need a picked file can
     * fix, as preview marker lines (deduplicated). The Patch UI
     * renders each as an "Add file" button; other surfaces show
     * the readable first field.
     */
    public static List<String> addFileOptions(List<Need> needs) {
        List<String> options = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (Need need : needs) {
            String line = need.addFileLine();
            if (line != null && seen.add(line)) options.add(line);
        }
        return options;
    }

    private static String baseName(String path) {
        String normalized = path.replace('\\', '/');
        int slash = normalized.lastIndexOf('/');
        return slash >= 0 ? normalized.substring(slash + 1)
                : normalized;
    }

    public static String summary(List<Need> needs) {
        int supplied = 0;
        int guest = 0;
        int missing = 0;
        int unsupported = 0;
        for (Need need : needs) {
            switch (need.status) {
                case SUPPLIED:
                    supplied++;
                    break;
                case GUEST_CHECK:
                    guest++;
                    break;
                case MISSING:
                    missing++;
                    break;
                default:
                    unsupported++;
                    break;
            }
        }
        return "needs detected: " + needs.size() + " (" + supplied
                + " supplied, " + guest + " guest-checked at build, "
                + missing + " missing, " + unsupported + " unsupported)";
    }

    // ---- Helpers --------------------------------------------------------

    static String findPackFile(Set<String> pack, String source) {
        if (source == null || source.isEmpty()) return null;
        String wanted = source.replace('\\', '/');
        if (pack.contains(wanted)) return wanted;
        String base = wanted.substring(wanted.lastIndexOf('/') + 1);
        for (String file : pack) {
            if (file.equals(base) || file.endsWith("/" + base)) {
                return file;
            }
        }
        return null;
    }

    static String classNameFromSmaliPath(String path) {
        if (path == null) return null;
        String normalized = path.replace('\\', '/');
        if (!normalized.endsWith(".smali")) return null;
        int smaliIndex = normalized.indexOf("smali");
        String classPath = normalized;
        if (smaliIndex >= 0) {
            int slash = normalized.indexOf('/', smaliIndex);
            if (slash >= 0) classPath = normalized.substring(slash + 1);
        }
        classPath = classPath.substring(0,
                classPath.length() - ".smali".length());
        if (classPath.isEmpty() || classPath.contains("*")) return null;
        return classPath.replace('/', '.');
    }

    private static final Pattern ACTIVITY_NAME = Pattern.compile(
            "<activity(?:-alias)?\\b[^>]*?android:name\\s*=\\s*"
                    + "\"([^\"]+)\"");

    static List<String> manifestActivityNames(String xml) {
        List<String> names = new ArrayList<>();
        if (xml == null) return names;
        Matcher matcher = ACTIVITY_NAME.matcher(xml);
        while (matcher.find()) {
            String name = matcher.group(1).trim();
            // Relative names (.Main) belong to the guest package;
            // they cannot be matched to pack classes here.
            if (!name.isEmpty() && !name.startsWith(".")) {
                names.add(name);
            }
        }
        return names;
    }

    private static boolean isCompiledResource(String path) {
        if (!path.startsWith("res/")) return false;
        // res/raw files are plain entries; other res files are
        // compiled (XML handled above, binary left unsupported).
        return !path.startsWith("res/raw/");
    }

    private static boolean hasEntryPrefix(Set<String> entries,
                                          String prefix) {
        if (!prefix.endsWith("/")) return false;
        for (String entry : entries) {
            if (entry.startsWith(prefix)) return true;
        }
        return false;
    }

    private static String unsupportedDetail(String unsupported) {
        String lower = unsupported.toLowerCase(Locale.ROOT);
        if (lower.contains(".arsc")) {
            return "direct resources.arsc editing is not supported; use res/layout/*.xml or res/values/*.xml";
        }
        if (lower.contains("min_engine_ver")) {
            return "patch was made for a newer APK Editor engine; "
                    + "some rules may not apply";
        }
        return "reported, not applied";
    }

    private static String firstLine(String value) {
        if (value == null) return "";
        int newline = value.indexOf('\n');
        return (newline < 0 ? value : value.substring(0, newline)).trim();
    }
}
