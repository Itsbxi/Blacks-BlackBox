package de.robv.android.xposed;

import android.util.Log;

import java.lang.reflect.Executable;
import java.lang.reflect.Member;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.libxposed.api.LSPlantHookBackend;
import io.github.libxposed.api.XposedInterface;

public final class XposedBridge {
    public static final String TAG = "Xposed";

    /** Legacy modules commonly reference this; the boot/system loader. */
    public static final ClassLoader BOOTCLASSLOADER = ClassLoader.getSystemClassLoader();

    public static int getXposedVersion() {
        return 82;
    }

    private static final ThreadLocal<XposedInterface> CURRENT_MODULE = new ThreadLocal<>();
    private static final ConcurrentHashMap<HookKey, CopyOnWriteArrayList<HookRegistration>> HOOKS =
            new ConcurrentHashMap<>();

    private XposedBridge() {}

    @FunctionalInterface
    public interface ModuleCall<T> {
        T call() throws Throwable;
    }

    public static <T> T withModuleInterface(XposedInterface framework, ModuleCall<T> call)
            throws Throwable {
        if (framework == null || call == null) {
            throw new IllegalArgumentException("Framework and callback are required");
        }
        XposedInterface previous = CURRENT_MODULE.get();
        CURRENT_MODULE.set(framework);
        try {
            return call.call();
        } finally {
            if (previous == null) CURRENT_MODULE.remove();
            else CURRENT_MODULE.set(previous);
        }
    }

    public static XC_MethodHook.Unhook hookMethod(Member method, XC_MethodHook callback) {
        if (!(method instanceof Executable)) {
            throw new IllegalArgumentException("Only methods and constructors can be hooked");
        }
        if (callback == null) throw new IllegalArgumentException("Hook callback is required");
        XposedInterface framework = requireModuleInterface();
        HookKey key = new HookKey(method, callback);
        XposedInterface.HookHandle handle = framework.hook((Executable) method)
                .setPriority(callback.getPriority())
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .intercept(chain -> withModuleInterface(framework, () -> {
                    XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
                    param.method = chain.getExecutable();
                    param.thisObject = chain.getThisObject();
                    param.args = chain.getArgs().toArray();
                    callback.beforeHookedMethod(param);
                    if (!param.isReturnEarly()) {
                        try {
                            param.setResultFromOriginal(chain.proceed(param.args));
                        } catch (Throwable failure) {
                            param.setThrowableFromOriginal(failure);
                        }
                    }
                    callback.afterHookedMethod(param);
                    if (param.getThrowable() != null) throw param.getThrowable();
                    return param.getResult();
                }));

        HookRegistration registration = new HookRegistration(key, handle);
        HOOKS.computeIfAbsent(key, ignored -> new CopyOnWriteArrayList<>()).add(registration);
        return callback.new Unhook(method, registration::unhook);
    }

    public static void unhookMethod(Member method, XC_MethodHook callback) {
        if (method == null || callback == null) return;
        HookKey key = new HookKey(method, callback);
        List<HookRegistration> registrations = HOOKS.remove(key);
        if (registrations == null) return;
        for (HookRegistration registration : registrations) registration.unhookBackend();
    }

    public static Set<XC_MethodHook.Unhook> hookAllMethods(
            Class<?> clazz, String methodName, XC_MethodHook callback) {
        if (clazz == null || methodName == null) {
            throw new IllegalArgumentException("Class and method name are required");
        }
        Set<XC_MethodHook.Unhook> result = new LinkedHashSet<>();
        for (java.lang.reflect.Method method : clazz.getDeclaredMethods()) {
            if (method.getName().equals(methodName)) result.add(hookMethod(method, callback));
        }
        return Collections.unmodifiableSet(result);
    }

    public static Set<XC_MethodHook.Unhook> hookAllConstructors(
            Class<?> clazz, XC_MethodHook callback) {
        if (clazz == null) throw new IllegalArgumentException("Class is required");
        Set<XC_MethodHook.Unhook> result = new LinkedHashSet<>();
        for (java.lang.reflect.Constructor<?> constructor : clazz.getDeclaredConstructors()) {
            result.add(hookMethod(constructor, callback));
        }
        return Collections.unmodifiableSet(result);
    }

    public static Object invokeOriginalMethod(Member method, Object receiver, Object[] args)
            throws Throwable {
        if (!(method instanceof Executable)) {
            throw new IllegalArgumentException("Only methods and constructors can be invoked");
        }
        return LSPlantHookBackend.INSTANCE.invokeOriginal(
                (Executable) method, receiver, args == null ? new Object[0] : args);
    }

    public static void log(String message) {
        Log.i(TAG, message);
    }

    public static void log(Throwable throwable) {
        Log.e(TAG, "Legacy module failure", throwable);
    }

    private static XposedInterface requireModuleInterface() {
        XposedInterface framework = CURRENT_MODULE.get();
        if (framework == null) {
            throw new IllegalStateException(
                    "Legacy Xposed hooks may only be registered while a module callback is active");
        }
        return framework;
    }

    private static final class HookKey {
        private final Member method;
        private final XC_MethodHook callback;

        private HookKey(Member method, XC_MethodHook callback) {
            this.method = method;
            this.callback = callback;
        }

        @Override
        public boolean equals(Object other) {
            if (!(other instanceof HookKey)) return false;
            HookKey key = (HookKey) other;
            return method.equals(key.method) && callback == key.callback;
        }

        @Override
        public int hashCode() {
            return 31 * method.hashCode() + System.identityHashCode(callback);
        }
    }

    private static final class HookRegistration {
        private final HookKey key;
        private final XposedInterface.HookHandle handle;

        private HookRegistration(HookKey key, XposedInterface.HookHandle handle) {
            this.key = key;
            this.handle = handle;
        }

        private void unhook() {
            List<HookRegistration> registrations = HOOKS.get(key);
            if (registrations != null) {
                registrations.remove(this);
                if (registrations.isEmpty()) HOOKS.remove(key, registrations);
            }
            unhookBackend();
        }

        private void unhookBackend() {
            handle.unhook();
        }
    }
}
