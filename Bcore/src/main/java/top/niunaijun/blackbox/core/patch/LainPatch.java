package top.niunaijun.blackbox.core.patch;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Parser for APK Editor patch packs, translated for runtime use.
 *
 * A patch is a .zip containing patch.txt (plus resource files), or a
 * plain patch.txt. The script has metadata sections ([AUTHOR],
 * [PACKAGE], [MIN_ENGINE_VER]) and rule blocks:
 *
 *   [MATCH_REPLACE]
 *   NAME:
 *       unlock
 *   TARGET:
 *       smali/com/example/License.smali
 *   MATCH:
 *       .method public isPremium()Z\n    .locals 1\n    const/4 v0, 0x0\n    return v0\n.end method
 *   REGEX:
 *       false
 *   REPLACE:
 *       .method public isPremium()Z\n    .locals 1\n    const/4 v0, 0x1\n    return v0\n.end method
 *   [/MATCH_REPLACE]
 *
 * APK Editor applies these by decoding the APK, editing smali/res and
 * rebuilding + re-signing. LainBox never rebuilds the guest APK:
 * rules that translate to a runtime hook are executed inside the
 * guest process instead (GameGuardian-style overlay):
 *   - MATCH_REPLACE that stubs a whole method to a constant return
 *     (const/const-string/return-void body) becomes a method hook.
 *   - ADD_FILES of a .dex becomes a classloader dex injection.
 *   - EXECUTE_DEX loads the script dex and calls its entrance.
 * Everything else (REMOVE_FILES, MERGE, resource edits, arbitrary
 * smali rewrites, MATCH_ASSIGN/MATCH_GOTO branching) is parsed and
 * reported as unsupported with a reason, never silently dropped.
 *
 * LainBox also accepts one-line runtime rules in [MATCH_REPLACE] or
 * headerless, for hand-written patches:
 *   return com.example.License#isPremium()Z = true
 *   nop    com.example.Ads#show()V
 *   arg    com.example.Player#setSpeed(F)V 0 = 2.0
 *   field  com.example.Flags#DEBUG:Z = true
 *   freeze com.example.Game#coins:I = 9999
 */
public final class LainPatch {

    public enum Kind {
        RETURN, NOP, ARG, FIELD, FREEZE, ADD_DEX, EXECUTE_DEX,
        /** Smali MATCH_REPLACE applied via dex overlay (phase 2). */
        OVERLAY,
        // Phase 4 swap/hook rules.
        CALL_SWAP, KEY_SWAP, FIELD_SWAP, START_HOOK
    }

    public static final class Rule {
        public final Kind kind;
        public final String className;
        /** Method/field name, or source file for ADD_DEX/EXECUTE_DEX. */
        public final String memberName;
        /** Method descriptor "(params)ret", field type, or entrance. */
        public final String descriptor;
        public final int argIndex;
        public final String valueText;
        public final String sourceLine;

        Rule(Kind kind, String className, String memberName, String descriptor,
             int argIndex, String valueText, String sourceLine) {
            this.kind = kind;
            this.className = className;
            this.memberName = memberName;
            this.descriptor = descriptor;
            this.argIndex = argIndex;
            this.valueText = valueText;
            this.sourceLine = sourceLine;
        }

        // Phase 4 payload: swap target / key pair / start-hook action.
        public String swapClassName;
        public String swapMemberName;
        public String swapDescriptor;
        public String keyFrom;
        public String keyTo;
        public String startAction;

        // OVERLAY payload (null for other kinds).
        public String overlayTarget;
        public String overlayMatch;
        public String overlayReplace;
        public boolean overlayRegex;

        public String describe() {
            if (kind == Kind.CALL_SWAP) {
                return "callswap " + className + "#" + memberName + descriptor
                        + " -> " + swapClassName + "#" + swapMemberName
                        + swapDescriptor;
            }
            if (kind == Kind.FIELD_SWAP) {
                return "fieldswap " + className + "#" + memberName + ":"
                        + descriptor + " <-> " + swapClassName + "#"
                        + swapMemberName + ":" + swapDescriptor;
            }
            if (kind == Kind.KEY_SWAP) {
                return "keyswap \"" + keyFrom + "\" -> \"" + keyTo + "\"";
            }
            if (kind == Kind.START_HOOK) {
                return "starthook " + className + "#" + memberName
                        + descriptor + (startAction == null
                        || startAction.isEmpty() ? "" : " = " + startAction);
            }
            if (kind == Kind.OVERLAY) {
                return "overlay " + overlayTarget
                        + (overlayRegex ? " (regex)" : "");
            }
            if (kind == Kind.ADD_DEX) return "add_dex " + memberName;
            if (kind == Kind.EXECUTE_DEX) {
                return "execute_dex " + memberName + " " + className
                        + "#" + descriptor;
            }
            return kind.name().toLowerCase(Locale.ROOT) + " " + className + "#"
                    + memberName + descriptor
                    + (valueText != null ? " = " + valueText : "");
        }
    }

    /** One APK Editor rule block, executed in order by the overlay. */
    public static final class Step {
        public String type = "";      // MATCH_REPLACE, ADD_FILES, ...
        public String name = "";
        public String target = "";
        public String match = "";
        public String replace = "";
        public boolean regex;
        public String source = "";
        public boolean extract;
        public String assign = "";
        public String gotoName = "";
        /** True when TARGET was empty and defaulted to all smali. */
        public boolean targetDefaulted;
        /** True when MATCH was empty and the step replaces the
         *  whole target file with REPLACE. */
        public boolean matchWholeFile;
        /** Set only for synthetic universal-patch overlay steps. */
        public UniversalPatch.Need universalNeed;

        public String describe() {
            return "[" + type + "]" + (name.isEmpty() ? "" : " " + name)
                    + (target.isEmpty() ? "" : " target=" + firstLine(target))
                    + (source.isEmpty() ? "" : " source=" + firstLine(source));
        }
    }

    public String name = "";
    public String author = "";
    public String description = "";
    public String version = "";
    public int minEngineVer = 0;
    /** Raw [PACKAGE] value: a package, "*", or comma-separated list. */
    public String targetPackage = "";
    public final List<Rule> rules = new ArrayList<>();
    /** Ordered APK Editor script steps (phase 3), in file order. */
    public final List<Step> steps = new ArrayList<>();
    public final List<String> unsupported = new ArrayList<>();
    public final List<String> errors = new ArrayList<>();

