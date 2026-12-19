package top.niunaijun.blackbox.core.system.xposed;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.core.system.ISystemService;

public final class BModuleStateService extends IModuleStateService.Stub implements ISystemService {
    private static final String PREF_NAME = "modern_lsposed_modules";
    private static final String KEY_LOG = "activation_logs";
    private static final int MAX_FAILURES = 3;
    private static final int MAX_LOG_LINES = 200;
    private static final Pattern PACKAGE_NAME_PATTERN =
            Pattern.compile("[A-Za-z_][A-Za-z0-9_]*(\\.[A-Za-z_][A-Za-z0-9_]*)+");
    private static final BModuleStateService INSTANCE = new BModuleStateService();

    private final Object stateLock = new Object();

    private BModuleStateService() {}

    public static BModuleStateService get() {
        return INSTANCE;
    }

    @Override
    public void systemReady() {}

    @Override
    public Bundle getModules() {
        synchronized (stateLock) {
            SharedPreferences prefs = preferences();
            Set<String> packages = new LinkedHashSet<>();
            for (String key : prefs.getAll().keySet()) {
                int separator = key.indexOf('|');
                if (separator > 0) packages.add(key.substring(0, separator));
            }
            Bundle modules = new Bundle();
            for (String packageName : packages) {
                Bundle state = getModuleStateLocked(prefs, packageName);
                if (state.containsKey("apk")) modules.putBundle(packageName, state);
            }
            return modules;
        }
    }

    @Override
    public Bundle getModuleState(String packageName) {
        validatePackage(packageName);
        synchronized (stateLock) {
            return getModuleStateLocked(preferences(), packageName);
        }
    }

