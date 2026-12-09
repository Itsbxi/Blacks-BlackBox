package io.github.libxposed.api;

public class PackageLoadedParam {
    public String packageName;
    public String processName;
    public boolean isFirstApplication;
    public ClassLoader classLoader;
}
