package io.github.libxposed.api;

import android.app.AppComponentFactory;
import android.content.pm.ApplicationInfo;

public interface XposedModuleInterface {
    interface ModuleLoadedParam {
        boolean isSystemServer();
        String getProcessName();
    }

    interface PackageLoadedParam {
        String getPackageName();
        ApplicationInfo getApplicationInfo();
        boolean isFirstPackage();
        ClassLoader getDefaultClassLoader();
    }

    interface PackageReadyParam extends PackageLoadedParam {
        ClassLoader getClassLoader();
        AppComponentFactory getAppComponentFactory();
    }

    interface SystemServerStartingParam {
        ClassLoader getClassLoader();
    }

    default void init(XposedInterface framework) {}

    default void onModuleLoaded(ModuleLoadedParam param) {}

    default void onPackageLoaded(PackageLoadedParam param) {
        if (param instanceof io.github.libxposed.api.PackageLoadedParam) {
            onPackageLoaded((io.github.libxposed.api.PackageLoadedParam) param);
        }
    }

    default void onPackageReady(PackageReadyParam param) {}

    default void onSystemServerStarting(SystemServerStartingParam param) {}

    @Deprecated
    default void onPackageLoaded(io.github.libxposed.api.PackageLoadedParam param) {}
}