    @Override
    public boolean saveModuleState(String packageName, Bundle state) {
        validatePackage(packageName);
        if (state == null) throw new IllegalArgumentException("Module state is required");
        synchronized (stateLock) {
            SharedPreferences.Editor editor = preferences().edit();
            for (String field : state.keySet()) {
                if (!isValidStateField(field)) {
                    throw new IllegalArgumentException("Invalid module state field");
                }
                String key = packageName + "|" + field;
                Object value = state.get(field);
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
                } else if (value instanceof ArrayList<?>) {
                    Set<String> strings = new LinkedHashSet<>();
                    for (Object item : (ArrayList<?>) value) {
                        if (!(item instanceof String)) {
                            throw new IllegalArgumentException(
                                    "Expected string values for module state field " + field);
                        }
                        strings.add((String) item);
                    }
                    editor.putStringSet(key, strings);
                } else {
                    throw new IllegalArgumentException("Unsupported module state value for " + field);
                }
            }
            return editor.commit();
        }
    }

    @Override
    public boolean removeModuleState(String packageName) {
        validatePackage(packageName);
        synchronized (stateLock) {
            SharedPreferences prefs = preferences();
            SharedPreferences.Editor editor = prefs.edit();
            String prefix = packageName + "|";
            for (String key : prefs.getAll().keySet()) {
                if (key.startsWith(prefix)) editor.remove(key);
            }
            return editor.commit();
        }
    }

    @Override
    public boolean isModuleEnabled(String packageName) {
        validatePackage(packageName);
        synchronized (stateLock) {
            return preferences().getBoolean(packageName + "|enabled", false);
        }
    }

    @Override
    public void setModuleEnabled(String packageName, boolean enabled) {
        validatePackage(packageName);
        synchronized (stateLock) {
            SharedPreferences.Editor editor = preferences().edit()
                    .putBoolean(packageName + "|enabled", enabled);
            if (enabled) {
                editor.putInt(packageName + "|failureCount", 0)
                        .putString(packageName + "|lastStatus", "Enabled; waiting for next app launch")
                        .remove(packageName + "|failureReason");
            }
            requireSaved(editor.commit(), "module enabled state");
        }
    }

    @Override
    public void setScopes(String packageName, String[] scopes) {
        validatePackage(packageName);
        if (scopes == null) throw new IllegalArgumentException("Scopes are required");
        synchronized (stateLock) {
            Set<String> values = new LinkedHashSet<>();
            Collections.addAll(values, scopes);
            requireSaved(preferences().edit().putStringSet(packageName + "|scopes", values).commit(),
                    "module scopes");
        }
    }

    @Override
    public boolean isScopedForApplication(String packageName, String targetPackage, int userId) {
        validateScope(packageName, targetPackage, userId);
        synchronized (stateLock) {
            SharedPreferences prefs = preferences();
            // Implicit self-scope for LEGACY modules only: they detect
            // activation by hooking a flag/method in their own package
            // from handleLoadPackage, so an enabled legacy module must
            // load in its own app process or its UI forever reports
            // "Inactive". Modern libxposed modules (e.g. Toki, API 102)
            // are NOT loaded into their own app by real LSPosed; they
            // detect activation via the IXposedService binder delivered
            // by VirtualXposedService. Enabled state is still checked
            // by callers, so a disabled module never loads.
            if (packageName.equals(targetPackage)) {
                return "legacy".equals(prefs.getString(packageName + "|format", "modern"));
            }
            String overrideKey = packageName + "|scopeOverride|" + userId + "|" + targetPackage;
            if (prefs.contains(overrideKey)) return prefs.getBoolean(overrideKey, false);
            return prefs.getStringSet(packageName + "|scopes", Collections.emptySet())
                    .contains(targetPackage);
        }
    }

    @Override
    public void setScopeForApplication(
            String packageName, String targetPackage, int userId, boolean enabled) {
        validateScope(packageName, targetPackage, userId);
        synchronized (stateLock) {
            String key = packageName + "|scopeOverride|" + userId + "|" + targetPackage;
            requireSaved(preferences().edit().putBoolean(key, enabled).commit(),
                    "per-application module scope");
        }
    }

    @Override
    public int recordFailure(
            String packageName, String targetPackage, String entry, String exceptionType, String detail) {
        validatePackage(packageName);
        if (targetPackage == null || entry == null || exceptionType == null) {
            throw new IllegalArgumentException("Failure details are required");
        }
        synchronized (stateLock) {
            SharedPreferences prefs = preferences();
            FailureUpdate update = nextFailure(
                    prefs.getInt(packageName + "|failureCount", 0),
                    entry, targetPackage, exceptionType, detail);
            SharedPreferences.Editor editor = prefs.edit()
                    .putInt(packageName + "|failureCount", update.count)
                    .putString(packageName + "|lastStatus", update.status)
                    .putString(packageName + "|failureReason", update.reason);
            if (update.disable) editor.putBoolean(packageName + "|enabled", false);
            requireSaved(editor.commit(), "module failure state");
            appendLogLocked(packageName + ": failed " + entry + " (" + exceptionType
                    + (detail == null || detail.isEmpty() ? "" : ": " + detail) + ")");
            if (update.count == MAX_FAILURES) {
                appendLogLocked(packageName + ": disabled after repeated load failures");
            }
            return update.count;
        }
    }

    @Override
    public void recordSuccess(String packageName, String targetPackage) {
        validatePackage(packageName);
        if (targetPackage == null) throw new IllegalArgumentException("Target package is required");
        synchronized (stateLock) {
            requireSaved(preferences().edit()
                    .putInt(packageName + "|failureCount", 0)
                    .putString(packageName + "|lastStatus", "Loaded for " + targetPackage)
                    .remove(packageName + "|failureReason")
                    .commit(), "module success state");
        }
    }

    @Override
    public void appendLog(String message) {
        if (message == null) throw new IllegalArgumentException("Log message is required");
        synchronized (stateLock) {
            appendLogLocked(message);
        }
    }

    @Override
    public String[] getLogs() {
        synchronized (stateLock) {
            Set<String> logs = preferences().getStringSet(KEY_LOG, Collections.emptySet());
            return logs.toArray(new String[0]);
        }
    }

    static FailureUpdate nextFailure(
            int previousCount, String entry, String targetPackage, String exceptionType, String detail) {
        int failures = previousCount + 1;
        String reason = entry + " for " + targetPackage + ": " + exceptionType
                + (detail == null || detail.isEmpty() ? "" : " - " + detail);
        if (reason.length() > 240) reason = reason.substring(0, 240);
        return new FailureUpdate(failures, failures >= MAX_FAILURES,
                "Load failed (" + failures + " failures)", reason);
    }

    private Bundle getModuleStateLocked(SharedPreferences prefs, String packageName) {
        Bundle state = new Bundle();
        String prefix = packageName + "|";
        for (Map.Entry<String, ?> entry : prefs.getAll().entrySet()) {
            if (!entry.getKey().startsWith(prefix)) continue;
            String field = entry.getKey().substring(prefix.length());
            Object value = entry.getValue();
            if (value instanceof Set<?>) {
                ArrayList<String> strings = new ArrayList<>();
                for (Object item : (Set<?>) value) {
                    if (!(item instanceof String)) {
                        throw new IllegalStateException(
                                "Expected string values for persisted module field " + field);
                    }
                    strings.add((String) item);
                }
                state.putStringArrayList(field, strings);
            } else if (value instanceof String) {
                state.putString(field, (String) value);
            } else if (value instanceof Boolean) {
                state.putBoolean(field, (Boolean) value);
            } else if (value instanceof Integer) {
                state.putInt(field, (Integer) value);
            } else if (value instanceof Long) {
                state.putLong(field, (Long) value);
            } else {
                throw new IllegalStateException("Unsupported persisted module value: " + field);
            }
        }
        return state;
    }

    private void appendLogLocked(String message) {
        SharedPreferences prefs = preferences();
        List<String> lines = new ArrayList<>(
                prefs.getStringSet(KEY_LOG, Collections.emptySet()));
        lines.add(System.currentTimeMillis() + " " + message);
        while (lines.size() > MAX_LOG_LINES) lines.remove(0);
        requireSaved(prefs.edit().putStringSet(KEY_LOG, new LinkedHashSet<>(lines)).commit(),
                "module activation log");
    }

    private static SharedPreferences preferences() {
        Context context = BlackBoxCore.getContext();
        if (context == null) throw new IllegalStateException("BlackBoxCore context is not initialized");
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    private static void validatePackage(String packageName) {
        if (packageName == null || packageName.isEmpty()) {
            throw new IllegalArgumentException("Module package name is required");
        }
    }

    static boolean isValidStateField(String field) {
        if (field == null || field.isEmpty()) return false;
        if (!field.contains("|")) return true;
        String[] parts = field.split("\\|", -1);
        if (parts.length != 3 || !"scopeOverride".equals(parts[0])
                || !PACKAGE_NAME_PATTERN.matcher(parts[2]).matches()) {
            return false;
        }
        try {
            return Integer.parseInt(parts[1]) >= 0;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static void validateScope(String packageName, String targetPackage, int userId) {
        validatePackage(packageName);
        if (targetPackage == null || targetPackage.isEmpty() || userId < 0) {
            throw new IllegalArgumentException("Target package and user ID are required");
        }
    }

    private static void requireSaved(boolean saved, String operation) {
        if (!saved) throw new IllegalStateException("Unable to persist " + operation);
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
}
