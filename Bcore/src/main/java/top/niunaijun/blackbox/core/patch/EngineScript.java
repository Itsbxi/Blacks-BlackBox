package top.niunaijun.blackbox.core.patch;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

import top.niunaijun.blackbox.BlackBoxCore;

/**
 * User-editable engine script (in-app Engine Editor).
 *
 * A small JS-like declarative language that really drives the
 * patch engine: config overrides, synthetic overlay steps,
 * runtime hook rules and universal-patch enable/disable, scoped
 * per guest package/user. Stored at
 * {@code <host files>/lainpatch-engine/engine-script.txt} so it
 * survives APK and engine-dex updates and is read fresh on every
 * overlay build / guest launch (Apply = save; next build/launch
 * picks it up, no reinstall).
 *
 * Example:
 * <pre>
 * set regexTimeoutMs 30000;
 * when package contains "vpn" {
 *   matchReplace("smali*&#47;*.smali", "const/4 v0, 0x0", "const/4 v0, 0x1");
 *   returnConst("com.example.License#isPremium()Z", true);
 *   enableUniversal("remove_ads");
 * }
 * </pre>
 */
public final class EngineScript {

    public static final String FILE_NAME = "engine-script.txt";

    public static final String DEFAULT_SCRIPT =
            "// LainPatch engine script \u2014 YOU control the engine here.\n"
            + "// This is the editable engine code surface: config, needs\n"
            + "// control, universal patch definitions and per-app rules.\n"
            + "// Saved script applies on the next overlay build / guest\n"
            + "// launch (hot, no APK reinstall). Reset = this template.\n"
            + "// True Java engine source cannot compile on-device; the\n"
            + "// engine dex hot-updates from GitHub, and everything the\n"
            + "// engine lets you steer is editable below.\n"
            + "\n"
            + "// ---- Engine config (uncomment to change) ----\n"
            + "// set regexTimeoutMs 20000;\n"
            + "// set maxWildcardSmaliKb 3072;\n"
            + "// set overlayBuildTimeoutMin 15;\n"
            + "// set applyTimeoutSec 90;\n"
            + "\n"
            + "// ---- Needs control ----\n"
            + "// set needsDetection on;      // off = run steps unchecked\n"
            + "// set skipMissingSteps on;    // off = try even if missing\n"
            + "// set strictNeeds off;        // on = abort build on missing\n"
            + "\n"
            + "// ---- Define your own universal patch ----\n"
            + "// universal \"my_patch\" \"My Patch\" {\n"
            + "//   description \"What it does\";\n"
            + "//   needsClass \"com.example.Sdk\";\n"
            + "//   hookNop \"com.example.Ads#show\";\n"
            + "//   hookReturn \"com.example.License#isValid\" true;\n"
            + "//   matchReplace(\"smali*/*.smali\", \"const/4 v0, 0x0\",\n"
            + "//       \"const/4 v0, 0x1\");\n"
            + "//   manifestReplace(\"android:allowBackup=\\\"false\\\"\",\n"
            + "//       \"android:allowBackup=\\\"true\\\"\");\n"
            + "//   addFile(\"assets/lainbox/my.txt\", \"hello\\n\");\n"
            + "//   addSmali(\"smali/com/example/Helper.smali\",\n"
            + "//       \".class public Lcom/example/Helper;\\n\"\n"
            + "//       + \".super Ljava/lang/Object;\\n\");\n"
            + "// }\n"
            + "// Then toggle it in Universal Patches, or:\n"
            + "// enableUniversal(\"my_patch\");\n"
            + "\n"
            + "// Built-in universals: remove_ads, remove_tracking,\n"
            + "// remove_license_check, remove_signature_check, hide_root,\n"
            + "// emulate_purchases, disable_cert_pinning, allow_backup,\n"
            + "// debuggable, remove_integrity_check, allow_screenshots,\n"
            + "// block_vibration, block_update_prompts,\n"
            + "// disable_haptic_feedback, keep_screen_on\n"
            + "\n"
            + "// ---- Per-app rules ----\n"
            + "// when package contains \"vpn\" {\n"
            + "//   matchReplace(\"smali*/*.smali\",\n"
            + "//       \"const/4 v0, 0x0\", \"const/4 v0, 0x1\");\n"
            + "//   returnConst(\"com.example.License#isPremium()Z\", true);\n"
            + "//   nop(\"com.example.Ads#show()V\");\n"
            + "//   setField(\"com.example.App#premium:Z\", true);\n"
            + "//   freeze(\"com.example.App#coins:I\", 9999);\n"
            + "//   setArg(\"com.example.App#setLevel(I)V\", 0, 99);\n"
            + "//   enableUniversal(\"remove_license_check\");\n"
            + "// }\n";

