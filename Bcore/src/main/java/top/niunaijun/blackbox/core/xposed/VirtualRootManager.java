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
    private static final Map<String, Boolean> SU_OPTED_IN_CACHE = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> SHIZUKU_CACHE = new ConcurrentHashMap<>();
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
                    SU_OPTED_IN_CACHE.remove(key(userId, packageName));
                    if (BActivityThread.isThreadInit()
                            && BActivityThread.getUserId() == userId
                            && packageName.equals(BActivityThread.getAppPackageName())) {
                        NativeCore.updateVirtualRootState(enabled);
                        if (enabled) {
                            // Guest opted in after startup: install the
                            // ProcessBuilder su hook now (it is skipped at
                            // bind time for non-opted-in guests). The native
                            // execve hook is only installed at startup, so a
                            // restart is still recommended after enabling.
                            SuAuthorizationHooks.install();
                        }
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

    /** Fail-safe variant: any service/Binder failure means "not enabled". */
    public static boolean isEnabledSafe(int userId, String packageName) {
        try {
            return isEnabled(userId, packageName);
        } catch (Throwable failure) {
            Log.w(TAG, "Virtual root check failed for " + packageName
                    + "; treating as disabled", failure);
            return false;
        }
    }

    public static boolean isCurrentProcessEnabledSafe() {
        if (!BActivityThread.isThreadInit()) return false;
        return isEnabledSafe(BActivityThread.getUserId(), BActivityThread.getAppPackageName());
    }

    /**
     * Whether this guest has opted into virtual su: either the legacy
     * per-app virtual-root toggle is on, or a non-deny su grant exists.
     * Guests that have not opted in must get baseline behaviour: no su
     * hooks at startup and immediate denial instead of a prompt.
     * Result is cached for the startup path; su attempts re-check fresh
     * (see {@link #isSuOptedInFresh}) so grants set while the guest is
     * running still take effect.
     */
    public static boolean isSuOptedIn(int userId, String packageName) {
        if (userId < 0 || packageName == null || packageName.isEmpty()) return false;
        Boolean cached = SU_OPTED_IN_CACHE.get(key(userId, packageName));
        if (cached != null) return cached;
        boolean optedIn = isSuOptedInFresh(userId, packageName);
        SU_OPTED_IN_CACHE.put(key(userId, packageName), optedIn);
        return optedIn;
    }

    public static boolean isSuOptedInFresh(int userId, String packageName) {
        if (userId < 0 || packageName == null || packageName.isEmpty()) return false;
        if (isEnabledSafe(userId, packageName)) return true;
        try {
            Bundle grant = getSuGrant(userId, packageName);
            if (grant == null || !grant.getBoolean("hasPolicy", false)) return false;
            SuGrantPolicy policy = SuGrantPolicy.fromValue(
                    grant.getInt("policy", SuGrantPolicy.DENY.getValue()));
            if (policy == SuGrantPolicy.DENY) return false;
            return policy != SuGrantPolicy.MINUTES
                    || grant.getLong("expiresAt", 0) > System.currentTimeMillis();
        } catch (Throwable failure) {
            Log.w(TAG, "Su grant check failed for " + packageName
                    + "; treating as not opted in", failure);
            return false;
        }
    }

    public static boolean isCurrentProcessSuOptedInFresh() {
        if (!BActivityThread.isThreadInit()) return false;
        return isSuOptedInFresh(BActivityThread.getUserId(), BActivityThread.getAppPackageName());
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
        SU_OPTED_IN_CACHE.remove(key(userId, packageName));
        if (BActivityThread.isThreadInit()
                && BActivityThread.getUserId() == userId
                && packageName.equals(BActivityThread.getAppPackageName())) {
            NativeCore.updateVirtualRootState(enabled);
        }
    }

    /** Virtual Shizuku: per-guest opt-in, fail-safe to disabled. */
    public static boolean isShizukuEnabledSafe(int userId, String packageName) {
        if (userId < 0 || packageName == null || packageName.isEmpty()) return false;
        Boolean cached = SHIZUKU_CACHE.get(key(userId, packageName));
        if (cached != null) return cached;
        boolean enabled;
        try {
            enabled = getService().isShizukuEnabled(userId, packageName);
        } catch (Throwable failure) {
            Log.w(TAG, "Virtual Shizuku check failed for " + packageName
                    + "; treating as disabled", failure);
            return false;
        }
        SHIZUKU_CACHE.put(key(userId, packageName), enabled);
        return enabled;
    }

    public static void setShizukuEnabled(int userId, String packageName, boolean enabled) {
        if (userId < 0 || packageName == null || packageName.isEmpty()) {
            throw new IllegalArgumentException("Package name and user ID are required");
        }
        try {
            getService().setShizukuEnabled(userId, packageName, enabled);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to persist virtual Shizuku setting", e);
        }
        SHIZUKU_CACHE.put(key(userId, packageName), enabled);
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
        SU_OPTED_IN_CACHE.remove(key(userId, packageName));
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
        // Baseline behaviour for guests that never opted into virtual su:
        // deny immediately. Prompting here can block the guest's startup
        // thread for up to SU_PROMPT_TIMEOUT_MILLIS (observed as TikTok
        // stuck loading). Opted-in guests (legacy toggle or grant) keep
        // the full prompt/grant flow below.
        if (!isSuOptedInFresh(userId, packageName)) {
            return SuGrantPolicy.DENY;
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

    /**
     * Register for virtual-root setting changes. Only called for opted-in
     * guests. Never throws: a settings-service failure must degrade to
     * baseline behaviour, not hang or crash guest startup.
     */
    public static void registerCurrentProcess(Context processContext) {
        if (processContext == null) return;
        try {
            IVirtualRootSettingsService settings = getService();
            IBinder binder = settings.asBinder();
            synchronized (SERVICE_LOCK) {
                if (registeredCallbackBinder != binder) {
                    settings.registerCallback(CALLBACK);
                    registeredCallbackBinder = binder;
                }
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Unable to register virtual root invalidation callback", failure);
        }
        if (BActivityThread.isThreadInit()) {
            ENABLED_CACHE.remove(key(BActivityThread.getUserId(), BActivityThread.getAppPackageName()));
        }
        NativeCore.updateVirtualRootState(isCurrentProcessEnabledSafe());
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
            SU_OPTED_IN_CACHE.clear();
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
