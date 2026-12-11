package top.niunaijun.blackbox.core.xposed;

import android.content.Context;
import android.content.Intent;
import android.os.IBinder;
import android.os.RemoteException;
import android.os.Bundle;
import android.util.Log;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.core.system.ServiceManager;
import top.niunaijun.blackbox.core.system.xposed.IVirtualRootSettingsCallback;
import top.niunaijun.blackbox.core.system.xposed.IVirtualRootSettingsService;

public final class VirtualRootManager {
    private static final String TAG = "VirtualRootManager";
    public static final long SU_PROMPT_TIMEOUT_MILLIS = 30_000L;
    private static final Map<String, Boolean> ENABLED_CACHE = new ConcurrentHashMap<>();
    private static final Object SERVICE_LOCK = new Object();
    private static volatile IBinder serviceBinder;
    private static volatile IVirtualRootSettingsService service;
    private static volatile IBinder registeredCallbackBinder;
    private static IBinder.DeathRecipient serviceDeathRecipient;

    private static final IVirtualRootSettingsCallback CALLBACK =
            new IVirtualRootSettingsCallback.Stub() {
                @Override
                public void onVirtualRootSettingChanged(
                        int userId, String packageName, boolean enabled) {
                    ENABLED_CACHE.put(key(userId, packageName), enabled);
                    if (BActivityThread.isThreadInit()
                            && BActivityThread.getUserId() == userId
                            && packageName.equals(BActivityThread.getAppPackageName())) {
                        NativeCore.updateVirtualRootState(enabled);
                    }
                }
            };

    private VirtualRootManager() {}

    private static String key(int userId, String packageName) {
        return userId + ":" + packageName;
    }

    public static boolean isEnabled(int userId, String packageName) {
        if (userId < 0 || packageName == null || packageName.isEmpty()) return false;
        Boolean cached = ENABLED_CACHE.get(key(userId, packageName));
        if (cached != null) return cached;
        try {
            boolean enabled = getService().isEnabled(userId, packageName);
            ENABLED_CACHE.put(key(userId, packageName), enabled);
            return enabled;
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to read virtual root setting", e);
        }
    }

    public static boolean isCurrentProcessEnabled() {
        if (!BActivityThread.isThreadInit()) return false;
        return isEnabled(BActivityThread.getUserId(), BActivityThread.getAppPackageName());
    }

    public static void setEnabled(int userId, String packageName, boolean enabled) {
        if (userId < 0 || packageName == null || packageName.isEmpty()) {
            throw new IllegalArgumentException("Package name and user ID are required");
        }
        try {
            getService().setEnabled(userId, packageName, enabled);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to persist virtual root setting", e);
        }
        ENABLED_CACHE.put(key(userId, packageName), enabled);
        if (BActivityThread.isThreadInit()
                && BActivityThread.getUserId() == userId
                && packageName.equals(BActivityThread.getAppPackageName())) {
            NativeCore.updateVirtualRootState(enabled);
        }
    }

    public static Bundle getSuGrant(int userId, String packageName) {
        try {
            return getService().getSuGrant(userId, packageName);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to read virtual su grant", e);
        }
    }

    public static void setSuGrant(
            int userId, String packageName, SuGrantPolicy policy, int durationMinutes) {
        if (policy == null) throw new IllegalArgumentException("Grant policy is required");
        try {
            getService().setSuGrant(userId, packageName, policy.getValue(), durationMinutes);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to persist virtual su grant", e);
        }
    }

    public static SuGrantPolicy requestSuAuthorization(String command) {
        if (!BActivityThread.isThreadInit()) {
            throw new IllegalStateException("Virtual app process is not initialized");
        }
        int userId = BActivityThread.getUserId();
        String packageName = BActivityThread.getAppPackageName();
        if (packageName == null || packageName.isEmpty()) {
            throw new IllegalStateException("Virtual app package is unavailable");
        }
        try {
            IVirtualRootSettingsService settings = getService();
            Bundle request = settings.beginSuRequest(userId, packageName, command);
            if (!request.getBoolean("promptRequired", false)) {
                return SuGrantPolicy.fromValue(request.getInt("policy", SuGrantPolicy.DENY.getValue()));
            }

            String requestId = request.getString("requestId");
            if (requestId == null || requestId.isEmpty()) {
                throw new IllegalStateException("Su prompt request has no ID");
            }
            Context context = BlackBoxCore.getContext();
            if (context == null) throw new IllegalStateException("BlackBoxCore context is not initialized");
            Intent prompt = new Intent()
                    .setClassName(context.getPackageName(),
                            context.getPackageName() + ".view.superuser.SuRequestActivity")
                    .putExtra("requestId", requestId)
                    .putExtra("userId", userId)
                    .putExtra("packageName", packageName)
                    .putExtra("command", command)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            try {
                context.startActivity(prompt);
            } catch (RuntimeException e) {
                try {
                    settings.resolveSuRequest(
                            requestId, SuGrantPolicy.DENY.getValue(), 0);
                } catch (RemoteException resolveFailure) {
                    e.addSuppressed(resolveFailure);
                }
                throw new IllegalStateException("Unable to show virtual su prompt", e);
            }
            Bundle decision = settings.awaitSuRequest(requestId);
            return SuGrantPolicy.fromValue(
                    decision.getInt("policy", SuGrantPolicy.DENY.getValue()));
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to authorize virtual su request", e);
        }
    }

