package top.niunaijun.blackbox.core.xposed;

import android.content.Context;
import android.content.SharedPreferences;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;

public final class VirtualRootManager {
    private static final String PREF_NAME = "virtual_root_manager";
    private VirtualRootManager() {}

    private static String key(int userId, String packageName) {
        return userId + ":" + packageName;
    }

    public static boolean isEnabled(int userId, String packageName) {
        Context context = BlackBoxCore.getContext();
        if (context == null || packageName == null) return false;
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(key(userId, packageName), false);
    }

    public static boolean isCurrentProcessEnabled() {
        if (!BActivityThread.isThreadInit()) return false;
        return isEnabled(BActivityThread.getUserId(), BActivityThread.getAppPackageName());
    }

    public static void setEnabled(int userId, String packageName, boolean enabled) {
        Context context = BlackBoxCore.getContext();
        if (context == null || packageName == null) return;
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(key(userId, packageName), enabled).apply();
    }

    public static boolean isSuCommand(String command) {
        if (command == null) return false;
        String value = command.trim();
        return value.equals("su") || value.startsWith("/su ") || value.endsWith("/su") ||
                value.equals("su ") || value.startsWith("su ");
    }
}
