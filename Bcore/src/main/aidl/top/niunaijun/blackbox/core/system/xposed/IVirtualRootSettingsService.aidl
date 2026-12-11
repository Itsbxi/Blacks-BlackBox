package top.niunaijun.blackbox.core.system.xposed;

import top.niunaijun.blackbox.core.system.xposed.IVirtualRootSettingsCallback;

interface IVirtualRootSettingsService {
    boolean isEnabled(int userId, String packageName);
    void setEnabled(int userId, String packageName, boolean enabled);
    void registerCallback(IVirtualRootSettingsCallback callback);
    void unregisterCallback(IVirtualRootSettingsCallback callback);
}
