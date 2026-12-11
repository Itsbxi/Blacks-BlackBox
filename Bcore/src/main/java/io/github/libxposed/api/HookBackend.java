package io.github.libxposed.api;

import java.lang.reflect.Member;

public interface HookBackend {
    XposedInterface.HookUnhook hook(Member target, XposedInterface.MethodHook callback);

    Object invokeOriginal(Member target, Object thisObject, Object[] args) throws Throwable;

    boolean deoptimize(Member target);
}
