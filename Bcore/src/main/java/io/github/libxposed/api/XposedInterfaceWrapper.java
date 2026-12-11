package io.github.libxposed.api;

import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;

import java.io.FileNotFoundException;
import java.lang.reflect.Executable;
import java.lang.reflect.Member;

public class XposedInterfaceWrapper implements XposedInterface {
    private XposedInterface base;
    private Runnable detachImpl;

    public final void attachFramework(XposedInterface framework, Runnable detachImpl) {
        if (base != null) throw new IllegalStateException("Framework already attached");
        if (framework == null || detachImpl == null) {
            throw new IllegalArgumentException("Framework and detach callback are required");
        }
        base = framework;
        this.detachImpl = detachImpl;
    }

    public final void detach() {
        requireAttached();
        detachImpl.run();
    }

    private XposedInterface requireAttached() {
        if (base == null) throw new IllegalStateException("Framework not attached");
        return base;
    }

    @Override public final int getApiVersion() { requireAttached(); return base.getApiVersion(); }
    @Override public final String getFrameworkName() { return requireAttached().getFrameworkName(); }
    @Override public final String getFrameworkVersion() { return requireAttached().getFrameworkVersion(); }
    @Override public final long getFrameworkVersionCode() { return requireAttached().getFrameworkVersionCode(); }
    @Override public final long getFrameworkProperties() { return requireAttached().getFrameworkProperties(); }
    @Override public final HookBuilder hook(Executable origin) { return requireAttached().hook(origin); }
    @Override public final boolean deoptimize(Executable executable) {
        return requireAttached().deoptimize(executable);
    }
    @Override public final void log(int priority, String tag, String message) {
        requireAttached().log(priority, tag, message);
    }
    @Override public final void log(int priority, String tag, String message, Throwable throwable) {
        requireAttached().log(priority, tag, message, throwable);
    }
    @Override public final ApplicationInfo getModuleApplicationInfo() {
        return requireAttached().getModuleApplicationInfo();
    }
    @Override public final SharedPreferences getRemotePreferences(String group) {
        return requireAttached().getRemotePreferences(group);
    }
    @Override public final String[] listRemoteFiles() { return requireAttached().listRemoteFiles(); }
    @Override public final ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException {
        return requireAttached().openRemoteFile(name);
    }
    @Override public final HookUnhook hook(Member target, MethodHook callback) {
        return requireAttached().hook(target, callback);
    }
    @Override public final void invokeOrigin(Member target, Object thisObject, Object[] args) throws Throwable {
        requireAttached().invokeOrigin(target, thisObject, args);
    }
    @Override public final XSharedPreferences getSharedPreferences() {
        return requireAttached().getSharedPreferences();
    }
    @Override public final XSharedPreferences getSharedPreferences(String name) {
        return requireAttached().getSharedPreferences(name);
    }
}
