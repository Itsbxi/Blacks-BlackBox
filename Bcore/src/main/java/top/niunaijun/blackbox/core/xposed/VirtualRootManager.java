package top.niunaijun.blackbox.core.xposed;

import android.content.Context;
import android.content.BroadcastReceiver;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.NativeCore;

public final class VirtualRootManager {
    private static final String PREF_NAME = "virtual_root_manager";
    private static final String ACTION_ROOT_SETTING_CHANGED =
            "top.niunaijun.blackbox.action.VIRTUAL_ROOT_SETTING_CHANGED";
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
        Intent intent = new Intent(ACTION_ROOT_SETTING_CHANGED)
                .setPackage(context.getPackageName());
        context.sendBroadcast(intent);
        if (BActivityThread.isThreadInit()
                && BActivityThread.getUserId() == userId
                && packageName.equals(BActivityThread.getAppPackageName())) {
            NativeCore.updateVirtualRootState(enabled);
        }
    }

    public static void registerCurrentProcess(Context processContext) {
        if (processContext == null) return;
        Context context = processContext.getApplicationContext();
        if (context == null) context = processContext;
        IntentFilter filter = new IntentFilter(ACTION_ROOT_SETTING_CHANGED);
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context ignored, Intent intent) {
                NativeCore.updateVirtualRootState(isCurrentProcessEnabled());
            }
        };
        if (Build.VERSION.SDK_INT >= 33) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            context.registerReceiver(receiver, filter);
        }
        NativeCore.updateVirtualRootState(isCurrentProcessEnabled());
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
