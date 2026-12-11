package io.github.libxposed.api;

import java.lang.reflect.Method;

public final class Api102SampleModule extends XposedModule {
    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        log(android.util.Log.INFO, "Api102Sample", param.getProcessName());
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        getRemotePreferences("sample").getBoolean("enabled", false);
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        getFrameworkName();
        getFrameworkVersion();
    }

    public HookHandle installHook(Method target) {
        deoptimize(target);
        return hook(target)
                .setPriority(PRIORITY_DEFAULT)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .setId("sample-hook")
                .intercept(Chain::proceed);
    }
}