    /** Parsed script: config + package-scoped actions + errors. */
    public static final class Script {
        public long regexTimeoutMs = -1;
        public long maxWildcardSmaliBytes = -1;
        public long overlayBuildTimeoutMs = -1;
        public long applyTimeoutMs = -1;
        public final List<Action> actions = new ArrayList<>();
        public final List<CustomUniversal> customUniversals =
                new ArrayList<>();
        /** Needs control: -1 unset, 0 off, 1 on. */
        public int needsDetection = -1;
        public int skipMissingSteps = -1;
        public int strictNeeds = -1;
        public final List<String> errors = new ArrayList<>();
        public String text = "";

        public boolean isEmpty() {
            return actions.isEmpty() && customUniversals.isEmpty()
                    && needsDetection < 0 && skipMissingSteps < 0
                    && strictNeeds < 0 && regexTimeoutMs < 0
                    && maxWildcardSmaliBytes < 0
                    && overlayBuildTimeoutMs < 0 && applyTimeoutMs < 0;
        }
    }

    public static final class Action {
        // matchReplace | returnConst | nop | setField | freeze |
        // setArg | enableUniversal | disableUniversal | log
        public String kind = "";
        public List<String> args = new ArrayList<>();
        /** Package matcher: "", or equals:/contains:/startsWith: */
        public String packageMatcher = "";
        public int userId = -1;
        /** Set when defined inside a universal { } block. */
        public String universalId = "";
        public int line;

        public boolean appliesTo(String packageName, int user) {
            if (userId >= 0 && userId != user) return false;
            if (packageMatcher.isEmpty()) return true;
            int colon = packageMatcher.indexOf(':');
            String op = packageMatcher.substring(0, colon);
            String value = packageMatcher.substring(colon + 1);
            if (packageName == null) return false;
            switch (op) {
                case "equals": return packageName.equals(value);
                case "contains": return packageName.contains(value);
                case "startsWith": return packageName.startsWith(value);
                default: return false;
            }
        }
    }

    /** A universal patch defined in the engine script. */
    public static final class CustomUniversal {
        public String id = "";
        public String title = "";
        public String description = "";
        public final List<String> needsClasses = new ArrayList<>();
        public final List<Action> actions = new ArrayList<>();

        /** As a catalog definition with declared needs. */
        public UniversalPatch.Definition definition() {
            List<UniversalPatch.Need> needs = new ArrayList<>();
            List<String[]> hooks = new ArrayList<>();
            String[] gate = needsClasses.toArray(new String[0]);
            for (Action action : actions) {
                switch (action.kind) {
                    case "hookNop":
                    case "hookReturn": {
                        String member = action.args.get(0);
                        int hash = member.indexOf('#');
                        if (hash <= 0) break;
                        String cls = member.substring(0, hash);
                        String method = member.substring(hash + 1);
                        int paren = method.indexOf('(');
                        if (paren > 0) method = method.substring(0, paren);
                        String mode = "nop";
                        String value = "";
                        if (action.kind.equals("hookReturn")
                                && action.args.size() > 1) {
                            value = action.args.get(1);
                            mode = value.equals("true") ? "returnTrue"
                                    : value.equals("false")
                                            ? "returnFalse"
                                            : "returnValue";
                        }
                        hooks.add(new String[]{cls, method, mode, value});
                        needs.add(UniversalPatch.Need.hooks(
                                "hook " + member, cls));
                        break;
                    }
                    case "matchReplace":
                        if (action.args.size() >= 3) {
                            needs.add(UniversalPatch.Need.smaliOverlay(
                                    "script matchReplace line "
                                            + action.line,
                                    action.args.get(0),
                                    action.args.get(1),
                                    action.args.get(2),
                                    action.args.size() == 4
                                            && action.args.get(3)
                                                    .equals("true"),
                                    gate));
                        }
                        break;
                    case "manifestReplace":
                        if (action.args.size() >= 2) {
                            needs.add(UniversalPatch.Need.manifest(
                                    "script manifestReplace line "
                                            + action.line,
                                    null, action.args.get(0),
                                    action.args.get(1),
                                    action.args.size() == 3
                                            && action.args.get(2)
                                                    .equals("true")));
                        }
                        break;
                    case "addFile":
                        if (action.args.size() >= 2) {
                            needs.add(UniversalPatch.Need.addedFile(
                                    "script addFile line " + action.line,
                                    action.args.get(0),
                                    action.args.get(1), gate));
                        }
                        break;
                    case "addSmali":
                        if (action.args.size() >= 2) {
                            needs.add(UniversalPatch.Need.addedSmali(
                                    "script addSmali line " + action.line,
                                    action.args.get(0),
                                    action.args.get(1), gate));
                        }
                        break;
                    default:
                        break;
                }
            }
            if (needs.isEmpty()) {
                needs.add(UniversalPatch.Need.hooks(
                        "script runtime rules", gate));
            }
            return new UniversalPatch.Definition(id,
                    title.isEmpty() ? id : title,
                    description.isEmpty()
                            ? "Defined in engine script" : description,
                    1, needs, hooks);
        }
    }

