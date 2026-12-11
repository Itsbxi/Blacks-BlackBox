package io.github.libxposed.api;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;

import java.io.FileNotFoundException;
import java.lang.reflect.Executable;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.List;

public interface XposedInterface {
    int API_101 = 101;
    int API_102 = 102;
    int LIB_API = API_102;

    long PROP_CAP_SYSTEM = 1L;
    long PROP_CAP_REMOTE = 1L << 1;
    long PROP_RT_API_PROTECTION = 1L << 2;

    int PRIORITY_DEFAULT = 50;
    int PRIORITY_LOWEST = Integer.MIN_VALUE;
    int PRIORITY_HIGHEST = Integer.MAX_VALUE;

    enum ExceptionMode {
        DEFAULT,
        PROTECTIVE,
        PASSTHROUGH
    }

    interface Chain {
        Executable getExecutable();
        Object getThisObject();
        List<Object> getArgs();
        Object getArg(int index);
        Object proceed() throws Throwable;
        Object proceed(Object[] args) throws Throwable;
        Object proceedWith(Object thisObject) throws Throwable;
        Object proceedWith(Object thisObject, Object[] args) throws Throwable;
    }

    interface Hooker {
        Object intercept(Chain chain) throws Throwable;
    }

    interface HookHandle {
        Executable getExecutable();
        void unhook();
        String getId();
        HookHandle replaceHook(Hooker hooker);
    }

    interface HookBuilder {
        HookBuilder setPriority(int priority);
        HookBuilder setExceptionMode(ExceptionMode mode);
        HookBuilder setId(String id);
        HookHandle intercept(Hooker hooker);
    }

    @Deprecated
    interface MethodHook {
        void beforeHookedMethod(MethodHookParam param) throws Throwable;
        void afterHookedMethod(MethodHookParam param) throws Throwable;
    }

    @Deprecated
    interface HookUnhook {
        void unhook();
    }

    @Deprecated
    final class MethodHookParam {
        public Member method;
        public Object thisObject;
        public Object[] args;
        private Object result;
        private Throwable throwable;
        private boolean returnEarly;

        public Object getResult() { return result; }
        public void setResult(Object value) {
            result = value;
            throwable = null;
            returnEarly = true;
        }
        public Throwable getThrowable() { return throwable; }
        public void setThrowable(Throwable value) {
            throwable = value;
            returnEarly = true;
        }
    }

    default int getApiVersion() { return LIB_API; }

    String getFrameworkName();

    String getFrameworkVersion();

    long getFrameworkVersionCode();

    long getFrameworkProperties();

    HookBuilder hook(Executable origin);

    boolean deoptimize(Executable executable);

    void log(int priority, String tag, String message);

    void log(int priority, String tag, String message, Throwable throwable);

    ApplicationInfo getModuleApplicationInfo();

    SharedPreferences getRemotePreferences(String group);

    @Deprecated
    default HookUnhook hook(Member target, MethodHook callback) {
        if (!(target instanceof Executable)) {
            throw new IllegalArgumentException("Only methods and constructors can be hooked");
        }
        if (callback == null) throw new IllegalArgumentException("Hook callback is required");
        HookHandle handle = hook((Executable) target).intercept(chain -> {
            MethodHookParam param = new MethodHookParam();
            param.method = chain.getExecutable();
            param.thisObject = chain.getThisObject();
            param.args = chain.getArgs().toArray();
            callback.beforeHookedMethod(param);
            if (!param.returnEarly) {
                try {
                    param.setResult(chain.proceed(param.args));
                } catch (Throwable t) {
                    param.setThrowable(t);
                }
            }
            callback.afterHookedMethod(param);
            if (param.throwable != null) throw param.throwable;
            return param.result;
        });
        return handle::unhook;
    }

    @Deprecated
    default void invokeOrigin(Member target, Object thisObject, Object[] args) throws Throwable {
        if (!(target instanceof Method)) {
            throw new IllegalArgumentException("Only methods can be invoked through this adapter");
        }
        try {
            ((Method) target).invoke(thisObject, args);
        } catch (InvocationTargetException e) {
            throw e.getCause();
        }
    }

    @Deprecated
    default XSharedPreferences getSharedPreferences() {
        throw new UnsupportedOperationException("Legacy preferences are unavailable");
    }

    @Deprecated
    default XSharedPreferences getSharedPreferences(String name) {
        throw new UnsupportedOperationException("Legacy preferences are unavailable");
    }

    default String[] listRemoteFiles() {
        throw new UnsupportedOperationException("Remote files are unavailable in this embedded framework");
    }

    default ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException {
        throw new UnsupportedOperationException("Remote files are unavailable in this embedded framework");
    }

    default boolean deoptimize(Method method) {
        return deoptimize((Executable) method);
    }
}
