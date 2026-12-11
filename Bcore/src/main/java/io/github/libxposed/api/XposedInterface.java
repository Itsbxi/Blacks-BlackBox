package io.github.libxposed.api;

import android.content.Context;

import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import top.niunaijun.blackbox.BlackBoxCore;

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
        private boolean returnEarly;

        public Object getResult() { return result; }
        public void setResult(Object result) {
            this.result = result;
            this.throwable = null;
            this.returnEarly = true;
        }
        public Throwable getThrowable() { return throwable; }
        public void setThrowable(Throwable throwable) {
            this.throwable = throwable;
            this.returnEarly = true;
        }

        boolean shouldReturnEarly() { return returnEarly; }
    }

    private static final Map<String, Context> MODULE_CONTEXTS = new ConcurrentHashMap<>();
    private static final HookBackend HOOK_BACKEND = new LSPlantHookBackend();
    private final String modulePackageName;
    private final Context moduleContext;

    public XposedInterface() {
        this.modulePackageName = null;
        this.moduleContext = null;
    }

    public XposedInterface(String modulePackageName) {
        this(modulePackageName, resolveModuleContext(modulePackageName, null));
    }

    public XposedInterface(String modulePackageName, Context moduleContext) {
        this.modulePackageName = modulePackageName;
        this.moduleContext = resolveModuleContext(modulePackageName, moduleContext);
    }

    public String getModulePackageName() { return modulePackageName; }

    public Context getModuleContext() { return moduleContext; }

    public static void registerModuleContext(String packageName, Context context) {
        if (packageName != null && context != null) {
            MODULE_CONTEXTS.put(packageName, context);
        }
    }

    public static Context resolveModuleContext(String packageName, Context preferredContext) {
        if (preferredContext != null) return preferredContext;
        Context registered = getModuleContext(packageName);
        if (registered != null) return registered;
        Context hostContext = BlackBoxCore.getContext();
        if (hostContext == null) return null;
        if (packageName == null || packageName.equals(hostContext.getPackageName())) return hostContext;
        try {
            return hostContext.createPackageContext(packageName,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
        } catch (android.content.pm.PackageManager.NameNotFoundException ignored) {
            return null;
        }
    }

    static Context getModuleContext(String packageName) {
        return packageName == null ? null : MODULE_CONTEXTS.get(packageName);
    }

    public HookUnhook hook(Member target, MethodHook callback) {
        if (target == null || callback == null) throw new IllegalArgumentException("Hook target and callback are required");
        return HOOK_BACKEND.hook(target, callback);
    }

    public HookUnhook hook(Method target, MethodHook callback) { return hook((Member) target, callback); }

    public void invokeOrigin(Member method, Object thisObject, Object[] args) throws Throwable {
        HOOK_BACKEND.invokeOriginal(method, thisObject, args);
    }

    public boolean deoptimize(Member method) { return HOOK_BACKEND.deoptimize(method); }

    public XSharedPreferences getSharedPreferences() {
        String preferenceName = modulePackageName == null
                ? "xposed"
                : "xposed_" + modulePackageName;
        return new XSharedPreferences(modulePackageName, preferenceName, moduleContext);
    }

    public XSharedPreferences getSharedPreferences(String name) {
        return new XSharedPreferences(modulePackageName, name, moduleContext);
    }
}
