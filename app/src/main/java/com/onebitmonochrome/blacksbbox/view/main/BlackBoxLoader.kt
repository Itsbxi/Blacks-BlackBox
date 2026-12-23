package com.onebitmonochrome.blacksbbox.view.main

import android.app.Application
import android.content.Context
import android.util.Log
import java.io.File
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.app.BActivityThread
import top.niunaijun.blackbox.core.xposed.ModuleManager
import top.niunaijun.blackbox.core.xposed.VirtualRootManager
import top.niunaijun.blackbox.core.shizuku.VirtualShizuku
import top.niunaijun.blackbox.core.xposed.VirtualXposedService
import top.niunaijun.blackbox.core.toki.TokiHooks
import top.niunaijun.blackbox.core.patch.PatchEngineUpdater
import top.niunaijun.blackbox.app.configuration.AppLifecycleCallback
import top.niunaijun.blackbox.app.configuration.ClientConfiguration
import top.niunaijun.blackbox.fake.device.DeviceSpoofManager
import com.onebitmonochrome.blacksbbox.app.App
import com.onebitmonochrome.blacksbbox.app.AppFreezeButtonManager
import com.onebitmonochrome.blacksbbox.app.AppFreezeManager
import com.onebitmonochrome.blacksbbox.app.rocker.RockerManager
import com.onebitmonochrome.blacksbbox.biz.cache.AppSharedPreferenceDelegate


class BlackBoxLoader {

    private var mHideRoot by AppSharedPreferenceDelegate(App.getContext(), false)

    private var mDaemonEnable by AppSharedPreferenceDelegate(App.getContext(), false)
    private var mShowShortcutPermissionDialog by AppSharedPreferenceDelegate(App.getContext(), true)

    
    // Default ON: unset = wiring enabled (on-demand connect in clone); explicit OFF blocks establish.
    private var mUseVpnNetwork by AppSharedPreferenceDelegate(App.getContext(), true)

    private var mDisableFlagSecure by AppSharedPreferenceDelegate(App.getContext(), false)

    fun hideRoot(): Boolean {
        return try {
            mHideRoot
        } catch (e: Exception) {
            Log.e(TAG, "Error getting hideRoot: ${e.message}")
            false
        }
    }

    fun invalidHideRoot(hideRoot: Boolean) {
        try {
            this.mHideRoot = hideRoot
        } catch (e: Exception) {
            Log.e(TAG, "Error setting hideRoot: ${e.message}")
        }
    }

    fun disableFlagSecure(): Boolean {
        return try {
            mDisableFlagSecure
        } catch (e: Exception) {
            Log.e(TAG, "Error getting disableFlagSecure: ${e.message}")
            false
        }
    }

    fun invalidDisableFlagSecure(disable: Boolean) {
        try {
            this.mDisableFlagSecure = disable
        } catch (e: Exception) {
            Log.e(TAG, "Error setting disableFlagSecure: ${e.message}")
        }
    }

    fun daemonEnable(): Boolean {
        return try {
            mDaemonEnable
        } catch (e: Exception) {
            Log.e(TAG, "Error getting daemonEnable: ${e.message}")
            false
        }
    }

    fun invalidDaemonEnable(enable: Boolean) {
        try {
            this.mDaemonEnable = enable
        } catch (e: Exception) {
            Log.e(TAG, "Error setting daemonEnable: ${e.message}")
        }
    }

    fun showShortcutPermissionDialog(): Boolean {
        return try {
            mShowShortcutPermissionDialog
        } catch (e: Exception) {
            Log.e(TAG, "Error getting showShortcutPermissionDialog: ${e.message}")
            true
        }
    }

    fun invalidShortcutPermissionDialog(show: Boolean) {
        try {
            this.mShowShortcutPermissionDialog = show
        } catch (e: Exception) {
            Log.e(TAG, "Error setting showShortcutPermissionDialog: ${e.message}")
        }
    }

    fun useVpnNetwork(): Boolean {
        return try {
            mUseVpnNetwork
        } catch (e: Exception) {
            Log.e(TAG, "Error getting useVpnNetwork: ${e.message}")
            true
        }
    }

    fun invalidUseVpnNetwork(enable: Boolean) {
        try {
            this.mUseVpnNetwork = enable
        } catch (e: Exception) {
            Log.e(TAG, "Error setting useVpnNetwork: ${e.message}")
        }
    }

    fun getBlackBoxCore(): BlackBoxCore {
        return try {
            BlackBoxCore.get()
        } catch (e: Exception) {
            Log.e(TAG, "Error getting BlackBoxCore: ${e.message}")
            throw e
        }
    }

