package top.niunaijun.blackbox.core.xposed;

import android.app.Application;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.text.TextUtils;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import io.github.libxposed.service.HookedProcess;
import io.github.libxposed.service.IHotReloadCallback;
import io.github.libxposed.service.IXposedScopeCallback;
import io.github.libxposed.service.IXposedService;

/**
 * Virtual libxposed service (IXposedService, API 102) for module apps
 * running as BlackBox guests.
 *
 * Modern modules (e.g. Toki, API 102) detect activation in their own app
 * process through the libxposed service library: the framework delivers an
 * IXposedService binder to io.github.libxposed.service.XposedServiceHelper
 * and the module UI flips to "Active" when onServiceBind fires. Without
 * this binder the module forever reports "Inactive" even when enabled and
 * scoped, and its settings / feature-status report (remote preferences)
 * never reach the hooked target.
 *
 * Delivery mirrors the Virtual Shizuku pattern: before Application.onCreate,
 * only when the guest package is itself an enabled module, reflectively call
 * the guest's XposedServiceHelper.onBinderReceived(IBinder).
 *
 * Cross-classloader note: the binder must NOT expose a local interface.
 * Our IXposedService class is loaded by the host classloader while the
 * module app has its own copy of the libxposed service classes; if
 * queryLocalInterface returned our Stub, the module's
 * IXposedService.Stub.asInterface() would try to cast it to its own
 * interface type and fail. Returning null forces a Binder proxy, and the
 * generated Stub.onTransact speaks the exact upstream wire protocol.
 * Callbacks are invoked by manual transact for the same reason.
 *
 * Remote preferences/files are backed by the module guest's own data
 * directory -- the same backing store ModuleXposedInterface uses in the
 * hooked target via createPackageContext(modulePackage) -- so settings
 * written in the module app are read by the hook in the target, and the
 * hook's feature-status report is read back by the module app.
 */
public final class VirtualXposedService extends IXposedService.Stub {
    private static final String TAG = "VirtualXposedService";
    private static final String SCOPE_CALLBACK_DESCRIPTOR =
            "io.github.libxposed.service.IXposedScopeCallback";
    private static final String HOT_RELOAD_CALLBACK_DESCRIPTOR =
            "io.github.libxposed.service.IHotReloadCallback";
    static final String REMOTE_FILES_DIR = "blackbox_remote_files";