    private LainPatch() {
    }

    /** True when [PACKAGE] allows this guest package. */
    public boolean targetsPackage(String packageName) {
        if (targetPackage == null || targetPackage.trim().isEmpty()) return true;
        for (String candidate : targetPackage.split(",")) {
            String trimmed = candidate.trim();
            if (trimmed.equals("*") || trimmed.equals(packageName)) return true;
        }
        return false;
    }

    public static LainPatch parse(String text) {
        LainPatch patch = new LainPatch();
        if (text == null) return patch;
        // A UTF-8 BOM would hide the first [SECTION] header and
        // silently drop [PACKAGE] targeting.
        if (text.startsWith("\uFEFF")) text = text.substring(1);
        String section = "";
        StringBuilder meta = new StringBuilder();
        Map<String, String> block = null;
        String blockKey = null;

        for (String rawLine : text.split("\\r?\\n")) {
            String line = rawLine.trim();
            // Comments only outside a value: a MATCH/REPLACE regex
            // or smali block may legitimately start lines with
            // '#' or '//', and dropping them truncates the pattern.
            if ((block == null || blockKey == null)
                    && (line.startsWith("#")
                            || line.startsWith("//"))) {
                continue;
            }

            if (line.startsWith("[") && line.endsWith("]")
                    && line.length() > 2
                    && (isKnownSection(line.substring(1,
                            line.length() - 1).trim())
                            || (isClosingTag(line)
                            && !(block != null
                            && ("MATCH".equals(blockKey)
                            || "REPLACE".equals(blockKey))
                            && hasContent(block, blockKey))))) {
                String tag = normalizeSection(line.substring(1,
                        line.length() - 1).trim());
                // TARGET:\n[LAUNCHER_ACTIVITIES] is a pseudo-
                // target value inside MATCH_REPLACE (APK Editor
                // form), not a new section: swallowing it as a
                // header orphaned the MATCH/REPLACE that follow
                // into a launcher block and left the original
                // MATCH_REPLACE empty ("skipped: empty MATCH").
                if (block != null && "TARGET".equals(blockKey)
                        && !hasContent(block, "TARGET")
                        && (tag.equals("LAUNCHER_ACTIVITIES")
                                || tag.equals("ACTIVITIES"))) {
                    appendBlockValue(block, "TARGET", line);
                    continue;
                }
                if (tag.startsWith("/")) {
                    // Closing tag: ends the open block/meta and
                    // never creates a step of its own. A stray
                    // or mismatched closer is simply ignored
                    // after closing whatever is open.
                    if (block != null) {
                        patch.finishBlock(section, block);
                        block = null;
                        blockKey = null;
                    }
                    patch.flushMeta(section, meta);
                    meta.setLength(0);
                    section = "";
                    continue;
                }
                // New section: close any open block/meta first.
                if (block != null) {
                    patch.finishBlock(section, block);
                    block = null;
                    blockKey = null;
                }
                patch.flushMeta(section, meta);
                meta.setLength(0);
                section = tag;
                if (isRuleBlock(section)) {
                    block = new LinkedHashMap<>();
                    blockKey = null;
                }
                continue;
            }
            if (line.isEmpty()) {
                // Blank lines inside a MATCH/REPLACE value are
                // part of the value; keep them.
                if (block != null && blockKey != null
                        && block.containsKey(blockKey)) {
                    appendBlockValue(block, blockKey, "");
                }
                continue;
            }

            if (block != null) {
                Matcher keyMatcher = BLOCK_KEY.matcher(line);
                boolean keyLine = keyMatcher.matches();
                if (keyLine) {
                    String rawKey = keyMatcher.group(1)
                            .toUpperCase(Locale.ROOT)
                            .replace(' ', '_').replace('-', '_');
                    String inline = keyMatcher.group(2).trim();
                    // Some patch writers name the target field
                    // FILE:/PATH:/etc. instead of TARGET:. Accept
                    // those aliases, but only before MATCH/REPLACE
                    // content starts, so a "path: ..." line inside
                    // a regex/smali value stays content.
                    String key;
                    if (isTargetAlias(rawKey, section)) {
                        if (hasContent(block, "MATCH")
                                || hasContent(block, "REPLACE")) {
                            keyLine = false;
                            key = rawKey;
                        } else {
                            key = "TARGET";
                        }
                    } else {
                        // FIND:/SEARCH:/PATTERN:/FROM: are MATCH,
                        // WITH:/NEW:/AFTER:/TO: are REPLACE, etc.
                        key = canonicalKey(rawKey, section);
                    }
                    // A key-looking line inside an open
                    // MATCH/REPLACE value is content, not a new
                    // field, when that field already has content
                    // (e.g. "find: ..." inside a regex). A field
                    // not yet set (REPLACE: after MATCH:, REGEX:
                    // after either) still starts a new field.
                    if (keyLine
                            && ("MATCH".equals(blockKey)
                                    || "REPLACE".equals(blockKey))
                            && hasContent(block, blockKey)
                            && hasContent(block, key)) {
                        keyLine = false;
                    }
                    if (keyLine) {
                        blockKey = key;
                        // Create the entry even with no inline
                        // value, so a value starting on a later
                        // line (after blank lines) is collected.
                        if (!block.containsKey(blockKey)) {
                            block.put(blockKey, "");
                        }
                        if (!inline.isEmpty()) {
                            appendBlockValue(block, blockKey, inline);
                        }
                    }
                }
                if (!keyLine && blockKey != null
                        && ("TARGET".equals(blockKey)
                                || "NAME".equals(blockKey))
                        && hasContent(block, blockKey)
                        && (section.equals("MATCH_REPLACE")
                                || section.equals("MATCH_ASSIGN")
                                || section.equals("MATCH_GOTO"))) {
                    // TARGET:/NAME: are single-line fields; a
                    // following non-key line is bare shorthand,
                    // not a continuation of the path.
                    blockKey = "_BARE";
                    appendBlockValue(block, blockKey,
                            rawLine.replaceAll("\\s+$", ""));
                } else if (!keyLine && blockKey != null) {
                    // Preserve indentation/backslashes verbatim:
                    // regexes and literal smali blocks depend on
                    // both. value() trims the outer edges only.
                    appendBlockValue(block, blockKey,
                            rawLine.replaceAll("\\s+$", ""));
                } else if (!keyLine) {
                    if (isRuntimeRuleLine(line)) {
                        patch.parseRuleLine(line);
                    } else if (section.equals("MATCH_REPLACE")
                            || section.equals("MATCH_ASSIGN")
                            || section.equals("MATCH_GOTO")
                            || section.equals("LAUNCHER_ACTIVITIES")
                            || section.equals("ACTIVITIES")) {
                        // Bare shorthand: pattern lines with no
                        // MATCH: key, optionally split from the
                        // replacement by a -> / => line.
                        blockKey = "_BARE";
                        appendBlockValue(block, blockKey,
                                rawLine.replaceAll("\\s+$", ""));
                    } else {
                        // One-line runtime rule inside a section.
                        patch.parseRuleLine(line);
                    }
                }
                continue;
            }

            switch (section) {
                case "PACKAGE":
                case "AUTHOR":
                case "NAME":
                case "DESCRIPTION":
                case "VERSION":
                case "MIN_ENGINE_VER":
                    if (meta.length() > 0) meta.append(' ');
                    meta.append(line);
                    break;
                case "":
                case "RULES":
                    patch.parseRuleLine(line);
                    break;
                default:
                    patch.unsupported.add("[" + section + "] " + line
                            + " (unknown section)");
                    break;
            }
        }
        if (block != null) patch.finishBlock(section, block);
        patch.flushMeta(section, meta);
        return patch;
    }

