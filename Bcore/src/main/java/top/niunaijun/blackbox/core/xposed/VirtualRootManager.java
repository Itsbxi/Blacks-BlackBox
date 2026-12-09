package top.niunaijun.blackbox.core.xposed;

import android.content.Context;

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
        if (context == null) throw new IllegalStateException("BlackBoxCore context is not initialized");
        if (userId < 0 || packageName == null || packageName.isEmpty()) {
            throw new IllegalArgumentException("Package name and user ID are required");
        }
        boolean saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(key(userId, packageName), enabled)
                .commit();
        if (!saved) throw new IllegalStateException("Unable to persist virtual root setting");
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
