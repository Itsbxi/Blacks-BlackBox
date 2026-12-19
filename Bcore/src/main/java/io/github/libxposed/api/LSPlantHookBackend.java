package io.github.libxposed.api;

import android.util.Log;

import androidx.annotation.Keep;

import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.core.xposed.ModuleManager;

public final class LSPlantHookBackend implements HookBackend {
    public static final LSPlantHookBackend INSTANCE = new LSPlantHookBackend();

    private static final String TAG = "LSPlantHookBackend";
    private static final AtomicLong NEXT_SEQUENCE = new AtomicLong();
    private static final Map<Executable, HookRecord> HOOKS = new ConcurrentHashMap<>();
    private static final Set<String> DISABLED_MODULES = ConcurrentHashMap.newKeySet();

    private LSPlantHookBackend() {}

    public static void setModuleEnabled(String modulePackageName, boolean enabled) {
        if (modulePackageName == null || modulePackageName.isEmpty()) return;
        if (enabled) DISABLED_MODULES.remove(modulePackageName);
        else DISABLED_MODULES.add(modulePackageName);
    }

    @Override
    public XposedInterface.HookHandle hook(
            String modulePackageName,
            Executable target,
            XposedInterface.Hooker hooker,
            int priority,
            XposedInterface.ExceptionMode exceptionMode,
            String id) {
        if (!(target instanceof Method)) {
            throw new IllegalArgumentException("LSPlant can only hook methods");
        }
        if (hooker == null) throw new IllegalArgumentException("Hooker is required");
        if (exceptionMode == null) throw new IllegalArgumentException("Exception mode is required");
        while (true) {
            HookRecord record = HOOKS.computeIfAbsent(target, key -> new HookRecord((Method) key));
            XposedInterface.HookHandle handle =
                    record.add(modulePackageName, hooker, priority, exceptionMode, id);
            if (handle != null) return handle;
        }
    }