    private final Application application;
    private final String modulePackage;
    private final int userId;
    // Activation diagnostics: log each distinct service query once so
    // the activation log shows whether the module app actually asked
    // the service for api/framework/scope after binder delivery
    // (Toki showed Inactive despite delivery, build-31).
    private final Set<String> loggedQueries =
            java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());

    private void logQuery(String query, String result) {
        if (loggedQueries.add(query)) {
            ModuleManager.appendLog(modulePackage + ": XposedService query "
                    + query + " -> " + result);
        }
    }

    private VirtualXposedService(Application application, String modulePackage, int userId) {
        this.application = application;
        this.modulePackage = modulePackage;
        this.userId = userId;
    }

    @Override
    public android.os.IInterface queryLocalInterface(String descriptor) {
        // Force Binder-proxy path in the module app; see class doc.
        return null;
    }

    /**
     * Deliver the virtual service binder if this guest is itself an
     * enabled module. Called before Application.onCreate. Fail-safe:
     * any failure leaves the guest at baseline startup.
     */
    public static void installIfModuleApp(Application application, String packageName, int userId) {
        try {
            if (application == null || TextUtils.isEmpty(packageName)) return;
            ModuleManager.ModuleInfo self = null;
            for (ModuleManager.ModuleInfo module : ModuleManager.getModules()) {
                if (packageName.equals(module.packageName)) {
                    self = module;
                    break;
                }
            }
            if (self == null) return;
            if (!self.enabled) {
                // Auto-disable after repeated load failures lands here:
                // no binder, module UI stays "Inactive". Re-enabling in
                // Modules resets the failure count (setModuleEnabled).
                Log.w(TAG, packageName + " is a disabled module; "
                        + "XposedService binder not delivered");
                ModuleManager.appendLog(packageName
                        + ": XposedService not delivered (module disabled; "
                        + "re-enable it in Modules to reset load failures)");
                return;
            }

            Class<?> helper = findServiceHelper(application);
            if (helper == null) {
                // Modern modules compile against libxposed service
                // compileOnly: Toki 1.0.4 references XposedServiceHelper
                // but does not define it, expecting the framework to
                // inject the service classes into the module app
                // process (as real LSPosed does). Inject the BlackBox
                // host dex (which contains io.github.libxposed.*) into
                // the guest classloader, appended after the guest's own
                // dex elements so guest classes still win.
                injectHostDex(application);
                helper = findServiceHelper(application);
            }
            if (helper == null) {
                Log.w(TAG, packageName + " is an enabled module but "
                        + "XposedServiceHelper is still unavailable after host dex injection");
                ModuleManager.appendLog(packageName
                        + ": XposedServiceHelper unavailable after host dex injection");
                return;
            }
            VirtualXposedService service =
                    new VirtualXposedService(application, packageName, userId);
            // onBinderReceived is package-private upstream.
            Method onBinderReceived = helper.getDeclaredMethod("onBinderReceived", IBinder.class);
            onBinderReceived.setAccessible(true);
            onBinderReceived.invoke(null, service);
            Log.i(TAG, "Virtual XposedService binder delivered to " + packageName);
            ModuleManager.appendLog(packageName + ": XposedService binder delivered (activation)"
                    + " helperLoader=" + helper.getClassLoader()
                    + " guestLoader=" + application.getClassLoader()
                    + " sameLoader=" + (helper.getClassLoader() == application.getClassLoader()));
        } catch (Throwable t) {
            Log.w(TAG, "Virtual XposedService install failed for " + packageName, t);
            try {
                ModuleManager.appendLog(packageName + ": XposedService delivery failed ("
                        + t.getClass().getSimpleName() + ": " + t.getMessage() + ")");
            } catch (Throwable ignored) {
            }
        }
    }

    private static Class<?> findServiceHelper(Application application) {
        try {
            return Class.forName("io.github.libxposed.service.XposedServiceHelper",
                    false, application.getClassLoader());
        } catch (Throwable e) {
            return null;
        }
    }

    /**
     * Append the BlackBox host APK dex elements to the guest
     * classloader so framework classes (io.github.libxposed.api/service,
     * de.robv.android.xposed) resolve in the module app process.
     * Only called for enabled module apps, before Application.onCreate.
     */
    private static void injectHostDex(Application application) {
        try {
            String hostApk = application.getPackageManager()
                    .getApplicationInfo(application.getPackageName(), 0).sourceDir;
            // In a guest process the package manager is virtualized and
            // sourceDir points at the guest APK; the host APK path comes
            // from the host context instead.
            android.content.Context hostContext =
                    top.niunaijun.blackbox.BlackBoxCore.getContext();
            if (hostContext != null) {
                hostApk = hostContext.getPackageCodePath();
            }
            if (TextUtils.isEmpty(hostApk)) return;
            ClassLoader loader = application.getClassLoader();
            java.lang.reflect.Field pathListField =
                    Class.forName("dalvik.system.BaseDexClassLoader")
                            .getDeclaredField("pathList");
            pathListField.setAccessible(true);
            Object pathList = pathListField.get(loader);
            if (pathList == null) return;
            java.util.ArrayList<java.io.File> files = new java.util.ArrayList<>();
            files.add(new java.io.File(hostApk));
            java.util.ArrayList<java.io.IOException> suppressed = new java.util.ArrayList<>();
            java.io.File optimizedDir = null;
            try {
                optimizedDir = application.getCodeCacheDir();
            } catch (Throwable ignored) {
            }
            Object[] newElements = makeDexElements(pathList, files, optimizedDir, suppressed);
            for (java.io.IOException e : suppressed) {
                Log.w(TAG, "Host dex open failed: " + e.getMessage());
            }
            if (newElements == null || newElements.length == 0) return;
            java.lang.reflect.Field dexElementsField =
                    pathList.getClass().getDeclaredField("dexElements");
            dexElementsField.setAccessible(true);
            Object[] original = (Object[]) dexElementsField.get(pathList);
            Object[] combined = (Object[]) java.lang.reflect.Array.newInstance(
                    original.getClass().getComponentType(),
                    original.length + newElements.length);
            System.arraycopy(original, 0, combined, 0, original.length);
            System.arraycopy(newElements, 0, combined, original.length, newElements.length);
            dexElementsField.set(pathList, combined);
            Log.i(TAG, "Injected host dex (" + newElements.length
                    + " elements) into module app classloader");
        } catch (Throwable t) {
            Log.w(TAG, "Host dex injection failed", t);
        }
    }

    private static Object[] makeDexElements(Object dexPathList,
                                            java.util.ArrayList<java.io.File> files,
                                            java.io.File optimizedDirectory,
                                            java.util.ArrayList<java.io.IOException> suppressed)
            throws Exception {
        Class<?> cls = dexPathList.getClass();
        try {
            Method m = cls.getDeclaredMethod("makePathElements",
                    java.util.List.class, java.io.File.class, java.util.List.class);
            m.setAccessible(true);
            return (Object[]) m.invoke(dexPathList, files, optimizedDirectory, suppressed);
        } catch (NoSuchMethodException ignored) {
        }
        Method m = cls.getDeclaredMethod("makeDexElements",
                java.util.ArrayList.class, java.io.File.class, java.util.ArrayList.class);
        m.setAccessible(true);
        return (Object[]) m.invoke(dexPathList, files, optimizedDirectory, suppressed);
    }

    // ---- framework details ----

    @Override
    public int getApiVersion() {
        logQuery("getApiVersion", String.valueOf(IXposedService.API_102));
        return IXposedService.API_102;
    }

    @Override
    public String getFrameworkName() {
        logQuery("getFrameworkName", "BlackBox");
        return "BlackBox";
    }

    @Override
    public String getFrameworkVersion() {
        return "1.0";
    }

    @Override
    public long getFrameworkVersionCode() {
        return 1;
    }

    @Override
    public long getFrameworkProperties() {
        logQuery("getFrameworkProperties", String.valueOf(IXposedService.PROP_CAP_REMOTE));
        return IXposedService.PROP_CAP_REMOTE;
    }

    // ---- scope ----

    @Override
    public List<String> getScope() {
        List<String> scope = ModuleManager.getEffectiveScope(modulePackage, userId);
        logQuery("getScope", String.valueOf(scope));
        return scope;
    }

    @Override
    public void requestScope(List<String> packages, IXposedScopeCallback callback) {
        List<String> approved = new ArrayList<>();
        String failure = null;
        try {
            if (packages != null) {
                for (String pkg : packages) {
                    if (TextUtils.isEmpty(pkg)) continue;
                    ModuleManager.setScopeForApplication(modulePackage, pkg, userId, true);
                    approved.add(pkg);
                }
            }
        } catch (Throwable t) {
            failure = String.valueOf(t.getMessage());
            Log.w(TAG, "requestScope failed for " + modulePackage, t);
        }
        if (callback == null) return;
        if (failure == null) {
            transactScopeApproved(callback.asBinder(), approved);
        } else {
            transactScopeFailed(callback.asBinder(), failure);
        }
    }

    @Override
    public void removeScope(List<String> packages) {
        if (packages == null) return;
        for (String pkg : packages) {
            if (TextUtils.isEmpty(pkg)) continue;
            try {
                ModuleManager.setScopeForApplication(modulePackage, pkg, userId, false);
            } catch (Throwable t) {
                Log.w(TAG, "removeScope failed for " + pkg, t);
            }
        }
    }

    @Override
    public List<HookedProcess> getRunningTargets() {
        logQuery("getRunningTargets", "[] (not tracked)");
        return new ArrayList<>();
    }

    @Override
    public void hotReloadModule(long targetId, Bundle data, IHotReloadCallback callback) {
        if (callback == null) return;
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeInterfaceToken(HOT_RELOAD_CALLBACK_DESCRIPTOR);
            parcel.writeInt(IXposedService.HOT_RELOAD_UNSUPPORTED);
            parcel.writeString("Hot reload is not supported in BlackBox; restart the target app");
            callback.asBinder().transact(
                    IBinder.FIRST_CALL_TRANSACTION + 1, parcel, null, IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            Log.w(TAG, "hotReload callback failed", t);
        } finally {
            parcel.recycle();
        }
    }

    private void transactScopeApproved(IBinder callback, List<String> approved) {
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeInterfaceToken(SCOPE_CALLBACK_DESCRIPTOR);
            parcel.writeStringList(approved);
            callback.transact(IBinder.FIRST_CALL_TRANSACTION + 1, parcel, null,
                    IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            Log.w(TAG, "scope approved callback failed", t);
        } finally {
            parcel.recycle();
        }
    }

    private void transactScopeFailed(IBinder callback, String message) {
        Parcel parcel = Parcel.obtain();
        try {
            parcel.writeInterfaceToken(SCOPE_CALLBACK_DESCRIPTOR);
            parcel.writeString(message);
            callback.transact(IBinder.FIRST_CALL_TRANSACTION + 2, parcel, null,
                    IBinder.FLAG_ONEWAY);
        } catch (Throwable t) {
            Log.w(TAG, "scope failed callback failed", t);
        } finally {
            parcel.recycle();
        }
    }

    // ---- remote preferences ----
    // Backing store: module guest's SharedPreferences file named exactly
    // <group>, matching ModuleXposedInterface.getRemotePreferences(group)
    // in the hooked target (moduleContext.getSharedPreferences(group)).

    private SharedPreferences prefs(String group) {
        if (TextUtils.isEmpty(group)) {
            throw new IllegalArgumentException("Preference group is required");
        }
        return application.getSharedPreferences(group, Application.MODE_PRIVATE);
    }

    @Override
    public Bundle requestRemotePreferences(String group) {
        Bundle result = new Bundle();
        for (Map.Entry<String, ?> entry : prefs(group).getAll().entrySet()) {
            putValue(result, entry.getKey(), entry.getValue());
        }
        return result;
    }

    @Override
    public void updateRemotePreferences(String group, Bundle diff) {
        if (diff == null) return;
        SharedPreferences.Editor editor = prefs(group).edit();
        // Upstream diff shape: {clear: boolean, put: Bundle, delete: List<String>}.
        // Accept a flat key/value bundle too, defensively.
        if (diff.getBoolean("clear", false)) editor.clear();
        Bundle put = diff.getBundle("put");
        if (put != null) {
            for (String key : put.keySet()) applyPut(editor, key, put.get(key));
        }
        ArrayList<String> delete = diff.getStringArrayList("delete");
        if (delete != null) {
            for (String key : delete) editor.remove(key);
        }
        if (put == null && delete == null) {
            for (String key : diff.keySet()) {
                if ("clear".equals(key)) continue;
                applyPut(editor, key, diff.get(key));
            }
        }
        editor.commit();
    }

    @Override
    public void deleteRemotePreferences(String group) {
        prefs(group).edit().clear().commit();
    }

    private static void putValue(Bundle bundle, String key, Object value) {
        if (value == null) {
            bundle.putString(key, null);
        } else if (value instanceof String) {
            bundle.putString(key, (String) value);
        } else if (value instanceof Boolean) {
            bundle.putBoolean(key, (Boolean) value);
        } else if (value instanceof Integer) {
            bundle.putInt(key, (Integer) value);
        } else if (value instanceof Long) {
            bundle.putLong(key, (Long) value);
        } else if (value instanceof Float) {
            bundle.putFloat(key, (Float) value);
        } else if (value instanceof Set) {
            ArrayList<String> list = new ArrayList<>();
            for (Object item : (Set<?>) value) list.add(String.valueOf(item));
            bundle.putStringArrayList(key, list);
        } else {
            bundle.putString(key, String.valueOf(value));
        }
    }

    private static void applyPut(SharedPreferences.Editor editor, String key, Object value) {
        if (value == null) {
            editor.remove(key);
        } else if (value instanceof String) {
            editor.putString(key, (String) value);
        } else if (value instanceof Boolean) {
            editor.putBoolean(key, (Boolean) value);
        } else if (value instanceof Integer) {
            editor.putInt(key, (Integer) value);
        } else if (value instanceof Long) {
            editor.putLong(key, (Long) value);
        } else if (value instanceof Float) {
            editor.putFloat(key, (Float) value);
        } else if (value instanceof Double) {
            editor.putFloat(key, ((Double) value).floatValue());
        } else if (value instanceof List) {
            Set<String> set = new LinkedHashSet<>();
            for (Object item : (List<?>) value) set.add(String.valueOf(item));
            editor.putStringSet(key, set);
        } else if (value instanceof String[]) {
            Set<String> set = new LinkedHashSet<>();
            CollectionsAddAll(set, (String[]) value);
            editor.putStringSet(key, set);
        } else {
            editor.putString(key, String.valueOf(value));
        }
    }

    private static void CollectionsAddAll(Set<String> set, String[] values) {
        for (String v : values) set.add(v);
    }

    // ---- remote files ----
    // Backing dir shared with ModuleXposedInterface in the hooked target.

    private File remoteFilesDir() {
        File dir = new File(application.getFilesDir(), REMOTE_FILES_DIR);
        if (!dir.exists()) dir.mkdirs();
        return dir;
    }

    private File remoteFile(String name) {
        if (TextUtils.isEmpty(name) || name.contains("/") || name.contains("..")) {
            throw new IllegalArgumentException("Invalid remote file name: " + name);
        }
        return new File(remoteFilesDir(), name);
    }

    @Override
    public String[] listRemoteFiles() {
        String[] names = remoteFilesDir().list();
        return names == null ? new String[0] : names;
    }

    @Override
    public ParcelFileDescriptor openRemoteFile(String name) throws RemoteException {
        try {
            File file = remoteFile(name);
            if (!file.exists()) file.createNewFile();
            return ParcelFileDescriptor.open(file,
                    ParcelFileDescriptor.MODE_READ_WRITE | ParcelFileDescriptor.MODE_CREATE);
        } catch (IOException e) {
            throw new RemoteException("openRemoteFile failed: " + e.getMessage());
        }
    }

    @Override
    public boolean deleteRemoteFile(String name) {
        try {
            return remoteFile(name).delete();
        } catch (Throwable t) {
            return false;
        }
    }
}
