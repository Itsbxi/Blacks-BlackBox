package top.niunaijun.blackbox.core.system.xposed;

import android.os.Bundle;
import top.niunaijun.blackbox.core.system.xposed.IVirtualRootSettingsCallback;

interface IVirtualRootSettingsService {
    boolean isEnabled(int userId, String packageName);
    void setEnabled(int userId, String packageName, boolean enabled);
    void registerCallback(IVirtualRootSettingsCallback callback);
    void unregisterCallback(IVirtualRootSettingsCallback callback);
    Bundle getSuGrant(int userId, String packageName);
    void setSuGrant(int userId, String packageName, int policy, int durationMinutes);
    Bundle beginSuRequest(int userId, String packageName, String command);
    Bundle awaitSuRequest(String requestId);
    boolean resolveSuRequest(String requestId, int policy, int durationMinutes);
    String[] getSuAuditLog();
    boolean isNotifyOnSu();
    void setNotifyOnSu(boolean enabled);
    boolean isShizukuEnabled(int userId, String packageName);
    void setShizukuEnabled(int userId, String packageName, boolean enabled);
}