    fun addLifecycleCallback() {
        try {
            BlackBoxCore.get()
                    .addAppLifecycleCallback(
                            object : AppLifecycleCallback() {
                                override fun beforeCreateApplication(
                                        packageName: String?,
                                        processName: String?,
                                        context: Context?,
                                        userId: Int
                                ) {
                                    try {
                                        // Remove Ads head start: hooks
                                        // before providers/Application.
                                        if (packageName != null && context != null) {
                                            try {
                                                PatchEngineUpdater.engine(context).installUniversalEarly(context, packageName, userId)
                                            } catch (t: Throwable) {
                                                Log.e(TAG, "Early patch install failed for $packageName", t)
                                            }
                                        }
                                        DeviceSpoofManager.applyToCurrentProcess(userId)
                                        Log.d(
                                                TAG,
                                                "beforeCreateApplication: pkg $packageName, processName $processName,userID:${BActivityThread.getUserId()}"
                                        )
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in beforeCreateApplication: ${e.message}")
                                    }
                                }

                                override fun beforeApplicationOnCreate(
                                        packageName: String?,
                                        processName: String?,
                                        application: Application?,
                                        userId: Int
                                ) {
                                    try {
                                        Log.d(
                                                TAG,
                                                "beforeApplicationOnCreate: pkg $packageName, processName $processName"
                                        )
                                        if (packageName != null && application != null) {
                                            // Stage-2 regression guard: only
                                            // guests that opted into virtual
                                            // su / LSPosed modules pay the
                                            // Binder + hook startup cost.
                                            // Everyone else keeps baseline
                                            // startup (TikTok regression).
                                            if (VirtualRootManager.isSuOptedIn(userId, packageName)) {
                                                VirtualRootManager.registerCurrentProcess(application)
                                            }
                                            // Virtual Shizuku: only for guests
                                            // the user opted in via long-press menu.
                                            VirtualShizuku.installIfEnabled(application, packageName, userId)
                                            // Modern libxposed modules detect
                                            // activation via IXposedService
                                            // binder in their own app process.
                                            VirtualXposedService.installIfModuleApp(application, packageName, userId)
                                            if (ModuleManager.hasEnabledModuleScopedTo(packageName, userId)) {
                                                ModuleManager.loadForApplication(application, packageName, userId)
                                            }
                                            // Built-in Toki features: only
                                            // TikTok guests with the master
                                            // toggle on; no-op otherwise.
                                            // Isolated: a Toki failure must
                                            // never skip patching, and a
                                            // patch failure must never
                                            // break Toki or guest startup.
                                            try {
                                                TokiHooks.installIfEnabled(application, packageName, userId)
                                            } catch (t: Throwable) {
                                                Log.e(TAG, "Toki install failed for $packageName", t)
                                            }
                                            // Patch tool (universal patches
                                            // + runtime patch files): only
                                            // guests with something enabled
                                            // pay any cost; requires Virtual
                                            // Root opt-in for the app.
                                            try {
                                                PatchEngineUpdater.engine(application).installRuntime(application, packageName, userId)
                                            } catch (t: Throwable) {
                                                Log.e(TAG, "Patch install failed for $packageName", t)
                                            }
                                        }
                                    } catch (e: Throwable) {
                                        Log.e(
                                                TAG,
                                                "Error in beforeApplicationOnCreate: ${e.message}",
                                                e
                                        )
                                    }
                                }

                                override fun afterApplicationOnCreate(
                                        packageName: String?,
                                        processName: String?,
                                        application: Application?,
                                        userId: Int
                                ) {
                                    try {
                                        Log.d(
                                                TAG,
                                                "afterApplicationOnCreate: pkg $packageName, processName $processName"
                                        )
                                        if (packageName != null && application != null) {
                                            ModuleManager.onApplicationCreated(application, packageName, userId)
                                        }
                                        // Guest Application.onCreate
                                        // completed: clear the LainPatch
                                        // overlay crash-loop counter.
                                        // Isolated + cheap (one file
                                        // check) since this runs for
                                        // every guest, patched or not.
                                        try {
                                            if (packageName != null) {
                                                PatchEngineUpdater.engine(application).markGuestStarted(userId, packageName)
                                            }
                                        } catch (t: Throwable) {
                                            Log.e(TAG, "Overlay crash-guard clear failed for $packageName", t)
                                        }
                                        RockerManager.init(application, userId)
                                    } catch (e: Exception) {
                                        Log.e(
                                                TAG,
                                                "Error in afterApplicationOnCreate: ${e.message}"
                                        )
                                    }
                                }

                                override fun onStoragePermissionNeeded(
                                        packageName: String?,
                                        userId: Int
                                ): Boolean {
                                    try {
                                        Log.w(
                                                TAG,
                                                "Storage permission needed for launching: $packageName"
                                        )
                                        
                                        
                                        
                                        val intent =
                                                android.content.Intent(
                                                        "com.onebitmonochrome.blacksbbox.REQUEST_STORAGE_PERMISSION"
                                                )
                                        intent.putExtra("package_name", packageName)
                                        intent.putExtra("user_id", userId)
                                        intent.setPackage(App.getContext().packageName)
                                        App.getContext().sendBroadcast(intent)
                                        
                                        
                                        
                                        
                                        
                                        return false
                                    } catch (e: Exception) {
                                        Log.e(
                                                TAG,
                                                "Error in onStoragePermissionNeeded: ${e.message}"
                                        )
                                        return false
                                    }
                                }

                                override fun onActivityStarted(activity: android.app.Activity) {
                                    try {
                                        AppFreezeButtonManager.sync(activity)
                                        AppFreezeManager.onActivityStarted(
                                                BActivityThread.getAppPackageName(),
                                                BActivityThread.getUserId()
                                        )
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in onActivityStarted: ${e.message}")
                                    }
                                }

                                override fun onActivityResumed(activity: android.app.Activity) {
                                    try {
                                        AppFreezeButtonManager.sync(activity)
                                        AppFreezeManager.onActivityResumed(
                                                BActivityThread.getAppPackageName(),
                                                BActivityThread.getUserId()
                                        )
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in onActivityResumed: ${e.message}")
                                    }
                                }

                                override fun onActivityStopped(activity: android.app.Activity) {
                                    try {
                                        AppFreezeManager.onActivityStopped(
                                                BActivityThread.getAppPackageName(),
                                                BActivityThread.getUserId(),
                                                activity.isChangingConfigurations
                                        )
                                        if (!activity.isChangingConfigurations) {
                                            AppFreezeButtonManager.remove(activity)
                                        }
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in onActivityStopped: ${e.message}")
                                    }
                                }

                                override fun onActivityCreated(
                                        activity: android.app.Activity,
                                        savedInstanceState: android.os.Bundle?
                                ) {
                                    try {
                                        AppFreezeButtonManager.sync(activity)
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in onActivityCreated: ${e.message}")
                                    }
                                }

                                override fun onActivityDestroyed(activity: android.app.Activity) {
                                    try {
                                        AppFreezeButtonManager.remove(activity)
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in onActivityDestroyed: ${e.message}")
                                    }
                                }
                            }
                    )
        } catch (e: Exception) {
            Log.e(TAG, "Error adding lifecycle callback: ${e.message}")
        }
    }

