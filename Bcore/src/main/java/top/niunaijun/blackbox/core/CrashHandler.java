package top.niunaijun.blackbox.core;

import android.os.Process;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.patch.LogCollector;
import top.niunaijun.blackbox.utils.Slog;


/**
 * Guest-process crash handler installed at bind-application time.
 * Must never mask the original crash: a null previous handler used to
 * throw NullPointerException here, and a throwing client exception
 * handler would replace the real stack trace.
 */
public class CrashHandler implements Thread.UncaughtExceptionHandler {
    private static final String TAG = "CrashHandler";
    private final Thread.UncaughtExceptionHandler mDefaultHandler;

    public static void create() {
        new CrashHandler();
    }

    public CrashHandler() {
        mDefaultHandler = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(this);
    }

    @Override
    public void uncaughtException(Thread t, Throwable e) {
        Slog.e(TAG, "Guest uncaught exception in thread \"" + t.getName() + "\"", e);
        LogCollector.recordCrash("guest", e);
        try {
            Thread.UncaughtExceptionHandler clientHandler =
                    BlackBoxCore.get().getExceptionHandler();
            if (clientHandler != null) {
                clientHandler.uncaughtException(t, e);
            }
        } catch (Throwable handlerError) {
            Slog.e(TAG, "Client exception handler threw; continuing with original crash",
                    handlerError);
        }
        if (mDefaultHandler != null && mDefaultHandler != this) {
            mDefaultHandler.uncaughtException(t, e);
        } else {
            // No chain to delegate to: die visibly rather than returning
            // and leaving the guest stuck on its loading screen.
            Process.killProcess(Process.myPid());
            System.exit(10);
        }
    }
}