    private static final Pattern BLOCK_KEY = Pattern.compile(
            "(?i)^(NAME|TARGET|TARGETS|TARGET_FILE|TARGET_PATH|FILE|"
                    + "FILES|FILE_PATH|FILENAME|FILE_NAME|PATH|DEST|"
                    + "DESTINATION|MATCH|MATCHES|MATCH_TEXT|"
                    + "REGEX_MATCH|FIND|FIND_TEXT|SEARCH|SEARCH_TEXT|"
                    + "PATTERN|LOOK_FOR|OLD|BEFORE|REGEX|IS_REGEX|"
                    + "USE_REGEX|REPLACE|REPLACE_WITH|REPLACEMENT|"
                    + "SUBSTITUTE|WITH|NEW|AFTER|SOURCE|EXTRACT|"
                    + "ASSIGN|GOTO|SCRIPT|SMALI_NEEDED|MAIN_CLASS|"
                    + "ENTRANCE|PARAM|FROM|TO|ACTION)"
                    + "\\s*[:=]\\s*(.*)$");

    /** Map field-name variants some patch writers use onto the
     *  canonical APK Editor keys. FROM:/TO: only mean
     *  MATCH:/REPLACE: inside match blocks; phase-4 swap blocks
     *  keep their own FROM:/TO:. */
    private static String canonicalKey(String key, String section) {
        boolean matchBlock = section.equals("MATCH_REPLACE")
                || section.equals("MATCH_ASSIGN")
                || section.equals("MATCH_GOTO")
                || section.equals("LAUNCHER_ACTIVITIES")
                || section.equals("ACTIVITIES");
        switch (key) {
            case "MATCHES":
            case "MATCH_TEXT":
            case "REGEX_MATCH":
            case "FIND":
            case "FIND_TEXT":
            case "SEARCH":
            case "SEARCH_TEXT":
            case "PATTERN":
            case "LOOK_FOR":
            case "OLD":
            case "BEFORE":
                return "MATCH";
            case "FROM":
                return matchBlock ? "MATCH" : key;
            case "REPLACE_WITH":
            case "REPLACEMENT":
            case "SUBSTITUTE":
            case "WITH":
            case "NEW":
            case "AFTER":
                return "REPLACE";
            case "TO":
                return matchBlock ? "REPLACE" : key;
            case "IS_REGEX":
            case "USE_REGEX":
                return "REGEX";
            default:
                return key;
        }
    }

    private static boolean isRuntimeRuleLine(String line) {
        int space = line.indexOf(' ');
        if (space <= 0) return false;
        String kind = line.substring(0, space).toLowerCase(Locale.ROOT);
        switch (kind) {
            case "return":
            case "nop":
            case "arg":
            case "field":
            case "assign":
            case "freeze":
            case "callswap":
            case "fieldswap":
            case "keyswap":
            case "starthook":
            case "addfile":
                return line.contains("#") || kind.equals("keyswap")
                        || kind.equals("addfile");
            default:
                return false;
        }
    }

    private static boolean hasContent(Map<String, String> block,
                                      String key) {
        String value = block.get(key);
        return value != null && !value.trim().isEmpty();
    }

    /** [MATCH-REPLACE], [FIND_REPLACE], [REPLACE] etc. all mean
     *  the APK Editor [MATCH_REPLACE] block. */
    /** Any "[/...]" / "[END ...]" line is a closing tag, even
     *  for a section name we do not know: it ends the open
     *  block instead of becoming value content or a new step. */
    private static boolean isClosingTag(String line) {
        String inner = line.substring(1, line.length() - 1).trim();
        return inner.startsWith("/")
                || inner.toUpperCase(Locale.ROOT).startsWith("END_")
                || inner.toUpperCase(Locale.ROOT).startsWith("END ");
    }

    private static String normalizeSection(String tag) {
        String name = tag.trim().toUpperCase(Locale.ROOT)
                .replace('-', '_').replace(' ', '_');
        // Closing variants: [/X], [/ X], [ /X ], [//X],
        // [END_X], [END X] all close section X.
        boolean closing = false;
        while (name.startsWith("/") || name.startsWith("_")) {
            if (name.startsWith("/")) closing = true;
            name = name.substring(1);
        }
        if (name.startsWith("END_")) {
            closing = true;
            name = name.substring(4);
        }
        while (name.startsWith("_")) name = name.substring(1);
        switch (name) {
            case "REPLACE":
            case "FIND_REPLACE":
            case "SEARCH_REPLACE":
            case "MATCHANDREPLACE":
                name = "MATCH_REPLACE";
                break;
            case "ADD_FILE":
                break;
            default:
                break;
        }
        return closing ? "/" + name : name;
    }

