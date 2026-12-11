package io.github.libxposed.api;

import androidx.annotation.Keep;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import top.niunaijun.blackbox.core.NativeCore;

public final class LSPlantHookBackend implements HookBackend {
    private static final Map<Method, HookRecord> HOOKS = new ConcurrentHashMap<>();

    @Override
    public XposedInterface.HookUnhook hook(Member target, XposedInterface.MethodHook callback) {
        if (!(target instanceof Method)) {
            throw new IllegalArgumentException("LSPlant can only hook methods");
        }
        if (callback == null) {
            throw new IllegalArgumentException("Hook callback is required");
        }
        Method method = (Method) target;
        HookRecord record = HOOKS.computeIfAbsent(method, HookRecord::new);
        return record.add(callback);
    }

    @Override
    public Object invokeOriginal(Member target, Object thisObject, Object[] args) throws Throwable {
        if (!(target instanceof Method)) {
            throw new IllegalArgumentException("LSPlant can only invoke methods");
        }
        HookRecord record = HOOKS.get(target);
        if (record != null) {
            return record.invokeOriginal(thisObject, args);
        }
        Method method = (Method) target;
        method.setAccessible(true);
        try {
            return method.invoke(thisObject, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Override
    public boolean deoptimize(Member target) {
        if (!(target instanceof Method)) {
            throw new IllegalArgumentException("LSPlant can only deoptimize methods");
        }
        return NativeCore.deoptimizeMethod((Method) target);
    }

    private static final class HookRecord {
        private final Method target;
        private final Method backup;
        private final Dispatcher dispatcher;
        private final List<XposedInterface.MethodHook> callbacks = new ArrayList<>();

        private HookRecord(Method target) {
            this.target = target;
            dispatcher = new Dispatcher(this);
            try {
                Method callback = Dispatcher.class.getDeclaredMethod("dispatch", Object[].class);
                callback.setAccessible(true);
                backup = NativeCore.hookMethod(target, dispatcher, callback);
            } catch (NoSuchMethodException e) {
                throw new IllegalStateException("Unable to prepare LSPlant callback", e);
            }
            if (backup == null) {
                throw new IllegalStateException("LSPlant failed to hook " + target);
            }
            backup.setAccessible(true);
        }

        private XposedInterface.HookUnhook add(XposedInterface.MethodHook callback) {
            synchronized (callbacks) {
                callbacks.add(callback);
            }
            AtomicBoolean active = new AtomicBoolean(true);
            return () -> {
                if (!active.compareAndSet(true, false)) return;
                synchronized (callbacks) {
                    if (!callbacks.remove(callback)) return;
                    if (callbacks.isEmpty()) {
                        if (!NativeCore.unhookMethod(target)) {
                            callbacks.add(callback);
                            active.set(true);
                            throw new IllegalStateException("LSPlant failed to unhook " + target);
                        }
                        HOOKS.remove(target, this);
                    }
                }
            };
        }

        private Object dispatch(Object[] rawArgs) throws Throwable {
            Object thisObject = Modifier.isStatic(target.getModifiers()) ? null : rawArgs[0];
            int offset = thisObject == null ? 0 : 1;
            Object[] args = Arrays.copyOfRange(rawArgs, offset, rawArgs.length);
            XposedInterface.MethodHookParam param = new XposedInterface.MethodHookParam();
            param.method = target;
            param.thisObject = thisObject;
            param.args = args;

            List<XposedInterface.MethodHook> snapshot;
            synchronized (callbacks) {
                snapshot = new ArrayList<>(callbacks);
            }
            for (XposedInterface.MethodHook callback : snapshot) {
                callback.beforeHookedMethod(param);
            }

            if (!param.shouldReturnEarly()) {
                try {
                    param.setResult(invokeOriginal(param.thisObject, param.args));
                } catch (Throwable t) {
                    param.setThrowable(t);
                }
            }

            for (int i = snapshot.size() - 1; i >= 0; i--) {
                snapshot.get(i).afterHookedMethod(param);
            }
            if (param.getThrowable() != null) {
                throw param.getThrowable();
            }
            return param.getResult();
        }

        private Object invokeOriginal(Object thisObject, Object[] args) throws Throwable {
            try {
                return backup.invoke(thisObject, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }

    private static final class Dispatcher {
        private final HookRecord record;

        private Dispatcher(HookRecord record) {
            this.record = record;
        }

        @Keep
        public Object dispatch(Object[] args) throws Throwable {
            return record.dispatch(args);
        }
    }
}
