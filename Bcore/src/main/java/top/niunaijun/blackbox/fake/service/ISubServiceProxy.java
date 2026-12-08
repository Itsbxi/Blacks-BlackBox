package top.niunaijun.blackbox.fake.service;

import android.os.IBinder;
import android.os.Bundle;
import android.text.TextUtils;
import android.telephony.SubscriptionInfo;
import android.util.Log;

import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.ArrayList;

import black.android.os.BRServiceManager;
import black.com.android.internal.telephony.BRISubStub;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager;
import top.niunaijun.blackbox.fake.device.DeviceSpoofProfile;
import top.niunaijun.blackbox.fake.hook.BinderInvocationStub;
import top.niunaijun.blackbox.fake.hook.MethodHook;
import top.niunaijun.blackbox.fake.hook.ProxyMethod;
import top.niunaijun.blackbox.utils.Slog;

/** Binder-level hook for the "isub" service (com.android.internal.telephony.ISub). */
public class ISubServiceProxy extends BinderInvocationStub {
    public static final String TAG = "ISubSvcProxy";
    private static final String SERVICE_NAME = "isub";

    public ISubServiceProxy() {
        super(BRServiceManager.get().getService(SERVICE_NAME));
    }

    @Override
    protected Object getWho() {
        IBinder binder = BRServiceManager.get().getService(SERVICE_NAME);
        if (binder == null) {
            return null;
        }
        return BRISubStub.get().asInterface(binder);
    }

    @Override
    protected void inject(Object baseInvocation, Object proxyInvocation) {
        replaceSystemService(SERVICE_NAME);
    }

    @Override
    public boolean isBadEnv() {
        return false;
    }

