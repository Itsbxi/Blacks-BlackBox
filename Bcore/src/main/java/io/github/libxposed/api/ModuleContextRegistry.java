package io.github.libxposed.api;

import android.content.Context;
import android.content.pm.PackageManager;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import top.niunaijun.blackbox.BlackBoxCore;

public final class ModuleContextRegistry {
    private static final Map<String, Context> CONTEXTS = new ConcurrentHashMap<>();

    private ModuleContextRegistry() {}

    public static void register(String packageName, Context context) {
        if (packageName != null && context != null) CONTEXTS.put(packageName, context);
    }

    public static Context resolve(String packageName, Context preferredContext) {
        if (preferredContext != null) return preferredContext;
        Context registered = packageName == null ? null : CONTEXTS.get(packageName);
        if (registered != null) return registered;
        Context hostContext = BlackBoxCore.getContext();
        if (hostContext == null) return null;
        if (packageName == null || packageName.equals(hostContext.getPackageName())) return hostContext;
        try {
            return hostContext.createPackageContext(packageName,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }
}
