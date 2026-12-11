package top.niunaijun.blackbox.core.xposed;

import android.app.Application;
import android.app.AppComponentFactory;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.text.TextUtils;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import dalvik.system.DexClassLoader;
import io.github.libxposed.api.ModuleContextRegistry;
import io.github.libxposed.api.ModuleLoadedParam;
import io.github.libxposed.api.ModuleXposedInterface;
import io.github.libxposed.api.LSPlantHookBackend;
import io.github.libxposed.api.PackageLoadedParam;
import io.github.libxposed.api.PackageReadyParam;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_LoadPackage;
import de.robv.android.xposed.XposedBridge;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.core.system.user.BUserInfo;
import top.niunaijun.blackbox.utils.BzFileUtils;

public final class ModuleManager {
    public static final String TAG = "ModernLSPosed";
    private static final String PREF_NAME = "modern_lsposed_modules";
    private static final String KEY_LOG = "activation_logs";
    private static final int MAX_MODULE_FAILURES = 3;
    private static final Pattern PACKAGE_NAME_PATTERN =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+");
    private static final ConcurrentHashMap<String, List<LoadedModule>> LOADED_MODULES =
            new ConcurrentHashMap<>();
    private static final Set<String> INITIALIZED_LEGACY_ZYGOTE_MODULES =
            ConcurrentHashMap.newKeySet();
    private static final ThreadLocal<Boolean> REPORTING_HOOK_FAILURE =
            ThreadLocal.withInitial(() -> false);

    private ModuleManager() {}

    public static final class ModuleInfo {
        public String packageName;
        public String name;
        public String version;
        public String description;
        public String apkPath;
        public int apiLevel = -1;
        public boolean enabled;
        public Set<String> scopes = new LinkedHashSet<>();
        public Set<String> defaultScopes = new LinkedHashSet<>();
        public String lastLoadStatus = "";
        public String failureReason = "";
    }

    private static final class LoadedModule {
        private final String packageName;
        private final XposedModuleInterface instance;

        private LoadedModule(String packageName, XposedModuleInterface instance) {
            this.packageName = packageName;
            this.instance = instance;
        }
    }

    static final class FailureUpdate {
        final int count;
        final boolean disable;
        final String status;
        final String reason;

        private FailureUpdate(int count, boolean disable, String status, String reason) {
            this.count = count;
            this.disable = disable;
            this.status = status;
            this.reason = reason;
        }
    }

    public static File getModuleDirectory() {
        File dir = new File(BEnvironment.getCacheDir(), "lsposed_modules");
        BzFileUtils.mkdirs(dir);
        return dir;
    }

    public static List<ModuleInfo> getModules() {
        Context context = BlackBoxCore.getContext();
        if (context == null) return Collections.emptyList();
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        List<ModuleInfo> result = new ArrayList<>();
        for (String packageName : prefs.getAll().keySet()) {
            if (packageName.equals(KEY_LOG)) continue;
            ModuleInfo info = readModule(prefs, packageName);
            if (info != null && info.apkPath != null) result.add(info);
        }
        Collections.sort(result, (a, b) -> a.name.compareToIgnoreCase(b.name));
        return result;
    }

    public static ModuleInfo importModule(InputStream source) throws Exception {
        Context context = BlackBoxCore.getContext();
        if (context == null) throw new IllegalStateException("BlackBoxCore context is not initialized");
        File temp = File.createTempFile("lsposed_import_", ".apk", getModuleDirectory());
        try {
        try (FileOutputStream out = new FileOutputStream(temp)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = source.read(buffer)) != -1) out.write(buffer, 0, count);
        }
        PackageManager pm = context.getPackageManager();
        android.content.pm.PackageInfo pi = pm.getPackageArchiveInfo(temp.getAbsolutePath(), 0);
        if (pi == null) throw new IllegalArgumentException("Invalid APK package");
        String packageName = pi.packageName;
        if (!isValidPackageName(packageName)) throw new IllegalArgumentException("APK has no valid package name");
        if (pi.applicationInfo != null) {
            pi.applicationInfo.sourceDir = temp.getAbsolutePath();
            pi.applicationInfo.publicSourceDir = temp.getAbsolutePath();
        }

