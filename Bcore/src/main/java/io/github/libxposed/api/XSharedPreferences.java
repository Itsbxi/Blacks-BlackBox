package io.github.libxposed.api;

import android.content.Context;
import android.content.SharedPreferences;

import java.util.Map;
import java.util.Set;

public class XSharedPreferences {
    private final SharedPreferences preferences;

    public XSharedPreferences(String modulePackageName) {
        this(modulePackageName, defaultFileName(modulePackageName), null);
    }

    public XSharedPreferences(String modulePackageName, Context moduleContext) {
        this(modulePackageName, defaultFileName(modulePackageName), moduleContext);
    }

    public XSharedPreferences(String modulePackageName, String preferenceName) {
        this(modulePackageName, preferenceName, null);
    }

    public XSharedPreferences(String modulePackageName, String preferenceName, Context moduleContext) {
        Context context = XposedInterface.resolveModuleContext(modulePackageName, moduleContext);
        preferences = context == null ? null : context.getSharedPreferences(
                preferenceName == null || preferenceName.isEmpty()
                        ? defaultFileName(modulePackageName)
                        : preferenceName,
                Context.MODE_PRIVATE);
    }

    private static String defaultFileName(String modulePackageName) {
        return modulePackageName == null ? "xposed" : modulePackageName + "_preferences";
    }

    public boolean getBoolean(String key, boolean defValue) {
        return preferences == null ? defValue : preferences.getBoolean(key, defValue);
    }

    public String getString(String key, String defValue) {
        return preferences == null ? defValue : preferences.getString(key, defValue);
    }

    public int getInt(String key, int defValue) {
        return preferences == null ? defValue : preferences.getInt(key, defValue);
    }

    public long getLong(String key, long defValue) {
        return preferences == null ? defValue : preferences.getLong(key, defValue);
    }

    public float getFloat(String key, float defValue) {
        return preferences == null ? defValue : preferences.getFloat(key, defValue);
    }

    public Set<String> getStringSet(String key, Set<String> defValue) {
        return preferences == null ? defValue : preferences.getStringSet(key, defValue);
    }

    public Map<String, ?> getAll() {
        return preferences == null ? java.util.Collections.emptyMap() : preferences.getAll();
    }

    public boolean contains(String key) {
        return preferences != null && preferences.contains(key);
    }

    public void reload() {
    }

    public void makeWorldReadable() {
    }
}