    fun attachBaseContext(context: Context) {
        try {
            BlackBoxCore.get()
                    .doAttachBaseContext(
                            context,
                            object : ClientConfiguration() {
                                override fun getHostPackageName(): String {
                                    return try {
                                        context.packageName
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error getting package name: ${e.message}")
                                        "unknown"
                                    }
                                }

                                override fun isHideRoot(): Boolean {
                                    return try {
                                        mHideRoot
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error checking hideRoot: ${e.message}")
                                        false
                                    }
                                }

                                override fun isEnableDaemonService(): Boolean {
                                    return try {
                                        mDaemonEnable
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error checking daemonEnable: ${e.message}")
                                        false
                                    }
                                }

                                override fun isUseVpnNetwork(): Boolean {
                                    return try {
                                        mUseVpnNetwork
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error checking useVpnNetwork: ${e.message}")
                                        true
                                    }
                                }

                                override fun isDisableFlagSecure(): Boolean {
                                    return try {
                                        mDisableFlagSecure
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error checking disableFlagSecure: ${e.message}")
                                        false
                                    }
                                }

                                override fun requestInstallPackage(
                                        file: File?,
                                        userId: Int
                                ): Boolean {
                                    return try {
                                        if (file == null) {
                                            Log.w(TAG, "requestInstallPackage: file is null")
                                            return false
                                        }
                                        val packageInfo =
                                                context.packageManager.getPackageArchiveInfo(
                                                        file.absolutePath,
                                                        0
                                                )
                                        false
                                    } catch (e: Exception) {
                                        Log.e(TAG, "Error in requestInstallPackage: ${e.message}")
                                        false
                                    }
                                }
                            }
                    )
        } catch (e: Exception) {
            Log.e(TAG, "Error in attachBaseContext: ${e.message}")
        }
    }

    fun doOnCreate(context: Context) {
        try {
            BlackBoxCore.get().doCreate()

            
            try {
                BlackBoxCore.get().addServiceAvailableCallback {
                    Log.d(TAG, "Services became available, triggering app list refresh")
                    
                    
                }
            } catch (e: Exception) {
                Log.e(TAG, "Error registering service available callback: ${e.message}")
            }
        } catch (e: Exception) {
            Log.e(TAG, "Error in doOnCreate: ${e.message}")
        }
    }

    companion object {
        val TAG: String = BlackBoxLoader::class.java.simpleName
    }
}
