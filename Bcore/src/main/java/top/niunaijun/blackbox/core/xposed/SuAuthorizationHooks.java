package top.niunaijun.blackbox.core.xposed;

import android.util.Log;

import androidx.annotation.Keep;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

import top.niunaijun.blackbox.core.NativeCore;

public final class SuAuthorizationHooks {
    private static final String TAG = "SuAuthorizationHooks";
    private static final Object DISPATCHER = new Dispatcher();
    private static final ThreadLocal<Boolean> AUTHORIZED_EXEC =
            ThreadLocal.withInitial(() -> false);
    private static Method processBuilderStartBackup;

    private SuAuthorizationHooks() {}

    /**
     * Install the ProcessBuilder.start su hook. Only called for guests
     * that opted into virtual su. Never throws: a hook failure must not
     * break bindApplication (baseline guests had no such hook at all).
     */
    public static synchronized void install() {
        if (processBuilderStartBackup != null) return;
        try {
            Method target = ProcessBuilder.class.getDeclaredMethod("start");
            Method callback = Dispatcher.class.getDeclaredMethod("dispatch", Object[].class);
            callback.setAccessible(true);
            Method backup = NativeCore.hookMethod(target, DISPATCHER, callback);
            if (backup == null) {
                Log.w(TAG, "LSPlant failed to hook ProcessBuilder.start; "
                        + "su via ProcessBuilder will not be intercepted");
                return;
            }
            backup.setAccessible(true);
            processBuilderStartBackup = backup;
        } catch (Throwable failure) {
            Log.w(TAG, "Unable to install ProcessBuilder su hook", failure);
        }
    }

    public static boolean isAuthorizedExecInProgress() {
        return AUTHORIZED_EXEC.get();
    }

    private static Object invokeOriginal(ProcessBuilder builder) throws Throwable {
        Method backup = processBuilderStartBackup;
        if (backup == null) throw new IllegalStateException("ProcessBuilder authorization hook is not installed");
        try {
            return backup.invoke(builder);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    private static Object dispatch(Object[] rawArgs) throws Throwable {
        if (rawArgs == null || rawArgs.length == 0 || !(rawArgs[0] instanceof ProcessBuilder)) {
            throw new IllegalStateException("Unexpected ProcessBuilder.start arguments");
        }
        ProcessBuilder builder = (ProcessBuilder) rawArgs[0];
        List<String> command = builder.command();
        if (command.isEmpty() || !VirtualRootManager.isSuCommand(command.get(0))) {
            return invokeOriginal(builder);
        }

        // Fast-fail for guests that never opted into virtual su: no
        // prompt, no blocking wait on the guest's startup thread.
        if (!VirtualRootManager.isCurrentProcessSuOptedInFresh()) {
            throw new IOException("Virtual su request denied");
        }
        SuGrantPolicy policy = VirtualRootManager.requestSuAuthorization(String.join(" ", command));
        if (policy == SuGrantPolicy.DENY) throw new IOException("Virtual su request denied");

        boolean previousState = VirtualRootManager.isCurrentProcessEnabledSafe();
        NativeCore.updateVirtualRootState(true,
                policy == SuGrantPolicy.ONCE || !previousState);
        AUTHORIZED_EXEC.set(true);
        try {
            return invokeOriginal(builder);
        } finally {
            AUTHORIZED_EXEC.remove();
            NativeCore.updateVirtualRootState(previousState, false);
        }
    }

    // Public: LSPlant's generated LSPHooker_ (different runtime
    // package) invokes dispatch() directly; a private class gave
    // IllegalAccessError crashing guests that exec (Dec 24 logs).
    @Keep
    public static final class Dispatcher {
        @Keep
        public Object dispatch(Object[] args) throws Throwable {
            return SuAuthorizationHooks.dispatch(args);
        }
    }
}
