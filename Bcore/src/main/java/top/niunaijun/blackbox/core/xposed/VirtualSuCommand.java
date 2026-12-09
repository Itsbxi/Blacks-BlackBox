package top.niunaijun.blackbox.core.xposed;

import java.util.ArrayList;
import java.util.List;

/** Builds the shell invocation used by the virtual su compatibility shim. */
public final class VirtualSuCommand {
    private static final String VERSION = "VirtualRoot su compatibility shim";

    private VirtualSuCommand() {}

    public static String[] toShellArguments(String[] suArguments) {
        if (suArguments == null || suArguments.length <= 1) {
            return new String[]{"sh"};
        }

        List<String> shellArguments = new ArrayList<>();
        shellArguments.add("sh");
        boolean userConsumed = false;
        for (int i = 1; i < suArguments.length; i++) {
            String argument = suArguments[i];
            if (argument == null) {
                return error("invalid null argument");
            }
            if ("--mount-master".equals(argument) || "-".equals(argument) || "--".equals(argument)) {
                continue;
            }
            if ("-v".equals(argument) || "-V".equals(argument)) {
                return new String[]{"sh", "-c", "echo '" + VERSION + "'"};
            }
            if ("-c".equals(argument)) {
                if (i + 1 >= suArguments.length || suArguments[i + 1] == null) {
                    return error("option -c requires a command");
                }
                shellArguments.add("-c");
                shellArguments.add(suArguments[++i]);
                while (++i < suArguments.length) {
                    if (suArguments[i] == null) return error("invalid null argument");
                    shellArguments.add(suArguments[i]);
                }
                return shellArguments.toArray(new String[0]);
            }
            if (argument.startsWith("-")) {
                return error("unsupported option: " + argument);
            }
            if (!userConsumed) {
                userConsumed = true;
                continue;
            }
            return error("a command must be supplied with -c");
        }
        return shellArguments.toArray(new String[0]);
    }

    private static String[] error(String message) {
        String escaped = message.replace("'", "'\\''");
        return new String[]{
                "sh",
                "-c",
                "echo 'su: " + escaped + "' >&2; exit 2"
        };
    }
}
