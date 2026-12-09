package top.niunaijun.blackbox.core.xposed;

import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.AssetManager;
import android.text.TextUtils;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

import dalvik.system.DexClassLoader;
import io.github.libxposed.api.PackageLoadedParam;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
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

    private ModuleManager() {}

    public static final class ModuleInfo {
        public String packageName;
        public String name;
        public String version;
        public String description;
        public String apkPath;
        public boolean enabled;
        public Set<String> scopes = new LinkedHashSet<>();
        public Set<String> defaultScopes = new LinkedHashSet<>();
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
        try (FileOutputStream out = new FileOutputStream(temp)) {
            byte[] buffer = new byte[8192];
            int count;
            while ((count = source.read(buffer)) != -1) out.write(buffer, 0, count);
        }
        PackageManager pm = context.getPackageManager();
        ApplicationInfo ai = pm.getApplicationInfo(context.getPackageName(), 0);
        android.content.pm.PackageInfo pi = pm.getPackageArchiveInfo(temp.getAbsolutePath(), 0);
        if (pi == null) throw new IllegalArgumentException("Invalid APK package");
        String packageName = pi.packageName;
        if (TextUtils.isEmpty(packageName)) throw new IllegalArgumentException("APK has no package name");

        Properties prop = new Properties();
        Set<String> scope = new LinkedHashSet<>();
        try (ZipFile zip = new ZipFile(temp)) {
            ZipEntry propEntry = zip.getEntry("META-INF/xposed/module.prop");
            if (propEntry != null) {
                try (InputStream in = zip.getInputStream(propEntry)) { prop.load(in); }
            }
            ZipEntry scopeEntry = zip.getEntry("META-INF/xposed/scope.list");
            if (scopeEntry != null) {
                try (InputStream in = zip.getInputStream(scopeEntry)) {
                    java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(in));
                    String line;
                    while ((line = reader.readLine()) != null) {
                        line = line.trim();
                        if (!line.isEmpty()) scope.add(line);
                    }
                }
            }
        }

        File installed = new File(getModuleDirectory(), packageName + ".apk");
        if (installed.exists()) installed.delete();
        java.nio.file.Files.move(temp.toPath(), installed.toPath());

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
        editor.putString(packageName + "|name", first(prop.getProperty("name"), pi.applicationInfo != null ? pi.applicationInfo.loadLabel(pm).toString() : packageName));
        editor.putString(packageName + "|version", first(prop.getProperty("version"), pi.versionName));
        editor.putString(packageName + "|description", prop.getProperty("description", ""));
        editor.putBoolean(packageName + "|enabled", true);
        editor.putStringSet(packageName + "|defaultScopes", scope);
        if (!prefs.contains(packageName + "|scopes")) editor.putStringSet(packageName + "|scopes", scope);
        editor.apply();
        appendLog("Imported " + packageName);
        return readModule(prefs, packageName);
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
        info.enabled = prefs.getBoolean(packageName + "|enabled", true);
        info.defaultScopes = new LinkedHashSet<>(prefs.getStringSet(packageName + "|defaultScopes", Collections.emptySet()));
        info.scopes = new LinkedHashSet<>(prefs.getStringSet(packageName + "|scopes", info.defaultScopes));
        return info;
    }

    public static void setEnabled(String packageName, boolean enabled) {
        BlackBoxCore.getContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putBoolean(packageName + "|enabled", enabled).apply();
    }

    public static void setScopes(String packageName, Set<String> scopes) {
        BlackBoxCore.getContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE).edit()
                .putStringSet(packageName + "|scopes", new LinkedHashSet<>(scopes)).apply();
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
        Context context = application;
        for (ModuleInfo module : getModules()) {
            if (!module.enabled || !module.scopes.contains(targetPackage)) continue;
            loadModule(context, module, targetPackage, userId);
        }
    }

    private static void loadModule(Context targetContext, ModuleInfo module, String targetPackage, int userId) {
        File apk = new File(module.apkPath);
        if (!apk.isFile()) {
            appendLog(module.packageName + ": APK missing");
            return;
        }
        try {
            File optimized = new File(targetContext.getCacheDir(), "lsposed_dex/" + module.packageName);
            BzFileUtils.mkdirs(optimized);
            ClassLoader targetLoader = targetContext.getClassLoader();
            DexClassLoader loader = new DexClassLoader(apk.getAbsolutePath(), optimized.getAbsolutePath(),
                    apk.getParent(), targetLoader);

            try {
                AssetManager assets = targetContext.getAssets();
                Method addAssetPath = AssetManager.class.getMethod("addAssetPath", String.class);
                addAssetPath.invoke(assets, apk.getAbsolutePath());
            } catch (Throwable ignored) {}

            try {
                Context moduleContext = targetContext.createPackageContext(module.packageName,
                        Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
                PackageManager pm = moduleContext.getPackageManager();
                pm.getApplicationInfo(module.packageName, 0);
            } catch (Throwable ignored) {}

            List<String> entries = readEntryList(apk);
            if (entries.isEmpty()) entries.addAll(readLegacyEntries(apk));
            if (entries.isEmpty()) appendLog(module.packageName + ": no entry class found");

            for (String entry : entries) {
                try {
                    Class<?> entryClass = loader.loadClass(entry);
                    Object instance = entryClass.getDeclaredConstructor().newInstance();
                    if (instance instanceof XposedModuleInterface) {
                        ((XposedModuleInterface) instance).init(new XposedInterface(module.packageName));
                    }
                    if (instance instanceof XposedModule) {
                        PackageLoadedParam param = new PackageLoadedParam();
                        param.packageName = targetPackage;
                        param.processName = BActivityThread.getAppProcessName();
                        param.classLoader = targetLoader;
                        param.isFirstApplication = true;
                        ((XposedModule) instance).onPackageLoaded(param);
                    } else {
                        invokeLegacy(entryClass, instance, targetPackage, targetLoader);
                    }
                    appendLog(module.packageName + ": loaded " + entry + " for " + targetPackage);
                } catch (Throwable t) {
                    appendLog(module.packageName + ": failed " + entry + " (" + t.getClass().getSimpleName() + ")");
                    Log.e(TAG, "Failed to load " + entry + " for " + targetPackage, t);
                }
            }
        } catch (Throwable t) {
            appendLog(module.packageName + ": loader failure (" + t.getClass().getSimpleName() + ")");
            Log.e(TAG, "Unable to load module " + module.packageName, t);
        }
    }

    private static List<String> readEntryList(File apk) throws Exception {
        List<String> result = new ArrayList<>();
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry entry = zip.getEntry("META-INF/xposed/java_init.list");
            if (entry == null) return result;
            try (InputStream in = zip.getInputStream(entry)) {
                java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(in));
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
            if (entry == null) return result;
            try (InputStream in = zip.getInputStream(entry)) {
                java.io.BufferedReader reader = new java.io.BufferedReader(new java.io.InputStreamReader(in));
                String line;
                while ((line = reader.readLine()) != null) {
                    line = line.trim();
                    if (!line.isEmpty()) result.add(line);
                }
            }
        }
        return result;
    }

    private static void invokeLegacy(Class<?> entryClass, Object instance, String targetPackage, ClassLoader loader) {
        try {
            for (Method method : entryClass.getMethods()) {
                if (!method.getName().equals("handleLoadPackage")) continue;
                if (method.getParameterTypes().length == 1) {
                    Class<?> paramType = method.getParameterTypes()[0];
                    try {
                        Object param = paramType.getDeclaredConstructor().newInstance();
                        try {
                            paramType.getField("packageName").set(param, targetPackage);
                            paramType.getField("classLoader").set(param, loader);
                        } catch (NoSuchFieldException ignored) {}
                        method.invoke(instance, param);
                        return;
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }
}
