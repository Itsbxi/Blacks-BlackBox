package top.niunaijun.blackbox.fake.service.libcore;

import android.os.Process;

import java.lang.reflect.Method;

import black.libcore.io.BRLibcore;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.IOCore;
import top.niunaijun.blackbox.entity.AppConfig;
import top.niunaijun.blackbox.fake.hook.ClassInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.utils.Reflector;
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
        if (method != null && (method.getName().equals("execve") || method.getName().equals("execv"))) {
            if (VirtualRootManager.isCurrentProcessEnabled() && args != null && args.length > 1) {
                String filename = args[0] instanceof String ? (String) args[0] : null;
                String[] argv = args[1] instanceof String[] ? (String[]) args[1] : null;
                boolean su = VirtualRootManager.isSuCommand(filename);
                if (!su && argv != null && argv.length > 0) {
                    su = VirtualRootManager.isSuCommand(argv[0]);
                }
                if (su) {
                    invokeArgs = args.clone();
                    invokeArgs[0] = "/system/bin/sh";
                    invokeArgs[1] = makeVirtualShellArgs(argv);
                }
            }
        }
        if (invokeArgs != null) {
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

    private static String[] makeVirtualShellArgs(String[] suArgs) {
        if (suArgs == null || suArgs.length <= 1) return new String[]{"sh"};
        if ("-c".equals(suArgs[1])) {
            String[] shellArgs = new String[Math.max(3, suArgs.length)];
            shellArgs[0] = "sh";
            shellArgs[1] = "-c";
            shellArgs[2] = suArgs.length > 2 ? suArgs[2] : "";
            if (suArgs.length > 3) {
                System.arraycopy(suArgs, 3, shellArgs, 3, suArgs.length - 3);
            }
            return shellArgs;
        }
        StringBuilder command = new StringBuilder();
        for (int i = 1; i < suArgs.length; i++) {
            if (i > 1) command.append(' ');
            command.append(suArgs[i]);
        }
        return new String[]{"sh", "-c", command.toString()};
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
