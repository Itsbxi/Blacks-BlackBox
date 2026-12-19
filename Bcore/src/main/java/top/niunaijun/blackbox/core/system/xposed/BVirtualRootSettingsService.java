package top.niunaijun.blackbox.core.system.xposed;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.util.Log;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.system.ISystemService;
import top.niunaijun.blackbox.core.xposed.SuGrantPolicy;

public final class BVirtualRootSettingsService extends IVirtualRootSettingsService.Stub
        implements ISystemService {
    private static final String TAG = "VirtualRootSettingsService";
    private static final String PREF_NAME = "virtual_root_manager";
    private static final String KEY_SU_AUDIT = "su_audit";
    private static final String KEY_NOTIFY_ON_SU = "notify_on_su";
    private static final String SU_NOTIFICATION_CHANNEL = "virtual_su";
    private static final int MAX_SU_AUDIT_ENTRIES = 200;
    private static final int SU_PROMPT_TIMEOUT_SECONDS = 30;
    private static final BVirtualRootSettingsService INSTANCE = new BVirtualRootSettingsService();

    private final Object settingsLock = new Object();
    private final java.util.Map<String, PendingSuRequest> pendingSuRequests = new java.util.HashMap<>();
    private final RemoteCallbackList<IVirtualRootSettingsCallback> callbacks =
            new RemoteCallbackList<>();

    private BVirtualRootSettingsService() {}

    public static BVirtualRootSettingsService get() {
        return INSTANCE;
    }

    @Override
    public void systemReady() {}

    @Override
    public boolean isEnabled(int userId, String packageName) {
        validateKey(userId, packageName);
        Context context = requireContext();
        synchronized (settingsLock) {
            return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .getBoolean(key(userId, packageName), false);
        }
    }

    @Override
    public void setEnabled(int userId, String packageName, boolean enabled) {
        validateKey(userId, packageName);
        Context context = requireContext();
        synchronized (settingsLock) {
            boolean saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                    .putBoolean(key(userId, packageName), enabled)
                    .commit();
            if (!saved) throw new IllegalStateException("Unable to persist virtual root setting");
        }
        notifyListeners(userId, packageName, enabled);
    }

    @Override
    public boolean isShizukuEnabled(int userId, String packageName) {
        validateKey(userId, packageName);
        Context context = requireContext();
        synchronized (settingsLock) {
            return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                    .getBoolean(shizukuKey(userId, packageName), false);
        }
    }

    @Override
    public void setShizukuEnabled(int userId, String packageName, boolean enabled) {
        validateKey(userId, packageName);
        Context context = requireContext();
        synchronized (settingsLock) {
            boolean saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                    .putBoolean(shizukuKey(userId, packageName), enabled)
                    .commit();
            if (!saved) throw new IllegalStateException("Unable to persist virtual Shizuku setting");
        }
    }

    private static String shizukuKey(int userId, String packageName) {
        return "shizuku:" + userId + ":" + packageName;
    }

    @Override
    public void registerCallback(IVirtualRootSettingsCallback callback) {
        if (callback == null) throw new IllegalArgumentException("Callback is required");
        callbacks.register(callback);
    }

    @Override
    public void unregisterCallback(IVirtualRootSettingsCallback callback) {
        if (callback != null) callbacks.unregister(callback);
    }

    @Override
    public Bundle getSuGrant(int userId, String packageName) {
        validateKey(userId, packageName);
        synchronized (settingsLock) {
            SharedPreferences prefs = preferences();
            String grantKey = grantKey(userId, packageName);
            int policyValue = prefs.getInt(grantKey, SuGrantPolicy.DENY.getValue());
            long expiresAt = prefs.getLong(expiryKey(userId, packageName), 0);
            boolean hasPolicy = prefs.contains(grantKey);
            if (hasPolicy) SuGrantPolicy.fromValue(policyValue);
            if (hasPolicy && policyValue == SuGrantPolicy.MINUTES.getValue()
                    && expiresAt <= System.currentTimeMillis()) {
                removeGrantLocked(prefs, userId, packageName);
                hasPolicy = false;
                policyValue = SuGrantPolicy.DENY.getValue();
                expiresAt = 0;
            }
            Bundle result = new Bundle();
            result.putInt("policy", policyValue);
            result.putLong("expiresAt", expiresAt);
            result.putBoolean("hasPolicy", hasPolicy);
            return result;
        }
    }

    @Override
    public void setSuGrant(int userId, String packageName, int policyValue, int durationMinutes) {
        validateKey(userId, packageName);
        SuGrantPolicy policy = SuGrantPolicy.fromValue(policyValue);
        long expiresAt = expiryForPolicy(policy, durationMinutes);
        synchronized (settingsLock) {
            saveGrantLocked(preferences(), userId, packageName, policy, expiresAt);
        }
    }

    @Override
    public Bundle beginSuRequest(int userId, String packageName, String command) {
        validateKey(userId, packageName);
        if (command == null) throw new IllegalArgumentException("Command is required");
        synchronized (settingsLock) {
            SharedPreferences prefs = preferences();
            String grantKey = grantKey(userId, packageName);
            if (prefs.contains(grantKey)) {
                SuGrantPolicy policy = SuGrantPolicy.fromValue(prefs.getInt(grantKey, -1));
                long expiresAt = prefs.getLong(expiryKey(userId, packageName), 0);
                if (policy == SuGrantPolicy.MINUTES
                        && !policy.isAllowed(expiresAt, System.currentTimeMillis())) {
                    removeGrantLocked(prefs, userId, packageName);
                } else if (policy == SuGrantPolicy.DENY) {
                    appendSuAuditLocked(prefs, userId, packageName, command, "denied");
                    return suDecision(SuGrantPolicy.DENY, null);
                } else if (policy == SuGrantPolicy.ONCE) {
                    removeGrantLocked(prefs, userId, packageName);
                    appendSuAuditLocked(prefs, userId, packageName, command, "allowed-once");
                    return suDecision(SuGrantPolicy.ONCE, null);
                } else {
                    appendSuAuditLocked(prefs, userId, packageName, command, "allowed-" + policy.name().toLowerCase());
                    return suDecision(policy, null);
                }
            }

            if (prefs.getBoolean(key(userId, packageName), false)) {
                appendSuAuditLocked(prefs, userId, packageName, command, "allowed-always");
                return suDecision(SuGrantPolicy.ALWAYS, null);
            }

            String requestId = UUID.randomUUID().toString();
            pendingSuRequests.put(requestId,
                    new PendingSuRequest(userId, packageName, command));
            Bundle result = suDecision(SuGrantPolicy.DENY, requestId);
            result.putBoolean("promptRequired", true);
            return result;
        }
    }

    @Override
    public Bundle awaitSuRequest(String requestId) {
        if (requestId == null || requestId.isEmpty()) {
            throw new IllegalArgumentException("Request ID is required");
        }
        PendingSuRequest request;
        synchronized (settingsLock) {
            request = pendingSuRequests.get(requestId);
        }
        if (request == null) throw new IllegalArgumentException("Su request is no longer pending");

        boolean interrupted = false;
        try {
            request.decisionReady.await(SU_PROMPT_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            interrupted = true;
        }

        synchronized (settingsLock) {
            if (!request.completed) {
                SharedPreferences prefs = preferences();
                saveGrantLocked(prefs, request.userId, request.packageName, SuGrantPolicy.DENY, 0);
                appendSuAuditLocked(prefs, request.userId, request.packageName,
                        request.command, interrupted ? "denied-interrupted" : "denied-timeout");
                request.policy = SuGrantPolicy.DENY;
                request.completed = true;
            }
            pendingSuRequests.remove(requestId);
        }
        if (interrupted) Thread.currentThread().interrupt();
        return suDecision(request.policy, null);
    }

    @Override
    public boolean resolveSuRequest(String requestId, int policyValue, int durationMinutes) {
        if (requestId == null || requestId.isEmpty()) {
            throw new IllegalArgumentException("Request ID is required");
        }
        SuGrantPolicy policy = SuGrantPolicy.fromValue(policyValue);
        long expiresAt = expiryForPolicy(policy, durationMinutes);
        synchronized (settingsLock) {
            PendingSuRequest request = pendingSuRequests.get(requestId);
            if (request == null || request.completed) return false;
            SharedPreferences prefs = preferences();
            if (policy == SuGrantPolicy.ONCE) {
                removeGrantLocked(prefs, request.userId, request.packageName);
            } else {
                saveGrantLocked(prefs, request.userId, request.packageName, policy, expiresAt);
            }
            appendSuAuditLocked(prefs, request.userId, request.packageName,
                    request.command, "decision-" + policy.name().toLowerCase());
            request.policy = policy;
            request.completed = true;
            request.decisionReady.countDown();
            return true;
        }
    }

    @Override
    public String[] getSuAuditLog() {
        synchronized (settingsLock) {
            List<String> entries = new ArrayList<>(
                    preferences().getStringSet(KEY_SU_AUDIT, Collections.emptySet()));
            Collections.sort(entries);
            Collections.reverse(entries);
            return entries.toArray(new String[0]);
        }
    }

    @Override
    public boolean isNotifyOnSu() {
        synchronized (settingsLock) {
            return preferences().getBoolean(KEY_NOTIFY_ON_SU, false);
        }
    }

    @Override
    public void setNotifyOnSu(boolean enabled) {
        synchronized (settingsLock) {
            boolean saved = preferences().edit().putBoolean(KEY_NOTIFY_ON_SU, enabled).commit();
            if (!saved) throw new IllegalStateException("Unable to persist notify-on-su setting");
        }
    }

    private void notifyListeners(int userId, String packageName, boolean enabled) {
        int count = callbacks.beginBroadcast();
        try {
            for (int i = 0; i < count; i++) {
                try {
                    callbacks.getBroadcastItem(i)
                            .onVirtualRootSettingChanged(userId, packageName, enabled);
                } catch (RemoteException e) {
                    Log.w(TAG, "Unable to notify a process of a virtual root setting change", e);
                }
            }
        } finally {
            callbacks.finishBroadcast();
        }
    }

    private static String key(int userId, String packageName) {
        return userId + ":" + packageName;
    }

    private static String grantKey(int userId, String packageName) {
        return "su_grant|" + key(userId, packageName);
    }

    private static String expiryKey(int userId, String packageName) {
        return grantKey(userId, packageName) + "|expires";
    }

    private static Bundle suDecision(SuGrantPolicy policy, String requestId) {
        Bundle result = new Bundle();
        result.putInt("policy", policy.getValue());
        result.putString("requestId", requestId);
        result.putBoolean("promptRequired", false);
        return result;
    }

    private static long expiryForPolicy(SuGrantPolicy policy, int durationMinutes) {
        if (policy == SuGrantPolicy.MINUTES) {
            return SuGrantPolicy.expiryForMinutes(System.currentTimeMillis(), durationMinutes);
        }
        if (durationMinutes != 0) {
            throw new IllegalArgumentException("Duration is only valid for a timed grant");
        }
        return 0;
    }

    private void saveGrantLocked(
            SharedPreferences prefs, int userId, String packageName,
            SuGrantPolicy policy, long expiresAt) {
        SharedPreferences.Editor editor = prefs.edit().putInt(grantKey(userId, packageName), policy.getValue());
        if (policy == SuGrantPolicy.MINUTES) {
            editor.putLong(expiryKey(userId, packageName), expiresAt);
        } else {
            editor.remove(expiryKey(userId, packageName));
        }
        if (!editor.commit()) throw new IllegalStateException("Unable to persist su grant");
    }

    private void removeGrantLocked(SharedPreferences prefs, int userId, String packageName) {
        if (!prefs.edit().remove(grantKey(userId, packageName))
                .remove(expiryKey(userId, packageName)).commit()) {
            throw new IllegalStateException("Unable to remove su grant");
        }
    }

    private void appendSuAuditLocked(
            SharedPreferences prefs, int userId, String packageName, String command, String result) {
        Set<String> entries = new LinkedHashSet<>(
                prefs.getStringSet(KEY_SU_AUDIT, Collections.emptySet()));
        String sanitizedCommand = command.replace('\n', ' ').replace('\r', ' ').replace('|', ' ');
        if (sanitizedCommand.length() > 120) {
            sanitizedCommand = sanitizedCommand.substring(0, 120);
        }
        entries.add(System.currentTimeMillis() + "|" + userId + "|" + packageName
                + "|" + sanitizedCommand + "|" + result);
        List<String> ordered = new ArrayList<>(entries);
        Collections.sort(ordered);
        while (ordered.size() > MAX_SU_AUDIT_ENTRIES) ordered.remove(0);
        if (!prefs.edit().putStringSet(KEY_SU_AUDIT, new LinkedHashSet<>(ordered)).commit()) {
            throw new IllegalStateException("Unable to persist su audit log");
        }
        if (prefs.getBoolean(KEY_NOTIFY_ON_SU, false)) {
            notifySu(userId, packageName, sanitizedCommand, result);
        }
    }

    private void notifySu(int userId, String packageName, String command, String result) {
        Context context = requireContext();
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
            Log.w(TAG, "Notify-on-su is enabled, but notification permission is not granted");
            return;
        }
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            Log.w(TAG, "Notify-on-su is enabled, but NotificationManager is unavailable");
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                manager.createNotificationChannel(new NotificationChannel(
                        SU_NOTIFICATION_CHANNEL, "Virtual su", NotificationManager.IMPORTANCE_DEFAULT));
            }
            Intent intent = new Intent().setClassName(context.getPackageName(),
                    context.getPackageName() + ".view.superuser.SuperuserManagerActivity")
                    .putExtra("userID", userId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            int pendingIntentFlags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                pendingIntentFlags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent contentIntent = PendingIntent.getActivity(
                    context, packageName.hashCode() ^ userId, intent, pendingIntentFlags);
            Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                    ? new Notification.Builder(context, SU_NOTIFICATION_CHANNEL)
                    : new Notification.Builder(context);
            builder.setSmallIcon(context.getApplicationInfo().icon)
                    .setContentTitle("Virtual su request")
                    .setContentText(packageName + ": " + result + " - " + command)
                    .setAutoCancel(true)
                    .setContentIntent(contentIntent);
            manager.notify(packageName.hashCode() ^ userId, builder.build());
        } catch (RuntimeException e) {
            Log.e(TAG, "Unable to deliver notify-on-su notification", e);
        }
    }

    private static void validateKey(int userId, String packageName) {
        if (userId < 0 || packageName == null || packageName.isEmpty()) {
            throw new IllegalArgumentException("Package name and user ID are required");
        }
    }

    private static Context requireContext() {
        Context context = BlackBoxCore.getContext();
        if (context == null) throw new IllegalStateException("BlackBoxCore context is not initialized");
        return context;
    }

    private static SharedPreferences preferences() {
        return requireContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    private static final class PendingSuRequest {
        final int userId;
        final String packageName;
        final String command;
        final CountDownLatch decisionReady = new CountDownLatch(1);
        SuGrantPolicy policy = SuGrantPolicy.DENY;
        boolean completed;

        PendingSuRequest(int userId, String packageName, String command) {
            this.userId = userId;
            this.packageName = packageName;
            this.command = command;
        }
    }
}
