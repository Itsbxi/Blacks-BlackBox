package top.niunaijun.blackbox.utils;

import android.os.Looper;
import android.os.Process;

import top.niunaijun.blackbox.BlackBoxCore;

/**
 * Last-resort uncaught-exception reporting.
 *
 * <p>History: this handler used to swallow any crash whose message or stack
 * trace merely mentioned "Context", "WebView", "TikTok", a social-media
 * package name, etc. Swallowing a main-thread / Application-startup crash
 * does not recover anything: the guest process stays alive with a dead UI,
 * which users see as an app stuck on its loading screen, and the real stack
 * trace is lost. That is exactly how a cloned TikTok presented.
 *
 * <p>Policy now:
 * <ul>
 *   <li>Always log the full stack trace.</li>
 *   <li>Never swallow a crash on the main thread, during
 *       Application.onCreate / bind-application, or any {@link Error}
 *       (UnsatisfiedLinkError, ClassNotFoundError, ...). Those are fatal:
 *       delegate to the previous handler so Android terminates the process
 *       visibly instead of leaving it in loading-screen limbo.</li>
 *   <li>Only a short list of specific, known-benign background-thread
 *       failures (see {@link #isKnownBenignBackgroundCrash}) may be
 *       swallowed, because the guest app can genuinely continue without
 *       that background work.</li>
 * </ul>
 */
public class SimpleCrashFix {
    private static final String TAG = "SimpleCrashFix";
    private static boolean sIsInstalled = false;

    public static void installSimpleFix() {
        if (sIsInstalled) {
            return;
        }
        try {
            installGlobalExceptionHandler();
            installContextWrapperHook();
            sIsInstalled = true;
            Slog.d(TAG, "Crash reporting handler installed");
        } catch (Exception e) {
            Slog.e(TAG, "Failed to install crash reporting handler", e);
        }
    }

    private static void installGlobalExceptionHandler() {
        final Thread.UncaughtExceptionHandler previousHandler =
                Thread.getDefaultUncaughtExceptionHandler();

        Thread.setDefaultUncaughtExceptionHandler((thread, throwable) -> {
            // Full stack first, whatever we decide below: a swallowed or
            // delegated crash must never become an invisible one.
            Slog.e(TAG, "Uncaught exception in thread \"" + thread.getName()
                    + "\" (id=" + thread.getId() + ")", throwable);

            if (isKnownBenignBackgroundCrash(thread, throwable)) {
                Slog.w(TAG, "Swallowing known-benign background crash; guest app continues");
                report("CRASH DETECTED (Caught/BenignBackground): " + throwable, true);
                return;
            }

            report("FATAL CRASH (Uncaught): " + throwable, false);

            // Fatal: hand off to whoever was installed before us (normally
            // Android's KillApplicationHandler) so the process dies cleanly
            // and the crash is visible, instead of returning and leaving a
            // half-initialised guest stuck on a loading screen.
            if (previousHandler != null) {
                previousHandler.uncaughtException(thread, throwable);
                return;
            }
            Process.killProcess(Process.myPid());
            System.exit(10);
        });
    }

    private static void report(String caption, boolean async) {
        try {
            BlackBoxCore.get().sendLogs(caption, async);
        } catch (Throwable e) {
            Slog.e(TAG, "Failed to report crash", e);
        }
    }

    private static void installContextWrapperHook() {
        try {
            ContextWrapperHook.installHook();
            Slog.d(TAG, "Context wrapper hook installed");
        } catch (Exception e) {
            Slog.e(TAG, "Failed to install context wrapper hook", e);
        }
    }

    /**
     * The only crashes that may be swallowed. Deliberately narrow:
     * background thread only, never an {@link Error}, never during
     * application startup, and only exact known signatures. Anything
     * broader re-creates the stuck-loading failure mode.
     */
    private static boolean isKnownBenignBackgroundCrash(Thread thread, Throwable throwable) {
        if (throwable == null || throwable instanceof Error) {
            return false;
        }
        if (thread == Looper.getMainLooper().getThread()) {
            return false;
        }
        if (isApplicationStartupCrash(throwable)) {
            return false;
        }

        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            String className = cause.getClass().getName();
            String message = cause.getMessage();

            // Play services simply not being available to a background
            // caller is recoverable: the guest can continue without GMS.
            if ("com.google.android.gms.common.GooglePlayServicesNotAvailableException"
                    .equals(className)
                    || "com.google.android.gms.common.GooglePlayServicesRepairableException"
                    .equals(className)) {
                return true;
            }

            // Virtual-UID attribution enforcement on a binder/background
            // thread: the calling operation fails, but it is not guest
            // startup and the process remains usable.
            if (cause instanceof SecurityException && message != null
                    && (message.contains("enforceCallingUid")
                    || message.contains("AttributionSource"))) {
                return true;
            }
        }
        return false;
    }

    /** True if any frame is guest application startup / bind-application. */
    private static boolean isApplicationStartupCrash(Throwable throwable) {
        for (Throwable cause = throwable; cause != null; cause = cause.getCause()) {
            StackTraceElement[] stack = cause.getStackTrace();
            if (stack == null) {
                continue;
            }
            for (StackTraceElement element : stack) {
                String className = element.getClassName();
                String methodName = element.getMethodName();
                if ("handleBindApplication".equals(methodName)
                        || "bindApplication".equals(methodName)
                        || "makeApplication".equals(methodName)
                        || "callApplicationOnCreate".equals(methodName)
                        || ("onCreate".equals(methodName)
                            && className.endsWith("Application"))) {
                    return true;
                }
            }
        }
        return false;
    }
}
