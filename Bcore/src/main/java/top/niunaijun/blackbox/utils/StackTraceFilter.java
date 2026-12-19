package top.niunaijun.blackbox.utils;

import android.os.Process;

/**
 * Strips virtualization frames from crash stack traces.
 *
 * <p>This must chain to the previously installed handler. The old version
 * replaced the default handler and simply returned, silently swallowing
 * every uncaught exception that reached it and leaving the guest process
 * alive with a dead UI (stuck loading screen, no visible crash).
 */
public class StackTraceFilter {
    private static boolean sIsInstalled = false;

    static {
        install();
    }

    public static void install() {
        if (sIsInstalled) {
            return;
        }
        try {
            final Thread.UncaughtExceptionHandler previousHandler =
                    Thread.getDefaultUncaughtExceptionHandler();
            Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
                // Log the unfiltered stack first: filtering below removes
                // the very frames needed to diagnose guest startup failures.
                Slog.e("StackTraceFilter", "Uncaught exception in thread \""
                        + thread.getName() + "\" (unfiltered)", throwable);
                try {
                    StackTraceElement[] original = throwable.getStackTrace();
                    if (original != null) {
                        throwable.setStackTrace(filterStackTrace(original));
                    }
                } catch (Throwable ignored) {
                    // Filtering is cosmetic; never let it eat the crash.
                }
                if (previousHandler != null) {
                    previousHandler.uncaughtException(thread, throwable);
                } else {
                    Slog.e("StackTraceFilter", "Uncaught exception, no previous handler", throwable);
                    Process.killProcess(Process.myPid());
                    System.exit(10);
                }
            });
            sIsInstalled = true;
        } catch (Throwable ignored) {
        }
    }

    private static StackTraceElement[] filterStackTrace(StackTraceElement[] stack) {
        return java.util.Arrays.stream(stack)
            .filter(element -> !isSuspicious(element.getClassName()))
            .toArray(StackTraceElement[]::new);
    }

    private static boolean isSuspicious(String className) {
        return className.toLowerCase().contains("xposed") ||
               className.toLowerCase().contains("epic") ||
               className.toLowerCase().contains("virtual") ||
               className.toLowerCase().contains("blackbox") ||
               className.toLowerCase().contains("hook");
    }
}
