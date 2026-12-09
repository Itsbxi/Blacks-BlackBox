package io.github.libxposed.api;

import android.content.Context;
import android.content.SharedPreferences;

import top.niunaijun.blackbox.BlackBoxCore;

public class XSharedPreferences {
    private final SharedPreferences preferences;

    public XSharedPreferences(String modulePackageName) {
        Context context = BlackBoxCore.getContext();
        preferences = context == null ? null : context.getSharedPreferences(
                modulePackageName == null ? "xposed" : "xposed_" + modulePackageName,
                Context.MODE_MULTI_PROCESS);
    }

    public boolean getBoolean(String key, boolean defValue) {
        return preferences != null && preferences.getBoolean(key, defValue);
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
}
