package de.robv.android.xposed;

import java.util.Map;
import java.util.Set;

public class XSharedPreferences {
    private final io.github.libxposed.api.XSharedPreferences preferences;

    public XSharedPreferences(String packageName) {
        this(packageName, packageName == null ? "xposed" : packageName + "_preferences");
    }

    public XSharedPreferences(String packageName, String preferenceName) {
        preferences = new io.github.libxposed.api.XSharedPreferences(packageName, preferenceName);
    }

    public boolean getBoolean(String key, boolean defValue) {
        return preferences.getBoolean(key, defValue);
    }

    public String getString(String key, String defValue) {
        return preferences.getString(key, defValue);
    }

    public int getInt(String key, int defValue) {
        return preferences.getInt(key, defValue);
    }

    public long getLong(String key, long defValue) {
        return preferences.getLong(key, defValue);
    }

    public float getFloat(String key, float defValue) {
        return preferences.getFloat(key, defValue);
    }

    public Set<String> getStringSet(String key, Set<String> defValue) {
        return preferences.getStringSet(key, defValue);
    }

    public Map<String, ?> getAll() {
        return preferences.getAll();
    }

    public boolean contains(String key) {
        return preferences.contains(key);
    }

    public void reload() {
        preferences.reload();
    }

    public void makeWorldReadable() {
        preferences.makeWorldReadable();
    }
}
