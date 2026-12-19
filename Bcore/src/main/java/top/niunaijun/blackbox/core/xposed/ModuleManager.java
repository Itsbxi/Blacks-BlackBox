package top.niunaijun.blackbox.core.xposed;

import android.app.Application;
import android.app.AppComponentFactory;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Build;
import android.os.Bundle;
import android.os.RemoteException;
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
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import io.github.libxposed.api.ModuleContextRegistry;
import io.github.libxposed.api.ModuleLoadedParam;
import io.github.libxposed.api.ModuleXposedInterface;
import io.github.libxposed.api.LSPlantHookBackend;
import io.github.libxposed.api.PackageLoadedParam;
import io.github.libxposed.api.PackageReadyParam;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import top.niunaijun.blackbox.core.system.ServiceManager;
import top.niunaijun.blackbox.core.system.xposed.IModuleStateService;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.IXposedHookZygoteInit;
import de.robv.android.xposed.XC_LoadPackage;
import de.robv.android.xposed.XposedBridge;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.BActivityThread;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.core.env.BEnvironment;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.core.system.user.BUserInfo;
import top.niunaijun.blackbox.utils.BzFileUtils;

public final class ModuleManager {
    public static final String TAG = "ModernLSPosed";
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
        /** Base APK plus any split APKs copied alongside it. */
        public List<String> apkPaths = new ArrayList<>();
        public int apiLevel = -1;
        public boolean enabled;
        public Set<String> scopes = new LinkedHashSet<>();
        public Set<String> defaultScopes = new LinkedHashSet<>();
        public String lastLoadStatus = "";
        public String failureReason = "";
        /** "modern" (module.prop/java_init.list) or "legacy" (xposed_init + manifest meta-data). */
        public String format = "modern";
        public int legacyMinVersion = -1;
        public List<String> entryClasses = new ArrayList<>();
    }

    private static final class LoadedModule {
        private final String packageName;
        private final XposedModuleInterface instance;

        private LoadedModule(String packageName, XposedModuleInterface instance) {
            this.packageName = packageName;
            this.instance = instance;
        }
    }

    public static File getModuleDirectory() {
        File dir = new File(BEnvironment.getCacheDir(), "lsposed_modules");
        BzFileUtils.mkdirs(dir);
        return dir;
    }

    public static List<ModuleInfo> getModules() {
        try {
            Bundle modules = stateService().getModules();
            List<ModuleInfo> result = new ArrayList<>();
            for (String packageName : modules.keySet()) {
                Bundle state = modules.getBundle(packageName);
                ModuleInfo info = readModule(state, packageName);
                if (info != null && !TextUtils.isEmpty(info.apkPath)) result.add(info);
            }
            Collections.sort(result, (a, b) -> first(a.name, a.packageName)
                    .compareToIgnoreCase(first(b.name, b.packageName)));
            return result;
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to read module state", e);
        }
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
        ParsedModule parsed = parseModuleApk(context, temp);
        String packageName = parsed.packageName;

        File installed = new File(getModuleDirectory(), packageName + ".apk");
        java.nio.file.Files.move(temp.toPath(), installed.toPath(),
                java.nio.file.StandardCopyOption.REPLACE_EXISTING);

        // Persist the module record BEFORE the best-effort virtual install.
        // Previously a virtual-install failure aborted the import after the
        // APK had been moved, leaving an orphan file and no list entry --
        // the module simply never showed up. Loading reads the APK from
        // apkPath directly, so the record must exist regardless.
        IModuleStateService stateService = stateService();
        Bundle existingState = stateService.getModuleState(packageName);
        Bundle state = new Bundle();
        state.putString("apk", installed.getAbsolutePath());
        state.putStringArrayList("apkPaths",
                new ArrayList<>(Collections.singletonList(installed.getAbsolutePath())));
        state.putString("name", parsed.name);
        state.putString("version", parsed.version);
        state.putString("description", parsed.description);
        state.putInt("apiLevel", parsed.apiLevel);
        state.putString("format", parsed.legacy ? "legacy" : "modern");
        state.putInt("legacyMinVersion", parsed.legacyMinVersion);
        state.putStringArrayList("entryClasses", new ArrayList<>(parsed.entries));
        state.putBoolean("enabled", true);
        state.putStringArrayList("defaultScopes", new ArrayList<>(parsed.scope));
        if (!existingState.containsKey("scopes")) {
            state.putStringArrayList("scopes", new ArrayList<>(parsed.scope));
        }
        if (!stateService.saveModuleState(packageName, state)) {
            throw new IllegalStateException("Unable to persist imported module");
        }
        appendLog("Imported " + packageName + (parsed.legacy ? " (legacy Xposed format)" : ""));

        // Best effort: also install into virtual users so the module has a
        // package context/resources. Failure here must not hide the module.
        List<BUserInfo> users = BlackBoxCore.get().getUsers();
        List<Integer> userIds = new ArrayList<>();
        for (BUserInfo user : users) userIds.add(user.id);
        if (userIds.isEmpty()) userIds.add(BUserHandle.USER_OWNER);
        for (int userId : userIds) {
            try {
                top.niunaijun.blackbox.entity.pm.InstallResult installResult =
                        BlackBoxCore.get().installPackageAsUser(installed, userId);
                if (installResult == null || !installResult.success) {
                    String reason = installResult == null ? "no install result" : installResult.msg;
                    Log.w(TAG, "Virtual install of module " + packageName
                            + " for user " + userId + " failed: " + reason);
                    appendLog(packageName + ": virtual install for user " + userId
                            + " failed (" + reason + "); module kept, loading from APK path");
                }
            } catch (Throwable installFailure) {
                Log.w(TAG, "Virtual install of module " + packageName
                        + " for user " + userId + " threw", installFailure);
            }
        }
        return readModule(stateService.getModuleState(packageName), packageName);
        } finally {
            if (temp.exists() && !temp.delete()) {
                Log.w(TAG, "Unable to delete temporary module APK " + temp);
            }
        }
    }

    private static final class ParsedModule {
        String packageName;
        String name;
        String version;
        String description = "";
        int apiLevel = -1;
        int legacyMinVersion = -1;
        boolean legacy;
        List<String> entries = new ArrayList<>();
        Set<String> scope = new LinkedHashSet<>();
    }

    /**
     * Parse a module APK in either format:
     * modern libxposed (META-INF/xposed/module.prop + java_init.list) or
     * legacy Xposed (assets/xposed_init entry list + manifest meta-data
     * xposedmodule/xposeddescription/xposedminversion). Legacy modules
     * such as Toki have no module.prop and were previously rejected.
     */
    private static ParsedModule parseModuleApk(Context context, File apk) throws Exception {
        PackageManager pm = context.getPackageManager();
        android.content.pm.PackageInfo pi = pm.getPackageArchiveInfo(
                apk.getAbsolutePath(), PackageManager.GET_META_DATA);
        if (pi == null) throw new IllegalArgumentException("Invalid APK package");
        String packageName = pi.packageName;
        if (!isValidPackageName(packageName)) {
            throw new IllegalArgumentException("APK has no valid package name");
        }
        if (pi.applicationInfo != null) {
            pi.applicationInfo.sourceDir = apk.getAbsolutePath();
            pi.applicationInfo.publicSourceDir = apk.getAbsolutePath();
        }

        Properties prop = new Properties();
        boolean hasModuleProperties = false;
        Set<String> scope = new LinkedHashSet<>();
        List<String> modernEntries = new ArrayList<>();
        List<String> legacyEntries = new ArrayList<>();
        try (ZipFile zip = new ZipFile(apk)) {
            ZipEntry propEntry = zip.getEntry("META-INF/xposed/module.prop");
            if (propEntry != null) {
                hasModuleProperties = true;
                try (InputStream in = zip.getInputStream(propEntry);
                     InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                    prop.load(reader);
                } catch (IllegalArgumentException malformed) {
                    // A malformed module.prop should not reject an otherwise
                    // valid module; fall back to manifest/label metadata.
                    Log.w(TAG, "Ignoring malformed module.prop in " + packageName, malformed);
                    prop.clear();
                }
            }
            ZipEntry scopeEntry = zip.getEntry("META-INF/xposed/scope.list");
            if (scopeEntry != null) {
                for (String line : readZipLines(zip, scopeEntry)) {
                    if (!isValidPackageName(line)) {
                        throw new IllegalArgumentException("Invalid package in scope.list: " + line);
                    }
                    scope.add(line);
                }
            }
            ZipEntry javaInit = zip.getEntry("META-INF/xposed/java_init.list");
            if (javaInit != null) modernEntries.addAll(readZipLines(zip, javaInit));
            ZipEntry xposedInit = zip.getEntry("assets/xposed_init");
            if (xposedInit == null) xposedInit = zip.getEntry("META-INF/xposed/xposed_init");
            if (xposedInit != null) legacyEntries.addAll(readZipLines(zip, xposedInit));
        }

        Bundle meta = pi.applicationInfo != null ? pi.applicationInfo.metaData : null;
        boolean legacyMeta = meta != null && isTruthyMeta(meta.get("xposedmodule"));
        boolean legacy = !legacyEntries.isEmpty() || legacyMeta;

        List<String> entries = new ArrayList<>();
        for (String entry : modernEntries) if (!entries.contains(entry)) entries.add(entry);
        for (String entry : legacyEntries) if (!entries.contains(entry)) entries.add(entry);

        if ((!hasModuleProperties && !legacy) || entries.isEmpty()) {
            throw new IllegalArgumentException(
                    "Not an Xposed/LSPosed module APK. Expected either the new format "
                            + "(META-INF/xposed/module.prop + java_init.list) or the legacy "
                            + "format (assets/xposed_init + xposedmodule manifest meta-data).");
        }
        for (String entry : entries) {
            if (!isValidEntryClass(entry)) {
                throw new IllegalArgumentException("Invalid module entry class: " + entry);
            }
        }

        ParsedModule parsed = new ParsedModule();
        parsed.packageName = packageName;
        parsed.legacy = legacy && modernEntries.isEmpty();
        parsed.entries = entries;
        parsed.scope = scope;
        String label = pi.applicationInfo != null
                ? String.valueOf(pi.applicationInfo.loadLabel(pm)) : packageName;
        parsed.name = first(prop.getProperty("name"), first(label, packageName));
        parsed.version = first(prop.getProperty("version"), first(pi.versionName, ""));
        parsed.description = first(prop.getProperty("description"),
                metaString(context, pi, meta, "xposeddescription"));
        parsed.apiLevel = parseApiLevel(prop);
        parsed.legacyMinVersion = metaInt(meta, "xposedminversion");
        if (parsed.legacy && parsed.apiLevel < 0) parsed.apiLevel = -1;
        return parsed;
    }

    private static boolean isTruthyMeta(Object value) {
        if (value instanceof Boolean) return (Boolean) value;
        if (value instanceof Number) return ((Number) value).intValue() != 0;
        return value != null && "true".equalsIgnoreCase(String.valueOf(value).trim());
    }

    private static int metaInt(Bundle meta, String key) {
        if (meta == null) return -1;
        Object value = meta.get(key);
        if (value instanceof Number) return ((Number) value).intValue();
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                return -1;
            }
        }
        return -1;
    }

    private static String metaString(Context context, android.content.pm.PackageInfo pi,
                                     Bundle meta, String key) {
        if (meta == null) return "";
        Object value = meta.get(key);
        if (value == null) return "";
        if (value instanceof Number) {
            // Meta-data values are often string resource references.
            try {
                android.content.res.Resources resources = context.getPackageManager()
                        .getResourcesForApplication(pi.applicationInfo);
                return resources.getString(((Number) value).intValue());
            } catch (Throwable ignored) {
                return "";
            }
        }
        return String.valueOf(value);
    }

    private static List<String> readZipLines(ZipFile zip, ZipEntry entry) throws Exception {
        List<String> result = new ArrayList<>();
        try (InputStream in = zip.getInputStream(entry)) {
            java.io.BufferedReader reader = new java.io.BufferedReader(
                    new InputStreamReader(in, StandardCharsets.UTF_8));
            String line;
            while ((line = reader.readLine()) != null) {
                line = line.trim();
                if (!line.isEmpty() && !line.startsWith("#")) result.add(line);
            }
        }
        return result;
    }

    /**
     * Recover module APKs already sitting in the module directory without a
     * persisted record (e.g. an import that died after the APK was moved).
     * Called from the modules UI, not guest startup. Returns how many were
     * recovered so they show in the list again.
     */
    public static int recoverImportedModules() {
        Context context = BlackBoxCore.getContext();
        if (context == null) return 0;
        File[] files = getModuleDirectory().listFiles(
                (dir, name) -> name.endsWith(".apk"));
        if (files == null || files.length == 0) return 0;
        int recovered = 0;
        try {
            IModuleStateService stateService = stateService();
            Set<String> known = new LinkedHashSet<>();
            for (ModuleInfo info : getModules()) known.add(info.packageName);
            for (File file : files) {
                try {
                    ParsedModule parsed = parseModuleApk(context, file);
                    if (known.contains(parsed.packageName)) continue;
                    Bundle state = new Bundle();
                    state.putString("apk", file.getAbsolutePath());
                    state.putStringArrayList("apkPaths",
                            new ArrayList<>(Collections.singletonList(file.getAbsolutePath())));
                    state.putString("name", parsed.name);
                    state.putString("version", parsed.version);
                    state.putString("description", parsed.description);
                    state.putInt("apiLevel", parsed.apiLevel);
                    state.putString("format", parsed.legacy ? "legacy" : "modern");
                    state.putInt("legacyMinVersion", parsed.legacyMinVersion);
                    state.putStringArrayList("entryClasses", new ArrayList<>(parsed.entries));
                    state.putBoolean("enabled", true);
                    state.putStringArrayList("defaultScopes", new ArrayList<>(parsed.scope));
                    state.putStringArrayList("scopes", new ArrayList<>(parsed.scope));
                    if (stateService.saveModuleState(parsed.packageName, state)) {
                        known.add(parsed.packageName);
                        recovered++;
                        appendLog("Recovered imported module " + parsed.packageName);
                    }
                } catch (Throwable notAModule) {
                    Log.w(TAG, "Skipping non-module file in module directory: "
                            + file.getName(), notAModule);
                }
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Module recovery failed", failure);
        }
        return recovered;
    }

    /**
     * Auto-detect a cloned/imported app that is itself an Xposed/LSPosed
     * module (either format) and register it so it shows in the Modules
     * list. Called after every successful clone/import; non-modules are
     * ignored quietly. Deduped by package: an existing record (e.g. from
     * the Modules-screen import) keeps its enabled state and scopes, only
     * metadata/entry classes are refreshed. New auto-detected modules
     * default to disabled -- the user enables and scopes them explicitly,
     * so merely cloning a module app never hooks anything by surprise.
     * The APK is copied into the module directory; the record never points
     * at the host-installed APK (which removeModule would try to delete).
     * Returns the module record, or null if the APK is not a module.
     */
    public static ModuleInfo registerInstalledModuleIfModule(File apkFile) {
        return registerInstalledModuleIfModule(apkFile, true);
    }

    private static ModuleInfo registerInstalledModuleIfModule(
            File apkFile, boolean logNotModule) {
        Context context = BlackBoxCore.getContext();
        if (context == null || apkFile == null || !apkFile.isFile()) {
            if (logNotModule) {
                appendLog("Auto-detect: no readable APK to check ("
                        + apkFile + ")");
            }
            return null;
        }
        ParsedModule parsed;
        try {
            parsed = parseModuleApk(context, apkFile);
        } catch (Throwable notAModule) {
            // Previously swallowed silently, so a cloned module that
            // failed detection simply never appeared in the Modules
            // list with no trace. Log the outcome.
            if (logNotModule) {
                appendLog("Auto-detect: " + apkFile.getName()
                        + " is not a module (" + describeThrowable(notAModule)
                        + ")");
            }
            return null;
        }
        try {
            IModuleStateService stateService = stateService();
            Bundle existing = stateService.getModuleState(parsed.packageName);
            File installed = new File(getModuleDirectory(), parsed.packageName + ".apk");
            boolean alreadyRecorded = existing.containsKey("apk");
            // Always refresh the copy when it is missing or its size
            // differs from the source: a stale/truncated copy from an
            // earlier import would otherwise be kept forever and the
            // entry class would never load from it.
            copyIfStale(apkFile, installed);
            // Split installs: the entry class may live in a split dex,
            // so copy every split of the host install alongside the base
            // and record all paths for the module classloader.
            List<String> apkPaths = new ArrayList<>();
            apkPaths.add(installed.getAbsolutePath());
            try {
                android.content.pm.PackageInfo host = context.getPackageManager()
                        .getPackageInfo(parsed.packageName, 0);
                String[] splits = host.applicationInfo != null
                        ? host.applicationInfo.splitSourceDirs : null;
                if (splits != null) {
                    File splitDir = new File(getModuleDirectory(),
                            parsed.packageName + "_splits");
                    BzFileUtils.mkdirs(splitDir);
                    for (String splitPath : splits) {
                        File split = new File(splitPath);
                        if (!split.isFile()) continue;
                        File copied = new File(splitDir, split.getName());
                        copyIfStale(split, copied);
                        apkPaths.add(copied.getAbsolutePath());
                    }
                }
            } catch (Throwable noHostInstall) {
                // Imported-from-file module with no host install: base only.
                Log.d(TAG, "No host install splits for " + parsed.packageName);
            }
            Bundle state = new Bundle();
            state.putString("apk", installed.getAbsolutePath());
            state.putStringArrayList("apkPaths", new ArrayList<>(apkPaths));
            state.putString("name", parsed.name);
            state.putString("version", parsed.version);
            state.putString("description", parsed.description);
            state.putInt("apiLevel", parsed.apiLevel);
            state.putString("format", parsed.legacy ? "legacy" : "modern");
            state.putInt("legacyMinVersion", parsed.legacyMinVersion);
            state.putStringArrayList("entryClasses", new ArrayList<>(parsed.entries));
            if (!alreadyRecorded) {
                state.putBoolean("enabled", false);
                state.putStringArrayList("defaultScopes", new ArrayList<>(parsed.scope));
                state.putStringArrayList("scopes", new ArrayList<>(parsed.scope));
            }
            if (!stateService.saveModuleState(parsed.packageName, state)) {
                appendLog("Auto-detect: detected module " + parsed.packageName
                        + " but saving its record failed");
                return null;
            }
            appendLog(alreadyRecorded
                    ? "Auto-detect: module " + parsed.packageName
                            + " already registered; record refreshed"
                    : "Detected module " + parsed.packageName
                            + (parsed.legacy ? " (legacy Xposed format)" : "")
                            + " from clone/import; enable and scope it in Modules");
            return readModule(stateService.getModuleState(parsed.packageName), parsed.packageName);
        } catch (Throwable failure) {
            Log.w(TAG, "Module auto-detection failed for " + apkFile, failure);
            appendLog("Auto-detect: failed to register module "
                    + parsed.packageName + " (" + describeThrowable(failure)
                    + ")");
            return null;
        }
    }

    // Packages already checked by the guest scan in this process and
    // found not to be modules, so opening Modules does not re-parse
    // every cloned app's APK each time.
    private static final Set<String> SCANNED_NON_MODULES =
            Collections.newSetFromMap(new ConcurrentHashMap<>());

    /**
     * Self-healing scan: register any already-cloned guest app that is
     * a module but has no record (auto-detection at clone time missed
     * or failed, or the record was lost). Called from the Modules UI
     * before listing, so a cloned module always appears there without
     * a manual import. New records default to disabled, same as
     * clone-time detection. Returns how many were newly registered.
     */
    public static int registerInstalledGuestModules() {
        int registered = 0;
        try {
            Set<String> known = new LinkedHashSet<>();
            for (ModuleInfo info : getModules()) known.add(info.packageName);
            Context context = BlackBoxCore.getContext();
            for (BUserInfo user : BlackBoxCore.get().getUsers()) {
                for (android.content.pm.ApplicationInfo app
                        : BlackBoxCore.get().getInstalledApplications(0, user.id)) {
                    String packageName = app.packageName;
                    if (packageName == null || known.contains(packageName)
                            || SCANNED_NON_MODULES.contains(packageName)
                            || packageName.equals(BlackBoxCore.getHostPkg())) {
                        continue;
                    }
                    File apk = BEnvironment.getBaseApkDir(packageName);
                    if (!apk.isFile() && context != null) {
                        try {
                            android.content.pm.PackageInfo host = context
                                    .getPackageManager()
                                    .getPackageInfo(packageName, 0);
                            if (host.applicationInfo != null
                                    && host.applicationInfo.sourceDir != null) {
                                apk = new File(host.applicationInfo.sourceDir);
                            }
                        } catch (Throwable noHostInstall) {
                            // Guest-only install; base.apk path above is
                            // the only candidate.
                        }
                    }
                    if (!apk.isFile()) continue;
                    ModuleInfo info =
                            registerInstalledModuleIfModule(apk, false);
                    if (info != null) {
                        known.add(packageName);
                        registered++;
                    } else {
                        SCANNED_NON_MODULES.add(packageName);
                    }
                }
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Installed-guest module scan failed", failure);
        }
        return registered;
    }

    private static void copyIfStale(File source, File dest) throws Exception {
        if (source.getCanonicalPath().equals(dest.getCanonicalPath())) return;
        if (dest.isFile() && dest.length() == source.length()) return;
        File parent = dest.getParentFile();
        if (parent != null) BzFileUtils.mkdirs(parent);
        try {
            java.nio.file.Files.copy(source.toPath(), dest.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable copyFailure) {
            // Files.copy can fail on some storage/SELinux combinations
            // where a plain stream copy works; a failed copy here used
            // to abort auto-registration silently.
            Log.w(TAG, "Files.copy failed for " + dest
                    + ", falling back to stream copy", copyFailure);
            try (InputStream in = new java.io.FileInputStream(source);
                 FileOutputStream out = new FileOutputStream(dest)) {
                byte[] buffer = new byte[8192];
                int count;
                while ((count = in.read(buffer)) != -1) {
                    out.write(buffer, 0, count);
                }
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

    private static ModuleInfo readModule(Bundle state, String packageName) {
        if (state == null || !state.containsKey("apk")) return null;
        ModuleInfo info = new ModuleInfo();
        info.packageName = packageName;
        info.apkPath = state.getString("apk");
        ArrayList<String> apkPaths = state.getStringArrayList("apkPaths");
        info.apkPaths = apkPaths == null || apkPaths.isEmpty()
                ? new ArrayList<>(Collections.singletonList(info.apkPath))
                : apkPaths;
        info.name = first(state.getString("name"), packageName);
        info.version = state.getString("version", "");
        info.description = state.getString("description", "");
        info.apiLevel = state.getInt("apiLevel", -1);
        info.enabled = state.getBoolean("enabled", true);
        ArrayList<String> defaultScopes = state.getStringArrayList("defaultScopes");
        info.defaultScopes = new LinkedHashSet<>(
                defaultScopes == null ? Collections.emptyList() : defaultScopes);
        ArrayList<String> scopes = state.getStringArrayList("scopes");
        info.scopes = new LinkedHashSet<>(scopes == null ? info.defaultScopes : scopes);
        info.format = first(state.getString("format"), "modern");
        info.legacyMinVersion = state.getInt("legacyMinVersion", -1);
        ArrayList<String> entryClasses = state.getStringArrayList("entryClasses");
        info.entryClasses = entryClasses == null ? new ArrayList<>() : entryClasses;
        info.lastLoadStatus = state.getString("lastStatus", "");
        info.failureReason = state.getString("failureReason", "");
        return info;
    }

    public static void setEnabled(String packageName, boolean enabled) {
        try {
            stateService().setModuleEnabled(packageName, enabled);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to persist module enabled state", e);
        }
        LSPlantHookBackend.setModuleEnabled(packageName, enabled);
    }

    public static void setScopes(String packageName, Set<String> scopes) {
        if (TextUtils.isEmpty(packageName) || scopes == null) {
            throw new IllegalArgumentException("Module package and scopes are required");
        }
        try {
            stateService().setScopes(packageName, scopes.toArray(new String[0]));
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to persist module scopes", e);
        }
    }

    /**
     * Effective scope for a user: persisted scopes with per-user
     * scopeOverride entries applied. Used by VirtualXposedService
     * getScope() so module apps see the same scope the UI configured.
     */
    public static List<String> getEffectiveScope(String modulePackage, int userId) {
        Set<String> scope = new LinkedHashSet<>();
        try {
            Bundle state = stateService().getModuleState(modulePackage);
            ArrayList<String> scopes = state.getStringArrayList("scopes");
            if (scopes == null) scopes = state.getStringArrayList("defaultScopes");
            if (scopes != null) scope.addAll(scopes);
            String prefix = "scopeOverride|" + userId + "|";
            for (String key : state.keySet()) {
                if (!key.startsWith(prefix)) continue;
                String target = key.substring(prefix.length());
                if (state.getBoolean(key, false)) scope.add(target);
                else scope.remove(target);
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Effective scope read failed for " + modulePackage, failure);
        }
        return new ArrayList<>(scope);
    }

    public static boolean isScopedForApplication(String modulePackage, String targetPackage, int userId) {
        if (TextUtils.isEmpty(modulePackage) || TextUtils.isEmpty(targetPackage)) return false;
        try {
            return stateService().isScopedForApplication(modulePackage, targetPackage, userId);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to read module scope", e);
        }
    }

    static boolean resolveScope(Set<String> scopes, Boolean userOverride, String targetPackage) {
        if (targetPackage == null || targetPackage.isEmpty()) return false;
        if (userOverride != null) return userOverride;
        return scopes != null && scopes.contains(targetPackage);
    }

    public static void setScopeForApplication(String modulePackage, String targetPackage, int userId, boolean enabled) {
        if (TextUtils.isEmpty(modulePackage) || TextUtils.isEmpty(targetPackage) || userId < 0) {
            throw new IllegalArgumentException("Module, target package, and user ID are required");
        }
        try {
            stateService().setScopeForApplication(modulePackage, targetPackage, userId, enabled);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to persist LSPosed module scope", e);
        }
    }

    public static void removeModule(String packageName) {
        Context context = BlackBoxCore.getContext();
        if (context == null) throw new IllegalStateException("BlackBoxCore context is not initialized");
        ModuleInfo info;
        try {
            info = readModule(stateService().getModuleState(packageName), packageName);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to read module state", e);
        }
        if (info != null && info.apkPath != null) new File(info.apkPath).delete();
        if (info != null && info.apkPaths != null) {
            for (String path : info.apkPaths) new File(path).delete();
        }
        try {
            for (BUserInfo user : BlackBoxCore.get().getUsers()) {
                BlackBoxCore.get().uninstallPackageAsUser(packageName, user.id);
            }
        } catch (Throwable ignored) {}
        try {
            if (!stateService().removeModuleState(packageName)) {
                throw new IllegalStateException("Unable to remove module state");
            }
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to remove module state", e);
        }
        appendLog("Removed " + packageName);
    }

    public static void appendLog(String message) {
        // Logging must never break the operation being logged (module
        // detection runs inside install; a dead state binder there
        // would otherwise abort auto-registration).
        try {
            stateService().appendLog(message);
        } catch (Throwable logFailure) {
            Log.w(TAG, "Unable to append module log: " + message, logFailure);
        }
    }

    public static List<String> getLogs() {
        try {
            String[] logs = stateService().getLogs();
            List<String> result = new ArrayList<>();
            Collections.addAll(result, logs);
            Collections.sort(result);
            Collections.reverse(result);
            return result;
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to read module logs", e);
        }
    }

    public static String createBackupJson() {
        try {
            JSONObject root = new JSONObject();
            root.put("schemaVersion", 1);
            JSONArray modules = new JSONArray();
            for (ModuleInfo info : getModules()) {
                Bundle state = stateService().getModuleState(info.packageName);
                JSONObject module = new JSONObject();
                module.put("packageName", info.packageName);
                module.put("enabled", info.enabled);
                module.put("scopes", new JSONArray(
                        state.getStringArrayList("scopes") == null
                                ? new ArrayList<>() : state.getStringArrayList("scopes")));
                JSONArray overrides = new JSONArray();
                for (String key : state.keySet()) {
                    if (!key.startsWith("scopeOverride|")) continue;
                    String[] parts = key.substring("scopeOverride|".length()).split("\\|", 2);
                    if (parts.length != 2) continue;
                    JSONObject override = new JSONObject();
                    override.put("userId", Integer.parseInt(parts[0]));
                    override.put("packageName", parts[1]);
                    override.put("enabled", state.getBoolean(key));
                    overrides.put(override);
                }
                module.put("scopeOverrides", overrides);
                modules.put(module);
            }
            root.put("modules", modules);
            return root.toString(2);
        } catch (RemoteException | JSONException | NumberFormatException e) {
            throw new IllegalStateException("Unable to create module settings backup", e);
        }
    }

    public static int restoreBackupJson(String json) {
        if (TextUtils.isEmpty(json)) throw new IllegalArgumentException("Backup file is empty");
        try {
            JSONObject root = new JSONObject(json);
            if (root.getInt("schemaVersion") != 1) {
                throw new IllegalArgumentException("Unsupported module backup version");
            }
            JSONArray modules = root.getJSONArray("modules");
            Set<String> installed = new LinkedHashSet<>();
            for (ModuleInfo info : getModules()) installed.add(info.packageName);
            int restored = 0;
            IModuleStateService service = stateService();
            for (int i = 0; i < modules.length(); i++) {
                JSONObject module = modules.getJSONObject(i);
                String packageName = module.getString("packageName");
                if (!isValidPackageName(packageName)) {
                    throw new IllegalArgumentException("Invalid module package in backup");
                }
                if (!installed.contains(packageName)) continue;

                Bundle current = service.getModuleState(packageName);
                Bundle update = new Bundle();
                for (String key : current.keySet()) {
                    if (key.startsWith("scopeOverride|")) update.putString(key, null);
                }
                boolean enabled = module.getBoolean("enabled");
                update.putBoolean("enabled", enabled);
                JSONArray scopesJson = module.getJSONArray("scopes");
                ArrayList<String> scopes = new ArrayList<>();
                for (int j = 0; j < scopesJson.length(); j++) {
                    String scope = scopesJson.getString(j);
                    if (!isValidPackageName(scope)) {
                        throw new IllegalArgumentException("Invalid module scope in backup: " + scope);
                    }
                    scopes.add(scope);
                }
                update.putStringArrayList("scopes", scopes);

                JSONArray overrides = module.getJSONArray("scopeOverrides");
                for (int j = 0; j < overrides.length(); j++) {
                    JSONObject override = overrides.getJSONObject(j);
                    int userId = override.getInt("userId");
                    String targetPackage = override.getString("packageName");
                    if (userId < 0 || !isValidPackageName(targetPackage)) {
                        throw new IllegalArgumentException("Invalid per-app scope in backup");
                    }
                    update.putBoolean("scopeOverride|" + userId + "|" + targetPackage,
                            override.getBoolean("enabled"));
                }
                if (!service.saveModuleState(packageName, update)) {
                    throw new IllegalStateException("Unable to restore settings for " + packageName);
                }
                LSPlantHookBackend.setModuleEnabled(packageName, enabled);
                restored++;
            }
            appendLog("Restored settings for " + restored + " module(s)");
            return restored;
        } catch (JSONException | RemoteException e) {
            throw new IllegalArgumentException("Invalid module backup: " + e.getMessage(), e);
        }
    }

    /**
     * Cheap startup gate: does any enabled module scope to this guest?
     * Fail-safe to false so module-service problems degrade to baseline
     * guest startup instead of hanging/crashing it.
     */
    public static boolean hasEnabledModuleScopedTo(String targetPackage, int userId) {
        if (TextUtils.isEmpty(targetPackage)) return false;
        try {
            for (ModuleInfo module : getModules()) {
                if (module.enabled
                        && isScopedForApplication(module.packageName, targetPackage, userId)) {
                    return true;
                }
            }
        } catch (Throwable failure) {
            Log.w(TAG, "Module scope check failed for " + targetPackage
                    + "; treating as no scoped modules", failure);
        }
        return false;
    }

    public static void loadForApplication(Application application, String targetPackage, int userId) {
        if (application == null || TextUtils.isEmpty(targetPackage)) return;
        List<ModuleInfo> modules;
        try {
            modules = getModules();
        } catch (Throwable failure) {
            Log.w(TAG, "Unable to list modules for " + targetPackage
                    + "; continuing without modules", failure);
            return;
        }
        // Initialize LSPlant once, before any module callback, only
        // when at least one enabled module scopes to this guest.
        // Diagnosing here (with the native reason) beats a bare
        // "LSPlant could not initialize" inside onPackageReady.
        boolean anyScoped = false;
        for (ModuleInfo module : modules) {
            if (module.enabled
                    && isScopedForApplication(module.packageName, targetPackage, userId)) {
                anyScoped = true;
                break;
            }
        }
        if (anyScoped) {
            String lsPlantError = NativeCore.ensureLsPlantInitialized();
            appendLog("LSPlant init for " + targetPackage + ": "
                    + (lsPlantError == null ? "ok"
                       : lsPlantError.startsWith("ok") ? lsPlantError
                       : "FAILED: " + lsPlantError));
        }
        for (ModuleInfo module : modules) {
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
                boolean moduleEnabled;
                try {
                    moduleEnabled = isEnabled(module.packageName);
                } catch (Throwable failure) {
                    Log.w(TAG, "Module enabled check failed for "
                            + module.packageName + "; skipping it", failure);
                    continue;
                }
                if (!moduleEnabled) continue;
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
            // Dex path: base + copied splits (entry class may be in a split).
            List<String> dexPaths = new ArrayList<>();
            if (module.apkPaths != null) {
                for (String path : module.apkPaths) {
                    if (!TextUtils.isEmpty(path) && new File(path).isFile()
                            && !dexPaths.contains(path)) {
                        dexPaths.add(path);
                    }
                }
            }
            if (dexPaths.isEmpty()) dexPaths.add(apk.getAbsolutePath());
            String dexPath = TextUtils.join(File.pathSeparator, dexPaths);

            // Parent classloader MUST see the framework API classes.
            // Modern modules compile against libxposed api/service
            // compileOnly (verified for Toki 1.0.4: TokiModule is defined
            // in its dex, io.github.libxposed.api.XposedModule is only
            // referenced), so with the guest (TikTok) loader as parent
            // the entry class fails to link its superclass and loadClass
            // surfaces ClassNotFoundException -- the exact build-22
            // activation-log failure. The composite parent resolves
            // framework packages from the BlackBox host loader (single
            // copy, so instanceof XposedModuleInterface works) and
            // everything else from the guest loader first.
            ClassLoader frameworkParent = new FrameworkClassLoader(
                    targetLoader, ModuleManager.class.getClassLoader());
            // Child-first: module dex wins over the guest for every
            // non-framework class. Parent-first delegation (the
            // DexClassLoader default) let the guest resolve the
            // module's own obfuscated classes first -- Toki and
            // TikTok both define short names like q4/af/bk0, so
            // Toki code linked against TikTok classes and died with
            // NoSuchMethodError/VerifyError (build-27 activation
            // log). Real LSPosed loads module code child-first and
            // modules reach target classes explicitly via
            // param.classLoader, never via parent delegation.
            ModuleDexClassLoader loader = new ModuleDexClassLoader(
                    dexPath, optimized.getAbsolutePath(),
                    nativeLibraryPath, frameworkParent);
            appendLog(module.packageName + ": loading for " + targetPackage
                    + " apk=" + apk.getAbsolutePath()
                    + " size=" + apk.length()
                    + " canRead=" + apk.canRead()
                    + " dexFiles=" + dexPaths.size()
                    + " dexEntries=" + describeDexEntries(dexPaths)
                    + " classLoader=child-first(module>framework-host>guest)");

            List<String> entries = new ArrayList<>();
            if (module.entryClasses != null) {
                for (String entry : module.entryClasses) {
                    if (isValidEntryClass(entry) && !entries.contains(entry)) entries.add(entry);
                }
            }
            if (entries.isEmpty()) {
                for (String entry : readEntryList(apk)) {
                    if (!entries.contains(entry)) entries.add(entry);
                }
                for (String entry : readLegacyEntries(apk)) {
                    if (!entries.contains(entry)) entries.add(entry);
                }
            }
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
                    Class<?> entryClass;
                    if (module.packageName.equals(targetPackage)) {
                        // Self-load for activation detection: resolve the
                        // entry through the app's own classloader so the
                        // module code and the settings UI share one copy
                        // of every class. Loading via the child
                        // DexClassLoader would create duplicate classes
                        // and the activation flag/method hook would land
                        // on the copy the UI never reads.
                        try {
                            entryClass = targetLoader.loadClass(entry);
                        } catch (ClassNotFoundException notInAppLoader) {
                            entryClass = loadEntryClass(loader, dexPaths,
                                    nativeLibraryPath, frameworkParent, entry, module);
                        }
                    } else {
                        entryClass = loadEntryClass(loader, dexPaths,
                                nativeLibraryPath, frameworkParent, entry, module);
                    }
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

    /**
     * Parent for module DexClassLoaders: framework API packages
     * (io.github.libxposed.*, de.robv.android.xposed.*) resolve from the
     * BlackBox host loader -- modules compile against them compileOnly
     * and expect the framework to provide them -- everything else from
     * the guest loader first, host as fallback.
     */
    static final class FrameworkClassLoader extends ClassLoader {
        private final ClassLoader guestLoader;
        private final ClassLoader hostLoader;
        // ClassLoader.getClassLoadingLock is not in the Android SDK stub,
        // so per-name locks are kept here instead.
        private final ConcurrentHashMap<String, Object> classLoadingLocks =
                new ConcurrentHashMap<>();

        FrameworkClassLoader(ClassLoader guestLoader, ClassLoader hostLoader) {
            super(null);
            this.guestLoader = guestLoader;
            this.hostLoader = hostLoader;
        }

        private static boolean isFrameworkClass(String name) {
            return name.startsWith("io.github.libxposed.")
                    || name.startsWith("de.robv.android.xposed.");
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve)
                throws ClassNotFoundException {
            synchronized (classLoadingLocks.computeIfAbsent(name, k -> new Object())) {
                Class<?> loaded = findLoadedClass(name);
                if (loaded != null) {
                    if (resolve) resolveClass(loaded);
                    return loaded;
                }
                ClassLoader first = isFrameworkClass(name) ? hostLoader : guestLoader;
                ClassLoader second = first == hostLoader ? guestLoader : hostLoader;
                try {
                    return first.loadClass(name);
                } catch (ClassNotFoundException | NoClassDefFoundError e) {
                    return second.loadClass(name);
                }
            }
        }

        @Override
        protected java.net.URL findResource(String name) {
            java.net.URL url = guestLoader.getResource(name);
            return url != null ? url : hostLoader.getResource(name);
        }

        @Override
        protected java.util.Enumeration<java.net.URL> findResources(String name)
                throws java.io.IOException {
            java.util.List<java.net.URL> urls = new ArrayList<>();
            java.util.Enumeration<java.net.URL> guest = guestLoader.getResources(name);
            while (guest.hasMoreElements()) urls.add(guest.nextElement());
            java.util.Enumeration<java.net.URL> host = hostLoader.getResources(name);
            while (host.hasMoreElements()) urls.add(host.nextElement());
            return Collections.enumeration(urls);
        }

        @Override
        protected String findLibrary(String libName) {
            try {
                java.lang.reflect.Method m = ClassLoader.class
                        .getDeclaredMethod("findLibrary", String.class);
                m.setAccessible(true);
                String path = (String) m.invoke(guestLoader, libName);
                if (path != null) return path;
                return (String) m.invoke(hostLoader, libName);
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    // ---- Child-first module classloading ----
    //
    // Order: (1) framework API + boot/platform classes from the parent
    // (FrameworkClassLoader: libxposed/de.robv from host, so framework
    // type identity is shared); (2) classes defined in the module dex
    // via findClass; (3) everything else from the parent (guest first,
    // host fallback). Only ClassNotFoundException from findClass falls
    // through -- a class the module defines but fails to link/verify
    // must surface its real error, not silently bind to a same-named
    // guest class.

    private interface ClassFinder {
        Class<?> find(String name) throws ClassNotFoundException;
    }

    private interface ClassResolver {
        void resolve(Class<?> clazz);
    }

    private static boolean isFrameworkOrBootClass(String name) {
        return FrameworkClassLoader.isFrameworkClass(name)
                || name.startsWith("java.")
                || name.startsWith("javax.")
                || name.startsWith("jdk.")
                || name.startsWith("sun.")
                || name.startsWith("android.")
                || name.startsWith("dalvik.")
                || name.startsWith("libcore.");
    }

    private static Class<?> loadModuleClass(ClassLoader loader,
                                            ClassFinder loadedFinder,
                                            ClassFinder finder,
                                            ClassResolver resolver,
                                            String name, boolean resolve)
            throws ClassNotFoundException {
        Class<?> clazz = loadedFinder.find(name);
        if (clazz == null && !name.startsWith("[")
                && !isFrameworkOrBootClass(name)) {
            try {
                clazz = finder.find(name);
            } catch (ClassNotFoundException notDefinedInModule) {
                clazz = null;
            }
        }
        if (clazz == null) {
            ClassLoader parent = loader.getParent();
            if (parent == null) throw new ClassNotFoundException(name);
            clazz = parent.loadClass(name);
        }
        if (resolve) resolver.resolve(clazz);
        return clazz;
    }

    private static java.net.URL moduleResource(java.net.URL own,
                                               ClassLoader parent,
                                               String name) {
        return own != null ? own
                : (parent != null ? parent.getResource(name) : null);
    }

    private static java.util.Enumeration<java.net.URL> moduleResources(
            java.util.Enumeration<java.net.URL> own,
            ClassLoader parent, String name) throws java.io.IOException {
        java.util.List<java.net.URL> urls = new ArrayList<>();
        while (own.hasMoreElements()) urls.add(own.nextElement());
        if (parent != null) {
            java.util.Enumeration<java.net.URL> parentUrls =
                    parent.getResources(name);
            while (parentUrls.hasMoreElements()) {
                java.net.URL url = parentUrls.nextElement();
                if (!urls.contains(url)) urls.add(url);
            }
        }
        return Collections.enumeration(urls);
    }

    static final class ModuleDexClassLoader extends DexClassLoader {
        private final ConcurrentHashMap<String, Object> locks =
                new ConcurrentHashMap<>();

        ModuleDexClassLoader(String dexPath, String optimizedDirectory,
                             String librarySearchPath, ClassLoader parent) {
            super(dexPath, optimizedDirectory, librarySearchPath, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve)
                throws ClassNotFoundException {
            synchronized (locks.computeIfAbsent(name, k -> new Object())) {
                return loadModuleClass(this, this::findLoadedClass,
                        this::findClass, this::resolveClass, name, resolve);
            }
        }

        @Override
        public java.net.URL getResource(String name) {
            return moduleResource(findResource(name), getParent(), name);
        }

        @Override
        public java.util.Enumeration<java.net.URL> getResources(String name)
                throws java.io.IOException {
            return moduleResources(findResources(name), getParent(), name);
        }
    }

    static final class ModulePathClassLoader
            extends dalvik.system.PathClassLoader {
        private final ConcurrentHashMap<String, Object> locks =
                new ConcurrentHashMap<>();

        ModulePathClassLoader(String dexPath, ClassLoader parent) {
            super(dexPath, parent);
        }

        ModulePathClassLoader(String dexPath, String librarySearchPath,
                              ClassLoader parent) {
            super(dexPath, librarySearchPath, parent);
        }

        @Override
        protected Class<?> loadClass(String name, boolean resolve)
                throws ClassNotFoundException {
            synchronized (locks.computeIfAbsent(name, k -> new Object())) {
                return loadModuleClass(this, this::findLoadedClass,
                        this::findClass, this::resolveClass, name, resolve);
            }
        }

        @Override
        public java.net.URL getResource(String name) {
            return moduleResource(findResource(name), getParent(), name);
        }

        @Override
        public java.util.Enumeration<java.net.URL> getResources(String name)
                throws java.io.IOException {
            return moduleResources(findResources(name), getParent(), name);
        }
    }

    /**
     * Load a module entry class, falling back to PathClassLoader and
     * then InMemoryDexClassLoader if the DexClassLoader cannot open the
     * dex (e.g. optimized-dir problems in the guest process). Every
     * attempt is logged with suppressed exceptions so the activation
     * log pinpoints the failure instead of a bare ClassNotFoundException.
     */
    private static Class<?> loadEntryClass(ModuleDexClassLoader loader, List<String> dexPaths,
                                           String nativeLibraryPath,
                                           ClassLoader frameworkParent,
                                           String entry, ModuleInfo module) throws Exception {
        try {
            return loader.loadClass(entry);
        } catch (ClassNotFoundException | NoClassDefFoundError first) {
            appendLog(module.packageName + ": DexClassLoader failed for " + entry
                    + " (" + describeThrowable(first) + "); trying PathClassLoader");
        }
        String dexPath = TextUtils.join(File.pathSeparator, dexPaths);
        try {
            ModulePathClassLoader pathLoader = Build.VERSION.SDK_INT >= 27
                    ? new ModulePathClassLoader(
                            dexPath, nativeLibraryPath, frameworkParent)
                    : new ModulePathClassLoader(dexPath, frameworkParent);
            return pathLoader.loadClass(entry);
        } catch (ClassNotFoundException | NoClassDefFoundError second) {
            appendLog(module.packageName + ": PathClassLoader failed for " + entry
                    + " (" + describeThrowable(second) + "); trying in-memory dex");
        }
        List<java.nio.ByteBuffer> dexBuffers = new ArrayList<>();
        for (String path : dexPaths) {
            try (ZipFile zip = new ZipFile(new File(path))) {
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry zipEntry = entries.nextElement();
                    String name = zipEntry.getName();
                    if (name.matches("classes\\d*\\.dex")) {
                        try (InputStream in = zip.getInputStream(zipEntry)) {
                            java.io.ByteArrayOutputStream out =
                                    new java.io.ByteArrayOutputStream();
                            byte[] buffer = new byte[8192];
                            int count;
                            while ((count = in.read(buffer)) != -1) {
                                out.write(buffer, 0, count);
                            }
                            dexBuffers.add(java.nio.ByteBuffer.wrap(out.toByteArray()));
                        }
                    }
                }
            }
        }
        if (dexBuffers.isEmpty()) {
            throw new ClassNotFoundException(
                    entry + " (no classes*.dex in " + dexPaths + ")");
        }
        // InMemoryDexClassLoader is final in the Android SDK, so this
        // last-resort fallback cannot be child-first; it only runs if
        // both child-first loaders failed to open the dex at all.
        dalvik.system.InMemoryDexClassLoader memoryLoader = Build.VERSION.SDK_INT >= 27
                ? new dalvik.system.InMemoryDexClassLoader(
                        dexBuffers.toArray(new java.nio.ByteBuffer[0]),
                        nativeLibraryPath, frameworkParent)
                : new dalvik.system.InMemoryDexClassLoader(
                        dexBuffers.toArray(new java.nio.ByteBuffer[0]), frameworkParent);
        return memoryLoader.loadClass(entry);
    }

    private static String describeThrowable(Throwable t) {
        // Full cause chain: a bare InvocationTargetException (module
        // constructor / reflective invoke) hides the real failure.
        StringBuilder sb = new StringBuilder();
        for (Throwable cause = t; cause != null; cause = cause.getCause()) {
            if (sb.length() > 0) sb.append(" <- caused by ");
            sb.append(cause.getClass().getSimpleName());
            if (cause.getMessage() != null) sb.append(": ").append(cause.getMessage());
            if (cause.getCause() == cause) break;
        }
        for (Throwable suppressed : t.getSuppressed()) {
            sb.append(" [suppressed ").append(suppressed.getClass().getSimpleName())
                    .append(": ").append(suppressed.getMessage()).append(']');
        }
        String text = sb.toString();
        return text.length() > 600 ? text.substring(0, 600) : text;
    }

    private static String describeDexEntries(List<String> dexPaths) {
        List<String> found = new ArrayList<>();
        for (String path : dexPaths) {
            try (ZipFile zip = new ZipFile(new File(path))) {
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    String name = entries.nextElement().getName();
                    if (name.matches("classes\\d*\\.dex")) {
                        found.add(new File(path).getName() + "!" + name);
                    }
                }
            } catch (Throwable t) {
                found.add(new File(path).getName() + "!<unreadable:"
                        + t.getClass().getSimpleName() + ">");
            }
        }
        return found.toString();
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
        if (failure == null) throw new IllegalArgumentException("Failure is required");
        // Framework-caused failures (LSPlant hook engine could not
        // initialize on this ART runtime) are not the module's fault:
        // counting them toward auto-disable silently disables the
        // module after 3 target launches, after which its app no
        // longer receives the XposedService binder and forever shows
        // "Inactive" (Toki, build-31). Log, but do not count.
        String message = String.valueOf(failure.getMessage());
        if (message.contains("LSPlant could not initialize")
                || message.contains("LSPlant failed to install")) {
            appendLog(packageName + ": failed " + entry + " ("
                    + failure.getClass().getSimpleName() + ": " + message
                    + ") [framework failure; not counted toward auto-disable]");
            return;
        }
        try {
            // Unwrap InvocationTargetException etc.: log the full
            // cause chain, not just the wrapper type/message.
            String detail = failure.getCause() != null
                    ? describeThrowable(failure)
                    : failure.getMessage();
            stateService().recordFailure(packageName, targetPackage, entry,
                    failure.getClass().getSimpleName(), detail);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to record module failure for " + packageName, e);
        }
    }

    private static void recordModuleSuccess(String packageName, String targetPackage) {
        try {
            stateService().recordSuccess(packageName, targetPackage);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to record module success for " + packageName, e);
        }
    }

    private static boolean isEnabled(String packageName) {
        try {
            return stateService().isModuleEnabled(packageName);
        } catch (RemoteException e) {
            throw new IllegalStateException("Unable to read module enabled state", e);
        }
    }

    private static IModuleStateService stateService() {
        android.os.IBinder binder = BlackBoxCore.get().getService(ServiceManager.MODULE_STATE);
        if (binder == null || !binder.isBinderAlive()) {
            throw new IllegalStateException("Module state service is unavailable");
        }
        return IModuleStateService.Stub.asInterface(binder);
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
                    if (!line.isEmpty() && !line.startsWith("#")) result.add(line);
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
                    if (!line.isEmpty() && !line.startsWith("#")) result.add(line);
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
            // Reflective fallback for entries that do not implement the
            // host IXposedHookLoadPackage copy (e.g. bundled de.robv
            // stubs, or a static handleLoadPackage). getMethods() also
            // returns the *abstract* interface method; invoking that
            // reflective Method throws AbstractMethodError ("abstract
            // method ... on receiver java.lang.Class<...>") -- the
            // build-28 UnleashedTikTok failure. Only invoke a concrete
            // method declared by the entry class hierarchy itself.
            Method concrete = null;
            for (Class<?> type = entryClass; type != null && concrete == null;
                    type = type.getSuperclass()) {
                for (Method method : type.getDeclaredMethods()) {
                    if (!method.getName().equals("handleLoadPackage")) continue;
                    if (method.getParameterTypes().length != 1) continue;
                    if (java.lang.reflect.Modifier.isAbstract(method.getModifiers())) continue;
                    concrete = method;
                    break;
                }
            }
            if (concrete != null) {
                Class<?> paramType = concrete.getParameterTypes()[0];
                java.lang.reflect.Constructor<?> paramConstructor =
                        paramType.getDeclaredConstructor();
                paramConstructor.setAccessible(true);
                Object param = paramConstructor.newInstance();
                setFieldIfPresent(paramType, param, "packageName", targetPackage);
                setFieldIfPresent(paramType, param, "processName", processName);
                setFieldIfPresent(paramType, param, "classLoader", loader);
                setFieldIfPresent(paramType, param, "appInfo", appInfo);
                setFieldIfPresent(paramType, param, "isFirstApplication", targetPackage.equals(processName));
                concrete.setAccessible(true);
                boolean isStatic = java.lang.reflect.Modifier.isStatic(concrete.getModifiers());
                concrete.invoke(isStatic ? null : instance, param);
                return true;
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