    private EngineScript() {
    }

    public static File scriptFile() {
        File root = new File(BlackBoxCore.getContext().getFilesDir(),
                "lainpatch-engine");
        return new File(root, FILE_NAME);
    }

    /** Load + parse the saved script; empty script if none saved. */
    public static Script load() {
        try {
            File file = scriptFile();
            if (!file.isFile()) return new Script();
            String text = new String(Files.readAllBytes(file.toPath()),
                    StandardCharsets.UTF_8);
            return parse(text);
        } catch (Throwable t) {
            Script script = new Script();
            script.errors.add("cannot read engine script: "
                    + t.getMessage());
            return script;
        }
    }

    // ---- Parser ---------------------------------------------------
    // Tokenizer + tiny recursive descent. Statements end with ';',
    // blocks use { }. Strings are double-quoted with \" \\ \n \t
    // escapes. // and # line comments, /* */ block comments.

    private static final class Token {
        final String text;
        final boolean string;
        final int line;

        Token(String text, boolean string, int line) {
            this.text = text;
            this.string = string;
            this.line = line;
        }
    }

    public static Script parse(String text) {
        Script script = new Script();
        script.text = text == null ? "" : text;
        try {
            PatchStore.requireText(script.text, "Engine script");
        } catch (Exception e) {
            script.errors.add(e.getMessage()
                    + " — Reset restores the bundled template");
            return script;
        }
        List<Token> tokens;
        try {
            tokens = tokenize(script.text, script.errors);
        } catch (Throwable t) {
            script.errors.add("tokenize failed: " + t.getMessage());
            return script;
        }
        int[] pos = {0};
        parseBlock(script, tokens, pos, "", -1, false, null);
        return script;
    }

