package io.github.libxposed.api;

public abstract class XposedModule implements XposedModuleInterface {
    protected XposedInterface framework;

    @Override
    public void init(XposedInterface framework) {
        this.framework = framework;
    }

    public abstract void onPackageLoaded(PackageLoadedParam param);
}