        Properties prop = new Properties();
        Set<String> scope = new LinkedHashSet<>();
        boolean hasModuleProperties = false;
        try (ZipFile zip = new ZipFile(temp)) {
            ZipEntry propEntry = zip.getEntry("META-INF/xposed/module.prop");
            if (propEntry != null) {
                hasModuleProperties = true;
                try (InputStream in = zip.getInputStream(propEntry);
                     InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                    prop.load(reader);
                }
            }
            ZipEntry scopeEntry = zip.getEntry("META-INF/xposed/scope.list");
            if (scopeEntry != null) {
                try (InputStream in = zip.getInputStream(scopeEntry)) {
                    java.io.BufferedReader reader = new java.io.BufferedReader(
                            new InputStreamReader(in, StandardCharsets.UTF_8));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        line = line.trim();
                        if (!line.isEmpty()) {
                            if (!isValidPackageName(line)) {
                                throw new IllegalArgumentException("Invalid package in scope.list: " + line);
                            }
                            scope.add(line);
                        }
                    }
                }
            }
        }
        if (!hasModuleProperties || TextUtils.isEmpty(prop.getProperty("name"))) {
            throw new IllegalArgumentException("APK is missing a valid META-INF/xposed/module.prop");
        }
        List<String> entries = readEntryList(temp);
        if (entries.isEmpty()) entries = readLegacyEntries(temp);
        if (entries.isEmpty()) {
            throw new IllegalArgumentException(
                    "APK has no META-INF/xposed/java_init.list or xposed_init entry");
        }
        for (String entry : entries) {
            if (!isValidEntryClass(entry)) {
                throw new IllegalArgumentException("Invalid module entry class: " + entry);
            }
        }

        File installed = new File(getModuleDirectory(), packageName + ".apk");
        java.nio.file.Files.move(temp.toPath(), installed.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        try {
            for (BUserInfo user : BlackBoxCore.get().getUsers()) {
                BlackBoxCore.get().installPackageAsUser(installed, user.id);
            }
            if (BlackBoxCore.get().getUsers().isEmpty()) {
                BlackBoxCore.get().installPackageAsUser(installed, BUserHandle.USER_OWNER);
            }
        } catch (Throwable t) {
            appendLog("Could not install module package " + packageName + ": " + t.getClass().getSimpleName());
        }

        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        SharedPreferences.Editor editor = prefs.edit();
        editor.putString(packageName + "|apk", installed.getAbsolutePath());
        editor.putString(packageName + "|name", first(prop.getProperty("name"),
                pi.applicationInfo != null ? pi.applicationInfo.loadLabel(pm).toString() : packageName));
        editor.putString(packageName + "|version", first(prop.getProperty("version"), pi.versionName));
        editor.putString(packageName + "|description", prop.getProperty("description", ""));
        editor.putInt(packageName + "|apiLevel", parseApiLevel(prop));
        editor.putBoolean(packageName + "|enabled", true);
        editor.putStringSet(packageName + "|defaultScopes", scope);
        if (!prefs.contains(packageName + "|scopes")) editor.putStringSet(packageName + "|scopes", scope);
        if (!editor.commit()) throw new IllegalStateException("Unable to persist imported module");
        appendLog("Imported " + packageName);
        return readModule(prefs, packageName);
        } finally {
            if (temp.exists() && !temp.delete()) {
                Log.w(TAG, "Unable to delete temporary module APK " + temp);
            }
        }
    }

    static boolean isValidPackageName(String packageName) {
        return packageName != null && PACKAGE_NAME_PATTERN.matcher(packageName).matches();
    }

    static boolean isValidEntryClass(String entry) {
        return entry != null
                && entry.matches("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)+");
    }

    private static int parseApiLevel(Properties properties) {
        String targetApi = properties.getProperty("targetApiVersion",
                properties.getProperty("minApiVersion", ""));
        try {
            return Integer.parseInt(targetApi);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    private static String first(String a, String b) {
        return TextUtils.isEmpty(a) ? (TextUtils.isEmpty(b) ? "" : b) : a;
    }

    private static ModuleInfo readModule(SharedPreferences prefs, String packageName) {
        if (!prefs.contains(packageName + "|apk")) return null;
        ModuleInfo info = new ModuleInfo();
        info.packageName = packageName;
        info.apkPath = prefs.getString(packageName + "|apk", null);
        info.name = prefs.getString(packageName + "|name", packageName);
        info.version = prefs.getString(packageName + "|version", "");
        info.description = prefs.getString(packageName + "|description", "");
        info.apiLevel = prefs.getInt(packageName + "|apiLevel", -1);
        info.enabled = prefs.getBoolean(packageName + "|enabled", true);
        info.defaultScopes = new LinkedHashSet<>(prefs.getStringSet(packageName + "|defaultScopes", Collections.emptySet()));
        info.scopes = new LinkedHashSet<>(prefs.getStringSet(packageName + "|scopes", info.defaultScopes));
        info.lastLoadStatus = prefs.getString(packageName + "|lastStatus", "");
        info.failureReason = prefs.getString(packageName + "|failureReason", "");
        return info;
    }

    public static void setEnabled(String packageName, boolean enabled) {
        Context context = BlackBoxCore.getContext();
        if (context == null) throw new IllegalStateException("BlackBoxCore context is not initialized");
        SharedPreferences.Editor editor = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(packageName + "|enabled", enabled);
        if (enabled) {
            editor.putInt(packageName + "|failureCount", 0)
                    .putString(packageName + "|lastStatus", "Enabled; waiting for next app launch")
                    .remove(packageName + "|failureReason");
        }
        boolean saved = editor.commit();
        if (!saved) throw new IllegalStateException("Unable to persist module enabled state");
        LSPlantHookBackend.setModuleEnabled(packageName, enabled);
    }

    public static void setScopes(String packageName, Set<String> scopes) {
        Context context = BlackBoxCore.getContext();
        if (context == null) throw new IllegalStateException("BlackBoxCore context is not initialized");
        if (TextUtils.isEmpty(packageName) || scopes == null) {
            throw new IllegalArgumentException("Module package and scopes are required");
        }
        boolean saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putStringSet(packageName + "|scopes", new LinkedHashSet<>(scopes))
                .commit();
        if (!saved) throw new IllegalStateException("Unable to persist module scopes");
    }

    private static String scopeOverrideKey(String modulePackage, String targetPackage, int userId) {
        return modulePackage + "|scopeOverride|" + userId + "|" + targetPackage;
    }

    public static boolean isScopedForApplication(String modulePackage, String targetPackage, int userId) {
        Context context = BlackBoxCore.getContext();
        if (context == null || TextUtils.isEmpty(modulePackage) || TextUtils.isEmpty(targetPackage)) return false;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String overrideKey = scopeOverrideKey(modulePackage, targetPackage, userId);
        ModuleInfo module = readModule(prefs, modulePackage);
        Boolean override = prefs.contains(overrideKey)
                ? prefs.getBoolean(overrideKey, false)
                : null;
        return module != null && resolveScope(module.scopes, override, targetPackage);
    }

    static boolean resolveScope(Set<String> scopes, Boolean userOverride, String targetPackage) {
        if (targetPackage == null || targetPackage.isEmpty()) return false;
        if (userOverride != null) return userOverride;
        return scopes != null && scopes.contains(targetPackage);
    }

    public static void setScopeForApplication(String modulePackage, String targetPackage, int userId, boolean enabled) {
        Context context = BlackBoxCore.getContext();
        if (context == null) throw new IllegalStateException("BlackBoxCore context is not initialized");
        if (TextUtils.isEmpty(modulePackage) || TextUtils.isEmpty(targetPackage) || userId < 0) {
            throw new IllegalArgumentException("Module, target package, and user ID are required");
        }
        boolean saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(scopeOverrideKey(modulePackage, targetPackage, userId), enabled)
                .commit();
        if (!saved) throw new IllegalStateException("Unable to persist LSPosed module scope");
    }

    public static void removeModule(String packageName) {
        Context context = BlackBoxCore.getContext();
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        ModuleInfo info = readModule(prefs, packageName);
        if (info != null && info.apkPath != null) new File(info.apkPath).delete();
        try {
            for (BUserInfo user : BlackBoxCore.get().getUsers()) {
                BlackBoxCore.get().uninstallPackageAsUser(packageName, user.id);
            }
        } catch (Throwable ignored) {}
        SharedPreferences.Editor editor = prefs.edit();
        for (String key : new ArrayList<>(prefs.getAll().keySet())) {
            if (key.startsWith(packageName + "|")) editor.remove(key);
        }
        editor.apply();
        appendLog("Removed " + packageName);
    }

    public static void appendLog(String message) {
        Context context = BlackBoxCore.getContext();
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        Set<String> old = prefs.getStringSet(KEY_LOG, Collections.emptySet());
        List<String> lines = new ArrayList<>(old);
        lines.add(System.currentTimeMillis() + " " + message);
        while (lines.size() > 200) lines.remove(0);
        prefs.edit().putStringSet(KEY_LOG, new LinkedHashSet<>(lines)).apply();
    }

    public static List<String> getLogs() {
        Context context = BlackBoxCore.getContext();
        if (context == null) return Collections.emptyList();
        Set<String> logs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getStringSet(KEY_LOG, Collections.emptySet());
        List<String> result = new ArrayList<>(logs);
        Collections.sort(result);
        Collections.reverse(result);
        return result;
    }

    public static void loadForApplication(Application application, String targetPackage, int userId) {
        if (application == null || TextUtils.isEmpty(targetPackage)) return;
        for (ModuleInfo module : getModules()) {
            try {
                if (!module.enabled || !isScopedForApplication(module.packageName, targetPackage, userId)) continue;
                loadModule(application, module, targetPackage, userId);
            } catch (Throwable failure) {
                recordModuleFailure(module.packageName, targetPackage, "module isolation", failure);
                Log.e(TAG, "Module failed independently: " + module.packageName, failure);
            }
        }
    }

    public static void onApplicationCreated(Application application, String targetPackage, int userId) {
        if (application == null || TextUtils.isEmpty(targetPackage)) return;
        List<LoadedModule> loaded = LOADED_MODULES.get(processKey(targetPackage, userId));
        if (loaded == null) return;

        PackageReadyParam param;
        try {
            param = new PackageReadyParam();
            param.packageName = targetPackage;
            param.processName = BActivityThread.getAppProcessName();
            param.isFirstApplication = targetPackage.equals(param.processName);
            param.applicationInfo = application.getApplicationInfo();
            param.classLoader = application.getClassLoader();
            param.appComponentFactory = getAppComponentFactory(application);
        } catch (Throwable failure) {
            Log.e(TAG, "Unable to prepare package-ready parameters for " + targetPackage, failure);
            return;
        }

        List<LoadedModule> snapshot;
        synchronized (loaded) {
            snapshot = new ArrayList<>(loaded);
        }
        for (LoadedModule module : snapshot) {
            try {
                if (!isEnabled(module.packageName)) continue;
                module.instance.onPackageReady(param);
            } catch (Throwable t) {
                try {
                    recordModuleFailure(module.packageName, targetPackage, "onPackageReady", t);
                } catch (Throwable trackingFailure) {
                    Log.e(TAG, "Unable to persist module failure for " + module.packageName, trackingFailure);
                }
                Log.e(TAG, "Module onPackageReady callback failed for " + module.packageName, t);
            }
        }
    }

    private static String processKey(String packageName, int userId) {
        return userId + ":" + BActivityThread.getAppProcessName() + ":" + packageName;
    }

    private static AppComponentFactory getAppComponentFactory(Application application) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null;
        String className = application.getApplicationInfo().appComponentFactory;
        if (TextUtils.isEmpty(className)) return new AppComponentFactory();
        try {
            Class<?> factoryClass = application.getClassLoader().loadClass(className);
            return (AppComponentFactory) factoryClass.getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | ClassCastException e) {
            throw new IllegalStateException("Unable to create the app component factory", e);
        }
    }

    private static void loadModule(Context targetContext, ModuleInfo module, String targetPackage, int userId) {
        File apk = new File(module.apkPath);
        if (!apk.isFile()) {
            recordModuleFailure(module.packageName, targetPackage, "module APK",
                    new IllegalStateException("APK missing"));
            return;
        }
        boolean moduleLoadFailed = false;
        try {
            File optimized = new File(targetContext.getCacheDir(), "lsposed_dex/" + module.packageName);
            BzFileUtils.mkdirs(optimized);
            ClassLoader targetLoader = targetContext.getClassLoader();
            Context moduleContext = null;
            try {
                moduleContext = targetContext.createPackageContext(module.packageName,
                        Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
                ModuleContextRegistry.register(module.packageName, moduleContext);
            } catch (Throwable t) {
                appendLog(module.packageName + ": module context unavailable (" + t.getClass().getSimpleName() + ")");
            }

            String nativeLibraryPath = apk.getParent();
            if (moduleContext != null) {
                String installedNativeLibraryPath = moduleContext.getApplicationInfo().nativeLibraryDir;
                if (!TextUtils.isEmpty(installedNativeLibraryPath)) {
                    nativeLibraryPath = installedNativeLibraryPath + File.pathSeparator + nativeLibraryPath;
                }
            }
            DexClassLoader loader = new DexClassLoader(apk.getAbsolutePath(), optimized.getAbsolutePath(),
                    nativeLibraryPath, targetLoader);

            List<String> entries = readEntryList(apk);
            if (entries.isEmpty()) entries.addAll(readLegacyEntries(apk));
            if (entries.isEmpty()) {
                recordModuleFailure(module.packageName, targetPackage, "module entry list",
                        new IllegalStateException("No entry class found"));
                return;
            }

            for (String entry : entries) {
                XposedModuleInterface moduleEntry = null;
                LoadedModule loadedEntry = null;
                String lifecycleKey = processKey(targetPackage, userId);
                try {
                    Class<?> entryClass = loader.loadClass(entry);
                    java.lang.reflect.Constructor<?> constructor = entryClass.getDeclaredConstructor();
                    constructor.setAccessible(true);
                    Object instance = constructor.newInstance();
                    XposedInterface framework = new ModuleXposedInterface(
                            module.packageName, moduleContext, userId, targetPackage);
                    if (instance instanceof XposedModuleInterface) {
                        moduleEntry = (XposedModuleInterface) instance;
                        List<LoadedModule> loaded = LOADED_MODULES.computeIfAbsent(
                                lifecycleKey, ignored -> Collections.synchronizedList(new ArrayList<>()));
                        loadedEntry = new LoadedModule(module.packageName, moduleEntry);
                        loaded.add(loadedEntry);
                        if (instance instanceof XposedModule) {
                            LoadedModule attachedEntry = loadedEntry;
                            ((XposedModule) instance).attachFramework(
                                    framework, () -> loaded.remove(attachedEntry));
                        }
                        moduleEntry.init(framework);

                        ModuleLoadedParam moduleParam = new ModuleLoadedParam();
                        moduleParam.modulePackageName = module.packageName;
                        moduleParam.modulePath = apk.getAbsolutePath();
                        moduleParam.processName = BActivityThread.getAppProcessName();
                        moduleParam.classLoader = loader;
                        moduleEntry.onModuleLoaded(moduleParam);

                        PackageLoadedParam param = new PackageLoadedParam();
                        param.packageName = targetPackage;
                        param.processName = BActivityThread.getAppProcessName();
                        param.classLoader = targetLoader;
                        param.isFirstApplication = targetPackage.equals(param.processName);
                        param.applicationInfo = targetContext.getApplicationInfo();
                        moduleEntry.onPackageLoaded(param);
                    } else {
                        boolean invoked = invokeLegacy(
                                entryClass, instance, targetPackage,
                                BActivityThread.getAppProcessName(), targetLoader,
                                targetContext.getApplicationInfo(), apk.getAbsolutePath(), module.packageName + ":"
                                        + userId + ":" + BActivityThread.getAppProcessName(), framework);
                        if (!invoked && !(instance instanceof XposedModuleInterface)) {
                            recordModuleFailure(module.packageName, targetPackage, entry,
                                    new IllegalArgumentException("Unsupported entry class"));
                            moduleLoadFailed = true;
                            if (!isEnabled(module.packageName)) break;
                            continue;
                        }
                    }
                    appendLog(module.packageName + ": loaded " + entry + " for " + targetPackage);
                } catch (Throwable t) {
                    if (loadedEntry != null) {
                        List<LoadedModule> loaded = LOADED_MODULES.get(lifecycleKey);
                        if (loaded != null) loaded.remove(loadedEntry);
                    }
                    moduleLoadFailed = true;
                    recordModuleFailure(module.packageName, targetPackage, entry, t);
                    Log.e(TAG, "Failed to load " + entry + " for " + targetPackage, t);
                    if (!isEnabled(module.packageName)) break;
                }
            }
            if (!moduleLoadFailed) recordModuleSuccess(module.packageName, targetPackage);
        } catch (Throwable t) {
            recordModuleFailure(module.packageName, targetPackage, "module loader", t);
            Log.e(TAG, "Unable to load module " + module.packageName, t);
        }
    }

    public static void reportRuntimeHookFailure(String packageName, Throwable failure) {
        if (REPORTING_HOOK_FAILURE.get()) return;
        REPORTING_HOOK_FAILURE.set(true);
        try {
            recordModuleFailure(packageName, "runtime hook", "hook callback", failure);
        } catch (Throwable trackingFailure) {
            Log.e(TAG, "Unable to record runtime hook failure for " + packageName, trackingFailure);
        } finally {
            REPORTING_HOOK_FAILURE.remove();
        }
    }

    private static void recordModuleFailure(String packageName, String targetPackage,
                                            String entry, Throwable failure) {
        Context context = BlackBoxCore.getContext();
        if (context == null) return;
        SharedPreferences prefs = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
        String countKey = packageName + "|failureCount";
        FailureUpdate update = nextFailure(prefs.getInt(countKey, 0), entry, targetPackage, failure);
        SharedPreferences.Editor editor = prefs.edit()
                .putInt(countKey, update.count)
                .putString(packageName + "|lastStatus", update.status)
                .putString(packageName + "|failureReason", update.reason);
        if (update.disable) {
            editor.putBoolean(packageName + "|enabled", false);
        }
        boolean saved = editor.commit();
        if (!saved) {
            Log.e(TAG, "Unable to save module failure state for " + packageName);
        } else if (update.disable) {
            LSPlantHookBackend.setModuleEnabled(packageName, false);
        }
        appendLog(packageName + ": failed " + entry + " (" + failure.getClass().getSimpleName() + ")");
        if (update.count == MAX_MODULE_FAILURES) {
            appendLog(packageName + ": disabled after repeated load failures");
        }
    }

    static FailureUpdate nextFailure(int previousCount, String entry, String targetPackage,
                                     Throwable failure) {
        if (failure == null) throw new IllegalArgumentException("Failure is required");
        int failures = previousCount + 1;
        String message = failure.getMessage();
        String reason = entry + " for " + targetPackage + ": "
                + failure.getClass().getSimpleName()
                + (message == null || message.isEmpty() ? "" : " - " + message);
        if (reason.length() > 240) reason = reason.substring(0, 240);
        return new FailureUpdate(failures, failures >= MAX_MODULE_FAILURES,
                "Load failed (" + failures + " failures)", reason);
    }

    private static void recordModuleSuccess(String packageName, String targetPackage) {
        Context context = BlackBoxCore.getContext();
        if (context == null) return;
        boolean saved = context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putString(packageName + "|lastStatus", "Loaded for " + targetPackage)
                .remove(packageName + "|failureReason")
                .commit();
        if (!saved) Log.e(TAG, "Unable to save module success state for " + packageName);
    }

    private static boolean isEnabled(String packageName) {
        Context context = BlackBoxCore.getContext();
        return context != null && context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
                .getBoolean(packageName + "|enabled", false);
    }

    private static List<String> readEntryList(File apk) throws Exception {
        List<String> result = new ArrayList<>();
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry("META-INF/xposed/java_init.list");
            if (entry == null) return result;
            try (InputStream in = zip.getInputStream(entry)) {
                java.io.BufferedReader reader = new java.io.BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) result.add(line);
                }
            }
        }
        return result;
    }

    private static List<String> readLegacyEntries(File apk) throws Exception {
        List<String> result = new ArrayList<>();
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry("assets/xposed_init");
            if (entry == null) entry = zip.getEntry("META-INF/xposed/xposed_init");
            if (entry == null) return result;
            try (InputStream in = zip.getInputStream(entry)) {
                java.io.BufferedReader reader = new java.io.BufferedReader(
                        new InputStreamReader(in, StandardCharsets.UTF_8));
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) result.add(line);
                }
            }
        }
        return result;
    }

    private static boolean invokeLegacy(Class<?> entryClass, Object instance, String targetPackage,
                                        String processName, ClassLoader loader, ApplicationInfo appInfo,
                                        String modulePath,
                                        String zygoteKey, XposedInterface framework) throws Throwable {
        return XposedBridge.withModuleInterface(framework, () -> {
            boolean invoked = false;
            if (instance instanceof IXposedHookZygoteInit) {
                synchronized (INITIALIZED_LEGACY_ZYGOTE_MODULES) {
                    if (!INITIALIZED_LEGACY_ZYGOTE_MODULES.contains(zygoteKey)) {
                        IXposedHookZygoteInit.StartupParam startupParam =
                                new IXposedHookZygoteInit.StartupParam();
                        startupParam.modulePath = modulePath;
                        startupParam.startsSystemServer = false;
                        ((IXposedHookZygoteInit) instance).initZygote(startupParam);
                        INITIALIZED_LEGACY_ZYGOTE_MODULES.add(zygoteKey);
                        invoked = true;
                    }
                }
            }
            if (instance instanceof IXposedHookLoadPackage) {
                XC_LoadPackage.LoadPackageParam param = new XC_LoadPackage.LoadPackageParam();
                param.packageName = targetPackage;
                param.processName = processName;
                param.classLoader = loader;
                param.appInfo = appInfo;
                param.isFirstApplication = targetPackage.equals(processName);
                ((IXposedHookLoadPackage) instance).handleLoadPackage(param);
                return true;
            }
            for (Method method : entryClass.getMethods()) {
                if (!method.getName().equals("handleLoadPackage")) continue;
                if (method.getParameterTypes().length == 1) {
                    Class<?> paramType = method.getParameterTypes()[0];
                    Object param = paramType.getDeclaredConstructor().newInstance();
                    setFieldIfPresent(paramType, param, "packageName", targetPackage);
                    setFieldIfPresent(paramType, param, "processName", processName);
                    setFieldIfPresent(paramType, param, "classLoader", loader);
                    setFieldIfPresent(paramType, param, "appInfo", appInfo);
                    setFieldIfPresent(paramType, param, "isFirstApplication", targetPackage.equals(processName));
                    method.invoke(instance, param);
                    return true;
                }
            }
            return invoked;
        });
    }

    private static void setFieldIfPresent(Class<?> type, Object instance, String name, Object value) throws Exception {
        try {
            type.getField(name).set(instance, value);
        } catch (NoSuchFieldException ignored) {
        }
    }
}
