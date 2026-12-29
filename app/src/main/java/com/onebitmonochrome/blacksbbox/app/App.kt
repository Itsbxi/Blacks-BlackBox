package com.onebitmonochrome.blacksbbox.app

import android.annotation.SuppressLint
import android.app.Application
import android.content.Context
import android.util.Log
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import com.google.android.material.color.DynamicColors
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.tor.TorManager


class App : Application() {

    companion object {

        @SuppressLint("StaticFieldLeak")
        @Volatile
        private lateinit var mContext: Context

        @JvmStatic
        fun getContext(): Context {
            return mContext
        }
    }

    override fun attachBaseContext(base: Context?) {
        try {
            super.attachBaseContext(base)

            try {
                BlackBoxCore.get().closeCodeInit()
            } catch (e: Exception) {
                Log.e("App", "Error in closeCodeInit: ${e.message}")
            }

            try {
                BlackBoxCore.get().onBeforeMainApplicationAttach(this, base)
            } catch (e: Exception) {
                Log.e("App", "Error in onBeforeMainApplicationAttach: ${e.message}")
            }

            mContext = base!!

            try {
                AppManager.doAttachBaseContext(base)
            } catch (e: Exception) {
                Log.e("App", "Error in doAttachBaseContext: ${e.message}")
            }

            try {

                BlackBoxCore.get().onAfterMainApplicationAttach(this, base)

            } catch (e: Exception) {

                Log.e("App", "Error in onAfterMainApplicationAttach: ${e.message}")

            }
        } catch (e: Exception) {
            Log.e("App", "Critical error in attachBaseContext: ${e.message}")
            if (base != null) {
                mContext = base
            }
        }
    }

    override fun onCreate() {
        try {
            super.onCreate()

            // Material You dynamic color, unless Orion theme is chosen
            // (Orion has its own fixed gradient palettes).
            try {
                val uiTheme = PreferenceManager.getDefaultSharedPreferences(this)
                    .getString("ui_theme", "orion_light")
                if (uiTheme == "material") {
                    DynamicColors.applyToActivitiesIfAvailable(this)
                }
            } catch (e: Exception) {
                Log.e("App", "Error applying dynamic colors: ${e.message}")
            }

            try {
                // Material You auto theme: follow system dark/light by
                // default; user can force Light or Dark in Settings.
                // Migrates the old dark_mode boolean on first run.
                val sp = PreferenceManager.getDefaultSharedPreferences(this)
                val themeMode = sp.getString("theme_mode", null)
                        ?: if (sp.contains("dark_mode")) {
                            if (sp.getBoolean("dark_mode", false)) "dark" else "light"
                        } else {
                            "auto"
                        }
                val uiTheme = sp.getString("ui_theme", "orion_light")
                AppCompatDelegate.setDefaultNightMode(
                        when (uiTheme) {
                            "orion_light" -> AppCompatDelegate.MODE_NIGHT_NO
                            "orion_dusk", "orion_dark", "orion_oled" ->
                                AppCompatDelegate.MODE_NIGHT_YES
                            else -> when (themeMode) {
                            "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                            "light" -> AppCompatDelegate.MODE_NIGHT_NO
                            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
                            }
                        }
                )
            } catch (e: Exception) {
                Log.e("App", "Error applying theme mode: ${e.message}")
            }

            // Built-in Tor: start if the toggle is on (no-op in guest
            // processes; TorManager elects a single host owner).
            try {
                TorManager.startIfEnabled()
            } catch (e: Exception) {
                Log.e("App", "Error starting Tor: ${e.message}")
            }

            // Preload UI sounds (tap/toggle now, the rest delayed).
            try {
                com.onebitmonochrome.blacksbbox.util.LainSounds.init(this)
            } catch (e: Exception) {
                Log.e("App", "Error init sounds: ${e.message}")
            }

            AppManager.doOnCreate(mContext)
        } catch (e: Exception) {
            Log.e("App", "Error in onCreate: ${e.message}")
        }
    }
}