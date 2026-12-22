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
            "// LainPatch engine script — edit me in the Engine Editor.\n"
            + "// Saved script applies on the next overlay build /\n"
            + "// guest launch. Reset restores this template.\n"
            + "\n"
            + "// Engine config (uncomment to change):\n"
            + "// set regexTimeoutMs 20000;\n"
            + "// set maxWildcardSmaliKb 3072;\n"
            + "// set overlayBuildTimeoutMin 15;\n"
            + "// set applyTimeoutSec 90;\n"
            + "\n"
            + "// Per-app rules, e.g.:\n"
            + "// when package contains \"vpn\" {\n"
            + "//   matchReplace(\"smali*/*.smali\",\n"
            + "//       \"const/4 v0, 0x0\", \"const/4 v0, 0x1\");\n"
            + "//   returnConst(\"com.example.License#isPremium()Z\", true);\n"
            + "//   nop(\"com.example.Ads#show()V\");\n"
            + "//   enableUniversal(\"remove_ads\");\n"
            + "// }\n"
            + "// when package == \"com.example.app\" {\n"
            + "//   disableUniversal(\"remove_tracking\");\n"
            + "// }\n";

    /** Parsed script: config + package-scoped actions + errors. */
    public static final class Script {
        public long regexTimeoutMs = -1;
        public long maxWildcardSmaliBytes = -1;
        public long overlayBuildTimeoutMs = -1;
        public long applyTimeoutMs = -1;
        public final List<Action> actions = new ArrayList<>();
        public final List<String> errors = new ArrayList<>();
        public String text = "";

        public boolean isEmpty() {
            return actions.isEmpty() && regexTimeoutMs < 0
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
        parseBlock(script, tokens, pos, "", -1, false);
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
                                   int userId, boolean inBlock) {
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
            if (!t.string && t.text.equals("set")) {
                parseSet(script, tokens, pos);
                continue;
            }
            if (!t.string && isActionKind(t.text)) {
                parseAction(script, tokens, pos, matcher, userId);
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
            parseBlock(script, tokens, pos, matcher, userId, true);
        }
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
                        + "overlayBuildTimeoutMin, applyTimeoutSec)");
        }
    }

    private static long clamp(long value, long min, long max) {
        return Math.max(min, Math.min(max, value));
    }

    private static void parseAction(Script script, List<Token> tokens,
                                    int[] pos, String matcher,
                                    int userId) {
        Token kind = next(tokens, pos);
        Action action = new Action();
        action.kind = kind.text;
        action.packageMatcher = matcher;
        action.userId = userId;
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
                && UniversalPatch.byId(action.args.get(0)) == null) {
            script.errors.add("line " + action.line
                    + ": unknown universal patch '"
                    + action.args.get(0) + "'");
        }
    }

    // ---- Applying -------------------------------------------------

    /** Overlay steps from matchReplace actions for this guest. */
    public static List<LainPatch.Step> overlaySteps(Script script,
                                                    String packageName,
                                                    int userId) {
        List<LainPatch.Step> steps = new ArrayList<>();
        for (Action action : script.actions) {
            if (!action.kind.equals("matchReplace")
                    || action.args.size() < 3
                    || !action.appliesTo(packageName, userId)) {
                continue;
            }
            LainPatch.Step step = new LainPatch.Step();
            step.type = "MATCH_REPLACE";
            step.name = "engine-script line " + action.line;
            step.target = action.args.get(0);
            step.match = action.args.get(1);
            step.replace = action.args.get(2);
            step.regex = action.args.size() == 4
                    && action.args.get(3).equals("true");
            steps.add(step);
        }
        return steps;
    }

    /** Runtime hook rules from script actions for this guest. */
    public static List<LainPatch.Rule> runtimeRules(Script script,
                                                    String packageName,
                                                    int userId) {
        StringBuilder generated = new StringBuilder();
        for (Action action : script.actions) {
            if (!action.appliesTo(packageName, userId)) continue;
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
                    + " action(s)"
                    + (script.isEmpty()
                            ? " (no config/actions — engine defaults)"
                            : ""));
        }
        return lines;
    }
}