    /** Field names some patches use instead of TARGET:. FILE:/
     *  PATH: only count in match/remove blocks, where the file
     *  named is the one being edited; in ADD_FILES a FILE: field
     *  would more likely name the source. */
    private static boolean isTargetAlias(String key, String section) {
        switch (key) {
            case "TARGETS":
            case "TARGET_FILE":
            case "TARGET_PATH":
            case "DEST":
            case "DESTINATION":
                return true;
            case "FILE":
            case "FILES":
            case "FILE_PATH":
            case "FILENAME":
            case "FILE_NAME":
            case "PATH":
                return section.equals("MATCH_REPLACE")
                        || section.equals("MATCH_ASSIGN")
                        || section.equals("MATCH_GOTO")
                        || section.equals("REMOVE_FILES");
            default:
                return false;
        }
    }

    /** Default target for a MATCH_* block with no TARGET field:
     *  APK Editor patches that omit it mean "search all smali",
     *  same as an explicit smali* wildcard. */
    static final String DEFAULT_SMALI_TARGET = "smali*/*.smali";

    private static boolean isRuleBlock(String section) {
        switch (section) {
            case "MATCH_REPLACE":
            case "MATCH_ASSIGN":
            case "MATCH_GOTO":
            case "GOTO":
            case "ADD_FILES":
            case "REMOVE_FILES":
            case "MERGE":
            case "EXECUTE_DEX":
            case "CALL_SWAP":
            case "KEY_SWAP":
            case "FIELD_SWAP":
            case "START_HOOK":
            case "ADD_FILE":
            case "LAUNCHER_ACTIVITIES":
            case "ACTIVITIES":
            case "DUMMY":
                return true;
            default:
                return false;
        }
    }

    /** Only known tags start a section. Any other "[...]" line
     *  (e.g. a regex character class on its own line) is value
     *  content, never a section header that truncates MATCH. */
    private static boolean isKnownSection(String tag) {
        String name = normalizeSection(tag);
        if (name.startsWith("/")) name = name.substring(1);
        switch (name) {
            case "PACKAGE":
            case "AUTHOR":
            case "NAME":
            case "DESCRIPTION":
            case "VERSION":
            case "MIN_ENGINE_VER":
            case "RULES":
                return true;
            default:
                return isRuleBlock(name);
        }
    }

    private static void appendBlockValue(Map<String, String> block,
                                         String key, String value) {
        String existing = block.get(key);
        block.put(key, existing == null
                ? value : existing + "\n" + value);
    }

    private void flushMeta(String section, StringBuilder meta) {
        String value = meta.toString().trim();
        if (value.isEmpty()) return;
        switch (section) {
            case "PACKAGE":
                targetPackage = value;
                break;
            case "AUTHOR":
                author = value;
                break;
            case "NAME":
                name = value;
                break;
            case "DESCRIPTION":
                description = value;
                break;
            case "VERSION":
                version = value;
                break;
            case "MIN_ENGINE_VER":
                try {
                    minEngineVer = Integer.parseInt(
                            value.split("\\s+")[0]);
                    if (minEngineVer > 2) {
                        unsupported.add("[MIN_ENGINE_VER] " + minEngineVer
                                + " is newer than the known APK Editor "
                                + "engine (2); rules may not all apply");
                    }
                } catch (NumberFormatException ignored) {
                }
                break;
            default:
                break;
        }
    }

    // ---- APK Editor rule blocks ----------------------------------------

    /** Why a block cannot become a step, or null if it can. */
    private static String invalidStepReason(String section, Step step) {
        switch (section) {
            case "MATCH_REPLACE":
            case "MATCH_ASSIGN":
            case "MATCH_GOTO":
                // Empty TARGET is defaulted to all smali in
                // finishBlock, never an error by itself.
                return step.match.isEmpty() ? "empty MATCH" : null;
            case "LAUNCHER_ACTIVITIES":
            case "ACTIVITIES":
                return step.match.isEmpty() ? "empty MATCH" : null;
            case "ADD_FILES":
            case "MERGE":
                return firstLine(step.source).isEmpty()
                        ? "empty SOURCE" : null;
            case "REMOVE_FILES":
                return firstLine(step.target).isEmpty()
                        ? "empty TARGET" : null;
            case "GOTO":
                return step.gotoName.isEmpty() ? "empty GOTO" : null;
            default:
                return null;
        }
    }

