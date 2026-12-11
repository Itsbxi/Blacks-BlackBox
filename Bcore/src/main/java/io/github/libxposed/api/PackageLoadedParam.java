package io.github.libxposed.api;

import android.content.pm.ApplicationInfo;

public class PackageLoadedParam implements XposedModuleInterface.PackageLoadedParam {
    public String packageName;
    public String processName;
    public boolean isFirstApplication;
    public ClassLoader classLoader;
    public ApplicationInfo applicationInfo;

    @Override public String getPackageName() { return packageName; }
    @Override public ApplicationInfo getApplicationInfo() { return applicationInfo; }
    @Override public boolean isFirstPackage() { return isFirstApplication; }
    @Override public ClassLoader getDefaultClassLoader() { return classLoader; }
    public ApplicationInfo getApplication() { return applicationInfo; }
    public boolean isFirstApplication() { return isFirstApplication; }
    public ClassLoader getClassLoader() { return classLoader; }
    public String getProcessName() { return processName; }
}
