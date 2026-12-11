package io.github.libxposed.api;

public abstract class XposedModule extends XposedInterfaceWrapper implements XposedModuleInterface {
    protected XposedInterface framework;

    @Override
    @Deprecated
    public void init(XposedInterface framework) {
        this.framework = framework;
    }
}
