package io.github.libxposed.api;

import android.content.Context;

import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

public class XposedInterface {
    public interface MethodHook {
        void beforeHookedMethod(MethodHookParam param) throws Throwable;
        void afterHookedMethod(MethodHookParam param) throws Throwable;
    }

    public interface HookUnhook {
        void unhook();
    }

    public static class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;
        private Object result;
        private Throwable throwable;

        public Object getResult() { return result; }
        public void setResult(Object result) { this.result = result; this.throwable = null; }
        public Throwable getThrowable() { return throwable; }
        public void setThrowable(Throwable throwable) { this.throwable = throwable; }
    }

    private static final Map<Member, MethodHook> HOOKS = new ConcurrentHashMap<>();
    private static final AtomicLong IDS = new AtomicLong();
    private final String modulePackageName;

    public XposedInterface() { this.modulePackageName = null; }

    public XposedInterface(String modulePackageName) { this.modulePackageName = modulePackageName; }

    public String getModulePackageName() { return modulePackageName; }

    public HookUnhook hook(Member target, MethodHook callback) {
        if (target == null || callback == null) throw new IllegalArgumentException("Hook target and callback are required");
        HOOKS.put(target, callback);
        return () -> HOOKS.remove(target, callback);
    }

    public HookUnhook hook(Method target, MethodHook callback) { return hook((Member) target, callback); }

    public void invokeOrigin(Member method, Object thisObject, Object[] args) throws Throwable {
        if (method instanceof Method) {
            Method javaMethod = (Method) method;
            javaMethod.setAccessible(true);
            javaMethod.invoke(thisObject, args);
        } else {
            throw new UnsupportedOperationException("Constructor invocation is not supported by this runtime");
        }
    }

    public XSharedPreferences getSharedPreferences() {
        return new XSharedPreferences(modulePackageName);
    }
}
