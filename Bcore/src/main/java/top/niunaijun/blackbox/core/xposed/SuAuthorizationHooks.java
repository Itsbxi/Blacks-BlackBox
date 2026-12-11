package top.niunaijun.blackbox.core.xposed;

import androidx.annotation.Keep;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.List;

import top.niunaijun.blackbox.core.NativeCore;

public final class SuAuthorizationHooks {
    private static final Object DISPATCHER = new Dispatcher();
    private static final ThreadLocal<Boolean> AUTHORIZED_EXEC =
            ThreadLocal.withInitial(() -> false);
    private static Method processBuilderStartBackup;

    private SuAuthorizationHooks() {}

    public static synchronized void install() {
        if (processBuilderStartBackup != null) return;
        try {
            Method target = ProcessBuilder.class.getDeclaredMethod("start");
            Method callback = Dispatcher.class.getDeclaredMethod("dispatch", Object[].class);
            callback.setAccessible(true);
            Method backup = NativeCore.hookMethod(target, DISPATCHER, callback);
            if (backup == null) throw new IllegalStateException("LSPlant failed to hook ProcessBuilder.start");
            backup.setAccessible(true);
            processBuilderStartBackup = backup;
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException("Unable to find ProcessBuilder.start", e);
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

        SuGrantPolicy policy = VirtualRootManager.requestSuAuthorization(String.join(" ", command));
        if (policy == SuGrantPolicy.DENY) throw new IOException("Virtual su request denied");

        boolean previousState = VirtualRootManager.isCurrentProcessEnabled();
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

    private static final class Dispatcher {
        @Keep
        public Object dispatch(Object[] args) throws Throwable {
            return SuAuthorizationHooks.dispatch(args);
        }
    }
}