    @ProxyMethod("getActiveSubscriptionInfoList")
    public static class GetActiveSubscriptionInfoList extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            DeviceSpoofProfile profile = enabledSimProfile();
            if (profile == null) {
                return method.invoke(who, args);
            }
            try {
                List<SubscriptionInfo> subscriptions = new ArrayList<>();
                subscriptions.add(createSubscriptionInfo(profile, firstIntArgument(args, 0)));
                return subscriptions;
            } catch (ReflectiveOperationException | IllegalArgumentException e) {
                Log.e(TAG, "Unable to construct spoofed SubscriptionInfo list", e);
                return method.invoke(who, args);
            }
        }
    }

    @ProxyMethod("getActiveSubscriptionInfo")
    public static class GetActiveSubscriptionInfo extends MethodHook {
        @Override
        protected Object hook(Object who, Method method, Object[] args) throws Throwable {
            DeviceSpoofProfile profile = enabledSimProfile();
            if (profile == null) {
                return method.invoke(who, args);
            }
            try {
                return createSubscriptionInfo(profile, firstIntArgument(args, 0));
            } catch (ReflectiveOperationException | IllegalArgumentException e) {
                Log.e(TAG, "Unable to construct spoofed SubscriptionInfo", e);
                return method.invoke(who, args);
            }
        }
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
        try {
            rewriteCallingPackage(args);
            return super.invoke(proxy, method, args);
        } catch (Throwable e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            if (cause instanceof SecurityException || cause instanceof IllegalArgumentException) {
                String msg = cause.getMessage();
                if (msg != null && (msg.contains("does not belong to")
                        || msg.contains("callingPackage")
                        || msg.contains("Calling uid")
                        || msg.contains("Uid "))) {
                    Slog.w(TAG, "UID/package enforcement in isub call " + method.getName() + ", returning safe default: " + msg);
                    return safeReturnValue(method);
                }
            }
            throw e;
        }
    }

    private static void rewriteCallingPackage(Object[] args) {
        if (args == null || args.length == 0) {
            return;
        }

        String vPkg;
        try {
            vPkg = BActivityThread.getAppPackageName();
        } catch (Throwable ignored) {
            return;
        }

        String hostPkg = BlackBoxCore.getHostPkg();
        if (TextUtils.isEmpty(vPkg) || TextUtils.isEmpty(hostPkg) || TextUtils.equals(vPkg, hostPkg)) {
            return;
        }

        for (int i = 0; i < args.length; i++) {
            if (args[i] instanceof String && TextUtils.equals((String) args[i], vPkg)) {
                args[i] = hostPkg;
            }
        }
    }

    private static Object safeReturnValue(Method method) {
        Class<?> rt = method.getReturnType();
        if (rt == null || rt == Void.TYPE) {
            return null;
        }
        if (rt == Boolean.TYPE) {
            return false;
        }
        if (rt == Integer.TYPE) {
            return 0;
        }
        if (rt == Long.TYPE) {
            return 0L;
        }
        if (rt == Float.TYPE) {
            return 0f;
        }
        if (rt == Double.TYPE) {
            return 0d;
        }
        if (rt == String.class) {
            return "";
        }
        if (List.class.isAssignableFrom(rt)) {
            return Collections.emptyList();
        }
        if (rt == Bundle.class) {
            return new Bundle();
        }
        if (rt.isArray()) {
            return Array.newInstance(rt.getComponentType(), 0);
        }
        return null;
    }

    private static DeviceSpoofProfile enabledSimProfile() {
        DeviceSpoofProfile profile = DeviceSpoofManager.getProfileForCurrentUser();
        return profile.simSpoofingEnabled ? profile : null;
    }

    private static int firstIntArgument(Object[] args, int fallback) {
        if (args != null) {
            for (Object arg : args) {
                if (arg instanceof Integer) {
                    return (Integer) arg;
                }
            }
        }
        return fallback;
    }

    private static SubscriptionInfo createSubscriptionInfo(DeviceSpoofProfile profile, int subscriptionId)
            throws ReflectiveOperationException {
        Class<?> builderClass = Class.forName("android.telephony.SubscriptionInfo$Builder");
        Constructor<?> constructor = builderClass.getConstructor();
        Object builder = constructor.newInstance();

        if (profile.operatorCode == null || !profile.operatorCode.matches("\\d{5,6}")) {
            throw new IllegalArgumentException("Invalid MCC+MNC operator code");
        }
        setBuilderValue(builder, new String[]{"setId"}, subscriptionId);
        setBuilderValue(builder, new String[]{"setIccId"}, profile.iccid);
        setBuilderValue(builder, new String[]{"setSimSlotIndex"}, 0);
        setBuilderValue(builder, new String[]{"setDisplayName"}, profile.carrierName);
        setBuilderValue(builder, new String[]{"setCarrierName"}, profile.carrierName);
        setBuilderValue(builder, new String[]{"setNumber"}, profile.phoneNumber);
        setBuilderValue(builder, new String[]{"setCountryIso"}, profile.simCountryIso);
        String mcc = profile.operatorCode.substring(0, 3);
        String mnc = profile.operatorCode.substring(3);
        setBuilderValue(builder, new String[]{"setMccString", "setMcc"}, mcc);
        setBuilderValue(builder, new String[]{"setMncString", "setMnc"}, mnc);

        Method build = builderClass.getMethod("build");
        return (SubscriptionInfo) build.invoke(builder);
    }

    private static void setBuilderValue(Object builder, String[] methodNames, Object value)
            throws ReflectiveOperationException {
        for (String methodName : methodNames) {
            for (Method method : builder.getClass().getMethods()) {
                if (!method.getName().equals(methodName) || method.getParameterTypes().length != 1) {
                    continue;
                }
                Class<?> parameterType = method.getParameterTypes()[0];
                Object argument = value;
                if (parameterType == Integer.TYPE && value instanceof String) {
                    argument = Integer.parseInt((String) value);
                } else if (parameterType != Integer.TYPE && !parameterType.isInstance(value)) {
                    continue;
                }
                try {
                    method.invoke(builder, argument);
                    return;
                } catch (IllegalAccessException | InvocationTargetException e) {
                    throw new ReflectiveOperationException("Failed to invoke " + methodName, e);
                }
            }
        }
        throw new NoSuchMethodException("No compatible builder method: " + String.join("/", methodNames));
    }
}