    private void finishBlock(String section, Map<String, String> block) {
        // MATCH_REPLACE whose TARGET is the pseudo-target
        // [LAUNCHER_ACTIVITIES] / [ACTIVITIES] (inline or on
        // the line after TARGET:) is a launcher-activities
        // edit: retag the step so the overlay builder and
        // needs detection run it against Activity classes
        // instead of looking for a file by that name.
        if (section.equals("MATCH_REPLACE")
                || section.equals("MATCH_ASSIGN")
                || section.equals("MATCH_GOTO")) {
            String target = firstLine(value(block, "TARGET"))
                    .toUpperCase(Locale.ROOT)
                    .replace("[", "").replace("]", "").trim()
                    .replace('-', '_').replace(' ', '_');
            if (target.equals("LAUNCHER_ACTIVITIES")
                    || target.equals("ACTIVITIES")) {
                section = target;
            }
        }
        Step step = new Step();
        step.type = section;
        step.name = value(block, "NAME");
        step.target = value(block, "TARGET");
        // Bare shorthand lines (no MATCH: key): "pattern -> repl",
        // a -> / => separator line, or pattern only.
        String bare = value(block, "_BARE");
        if (!bare.isEmpty() && !hasContent(block, "MATCH")) {
            String[] sides = splitBare(bare);
            block.put("MATCH", sides[0]);
            if (!sides[1].isEmpty() && !hasContent(block, "REPLACE")) {
                block.put("REPLACE", sides[1]);
            }
        }
        // REGEX: is normally true/false, but some patches put
        // the pattern itself there (REGEX: \\.method ...), with
        // MATCH empty or holding a literal. A non-boolean REGEX
        // value is the pattern and implies regex mode.
        String regexValue = value(block, "REGEX");
        String regexFirst = firstLine(regexValue);
        boolean regexFlag = "true".equalsIgnoreCase(regexFirst)
                || "yes".equalsIgnoreCase(regexFirst)
                || "1".equals(regexFirst);
        boolean regexOff = regexValue.isEmpty()
                || "false".equalsIgnoreCase(regexFirst)
                || "no".equalsIgnoreCase(regexFirst)
                || "0".equals(regexFirst);
        String matchText = stripTripleQuotes(value(block, "MATCH"));
        if (!regexFlag && !regexOff) {
            matchText = stripTripleQuotes(regexValue);
            regexFlag = true;
        }
        step.regex = regexFlag;
        // A regex MATCH keeps its escapes verbatim: backslash-n,
        // backslash-t and backslash-paren are regex syntax, not
        // literal newlines/tabs. Only a literal MATCH uses the
        // backslash-n separator form.
        step.match = step.regex ? matchText : unescape(matchText);
        step.replace = unescape(stripTripleQuotes(
                value(block, "REPLACE")));
        step.source = value(block, "SOURCE");
        step.extract = "true".equalsIgnoreCase(firstLine(value(block, "EXTRACT")));
        step.assign = value(block, "ASSIGN");
        step.gotoName = firstLine(value(block, "GOTO"));
        if (firstLine(step.target).isEmpty()
                && !step.match.isEmpty()
                && (section.equals("MATCH_REPLACE")
                        || section.equals("MATCH_ASSIGN")
                        || section.equals("MATCH_GOTO"))) {
            // No TARGET (and no FILE:/PATH: alias): the patch
            // means search every smali class. Default instead
            // of reporting the rule unsupported; the needs log
            // and overlay log both note the defaulted target.
            step.target = DEFAULT_SMALI_TARGET;
            step.targetDefaulted = true;
        }
        if (step.match.isEmpty() && !step.replace.isEmpty()
                && (section.equals("MATCH_REPLACE")
                        || section.equals("LAUNCHER_ACTIVITIES")
                        || section.equals("ACTIVITIES"))
                && !firstLine(step.target).isEmpty()
                && !firstLine(step.target).contains("*")) {
            // Empty MATCH with a REPLACE body and one concrete
            // target file means replace that file's whole
            // content (e.g. a full layout XML or smali class).
            step.match = "(?s)\\A.*\\z";
            step.regex = true;
            step.matchWholeFile = true;
        }
        if (step.match.isEmpty() && step.replace.isEmpty()
                && !step.name.isEmpty()
                && section.equals("MATCH_REPLACE")) {
            // Name-only block: a GOTO label, not a broken rule.
            step.type = "DUMMY";
            steps.add(step);
            return;
        }
        String invalid = invalidStepReason(section, step);
        if (invalid != null) {
            // Never create a step with an empty target/source:
            // it can only fail later as a mystery missing need.
            errors.add("[" + section + "] skipped: " + invalid);
            return;
        }
        if (!section.equals("EXECUTE_DEX")
                && !section.equals("CALL_SWAP")
                && !section.equals("KEY_SWAP")
                && !section.equals("FIELD_SWAP")
                && !section.equals("START_HOOK")) {
            steps.add(step);
        }
        String ruleName = value(block, "NAME");
        String label = "[" + section + "]"
                + (ruleName.isEmpty() ? "" : " " + ruleName);
        switch (section) {
            case "MATCH_REPLACE":
                translateMatchReplace(label, block, step);
                break;
            case "ADD_FILES": {
                String source = firstLine(value(block, "SOURCE"));
                String target = firstLine(value(block, "TARGET"));
                if (source.toLowerCase(Locale.ROOT).endsWith(".dex")) {
                    rules.add(new Rule(Kind.ADD_DEX, "", source, target,
                            -1, null, label));
                }
                // Non-dex ADD_FILES run as script steps (phase 3).
                break;
            }
            case "EXECUTE_DEX": {
                String script = firstLine(value(block, "SCRIPT"));
                String mainClass = firstLine(value(block, "MAIN_CLASS"));
                String entrance = firstLine(value(block, "ENTRANCE"));
                String param = value(block, "PARAM");
                if (script.isEmpty() || mainClass.isEmpty()
                        || entrance.isEmpty()) {
                    errors.add(label + " EXECUTE_DEX missing "
                            + "SCRIPT/MAIN_CLASS/ENTRANCE");
                } else {
                    rules.add(new Rule(Kind.EXECUTE_DEX, mainClass, script,
                            entrance, -1, param, label));
                }
                break;
            }
            case "CALL_SWAP":
            case "FIELD_SWAP":
            case "KEY_SWAP":
            case "START_HOOK":
            case "ADD_FILE":
                parsePhase4Block(section, label, block);
                break;
            case "LAUNCHER_ACTIVITIES":
            case "ACTIVITIES": {
                Rule rule = new Rule(Kind.OVERLAY, "", "",
                        "[" + section + "]", -1, null, label);
                rule.overlayTarget = "[" + section + "]";
                rule.overlayRegex = step.regex;
                rule.overlayMatch = step.match;
                rule.overlayReplace = step.replace;
                rules.add(rule);
                break;
            }
            case "REMOVE_FILES":
            case "MERGE":
            case "MATCH_ASSIGN":
            case "MATCH_GOTO":
            case "GOTO":
                // Executed as ordered script steps (phase 3).
                break;
            case "DUMMY":
                break;
            default:
                unsupported.add(label + " (unknown rule)");
                break;
        }
    }

