package top.niunaijun.blackbox.core.system.xposed;

import android.os.Bundle;

interface IModuleStateService {
    Bundle getModules();
    Bundle getModuleState(String packageName);
    boolean saveModuleState(String packageName, in Bundle state);
    boolean removeModuleState(String packageName);
    boolean isModuleEnabled(String packageName);
    void setModuleEnabled(String packageName, boolean enabled);
    void setScopes(String packageName, in String[] scopes);
    boolean isScopedForApplication(String packageName, String targetPackage, int userId);
    void setScopeForApplication(String packageName, String targetPackage, int userId, boolean enabled);
    int recordFailure(String packageName, String targetPackage, String entry,
            String exceptionType, String detail);
    void recordSuccess(String packageName, String targetPackage);
    void appendLog(String message);
    String[] getLogs();
}