    public static boolean resolveSuRequest(
            String requestId, SuGrantPolicy policy, int durationMinutes) {
        if (policy == null) throw new IllegalArgumentException("Grant policy is required");
        try {
            return getService().resolveSuRequest(
                    requestId, policy.getValue(), durationMinutes);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to resolve virtual su request", e);
        }
    }

    public static String[] getSuAuditLog() {
        try {
            return getService().getSuAuditLog();
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to read virtual su audit log", e);
        }
    }

    public static boolean isNotifyOnSu() {
        try {
            return getService().isNotifyOnSu();
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to read notify-on-su setting", e);
        }
    }

    public static void setNotifyOnSu(boolean enabled) {
        try {
            getService().setNotifyOnSu(enabled);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to update notify-on-su setting", e);
        }
    }

    public static void registerCurrentProcess(Context processContext) {
        if (processContext == null) throw new IllegalArgumentException("Process context is required");
        IVirtualRootSettingsService settings = getService();
        IBinder binder = settings.asBinder();
        synchronized (SERVICE_LOCK) {
            if (registeredCallbackBinder != binder) {
                try {
                    settings.registerCallback(CALLBACK);
                    registeredCallbackBinder = binder;
                } catch (RemoteException e) {
                    throw new IllegalStateException("Unable to register virtual root invalidation callback", e);
                }
            }
        }
        if (BActivityThread.isThreadInit()) {
            ENABLED_CACHE.remove(key(BActivityThread.getUserId(), BActivityThread.getAppPackageName()));
        }
        NativeCore.updateVirtualRootState(isCurrentProcessEnabled());
    }

    private static IVirtualRootSettingsService getService() {
        IBinder binder = BlackBoxCore.get().getService(ServiceManager.VIRTUAL_ROOT_SETTINGS);
        if (binder == null || !binder.isBinderAlive()) {
            throw new IllegalStateException("Virtual root settings service is unavailable");
        }
        synchronized (SERVICE_LOCK) {
            if (serviceBinder == binder && service != null) return service;
            if (serviceBinder != null && serviceDeathRecipient != null) {
                try {
                    serviceBinder.unlinkToDeath(serviceDeathRecipient, 0);
                } catch (RuntimeException e) {
                    Log.w(TAG, "Unable to unlink the previous settings service death recipient", e);
                }
            }
            IVirtualRootSettingsService resolved =
                    IVirtualRootSettingsService.Stub.asInterface(binder);
            IBinder.DeathRecipient deathRecipient = () -> onServiceDied(binder);
            try {
                binder.linkToDeath(deathRecipient, 0);
            } catch (RemoteException e) {
                throw new IllegalStateException("Virtual root settings service died", e);
            }
            serviceBinder = binder;
            service = resolved;
            serviceDeathRecipient = deathRecipient;
            return resolved;
        }
    }

    private static void onServiceDied(IBinder deadBinder) {
        synchronized (SERVICE_LOCK) {
            if (serviceBinder != deadBinder) return;
            serviceBinder = null;
            service = null;
            registeredCallbackBinder = null;
            serviceDeathRecipient = null;
            ENABLED_CACHE.clear();
        }
        NativeCore.updateVirtualRootState(false);
        Log.w(TAG, "Virtual root settings service died; cached access was disabled");
    }

    public static boolean isSuCommand(String command) {
        if (command == null) return false;
        String value = command.trim();
        if (value.isEmpty()) return false;
        int separator = 0;
        while (separator < value.length() && !Character.isWhitespace(value.charAt(separator))) separator++;
        String executable = value.substring(0, separator);
        int slash = executable.lastIndexOf('/');
        String name = slash < 0 ? executable : executable.substring(slash + 1);
        return "su".equals(name);
    }
}