    @Override
    public Object invokeOriginal(Executable target, Object thisObject, Object[] args) throws Throwable {
        if (!(target instanceof Method)) {
            throw new IllegalArgumentException("LSPlant can only invoke methods");
        }
        HookRecord record = HOOKS.get(target);
        if (record != null) return record.invokeOriginal(thisObject, args);
        try {
            return ((Method) target).invoke(thisObject, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Override
    public boolean deoptimize(Executable target) {
        if (!(target instanceof Method)) {
            throw new IllegalArgumentException("LSPlant can only deoptimize methods");
        }
        return NativeCore.deoptimizeMethod((Method) target);
    }

    private static final class HookRecord {
        private final Method target;
        private final Method backup;
        private final Dispatcher dispatcher;
        private final List<Registration> registrations = new ArrayList<>();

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
            if (backup == null) throw new IllegalStateException("LSPlant failed to hook " + target);
            backup.setAccessible(true);
        }

        private synchronized XposedInterface.HookHandle add(
                String modulePackageName,
                XposedInterface.Hooker hooker,
                int priority,
                XposedInterface.ExceptionMode exceptionMode,
                String id) {
            if (HOOKS.get(target) != this) return null;
            String owner = modulePackageName == null ? "" : modulePackageName;
            if (id != null) {
                for (int i = 0; i < registrations.size(); i++) {
                    Registration current = registrations.get(i);
                    if (id.equals(current.id) && Objects.equals(owner, current.modulePackageName)) {
                        current.active = false;
                        registrations.remove(current);
                        break;
                    }
                }
            }
            Registration registration = new Registration(
                    modulePackageName, hooker, priority, exceptionMode, id);
            registrations.add(registration);
            registrations.sort(Comparator
                    .comparingInt((Registration item) -> item.priority).reversed()
                    .thenComparingLong(item -> item.sequence));
            return new HookHandleImpl(this, registration);
        }

        private synchronized XposedInterface.HookHandle replace(
                Registration current, XposedInterface.Hooker hooker) {
            if (!current.active || !registrations.contains(current)) {
                throw new IllegalStateException("Hook handle is no longer active");
            }
            if (hooker == null) throw new IllegalArgumentException("Hooker is required");
            current.active = false;
            Registration replacement = new Registration(
                    current.modulePackageName, hooker, current.priority, current.exceptionMode, current.id);
            registrations.set(registrations.indexOf(current), replacement);
            return new HookHandleImpl(this, replacement);
        }

        private synchronized void remove(Registration registration) {
            if (!registration.active) return;
            registration.active = false;
            registrations.remove(registration);
            if (registrations.isEmpty()) {
                if (!NativeCore.unhookMethod(target)) {
                    registration.active = true;
                    registrations.add(registration);
                    registrations.sort(Comparator
                            .comparingInt((Registration item) -> item.priority).reversed()
                            .thenComparingLong(item -> item.sequence));
                    throw new IllegalStateException("LSPlant failed to unhook " + target);
                }
                HOOKS.remove(target, this);
            }
        }

        private Object dispatch(Object[] rawArgs) throws Throwable {
            Object[] callArgs = rawArgs == null ? new Object[0] : rawArgs;
            Object thisObject = Modifier.isStatic(target.getModifiers()) ? null : callArgs[0];
            int offset = thisObject == null ? 0 : 1;
            Object[] args = Arrays.copyOfRange(callArgs, offset, callArgs.length);
            List<Registration> snapshot;
            synchronized (this) {
                snapshot = new ArrayList<>(registrations);
            }
            return proceed(snapshot, 0, thisObject, args);
        }

        private Object proceed(
                List<Registration> snapshot, int index, Object thisObject, Object[] args) throws Throwable {
            if (index >= snapshot.size()) return invokeOriginal(thisObject, args);
            Registration registration = snapshot.get(index);
            if (DISABLED_MODULES.contains(registration.modulePackageName)) {
                return proceed(snapshot, index + 1, thisObject, args);
            }
            InvocationChain chain = new InvocationChain(this, snapshot, index + 1, thisObject, args);
            try {
                return registration.hooker.intercept(chain);
            } catch (Throwable failure) {
                if (!registration.modulePackageName.isEmpty()) {
                    ModuleManager.reportRuntimeHookFailure(registration.modulePackageName, failure);
                }
                if (registration.exceptionMode == XposedInterface.ExceptionMode.PASSTHROUGH) {
                    throw failure;
                }
                Log.e(TAG, "Hook failed in module " + registration.modulePackageName, failure);
                if (chain.proceeded) {
                    if (chain.proceededFailure != null) throw chain.proceededFailure;
                    return chain.proceededResult;
                }
                return chain.proceed();
            }
        }

        private Object invokeOriginal(Object thisObject, Object[] args) throws Throwable {
            try {
                return backup.invoke(thisObject, args);
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }
    }

    private static final class Registration {
        private final String modulePackageName;
        private final int priority;
        private final XposedInterface.ExceptionMode exceptionMode;
        private final String id;
        private final long sequence = NEXT_SEQUENCE.getAndIncrement();
        private final XposedInterface.Hooker hooker;
        private volatile boolean active = true;

        private Registration(
                String modulePackageName,
                XposedInterface.Hooker hooker,
                int priority,
                XposedInterface.ExceptionMode exceptionMode,
                String id) {
            this.modulePackageName = modulePackageName == null ? "" : modulePackageName;
            this.hooker = hooker;
            this.priority = priority;
            this.exceptionMode = exceptionMode;
            this.id = id;
        }
    }

    private static final class InvocationChain implements XposedInterface.Chain {
        private final HookRecord record;
        private final List<Registration> snapshot;
        private final int nextIndex;
        private final Object thisObject;
        private final Object[] args;
        private boolean proceeded;
        private Object proceededResult;
        private Throwable proceededFailure;

        private InvocationChain(
                HookRecord record,
                List<Registration> snapshot,
                int nextIndex,
                Object thisObject,
                Object[] args) {
            this.record = record;
            this.snapshot = snapshot;
            this.nextIndex = nextIndex;
            this.thisObject = thisObject;
            this.args = args.clone();
        }

        @Override public Executable getExecutable() { return record.target; }
        @Override public Object getThisObject() { return thisObject; }
        @Override public List<Object> getArgs() {
            return Collections.unmodifiableList(Arrays.asList(args.clone()));
        }
        @Override public Object getArg(int index) { return args[index]; }

        @Override
        public Object proceed() throws Throwable {
            return proceed(thisObject, args);
        }

        @Override
        public Object proceed(Object[] newArgs) throws Throwable {
            return proceed(thisObject, newArgs);
        }

        @Override
        public Object proceedWith(Object newThisObject) throws Throwable {
            return proceed(newThisObject, args);
        }

        @Override
        public Object proceedWith(Object newThisObject, Object[] newArgs) throws Throwable {
            return proceed(newThisObject, newArgs);
        }

        private Object proceed(Object receiver, Object[] newArgs) throws Throwable {
            if (newArgs == null) throw new IllegalArgumentException("Arguments must not be null");
            if (!Modifier.isStatic(record.target.getModifiers())
                    && (receiver == null || !record.target.getDeclaringClass().isInstance(receiver))) {
                throw new IllegalArgumentException("Receiver is not an instance of the declaring class");
            }
            proceeded = true;
            try {
                proceededResult = record.proceed(snapshot, nextIndex, receiver, newArgs.clone());
                proceededFailure = null;
                return proceededResult;
            } catch (Throwable failure) {
                proceededFailure = failure;
                throw failure;
            }
        }
    }

    private static final class HookHandleImpl implements XposedInterface.HookHandle {
        private final HookRecord record;
        private final Registration registration;

        private HookHandleImpl(HookRecord record, Registration registration) {
            this.record = record;
            this.registration = registration;
        }

        @Override public Executable getExecutable() { return record.target; }
        @Override public String getId() { return registration.id; }

        @Override
        public void unhook() {
            record.remove(registration);
        }

        @Override
        public XposedInterface.HookHandle replaceHook(XposedInterface.Hooker hooker) {
            return record.replace(registration, hooker);
        }
    }

    // Public: LSPlant's generated LSPHooker_ class (anonymous dex,
    // different runtime package) must be able to access the receiver
    // type; a private Dispatcher caused intermittent IllegalAccessError.
    public static final class Dispatcher {
        private final HookRecord record;

        public Dispatcher(HookRecord record) {
            this.record = record;
        }

        @Keep
        public Object dispatch(Object[] args) throws Throwable {
            return record.dispatch(args);
        }
    }
}