    private static List<Token> tokenize(String text,
                                        List<String> errors) {
        List<Token> out = new ArrayList<>();
        int line = 1;
        int i = 0;
        int n = text.length();
        while (i < n) {
            char c = text.charAt(i);
            if (c == '\n') { line++; i++; continue; }
            if (Character.isWhitespace(c)) { i++; continue; }
            if (c == '/' && i + 1 < n && text.charAt(i + 1) == '/') {
                while (i < n && text.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '#') {
                while (i < n && text.charAt(i) != '\n') i++;
                continue;
            }
            if (c == '/' && i + 1 < n && text.charAt(i + 1) == '*') {
                int end = text.indexOf("*/", i + 2);
                if (end < 0) {
                    errors.add("line " + line
                            + ": unterminated /* comment");
                    break;
                }
                for (int j = i; j < end; j++) {
                    if (text.charAt(j) == '\n') line++;
                }
                i = end + 2;
                continue;
            }
            if (c == '"') {
                StringBuilder sb = new StringBuilder();
                int startLine = line;
                i++;
                boolean closed = false;
                while (i < n) {
                    char ch = text.charAt(i++);
                    if (ch == '"') { closed = true; break; }
                    if (ch == '\\' && i < n) {
                        char esc = text.charAt(i++);
                        switch (esc) {
                            case 'n': sb.append('\n'); break;
                            case 't': sb.append('\t'); break;
                            case 'r': sb.append('\r'); break;
                            case '"': sb.append('"'); break;
                            case '\\': sb.append('\\'); break;
                            default:
                                // Keep regex escapes (\d, \s, \.)
                                // intact for matchReplace patterns.
                                sb.append('\\').append(esc);
                                break;
                        }
                    } else {
                        if (ch == '\n') line++;
                        sb.append(ch);
                    }
                }
                if (!closed) {
                    errors.add("line " + startLine
                            + ": unterminated string");
                }
                out.add(new Token(sb.toString(), true, startLine));
                continue;
            }
            if ("{}();,=".indexOf(c) >= 0) {
                // == as one token
                if (c == '=' && i + 1 < n
                        && text.charAt(i + 1) == '=') {
                    out.add(new Token("==", false, line));
                    i += 2;
                } else {
                    out.add(new Token(String.valueOf(c), false, line));
                    i++;
                }
                continue;
            }
            int start = i;
            while (i < n) {
                char ch = text.charAt(i);
                if (Character.isWhitespace(ch)
                        || "{}();,\"#".indexOf(ch) >= 0) break;
                if (ch == '/' && i + 1 < n
                        && (text.charAt(i + 1) == '/'
                        || text.charAt(i + 1) == '*')) break;
                if (ch == '=' ) break;
                i++;
            }
            if (i == start) { i++; continue; }
            out.add(new Token(text.substring(start, i), false, line));
        }
        return out;
    }

    private static Token peek(List<Token> tokens, int[] pos) {
        return pos[0] < tokens.size() ? tokens.get(pos[0]) : null;
    }

    private static Token next(List<Token> tokens, int[] pos) {
        return pos[0] < tokens.size() ? tokens.get(pos[0]++) : null;
    }

    private static boolean expect(Script script, List<Token> tokens,
                                  int[] pos, String what) {
        Token t = next(tokens, pos);
        if (t == null || t.string || !t.text.equals(what)) {
            script.errors.add("line " + (t == null ? "?" : t.line)
                    + ": expected '" + what + "'"
                    + (t == null ? ", found end of script"
                            : ", found '" + t.text + "'"));
            return false;
        }
        return true;
    }

    private static void parseBlock(Script script, List<Token> tokens,
                                   int[] pos, String matcher,
                                   int userId, boolean inBlock,
                                   CustomUniversal universal) {
        while (pos[0] < tokens.size()) {
            Token t = peek(tokens, pos);
            if (t == null) return;
            if (!t.string && t.text.equals("}")) {
                if (inBlock) { pos[0]++; return; }
                script.errors.add("line " + t.line + ": unexpected '}'");
                pos[0]++;
                continue;
            }
            if (!t.string && t.text.equals("when")) {
                parseWhen(script, tokens, pos);
                continue;
            }
            if (!t.string && t.text.equals("universal")) {
                parseUniversal(script, tokens, pos);
                continue;
            }
            if (universal != null && !t.string
                    && (t.text.equals("description")
                    || t.text.equals("needsClass")
                    || t.text.equals("hookNop")
                    || t.text.equals("hookReturn"))) {
                parseUniversalField(script, tokens, pos, universal);
                continue;
            }
            if (!t.string && t.text.equals("set")) {
                parseSet(script, tokens, pos);
                continue;
            }
            if (!t.string && isActionKind(t.text)) {
                parseAction(script, tokens, pos, matcher, userId, universal);
                continue;
            }
            script.errors.add("line " + t.line + ": unknown statement '"
                    + t.text + "'");
            // Skip to next ';' or '}' to resync.
            while (pos[0] < tokens.size()) {
                Token skip = next(tokens, pos);
                if (skip != null && !skip.string
                        && (skip.text.equals(";")
                        || skip.text.equals("}"))) {
                    if (skip.text.equals("}") && inBlock) return;
                    break;
                }
            }
        }
        if (inBlock) {
            script.errors.add("missing closing '}' for when block");
        }
    }

    private static boolean isActionKind(String name) {
        switch (name) {
            case "matchReplace": case "returnConst": case "nop":
            case "setField": case "freeze": case "setArg":
            case "enableUniversal": case "disableUniversal":
            case "manifestReplace": case "addFile": case "addSmali":
            case "log":
                return true;
            default:
                return false;
        }
    }

    private static void parseWhen(Script script, List<Token> tokens,
                                  int[] pos) {
        Token when = next(tokens, pos); // when
        Token subject = next(tokens, pos);
        String matcher = "";
        int userId = -1;
        if (subject != null && !subject.string
                && subject.text.equals("package")) {
            Token op = next(tokens, pos);
            Token value = next(tokens, pos);
            if (op == null || value == null || !value.string) {
                script.errors.add("line " + when.line
                        + ": when package needs: == \"pkg\", "
                        + "contains \"x\" or startsWith \"x\"");
            } else if (op.text.equals("==")) {
                matcher = "equals:" + value.text;
            } else if (op.text.equals("contains")
                    || op.text.equals("startsWith")) {
                matcher = op.text + ":" + value.text;
            } else {
                script.errors.add("line " + op.line
                        + ": unknown package operator '" + op.text + "'");
            }
        } else if (subject != null && !subject.string
                && subject.text.equals("user")) {
            expect(script, tokens, pos, "==");
            Token value = next(tokens, pos);
            try {
                userId = Integer.parseInt(value.text);
            } catch (Throwable e) {
                script.errors.add("line " + when.line
                        + ": when user needs a number, e.g. user == 0");
            }
        } else {
            script.errors.add("line " + when.line
                    + ": when needs 'package' or 'user'");
        }
        if (expect(script, tokens, pos, "{")) {
            parseBlock(script, tokens, pos, matcher, userId, true, null);
        }
    }

    private static void parseUniversal(Script script,
                                       List<Token> tokens, int[] pos) {
        Token kw = next(tokens, pos);
        Token id = next(tokens, pos);
        Token title = peek(tokens, pos);
        CustomUniversal custom = new CustomUniversal();
        if (id == null || !id.string) {
            script.errors.add("line " + kw.line
                    + ": universal needs \"id\" \"Title\" { ... }");
        } else {
            custom.id = id.text;
            if (title != null && title.string) {
                custom.title = next(tokens, pos).text;
            } else {
                custom.title = id.text;
            }
            if (!custom.id.matches("[a-z0-9_]+")) {
                script.errors.add("line " + kw.line
                        + ": universal id must be [a-z0-9_]+");
            }
            if (UniversalPatch.byId(custom.id) != null) {
                script.errors.add("line " + kw.line + ": universal '"
                        + custom.id + "' is built in; pick another id");
            }
            for (CustomUniversal other : script.customUniversals) {
                if (other.id.equals(custom.id)) {
                    script.errors.add("line " + kw.line
                            + ": duplicate universal '" + custom.id + "'");
                }
            }
            script.customUniversals.add(custom);
        }
        if (expect(script, tokens, pos, "{")) {
            parseBlock(script, tokens, pos, "", -1, true, custom);
        }
    }

    private static void parseUniversalField(Script script,
                                            List<Token> tokens,
                                            int[] pos,
                                            CustomUniversal universal) {
        Token kind = next(tokens, pos);
        // Forms: description "..."; needsClass "...";
        // hookNop "..."; hookReturn "..." value;
        // also parenthesised: hookNop("..."); etc.
        boolean paren = false;
        Token peeked = peek(tokens, pos);
        if (peeked != null && !peeked.string && peeked.text.equals("(")) {
            pos[0]++;
            paren = true;
        }
        List<String> args = new ArrayList<>();
        while (pos[0] < tokens.size()) {
            Token t = peek(tokens, pos);
            if (t == null) break;
            if (!t.string && (t.text.equals(";")
                    || t.text.equals(")"))) {
                pos[0]++;
                if (t.text.equals(")")) {
                    Token semi = peek(tokens, pos);
                    if (semi != null && !semi.string
                            && semi.text.equals(";")) pos[0]++;
                }
                break;
            }
            if (!t.string && t.text.equals(",")) { pos[0]++; continue; }
            args.add(next(tokens, pos).text);
        }
        if (kind.text.equals("description")) {
            if (!args.isEmpty()) universal.description = args.get(0);
            return;
        }
        if (kind.text.equals("needsClass")) {
            if (!args.isEmpty()) universal.needsClasses.add(args.get(0));
            else script.errors.add("line " + kind.line
                    + ": needsClass needs a class name");
            return;
        }
        Action action = new Action();
        action.kind = kind.text;
        action.args = args;
        action.universalId = universal.id;
        action.line = kind.line;
        if (args.isEmpty() || !args.get(0).contains("#")) {
            script.errors.add("line " + kind.line + ": " + kind.text
                    + " needs \"com.example.Class#method\"");
        }
        if (kind.text.equals("hookReturn") && args.size() < 2) {
            script.errors.add("line " + kind.line
                    + ": hookReturn needs a value (true/false/number)");
        }
        universal.actions.add(action);
        script.actions.add(action);
    }

    private static void parseSet(Script script, List<Token> tokens,
                                 int[] pos) {
        Token set = next(tokens, pos); // set
        Token name = next(tokens, pos);
        Token value = next(tokens, pos);
        expect(script, tokens, pos, ";");
        if (name == null || value == null) {
            script.errors.add("line " + set.line
                    + ": set needs a name and a number");
            return;
        }
        if (name.text.equals("needsDetection")
                || name.text.equals("skipMissingSteps")
                || name.text.equals("strictNeeds")) {
            int flag = value.text.equals("on")
                    || value.text.equals("true")
                    || value.text.equals("1") ? 1
                    : value.text.equals("off")
                            || value.text.equals("false")
                            || value.text.equals("0") ? 0 : -2;
            if (flag == -2) {
                script.errors.add("line " + value.line + ": set "
                        + name.text + " needs on/off");
                return;
            }
            if (name.text.equals("needsDetection")) {
                script.needsDetection = flag;
            } else if (name.text.equals("skipMissingSteps")) {
                script.skipMissingSteps = flag;
            } else {
                script.strictNeeds = flag;
            }
            return;
        }
        long number;
        try {
            number = Long.parseLong(value.text);
        } catch (NumberFormatException e) {
            script.errors.add("line " + value.line + ": '" + value.text
                    + "' is not a number");
            return;
        }
        switch (name.text) {
            case "regexTimeoutMs":
                script.regexTimeoutMs = clamp(number, 1000, 300000);
                break;
            case "maxWildcardSmaliKb":
                script.maxWildcardSmaliBytes =
                        clamp(number, 64, 65536) * 1024L;
                break;
            case "overlayBuildTimeoutMin":
                script.overlayBuildTimeoutMs =
                        clamp(number, 1, 120) * 60_000L;
                break;
            case "applyTimeoutSec":
                script.applyTimeoutMs = clamp(number, 5, 3600) * 1000L;
                break;
            default:
                script.errors.add("line " + name.line
                        + ": unknown setting '" + name.text
                        + "' (regexTimeoutMs, maxWildcardSmaliKb, "
                        + "overlayBuildTimeoutMin, applyTimeoutSec, "
                        + "needsDetection, skipMissingSteps, "
                        + "strictNeeds)");
        }
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static void parseAction(Script script, List<Token> tokens,
                                    int[] pos, String matcher,
                                    int userId,
                                    CustomUniversal universal) {
        Token kind = next(tokens, pos);
        Action action = new Action();
        action.kind = kind.text;
        action.packageMatcher = matcher;
        action.userId = userId;
        action.universalId = universal == null ? "" : universal.id;
        action.line = kind.line;
        if (!expect(script, tokens, pos, "(")) return;
        while (true) {
            Token t = peek(tokens, pos);
            if (t == null) {
                script.errors.add("line " + kind.line
                        + ": unterminated " + kind.text + "(...)");
                return;
            }
            if (!t.string && t.text.equals(")")) { pos[0]++; break; }
            if (!t.string && t.text.equals(",")) { pos[0]++; continue; }
            action.args.add(next(tokens, pos).text);
        }
        expect(script, tokens, pos, ";");
        validateAction(script, action);
        script.actions.add(action);
        if (universal != null) universal.actions.add(action);
    }

    private static void validateAction(Script script, Action action) {
        int args = action.args.size();
        switch (action.kind) {
            case "matchReplace":
                if (args < 3 || args > 4) {
                    script.errors.add("line " + action.line
                            + ": matchReplace(target, match, replace"
                            + "[, regex]) needs 3-4 args");
                } else if (args == 4
                        && action.args.get(3).equals("true")) {
                    try {
                        Pattern.compile(action.args.get(1));
                    } catch (PatternSyntaxException e) {
                        script.errors.add("line " + action.line
                                + ": bad regex: " + e.getDescription());
                    }
                }
                break;
            case "returnConst": case "setField": case "freeze":
                if (args != 2) {
                    script.errors.add("line " + action.line + ": "
                            + action.kind + "(member, value) needs 2 args");
                }
                break;
            case "setArg":
                if (args != 3) {
                    script.errors.add("line " + action.line
                            + ": setArg(member, index, value) needs 3 args");
                }
                break;
            case "manifestReplace":
                if (args < 2 || args > 3) {
                    script.errors.add("line " + action.line
                            + ": manifestReplace(match, replace"
                            + "[, regex]) needs 2-3 args");
                }
                break;
            case "addFile": case "addSmali":
                if (args != 2) {
                    script.errors.add("line " + action.line + ": "
                            + action.kind + "(target, content) "
                            + "needs 2 args");
                }
                break;
            case "nop": case "enableUniversal":
            case "disableUniversal": case "log":
                if (args != 1) {
                    script.errors.add("line " + action.line + ": "
                            + action.kind + "(...) needs 1 arg");
                }
                break;
            default:
                break;
        }
        if ((action.kind.equals("enableUniversal")
                || action.kind.equals("disableUniversal"))
                && args == 1
                && UniversalPatch.byId(action.args.get(0)) == null
                && !isCustomUniversal(script, action.args.get(0))) {
            script.errors.add("line " + action.line
                    + ": unknown universal patch '"
                    + action.args.get(0) + "'");
        }
    }

    public static boolean isCustomUniversal(Script script, String id) {
        for (CustomUniversal custom : script.customUniversals) {
            if (custom.id.equals(id)) return true;
        }
        return false;
    }

    public static CustomUniversal customById(Script script, String id) {
        for (CustomUniversal custom : script.customUniversals) {
            if (custom.id.equals(id)) return custom;
        }
        return null;
    }

    /** Enabled ids incl. custom universals (toggle or script). */
    public static List<String> universalIds(Script script,
                                            List<String> enabled,
                                            String packageName,
                                            int userId,
                                            boolean includeCustom) {
        List<String> ids = universalIds(script, enabled, packageName,
                userId);
        return ids;
    }

    private static boolean actionActive(Action action, Script script,
                                        List<String> enabledUniversals,
                                        String packageName, int userId) {
        if (!action.appliesTo(packageName, userId)) return false;
        if (action.universalId == null
                || action.universalId.isEmpty()) return true;
        return enabledUniversals != null
                && enabledUniversals.contains(action.universalId);
    }

    // ---- Applying -------------------------------------------------

    /** Overlay steps from matchReplace actions for this guest. */
    public static List<LainPatch.Step> overlaySteps(Script script,
                                                    String packageName,
                                                    int userId) {
        List<LainPatch.Step> steps = new ArrayList<>();
        for (Action action : script.actions) {
            // Universal-scoped overlay actions run through the
            // definition's declared needs when toggled on.
            if (action.universalId != null
                    && !action.universalId.isEmpty()) continue;
            if (!action.appliesTo(packageName, userId)) continue;
            LainPatch.Step step = new LainPatch.Step();
            step.name = "engine-script line " + action.line;
            if (action.kind.equals("matchReplace")
                    && action.args.size() >= 3) {
                step.type = "MATCH_REPLACE";
                step.target = action.args.get(0);
                step.match = action.args.get(1);
                step.replace = action.args.get(2);
                step.regex = action.args.size() == 4
                        && action.args.get(3).equals("true");
            } else if (action.kind.equals("manifestReplace")
                    && action.args.size() >= 2) {
                step.type = "MATCH_REPLACE";
                step.target = "AndroidManifest.xml";
                step.match = action.args.get(0);
                step.replace = action.args.get(1);
                step.regex = action.args.size() == 3
                        && action.args.get(2).equals("true");
            } else if ((action.kind.equals("addFile")
                    || action.kind.equals("addSmali"))
                    && action.args.size() >= 2) {
                step.type = "ADD_FILES";
                step.target = action.args.get(0);
                step.source = action.args.get(0);
                step.universalNeed = action.kind.equals("addSmali")
                        ? UniversalPatch.Need.addedSmali(step.name,
                                step.target, action.args.get(1))
                        : UniversalPatch.Need.addedFile(step.name,
                                step.target, action.args.get(1));
            } else {
                continue;
            }
            steps.add(step);
        }
        return steps;
    }

    /** Runtime hook rules from script actions for this guest. */
    public static List<LainPatch.Rule> runtimeRules(Script script,
                                                    String packageName,
                                                    int userId) {
        return runtimeRules(script, packageName, userId,
                universalIds(script, new ArrayList<String>(),
                        packageName, userId));
    }

    public static List<LainPatch.Rule> runtimeRules(
            Script script, String packageName, int userId,
            List<String> enabledUniversals) {
        StringBuilder generated = new StringBuilder();
        for (Action action : script.actions) {
            if (!actionActive(action, script, enabledUniversals,
                    packageName, userId)) continue;
            switch (action.kind) {
                case "returnConst":
                    if (action.args.size() == 2) {
                        generated.append("return ")
                                .append(action.args.get(0))
                                .append(" = ")
                                .append(action.args.get(1)).append('\n');
                    }
                    break;
                case "nop":
                    if (action.args.size() == 1) {
                        generated.append("nop ")
                                .append(action.args.get(0)).append('\n');
                    }
                    break;
                case "setField":
                    if (action.args.size() == 2) {
                        generated.append("field ")
                                .append(action.args.get(0))
                                .append(" = ")
                                .append(action.args.get(1)).append('\n');
                    }
                    break;
                case "freeze":
                    if (action.args.size() == 2) {
                        generated.append("freeze ")
                                .append(action.args.get(0))
                                .append(" = ")
                                .append(action.args.get(1)).append('\n');
                    }
                    break;
                case "setArg":
                    if (action.args.size() == 3) {
                        generated.append("arg ")
                                .append(action.args.get(0)).append(' ')
                                .append(action.args.get(1))
                                .append(" = ")
                                .append(action.args.get(2)).append('\n');
                    }
                    break;
                default:
                    break;
            }
        }
        if (generated.length() == 0) return new ArrayList<>();
        return LainPatch.parse(generated.toString()).rules;
    }

    /** Universal patch ids after script enable/disable actions. */
    public static List<String> universalIds(Script script,
                                            List<String> enabled,
                                            String packageName,
                                            int userId) {
        Set<String> result = new LinkedHashSet<>(enabled);
        for (Action action : script.actions) {
            if (!action.appliesTo(packageName, userId)
                    || action.args.size() != 1) continue;
            if (action.kind.equals("enableUniversal")) {
                result.add(action.args.get(0));
            } else if (action.kind.equals("disableUniversal")) {
                result.remove(action.args.get(0));
            }
        }
        return new ArrayList<>(result);
    }

    public static List<String> logLines(Script script,
                                        String packageName, int userId) {
        List<String> lines = new ArrayList<>();
        for (Action action : script.actions) {
            if (action.kind.equals("log") && action.args.size() == 1
                    && action.appliesTo(packageName, userId)) {
                lines.add("engine-script: " + action.args.get(0));
            }
        }
        return lines;
    }

    /** Human validation summary for the editor. */
    public static List<String> validate(String text) {
        Script script = parse(text);
        List<String> lines = new ArrayList<>();
        for (String error : script.errors) lines.add("✗ " + error);
        if (script.errors.isEmpty()) {
            lines.add("✓ script OK: " + script.actions.size()
                    + " action(s), " + script.customUniversals.size()
                    + " custom universal(s)"
                    + (script.isEmpty()
                            ? " (no config/actions — engine defaults)"
                            : ""));
        }
        return lines;
    }
}
