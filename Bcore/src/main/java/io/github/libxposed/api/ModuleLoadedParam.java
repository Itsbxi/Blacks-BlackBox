package io.github.libxposed.api;

public class ModuleLoadedParam implements XposedModuleInterface.ModuleLoadedParam {
    public String modulePackageName;
    public String modulePath;
    public String processName;
    public ClassLoader classLoader;
    public boolean systemServer;

    public String getModulePackageName() { return modulePackageName; }
    public String getModulePath() { return modulePath; }
    public ClassLoader getClassLoader() { return classLoader; }
    @Override public boolean isSystemServer() { return systemServer; }
    @Override public String getProcessName() { return processName; }
}
