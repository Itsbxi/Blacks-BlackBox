package io.github.libxposed.api;

import android.app.AppComponentFactory;

public class PackageReadyParam extends PackageLoadedParam
        implements XposedModuleInterface.PackageReadyParam {
    public AppComponentFactory appComponentFactory;

    @Override public AppComponentFactory getAppComponentFactory() { return appComponentFactory; }
}
