package io.github.libxposed.api;

import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.os.ParcelFileDescriptor;
import android.text.TextUtils;

import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import android.util.Log;

import java.lang.reflect.Executable;
import java.lang.reflect.Member;

import top.niunaijun.blackbox.core.xposed.ModuleManager;

public final class ModuleXposedInterface implements XposedInterface {
    private final String modulePackageName;
    private final Context moduleContext;
    private final int userId;
    private final String targetPackageName;

    public ModuleXposedInterface(
            String modulePackageName, Context moduleContext, int userId, String targetPackageName) {
        this.modulePackageName = modulePackageName;
        this.moduleContext = ModuleContextRegistry.resolve(modulePackageName, moduleContext);
        this.userId = userId;
        this.targetPackageName = targetPackageName;
    }

    @Override public String getFrameworkName() { return "BlackBox"; }
    @Override public String getFrameworkVersion() { return "1"; }
    @Override public long getFrameworkVersionCode() { return 1; }
    @Override public long getFrameworkProperties() { return 0; }

    @Override
    public HookBuilder hook(Executable origin) {
        if (origin == null) throw new IllegalArgumentException("Hook target is required");
        return new HookBuilder() {
            private int priority = PRIORITY_DEFAULT;
            private ExceptionMode exceptionMode = ExceptionMode.DEFAULT;
            private String id;

            @Override
            public HookBuilder setPriority(int value) {
                priority = value;
                return this;
            }

            @Override
            public HookBuilder setExceptionMode(ExceptionMode value) {
                if (value == null) throw new IllegalArgumentException("Exception mode is required");
                exceptionMode = value;
                return this;
            }

            @Override
            public HookBuilder setId(String value) {
                id = value;
                return this;
            }

            @Override
            public HookHandle intercept(Hooker hooker) {
                return LSPlantHookBackend.INSTANCE.hook(
                        modulePackageName, origin, hooker, priority, exceptionMode, id);
            }
        };
    }

    @Override
    public boolean deoptimize(Executable executable) {
        if (executable == null) throw new IllegalArgumentException("Executable is required");
        return LSPlantHookBackend.INSTANCE.deoptimize(executable);
    }

    @Override
    public void invokeOrigin(Member target, Object thisObject, Object[] args) throws Throwable {
        if (!(target instanceof Executable)) {
            throw new IllegalArgumentException("Only executables can be invoked through this adapter");
        }
        LSPlantHookBackend.INSTANCE.invokeOriginal((Executable) target, thisObject, args);
    }

    @Override
    public XSharedPreferences getSharedPreferences() {
        return new XSharedPreferences(modulePackageName, moduleContext);
    }

    @Override
    public XSharedPreferences getSharedPreferences(String name) {
        return new XSharedPreferences(modulePackageName, name, moduleContext);
    }

    @Override
    public void log(int priority, String tag, String message) {
        Log.println(priority, TextUtils.isEmpty(tag) ? ModuleManager.TAG : tag, message);
    }

    @Override
    public void log(int priority, String tag, String message, Throwable throwable) {
        Log.println(priority, TextUtils.isEmpty(tag) ? ModuleManager.TAG : tag,
                message + (throwable == null ? "" : "\n" + Log.getStackTraceString(throwable)));
    }

    @Override
    public ApplicationInfo getModuleApplicationInfo() {
        if (moduleContext == null) {
            throw new IllegalStateException("Module package context is unavailable");
        }
        return moduleContext.getApplicationInfo();
    }

    @Override
    public SharedPreferences getRemotePreferences(String group) {
        if (TextUtils.isEmpty(group)) throw new IllegalArgumentException("Preference group is required");
        if (moduleContext == null) {
            throw new IllegalStateException("Module package context is unavailable");
        }
        return moduleContext.getSharedPreferences(group, Context.MODE_PRIVATE);
    }

    // Remote files share the module guest's files dir with
    // VirtualXposedService in the module app process.
    private File remoteFilesDir() throws FileNotFoundException {
        if (moduleContext == null) {
            throw new FileNotFoundException("Module package context is unavailable");
        }
        File dir = new File(moduleContext.getFilesDir(), "blackbox_remote_files");
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File remoteFile(String name) throws FileNotFoundException {
        if (TextUtils.isEmpty(name) || name.contains("/") || name.contains("..")) {
            throw new FileNotFoundException("Invalid remote file name: " + name);
        }
        return new File(remoteFilesDir(), name);
    }

    @Override
    public String[] listRemoteFiles() {
        try {
            String[] names = remoteFilesDir().list();
            return names == null ? new String[0] : names;
        } catch (Throwable t) {
            return new String[0];
        }
    }

    @Override
    public ParcelFileDescriptor openRemoteFile(String name) throws FileNotFoundException {
        File file = remoteFile(name);
        try {
            if (!file.exists()) file.createNewFile();
            return ParcelFileDescriptor.open(file,
                    ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE);
        } catch (IOException e) {
            FileNotFoundException fnf = new FileNotFoundException(e.getMessage());
            fnf.initCause(e);
            throw fnf;
        }
    }

    public String getModulePackageName() { return modulePackageName; }
    public int getUserId() { return userId; }
    public String getTargetPackageName() { return targetPackageName; }
}
