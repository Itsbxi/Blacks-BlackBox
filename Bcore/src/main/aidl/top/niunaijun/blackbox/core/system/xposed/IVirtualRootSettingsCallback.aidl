package top.niunaijun.blackbox.core.system.xposed;

interface IVirtualRootSettingsCallback {
    void onVirtualRootSettingChanged(int userId, String packageName, boolean enabled);
}
