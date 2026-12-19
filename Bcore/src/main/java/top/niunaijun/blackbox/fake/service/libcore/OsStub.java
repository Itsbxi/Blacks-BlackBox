package top.niunaijun.blackbox.fake.service.libcore;

import android.os.Process;

import java.lang.reflect.Method;
import java.io.IOException;
import java.util.Arrays;

import black.libcore.io.BRLibcore;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.IOCore;
import top.niunaijun.blackbox.entity.AppConfig;
import top.niunaijun.blackbox.fake.hook.ClassInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.utils.Reflector;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.core.xposed.SuAuthorizationHooks;
import top.niunaijun.blackbox.core.xposed.SuGrantPolicy;
import top.niunaijun.blackbox.core.xposed.VirtualRootManager;


public class OsStub extends ClassInvocationStub {
    public static final String TAG = "OsStub";
    private Object mBase;

    public OsStub() {
        mBase = BRLibcore.get().os();
    }

    @Override
    protected Object getWho() {
        return mBase;
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        BRLibcore.get()._set_os(proxyInvocation);
    }

    @Override
    protected void onBindMethod() {
    }

    @Override
    public boolean isBadEnv() {
        return BRLibcore.get().os() != getProxyInvocation();
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        Object[] invokeArgs = args;
        boolean suExec = false;
        String suCommand = "";
        if (method != null && (method.getName().equals("execve") || method.getName().equals("execv"))) {
            if (args != null && args.length > 1) {
                String filename = args[0] instanceof String ? (String) args[0] : null;
                String[] argv = args[1] instanceof String[] ? (String[]) args[1] : null;
                suExec = VirtualRootManager.isSuCommand(filename)
                        || (argv != null && argv.length > 0
                        && VirtualRootManager.isSuCommand(argv[0]));
                if (suExec) {
                    suCommand = (filename == null ? "" : filename) + " "
                            + (argv == null ? "" : Arrays.toString(argv));
                }
            }
        }
        if (suExec && !SuAuthorizationHooks.isAuthorizedExecInProgress()) {
            // Fast-fail for guests that never opted into virtual su:
            // deny immediately instead of prompting/blocking startup.
            if (!VirtualRootManager.isCurrentProcessSuOptedInFresh()) {
                throw new IOException("Virtual su request denied");
            }
            SuGrantPolicy policy = VirtualRootManager.requestSuAuthorization(suCommand);
            if (policy == SuGrantPolicy.DENY) throw new IOException("Virtual su request denied");
            boolean previousState = VirtualRootManager.isCurrentProcessEnabledSafe();
            NativeCore.updateVirtualRootState(true,
                    policy == SuGrantPolicy.ONCE || !previousState);
            try {
                return super.invoke(proxy, method, invokeArgs);
            } finally {
                NativeCore.updateVirtualRootState(previousState, false);
            }
        }
        if (!suExec && invokeArgs != null) {
            for (int i = 0; i < invokeArgs.length; i++) {
                if (invokeArgs[i] == null)
                    continue;
                if (invokeArgs[i] instanceof String && ((String) invokeArgs[i]).startsWith("/")) {
                    String orig = (String) invokeArgs[i];
                    invokeArgs[i] = IOCore.get().redirectPath(orig);



                }
            }
        }
        return super.invoke(proxy, method, invokeArgs);
    }

    @ProxyMethod("getuid")
    public static class getuid extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            int callUid = (int) method.invoke(who, args);
            return getFakeUid(callUid);
        }
    }

    @ProxyMethod("stat")
    public static class stat extends MethodHook {

        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            Object invoke = null;
            try {
                invoke = method.invoke(who, args);
            } catch (Throwable e) {
                throw e.getCause();
            }
            Reflector.with(invoke).field("st_uid").set(getFakeUid(-1));
            return invoke;
        }
    }

    private static int getFakeUid(int callUid) {
        if (callUid > 0 && callUid <= Process.FIRST_APPLICATION_UID)
            return callUid;

        AppConfig appConfig = BlackBoxCore.getAppConfig();
        if (appConfig != null && appConfig.buid > 0) {
            return appConfig.buid;
        }

        if (BActivityThread.isThreadInit() && BActivityThread.currentActivityThread().isInit()) {
            return BActivityThread.getBAppId();
        } else {
            return BlackBoxCore.getHostUid();
        }
    }
}
