package top.niunaijun.blackbox.core.system.xposed;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.RemoteCallbackList;
import android.os.RemoteException;
import android.util.Log;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.system.ISystemService;

public final class BVirtualRootSettingsService extends IVirtualRootSettingsService.Stub
        implements ISystemService {
    private static final String TAG = "VirtualRootSettingsService";
    private static final String PREF_NAME = "virtual_root_manager";
    private static final BVirtualRootSettingsService INSTANCE = new BVirtualRootSettingsService();

    private final Object settingsLock = new Object();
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
    public void registerCallback(IVirtualRootSettingsCallback callback) {
        if (callback == null) throw new IllegalArgumentException("Callback is required");
        callbacks.register(callback);
    }

    @Override
    public void unregisterCallback(IVirtualRootSettingsCallback callback) {
        if (callback != null) callbacks.unregister(callback);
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
}
