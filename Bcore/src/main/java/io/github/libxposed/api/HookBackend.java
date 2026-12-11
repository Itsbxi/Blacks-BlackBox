package io.github.libxposed.api;

import java.lang.reflect.Executable;

public interface HookBackend {
    XposedInterface.HookHandle hook(
            String modulePackageName,
            Executable target,
            XposedInterface.Hooker hooker,
            int priority,
            XposedInterface.ExceptionMode exceptionMode,
            String id);

    Object invokeOriginal(Executable target, Object thisObject, Object[] args) throws Throwable;

    boolean deoptimize(Executable target);
}