    /** Split bare shorthand into {match, replace}. */
    private static String[] splitBare(String bare) {
        String[] lines = bare.split("\n");
        for (int i = 0; i < lines.length; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.equals("->") || trimmed.equals("=>")
                    || trimmed.equals(">>>")) {
                StringBuilder match = new StringBuilder();
                StringBuilder replace = new StringBuilder();
                for (int j = 0; j < i; j++) {
                    if (match.length() > 0) match.append('\n');
                    match.append(lines[j]);
                }
                for (int j = i + 1; j < lines.length; j++) {
                    if (replace.length() > 0) replace.append('\n');
                    replace.append(lines[j]);
                }
                return new String[]{match.toString().trim(),
                        replace.toString().trim()};
            }
        }
        if (lines.length == 1) {
            for (String separator : new String[]{" => ", " -> "}) {
                int at = bare.indexOf(separator);
                if (at > 0) {
                    return new String[]{
                            bare.substring(0, at).trim(),
                            bare.substring(at + separator.length())
                                    .trim()};
                }
            }
        }
        return new String[]{bare, ""};
    }

    /** MATCH: """ ... """ heredoc-style values. */
    private static String stripTripleQuotes(String text) {
        String value = text == null ? "" : text.trim();
        for (String quote : new String[]{"\"\"\"", "'''"}) {
            if (value.length() >= 2 * quote.length()
                    && value.startsWith(quote)
                    && value.endsWith(quote)) {
                return value.substring(quote.length(),
                        value.length() - quote.length()).trim();
            }
            if (value.startsWith(quote)) {
                return value.substring(quote.length()).trim();
            }
        }
        return value;
    }

    private static String value(Map<String, String> block, String key) {
        String value = block.get(key);
        return value == null ? "" : value.trim();
    }

    private static String firstLine(String value) {
        int newline = value.indexOf('\n');
        return (newline < 0 ? value : value.substring(0, newline)).trim();
    }

    /** Phase 4 blocks: [CALL_SWAP] FROM:/TO:, [KEY_SWAP] FROM:/TO:,
     *  [FIELD_SWAP] FROM:/TO:, [START_HOOK] TARGET:/ACTION:,
     *  [ADD_FILE] SOURCE:/TARGET: (alias of ADD_FILES). */
    private void parsePhase4Block(String section, String label,
                                  Map<String, String> block) {
        try {
            String from = firstLine(value(block, "FROM"));
            String to = firstLine(value(block, "TO"));
            switch (section) {
                case "CALL_SWAP": {
                    Rule rule = memberRule(Kind.CALL_SWAP, from, label);
                    String[] swap = parseMemberRef(to);
                    rule.swapClassName = swap[0];
                    rule.swapMemberName = swap[1];
                    rule.swapDescriptor = swap[2];
                    rules.add(rule);
                    break;
                }
                case "FIELD_SWAP": {
                    Rule rule = memberRule(Kind.FIELD_SWAP, from, label);
                    String[] swap = parseMemberRef(to);
                    rule.swapClassName = swap[0];
                    rule.swapMemberName = swap[1];
                    rule.swapDescriptor = swap[2];
                    rules.add(rule);
                    break;
                }
                case "KEY_SWAP": {
                    Rule rule = new Rule(Kind.KEY_SWAP, "", label, "",
                            -1, null, label);
                    rule.keyFrom = unquoteText(from);
                    rule.keyTo = unquoteText(to);
                    rules.add(rule);
                    break;
                }
                case "START_HOOK": {
                    String target = firstLine(value(block, "TARGET"));
                    if (target.isEmpty()) target = from;
                    Rule rule = memberRule(Kind.START_HOOK, target, label);
                    rule.startAction = value(block, "ACTION");
                    rules.add(rule);
                    break;
                }
                case "ADD_FILE": {
                    // Reuse ADD_FILES step execution.
                    Step step = new Step();
                    step.type = "ADD_FILES";
                    step.name = value(block, "NAME");
                    step.source = value(block, "SOURCE");
                    step.target = value(block, "TARGET");
                    step.extract = "true".equalsIgnoreCase(
                            firstLine(value(block, "EXTRACT")));
                    if (firstLine(step.source).isEmpty()) {
                        errors.add(label + " skipped: empty SOURCE");
                        break;
                    }
                    steps.add(step);
                    String source = firstLine(step.source);
                    if (source.toLowerCase(Locale.ROOT).endsWith(".dex")) {
                        rules.add(new Rule(Kind.ADD_DEX, "", source,
                                firstLine(step.target), -1, null, label));
                    }
                    break;
                }
                default:
                    break;
            }
        } catch (Exception e) {
            errors.add(label + " (" + e.getMessage() + ")");
        }
    }

    private Rule memberRule(Kind kind, String ref, String label) {
        String[] parts = parseMemberRef(ref);
        return new Rule(kind, parts[0], parts[1], parts[2], -1, null, label);
    }

    /** Parse class#method(sig)ret or class#field:type into 3 parts. */
    static String[] parseMemberRef(String ref) {
        String text = ref == null ? "" : ref.trim();
        int hash = text.indexOf('#');
        if (hash <= 0) {
            throw new IllegalArgumentException(
                    "expected <class>#<member>: " + ref);
        }
        String className = text.substring(0, hash).trim();
        String member = text.substring(hash + 1).trim();
        int paren = member.indexOf('(');
        if (paren > 0) {
            return new String[]{className,
                    member.substring(0, paren).trim(),
                    member.substring(paren).trim()};
        }
        int colon = member.lastIndexOf(':');
        if (colon > 0) {
            return new String[]{className,
                    member.substring(0, colon).trim(),
                    member.substring(colon + 1).trim()};
        }
        throw new IllegalArgumentException(
                "expected method(sig) or field:type: " + ref);
    }

    static String unquoteText(String text) {
        String value = text == null ? "" : text.trim();
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    /**
     * Translate a smali MATCH_REPLACE into a runtime hook when it stubs
     * one whole method to a constant. Anything more surgical cannot be
     * expressed as a hook and is reported, with the target kept in the
     * message so the user can see exactly what did not apply.
     */
    private void translateMatchReplace(String label,
                                       Map<String, String> block,
                                       Step step) {
        // Use the step's effective fields so an alias target
        // (FILE:/PATH:) or a defaulted wildcard target reaches
        // the overlay rule, not just the script step.
        String target = firstLine(step.target);
        String match = step.match;
        String replace = step.replace;

        String className = classNameFromSmaliTarget(target);
        MethodSig sig = findMethodSig(replace);
        if (sig == null) sig = findMethodSig(match);
        boolean smaliTarget = target.replace('\\', '/').contains("smali");
        if (className == null || sig == null) {
            if (smaliTarget && !match.isEmpty()) {
                addOverlayRule(label, step, target, match, replace);
            } else if (target.contains("AndroidManifest")) {
                addOverlayRule(label, step, target, match, replace);
            } else if (target.endsWith(".arsc")) {
                unsupported.add(label + " MATCH_REPLACE target=" + target
                        + " (direct resources.arsc editing not"
                        + " supported; use res/layout/*.xml or"
                        + " res/values/*.xml)");
            }
            // Other targets (assets/, res/raw/, compiled res XML,
            // res/values) run as overlay steps.
            return;
        }
        String body = methodBody(replace);
        if (body == null) body = replace;
        ConstantReturn constant = parseConstantReturn(body, sig.descriptor);
        if (constant == null) {
            // Arbitrary smali rewrite: dex overlay phase 2.
            addOverlayRule(label, step, target, match, replace);
            return;
        }
        if (constant.isVoid) {
            rules.add(new Rule(Kind.NOP, className, sig.name, sig.descriptor,
                    -1, null, label));
        } else {
            rules.add(new Rule(Kind.RETURN, className, sig.name,
                    sig.descriptor, -1, constant.valueText, label));
        }
    }

    private void addOverlayRule(String label, Step step,
                                String target, String match, String replace) {
        Rule rule = new Rule(Kind.OVERLAY, "", label, "", -1, null, label);
        rule.overlayTarget = target;
        rule.overlayMatch = match;
        rule.overlayReplace = replace;
        rule.overlayRegex = step.regex;
        rules.add(rule);
    }

    private static String unescape(String text) {
        return text.replace("\\n", "\n")
                .replace("\\t", "\t")
                .replace("\\r", "\r");
    }

    /** smali/com/foo/Bar.smali or smali_classes2/com/foo/Bar.smali. */
    static String classNameFromSmaliTarget(String target) {
        if (target == null) return null;
        String path = target.trim().replace('\\', '/');
        int smaliIndex = path.indexOf("smali");
        if (smaliIndex < 0 || !path.endsWith(".smali")) return null;
        int slash = path.indexOf('/', smaliIndex);
        if (slash < 0) return null;
        String classPath = path.substring(slash + 1,
                path.length() - ".smali".length());
        if (classPath.isEmpty() || classPath.contains("*")) return null;
        return classPath.replace('/', '.');
    }

    private static final class MethodSig {
        String name;
        String descriptor;
    }

    private static final Pattern METHOD_PATTERN = Pattern.compile(
            "\\.method\\s+(?:[\\w-]+\\s+)*?([\\w$<>]+)(\\([^)]*\\)\\S+)");

    private static MethodSig findMethodSig(String smali) {
        if (smali == null) return null;
        // Regex MATCH patterns escape the signature: \( \) \s etc.
        String normalized = smali.replace("\\(", "(")
                .replace("\\)", ")")
                .replace("\\s+", " ")
                .replace("\\s", " ")
                .replace("[\\s\\S]*?", "\n")
                .replace("[\\s\\S]*", "\n")
                .replace(".*?", "\n")
                .replace(".*", "\n");
        Matcher matcher = METHOD_PATTERN.matcher(normalized);
        if (!matcher.find()) return null;
        MethodSig sig = new MethodSig();
        sig.name = matcher.group(1);
        sig.descriptor = matcher.group(2);
        return sig;
    }

    private static String methodBody(String smali) {
        int start = smali.indexOf(".method");
        if (start < 0) return null;
        int lineEnd = smali.indexOf('\n', start);
        if (lineEnd < 0) return "";
        int end = smali.indexOf(".end method", lineEnd);
        return end < 0 ? smali.substring(lineEnd + 1)
                : smali.substring(lineEnd + 1, end);
    }

    private static final class ConstantReturn {
        boolean isVoid;
        String valueText;
    }

    private static final Pattern CONST_PATTERN = Pattern.compile(
            "const(?:/4|/16|/high16|-wide(?:/16|/32|/high16)?)?\\s+"
                    + "[vp]\\d+\\s*,\\s*(-?0x[0-9a-fA-F]+|-?\\d+)");
    private static final Pattern CONST_STRING_PATTERN = Pattern.compile(
            "const-string(?:/jumbo)?\\s+[vp]\\d+\\s*,\\s*(\"(?:[^\"\\\\]|\\\\.)*\")");

    private static ConstantReturn parseConstantReturn(String body,
                                                      String descriptor) {
        String cleaned = body.replaceAll("(?m)^\\s*\\.(locals|registers).*$", "")
                .trim();
        if (cleaned.isEmpty()) return null;
        if (cleaned.contains("return-void")
                && !cleaned.contains("invoke")
                && !cleaned.contains("sget")
                && !cleaned.contains("iget")) {
            ConstantReturn result = new ConstantReturn();
            result.isVoid = true;
            return result;
        }
        if (!cleaned.contains("return")) return null;
        // A constant stub must not call anything or read fields.
        if (cleaned.contains("invoke") || cleaned.contains("sget")
                || cleaned.contains("iget") || cleaned.contains("new-instance")
                || cleaned.contains("check-cast")) {
            return null;
        }
        Matcher stringMatcher = CONST_STRING_PATTERN.matcher(cleaned);
        if (stringMatcher.find()) {
            ConstantReturn result = new ConstantReturn();
            result.valueText = stringMatcher.group(1);
            return result;
        }
        Matcher constMatcher = CONST_PATTERN.matcher(cleaned);
        if (!constMatcher.find()) return null;
        String raw = constMatcher.group(1);
        long bits;
        try {
            bits = raw.startsWith("-0x") || raw.startsWith("-0X")
                    ? -Long.parseLong(raw.substring(3), 16)
                    : raw.startsWith("0x") || raw.startsWith("0X")
                    ? Long.parseLong(raw.substring(2), 16)
                    : Long.parseLong(raw);
        } catch (NumberFormatException e) {
            return null;
        }
        String returnType = returnDescriptor(descriptor);
        ConstantReturn result = new ConstantReturn();
        if (returnType.equals("F")) {
            result.valueText = String.valueOf(
                    Float.intBitsToFloat((int) bits));
        } else if (returnType.equals("D")) {
            result.valueText = String.valueOf(
                    Double.longBitsToDouble(bits));
        } else if (returnType.equals("Z")) {
            result.valueText = bits != 0 ? "true" : "false";
        } else {
            result.valueText = String.valueOf(bits);
        }
        return result;
    }

    // ---- One-line runtime rules -----------------------------------------

    private void parseRuleLine(String line) {
        try {
            int space = line.indexOf(' ');
            if (space <= 0) throw new IllegalArgumentException("missing rule kind");
            String kindText = line.substring(0, space).trim()
                    .toLowerCase(Locale.ROOT);
            String rest = line.substring(space + 1).trim();
            // Phase 4 one-line swap/hook rules.
            if (kindText.equals("callswap") || kindText.equals("fieldswap")) {
                String[] sides = rest.split(kindText.equals("callswap")
                        ? "->" : "<->");
                if (sides.length != 2) {
                    throw new IllegalArgumentException(
                            "expected <from> " + (kindText.equals("callswap")
                                    ? "->" : "<->") + " <to>");
                }
                Rule rule = memberRule(kindText.equals("callswap")
                        ? Kind.CALL_SWAP : Kind.FIELD_SWAP,
                        sides[0].trim(), line);
                String[] swap = parseMemberRef(sides[1].trim());
                rule.swapClassName = swap[0];
                rule.swapMemberName = swap[1];
                rule.swapDescriptor = swap[2];
                rules.add(rule);
                return;
            }
            if (kindText.equals("keyswap")) {
                String[] sides = rest.split("->");
                if (sides.length != 2) {
                    throw new IllegalArgumentException(
                            "expected \"from\" -> \"to\"");
                }
                Rule rule = new Rule(Kind.KEY_SWAP, "", line, "",
                        -1, null, line);
                rule.keyFrom = unquoteText(sides[0]);
                rule.keyTo = unquoteText(sides[1]);
                rules.add(rule);
                return;
            }
            if (kindText.equals("starthook")) {
                String target = rest;
                String action = "";
                int eq = indexOfEqualsOutsideQuotes(rest);
                if (eq >= 0) {
                    target = rest.substring(0, eq).trim();
                    action = rest.substring(eq + 1).trim();
                }
                Rule rule = memberRule(Kind.START_HOOK, target, line);
                rule.startAction = action;
                rules.add(rule);
                return;
            }
            if (kindText.equals("addfile")) {
                String[] sides = rest.split("->");
                Step step = new Step();
                step.type = "ADD_FILES";
                step.source = sides[0].trim();
                step.target = sides.length > 1 ? sides[1].trim() : "";
                steps.add(step);
                return;
            }
            Kind kind;
            switch (kindText) {
                case "return":
                    kind = Kind.RETURN;
                    break;
                case "nop":
                    kind = Kind.NOP;
                    break;
                case "arg":
                    kind = Kind.ARG;
                    break;
                case "field":
                case "assign":
                    kind = Kind.FIELD;
                    break;
                case "freeze":
                    kind = Kind.FREEZE;
                    break;
                default:
                    unsupported.add(line + " (not a runtime rule)");
                    return;
            }

            String target = rest;
            String valueText = null;
            int eq = indexOfEqualsOutsideQuotes(rest);
            if (eq >= 0) {
                target = rest.substring(0, eq).trim();
                valueText = rest.substring(eq + 1).trim();
            }
            if (kind != Kind.NOP && (valueText == null || valueText.isEmpty())) {
                throw new IllegalArgumentException("missing '= value'");
            }

            int argIndex = -1;
            if (kind == Kind.ARG) {
                int lastSpace = target.lastIndexOf(' ');
                if (lastSpace > 0) {
                    String tail = target.substring(lastSpace + 1).trim();
                    try {
                        argIndex = Integer.parseInt(tail);
                        target = target.substring(0, lastSpace).trim();
                    } catch (NumberFormatException ignored) {
                        argIndex = 0;
                    }
                } else {
                    argIndex = 0;
                }
            }

            int hash = target.indexOf('#');
            if (hash <= 0 || hash == target.length() - 1) {
                throw new IllegalArgumentException("expected <class>#<member>");
            }
            String className = target.substring(0, hash).trim();
            String member = target.substring(hash + 1).trim();

            String memberName;
            String descriptor;
            if (kind == Kind.FIELD || kind == Kind.FREEZE) {
                int colon = member.lastIndexOf(':');
                if (colon <= 0 || colon == member.length() - 1) {
                    throw new IllegalArgumentException(
                            "expected <field>:<type descriptor>");
                }
                memberName = member.substring(0, colon).trim();
                descriptor = member.substring(colon + 1).trim();
            } else {
                int paren = member.indexOf('(');
                if (paren <= 0 || !member.contains(")")) {
                    throw new IllegalArgumentException(
                            "expected <method>(<params>)<ret>");
                }
                memberName = member.substring(0, paren).trim();
                descriptor = member.substring(paren).trim();
            }
            if (className.isEmpty() || memberName.isEmpty()
                    || descriptor.isEmpty()) {
                throw new IllegalArgumentException(
                        "empty class/member/descriptor");
            }
            rules.add(new Rule(kind, className, memberName, descriptor,
                    argIndex, valueText, line));
        } catch (Exception e) {
            errors.add(line + " (" + e.getMessage() + ")");
        }
    }

    private static int indexOfEqualsOutsideQuotes(String text) {
        boolean inQuotes = false;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '"' && (i == 0 || text.charAt(i - 1) != '\\')) {
                inQuotes = !inQuotes;
            } else if (c == '=' && !inQuotes) {
                return i;
            }
        }
        return -1;
    }

    public static List<String> parameterDescriptors(String methodDescriptor) {
        List<String> params = new ArrayList<>();
        if (methodDescriptor == null || !methodDescriptor.startsWith("(")) {
            return params;
        }
        int i = 1;
        while (i < methodDescriptor.length()
                && methodDescriptor.charAt(i) != ')') {
            int start = i;
            while (i < methodDescriptor.length()
                    && methodDescriptor.charAt(i) == '[') {
                i++;
            }
            if (i >= methodDescriptor.length()) break;
            if (methodDescriptor.charAt(i) == 'L') {
                int semi = methodDescriptor.indexOf(';', i);
                if (semi < 0) break;
                i = semi + 1;
            } else {
                i++;
            }
            params.add(methodDescriptor.substring(start, i));
        }
        return Collections.unmodifiableList(params);
    }

    public static String returnDescriptor(String methodDescriptor) {
        if (methodDescriptor == null) return "V";
        int close = methodDescriptor.indexOf(')');
        if (close < 0 || close == methodDescriptor.length() - 1) return "V";
        return methodDescriptor.substring(close + 1).trim();
    }
}
