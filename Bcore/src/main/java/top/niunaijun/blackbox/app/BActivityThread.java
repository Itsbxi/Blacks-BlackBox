package top.niunaijun.blackbox.app;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.app.Service;
import android.app.job.JobService;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.ContentProvider;
import android.content.ContentProviderClient;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.content.pm.ServiceInfo;
import android.content.res.Resources;
import android.os.Binder;
import android.os.Build;
import android.os.ConditionVariable;
import android.os.Handler;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Looper;
import android.os.RemoteException;
import android.os.StrictMode;
import android.text.TextUtils;
import android.util.Log;
import android.webkit.WebView;

import java.io.File;
import java.lang.reflect.Method;
import java.security.Security;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import black.android.app.ActivityThreadAppBindDataContext;
import black.android.app.BRActivity;
import black.android.app.BRActivityManagerNative;
import black.android.app.BRActivityThread;
import black.android.app.BRActivityThreadActivityClientRecord;
import black.android.app.BRActivityThreadAppBindData;
import black.android.app.BRActivityThreadNMR1;
import black.android.app.BRActivityThreadQ;
import black.android.app.BRContextImpl;
import black.android.app.BRLoadedApk;
import black.android.app.BRService;
import black.android.app.LoadedApk;
import black.android.content.BRBroadcastReceiver;
import black.android.content.BRContentProviderClient;
import black.android.graphics.BRCompatibility;
import black.android.security.net.config.BRNetworkSecurityConfigProvider;
import black.com.android.internal.content.BRReferrerIntent;
import black.dalvik.system.BRVMRuntime;
import top.niunaijun.blackbox.BlackBoxCore;
import top.niunaijun.blackbox.app.configuration.AppLifecycleCallback;
import top.niunaijun.blackbox.app.dispatcher.AppServiceDispatcher;
import top.niunaijun.blackbox.core.CrashHandler;
import top.niunaijun.blackbox.core.IBActivityThread;
import top.niunaijun.blackbox.core.IOCore;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.core.xposed.SuAuthorizationHooks;
import top.niunaijun.blackbox.core.xposed.VirtualRootManager;
import top.niunaijun.blackbox.core.patch.PatchEngineUpdater;
import top.niunaijun.blackbox.core.env.VirtualRuntime;
import top.niunaijun.blackbox.core.system.user.BUserHandle;
import top.niunaijun.blackbox.entity.AppConfig;
import top.niunaijun.blackbox.entity.am.ReceiverData;

import top.niunaijun.blackbox.fake.delegate.AppInstrumentation;
import top.niunaijun.blackbox.fake.delegate.ContentProviderDelegate;

import top.niunaijun.blackbox.fake.hook.HookManager;
import top.niunaijun.blackbox.fake.service.HCallbackProxy;
import top.niunaijun.blackbox.utils.Reflector;
import top.niunaijun.blackbox.utils.SocialMediaAppCrashPrevention;
import top.niunaijun.blackbox.utils.SafeContextWrapper;
import top.niunaijun.blackbox.utils.GlobalContextWrapper;
import top.niunaijun.blackbox.utils.Slog;
import top.niunaijun.blackbox.utils.compat.ActivityManagerCompat;
import top.niunaijun.blackbox.utils.compat.BuildCompat;
import top.niunaijun.blackbox.utils.compat.ContextCompat;
import top.niunaijun.blackbox.utils.compat.StrictModeCompat;
import top.niunaijun.blackbox.core.system.JarManager;


public class BActivityThread extends IBActivityThread.Stub {
    public static final String TAG = "BActivityThread";

    private static BActivityThread sBActivityThread;
    private AppBindData mBoundApplication;
    private Application mInitialApplication;
    private AppConfig mAppConfig;
    private final List<ProviderInfo> mProviders = new ArrayList<>();
    private final Handler mH = BlackBoxCore.get().getHandler();
    private static final Object mConfigLock = new Object();

    public static boolean isThreadInit() {
        return sBActivityThread != null;
    }

    public static BActivityThread currentActivityThread() {
        if (sBActivityThread == null) {
            synchronized (BActivityThread.class) {
                if (sBActivityThread == null) {
                    sBActivityThread = new BActivityThread();
                }
            }
        }
        return sBActivityThread;
    }

    public static AppConfig getAppConfig() {
        synchronized (mConfigLock) {
            return currentActivityThread().mAppConfig;
        }
    }

    public static List<ProviderInfo> getProviders() {
        return currentActivityThread().mProviders;
    }

    public static String getAppProcessName() {
        if (getAppConfig() != null) {
            return getAppConfig().processName;
        } else if (currentActivityThread().mBoundApplication != null) {
            return currentActivityThread().mBoundApplication.processName;
        } else {
            return null;
        }
    }

    public static String getAppPackageName() {
        if (getAppConfig() != null) {
            return getAppConfig().packageName;
        } else if (currentActivityThread().mInitialApplication != null) {
            return currentActivityThread().mInitialApplication.getPackageName();
        } else {
            return null;
        }
    }

    public static Application getApplication() {
        return currentActivityThread().mInitialApplication;
    }

    /** Host/guest context for callers that need one before bind. */
    public static Context createContext() {
        Application application = getApplication();
        return application != null ? application
                : BlackBoxCore.getContext();
    }

    public static int getAppPid() {
        return getAppConfig() == null ? -1 : getAppConfig().bpid;
    }

    public static int getBUid() {
        return getAppConfig() == null ? BUserHandle.AID_APP_START : getAppConfig().buid;
    }

    public static int getBAppId() {
        return BUserHandle.getAppId(getBUid());
    }

    public static int getCallingBUid() {
        return getAppConfig() == null ? BlackBoxCore.getHostUid() : getAppConfig().callingBUid;
    }

    public static int getUid() {
        return getAppConfig() == null ? -1 : getAppConfig().uid;
    }

    public static int getUserId() {
        return getAppConfig() == null ? 0 : getAppConfig().userId;
    }

    public void initProcess(AppConfig appConfig) {
        synchronized (mConfigLock) {
            if (this.mAppConfig != null && !this.mAppConfig.packageName.equals(appConfig.packageName)) {
                
                throw new RuntimeException("reject init process: " + appConfig.processName + ", this process is : " + this.mAppConfig.processName);
            }
            this.mAppConfig = appConfig;
            IBinder iBinder = asBinder();
            try {
                iBinder.linkToDeath(new DeathRecipient() {
                    @Override
                    public void binderDied() {
                        synchronized (mConfigLock) {
                            try {
                                iBinder.linkToDeath(this, 0);
                            } catch (RemoteException ignored) {
                            }
                            mAppConfig = null;
                        }
                    }
                }, 0);
            } catch (RemoteException e) {
                e.printStackTrace();
            }
        }
    }

    public boolean isInit() {
        return mBoundApplication != null;
    }

    public Service createService(ServiceInfo serviceInfo, IBinder token) {
        if (!BActivityThread.currentActivityThread().isInit()) {
            BActivityThread.currentActivityThread().bindApplication(serviceInfo.packageName, serviceInfo.processName);
        }
        ClassLoader classLoader = BRLoadedApk.get(mBoundApplication.info).getClassLoader();
        Service service;
        try {
            service = (Service) classLoader.loadClass(serviceInfo.name).newInstance();
        } catch (ClassNotFoundException e) {
            
            if (serviceInfo.name.contains("google.android.gms") || 
                serviceInfo.name.contains("google.android.location")) {
                Slog.w(TAG, "Google Play Services class not found, skipping: " + serviceInfo.name);
                return null;
            }
            e.printStackTrace();
            Slog.e(TAG, "Unable to instantiate service " + serviceInfo.name
                    + ": " + e.toString());
            return null;
        } catch (Exception e) {
            e.printStackTrace();
            Slog.e(TAG, "Unable to instantiate service " + serviceInfo.name
                    + ": " + e.toString());
            return null;
        }

        try {
            Context context = BlackBoxCore.getContext().createPackageContext(
                    serviceInfo.packageName,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY
            );
            BRContextImpl.get(context).setOuterContext(service);
            BRService.get(service).attach(
                    context,
                    BlackBoxCore.mainThread(),
                    serviceInfo.name,
                    token,
                    mInitialApplication,
                    BRActivityManagerNative.get().getDefault()
            );
            ContextCompat.fix(context);
            service.onCreate();
            return service;
        } catch (Exception e) {
            
            if (serviceInfo.name.contains("google.android.gms") || 
                serviceInfo.name.contains("google.android.location")) {
                Slog.w(TAG, "Google Play Services service creation failed, skipping: " + serviceInfo.name);
                return null;
            }
            Slog.w(TAG, "Service creation failed, but continuing: " + serviceInfo.name + " - " + e.getMessage());
            return null;
        }
    }

    public JobService createJobService(ServiceInfo serviceInfo) {
        if (!BActivityThread.currentActivityThread().isInit()) {
            BActivityThread.currentActivityThread().bindApplication(serviceInfo.packageName, serviceInfo.processName);
        }
        ClassLoader classLoader = BRLoadedApk.get(mBoundApplication.info).getClassLoader();
        JobService service;
        try {
            service = (JobService) classLoader.loadClass(serviceInfo.name).newInstance();
        } catch (ClassNotFoundException e) {
            
            if (serviceInfo.name.contains("google.android.gms") || 
                serviceInfo.name.contains("google.android.location")) {
                Slog.w(TAG, "Google Play Services JobService class not found, skipping: " + serviceInfo.name);
                return null;
            }
            e.printStackTrace();
            Slog.e(TAG, "Unable to create JobService " + serviceInfo.name
                    + ": " + e.toString());
            return null;
        } catch (Exception e) {
            e.printStackTrace();
            Slog.e(TAG, "Unable to create JobService " + serviceInfo.name
                    + ": " + e.toString());
            return null;
        }

        try {
            Context context = BlackBoxCore.getContext().createPackageContext(
                    serviceInfo.packageName,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY
            );
            BRContextImpl.get(context).setOuterContext(service);
            BRService.get(service).attach(
                    context,
                    BlackBoxCore.mainThread(),
                    serviceInfo.name,
                    BActivityThread.currentActivityThread().getActivityThread(),
                    mInitialApplication,
                    BRActivityManagerNative.get().getDefault()
            );
            ContextCompat.fix(context);
            service.onCreate();
            service.onBind(null);
            return service;
        } catch (Exception e) {
            
            if (serviceInfo.name.contains("google.android.gms") || 
                serviceInfo.name.contains("google.android.location")) {
                Slog.w(TAG, "Google Play Services JobService creation failed, skipping: " + serviceInfo.name);
                return null;
            }
            Slog.w(TAG, "JobService creation failed, but continuing: " + serviceInfo.name + " - " + e.getMessage());
            return null;
        }
    }

    public void bindApplication(final String packageName, final String processName) {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            final ConditionVariable conditionVariable = new ConditionVariable();
            BlackBoxCore.get().getHandler().post(() -> {
                
                Object bindData = createBindApplicationData(packageName, processName);
                handleBindApplication(packageName, processName);
                conditionVariable.open();
            });
            conditionVariable.block();
        } else {
            
            Object bindData = createBindApplicationData(packageName, processName);
            handleBindApplication(packageName, processName);
        }
    }
    
    
    private Object createBindApplicationData(String packageName, String processName) {
        try {
            
            PackageInfo packageInfo = BlackBoxCore.getBPackageManager().getPackageInfo(packageName, PackageManager.GET_PROVIDERS, getUserId());
            ApplicationInfo applicationInfo = packageInfo.applicationInfo;
            
            
            
            return new Object() {
                public ApplicationInfo getInfo() { return applicationInfo; }
                public List<ProviderInfo> getProviders() { 
                    return packageInfo.providers != null ? Arrays.asList(packageInfo.providers) : new ArrayList<>();
                }
            };
        } catch (Exception e) {
            Slog.e(TAG, "Error creating bind application data", e);
            
            return new Object() {
                public ApplicationInfo getInfo() { return null; }
                public List<ProviderInfo> getProviders() { return new ArrayList<>(); }
            };
        }
    }

    public synchronized void handleBindApplication(String packageName, String processName) {
        if (isInit())
            return;
        try {
            CrashHandler.create();
        } catch (Throwable ignored) {
        }

        int virtualUserId = BActivityThread.getUserId();
        int hostUserId = BlackBoxCore.getHostUserId();
        PackageInfo packageInfo = BlackBoxCore.getBPackageManager().getPackageInfo(
                packageName,
                PackageManager.GET_PROVIDERS,
                virtualUserId
        );
        if (packageInfo == null && hostUserId != virtualUserId) {
            packageInfo = BlackBoxCore.getBPackageManager().getPackageInfo(
                    packageName,
                    PackageManager.GET_PROVIDERS,
                    hostUserId
            );
        }
        if (packageInfo == null && virtualUserId != 0) {
            packageInfo = BlackBoxCore.getBPackageManager().getPackageInfo(
                    packageName,
                    PackageManager.GET_PROVIDERS,
                    0
            );
        }
        if (packageInfo == null || packageInfo.applicationInfo == null) {
            // Do not return silently: the stub activity would sit on its
            // loading screen forever with no error. Fail visibly instead.
            Slog.e(TAG, "handleBindApplication: PackageInfo is null for pkg=" + packageName
                    + ", vUserId=" + virtualUserId + ", hostUserId=" + hostUserId);
            throw new RuntimeException("handleBindApplication: no PackageInfo for "
                    + packageName + " (virtualUserId=" + virtualUserId + ")");
        }

        ApplicationInfo applicationInfo = packageInfo.applicationInfo;

        ensureApacheLegacyOnSharedLibraryPath(applicationInfo);
        if (packageInfo.providers == null) {
            packageInfo.providers = new ProviderInfo[]{};
        }
        mProviders.addAll(Arrays.asList(packageInfo.providers));

        Object boundApplication = BRActivityThread.get(BlackBoxCore.mainThread()).mBoundApplication();

        Context packageContext = createPackageContext(applicationInfo);
        if (packageContext == null) {
            throw new RuntimeException("handleBindApplication: createPackageContext returned null for "
                    + packageName + " sourceDir=" + applicationInfo.sourceDir);
        }
        Object loadedApk = BRContextImpl.get(packageContext).mPackageInfo();
        BRLoadedApk.get(loadedApk)._set_mSecurityViolation(false);
        
        BRLoadedApk.get(loadedApk)._set_mApplicationInfo(applicationInfo);

        try {
            top.niunaijun.blackbox.utils.Reflector.with(loadedApk).field("mClassLoader").set(null);
            // Factory may have been created during createPackageContext
            // with the pre-swap classloader; its loadLibrary/RegisterNatives
            // would then bind to that loader's copies of guest classes,
            // while Application/activity load via the new guest loader
            // (MT Manager native <clinit> missing despite preload).
            // Force recreation from virtual ApplicationInfo + guest loader.
            try {
                top.niunaijun.blackbox.utils.Reflector.with(loadedApk)
                        .field("mAppComponentFactory").set(null);
            } catch (Throwable ignored) {
            }
            try {
                top.niunaijun.blackbox.utils.Reflector.with(loadedApk)
                        .field("mApplication").set(null);
            } catch (Throwable ignored) {
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Failed to reset LoadedApk.mClassLoader: " + t.getMessage());
        }

        try {
            BRLoadedApk.get(loadedApk).getClassLoader();
        } catch (Throwable t) {
            Slog.w(TAG, "Failed to (re)create LoadedApk classloader: " + t.getMessage());
        }

        try {
            ClassLoader cl = BRLoadedApk.get(loadedApk).getClassLoader();
            boolean hasApacheLegacy;
            try {
                Class.forName("org.apache.http.entity.InputStreamEntity", false, cl);
                hasApacheLegacy = true;
            } catch (Throwable ignored) {
                hasApacheLegacy = false;
            }

            if (!hasApacheLegacy) {
                String apacheLegacyJar = pickApacheLegacyJarPath();
                if (apacheLegacyJar != null) {
                    injectJarIntoClassLoader(cl, apacheLegacyJar, BlackBoxCore.getContext());
                    Slog.d(TAG, "Injected apache legacy jar for " + packageName);
                }
            }
        } catch (Throwable t) {
            Slog.w(TAG, "Apache legacy injection failed for " + packageName + ": " + t.getMessage());
        }

        // Stage-3: some guests (TikTok) ship most of their code in dex
        // archives disguised as native libraries (libdex_*.so, actually
        // ZIPs containing classes*.dex) and load them from their own
        // Application.attachBaseContext. If that loading does not run
        // or fails in the virtual environment, the guest dies with
        // ClassNotFoundException for its launcher activity (observed:
        // com.ss.android.ugc.aweme.main.MainActivity, 35x in one log,
        // UI stuck on BlackBox loading screen) even though base.apk and
        // every split are already on the DexPathList -- the class simply
        // is not in any of those dex files. Inject disguised-dex
        // archives into the guest classloader before makeApplication
        // so both the Application class and activities resolve.
        try {
            ClassLoader guestCl = BRLoadedApk.get(loadedApk).getClassLoader();
            Slog.d(TAG, "bindApplication diag pkg=" + packageName
                    + " appClass=" + applicationInfo.className
                    + " appComponentFactory=" + (Build.VERSION.SDK_INT >= 28
                            ? applicationInfo.appComponentFactory : "n/a")
                    + " classLoaderName=" + getClassLoaderName(applicationInfo)
                    + " splits=" + (applicationInfo.splitNames == null
                            ? 0 : applicationInfo.splitNames.length)
                    + " nativeLibraryDir=" + applicationInfo.nativeLibraryDir
                    + " guestCl=" + guestCl);
            injectDisguisedDexLibraries(guestCl, applicationInfo, packageContext);
        } catch (Throwable t) {
            Slog.w(TAG, "Disguised-dex injection failed for " + packageName, t);
        }

        // LainPatch phase 2 (dex overlay): prepend patched-class dex
        // before makeApplication so no guest class loads unpatched.
        // No-op unless the app has enabled overlay patches + Virtual
        // Root; baseline guests keep exact startup behaviour.
        try {
            ClassLoader guestCl = BRLoadedApk.get(loadedApk).getClassLoader();
            PatchEngineUpdater.engine(packageContext)
                    .installOverlay(applicationInfo, packageName,
                            virtualUserId, guestCl, packageContext);
        } catch (Throwable t) {
            Slog.w(TAG, "LainPatch overlay failed for " + packageName, t);
        }

        int targetSdkVersion = applicationInfo.targetSdkVersion;
        if (targetSdkVersion < Build.VERSION_CODES.GINGERBREAD) {
            StrictMode.ThreadPolicy newPolicy = new StrictMode.ThreadPolicy.Builder(StrictMode.getThreadPolicy()).permitNetwork().build();
            StrictMode.setThreadPolicy(newPolicy);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            if (targetSdkVersion < Build.VERSION_CODES.N) {
                StrictModeCompat.disableDeathOnFileUriExposure();
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            WebView.setDataDirectorySuffix(getUserId() + ":" + packageName + ":" + processName);
        }

        // Known-fragile split-APK guests (TikTok incl. regional variants,
        // Instagram, ...): verify code paths exist before makeApplication
        // so a broken clone logs the exact missing split/native dir
        // instead of presenting as stuck loading.
        SocialMediaAppCrashPrevention.applyCrashPrevention(packageName, applicationInfo);

        VirtualRuntime.setupRuntime(processName, applicationInfo);

        BRVMRuntime.get(BRVMRuntime.get().getRuntime()).setTargetSdkVersion(applicationInfo.targetSdkVersion);
        if (BuildCompat.isS()) {
            BRCompatibility.get().setTargetSdkVersion(applicationInfo.targetSdkVersion);
        }

        NativeCore.init(Build.VERSION.SDK_INT);
        // Stage-2 regression guard: the LSPosed/virtual-root startup
        // hooks only exist for guests that opted into virtual su.
        // Baseline guests (e.g. TikTok cloned from installed apps) must
        // start exactly as they did before that series: no ART hook on
        // ProcessBuilder.start, no native execve hook, no su prompt
        // that can block startup. Module-scoped guests still get LSPlant
        // via ModuleManager when their modules load.
        boolean suOptedIn = VirtualRootManager.isSuOptedIn(virtualUserId, packageName);
        NativeCore.updateSuHookOptedIn(suOptedIn);
        if (suOptedIn) {
            SuAuthorizationHooks.install();
        } else {
            Slog.d(TAG, "Virtual su not opted in for " + packageName
                    + "; skipping su hooks (baseline startup)");
        }
        assert packageContext != null;
        IOCore.get().enableRedirect(packageContext);

        AppBindData bindData = new AppBindData();
        bindData.appInfo = applicationInfo;
        bindData.processName = processName;
        bindData.info = loadedApk;
        bindData.providers = mProviders;

        ActivityThreadAppBindDataContext activityThreadAppBindData = BRActivityThreadAppBindData.get(boundApplication);
        activityThreadAppBindData._set_instrumentationName(new ComponentName(bindData.appInfo.packageName, Instrumentation.class.getName()));
        activityThreadAppBindData._set_appInfo(bindData.appInfo);
        activityThreadAppBindData._set_info(bindData.info);
        activityThreadAppBindData._set_processName(bindData.processName);
        activityThreadAppBindData._set_providers(bindData.providers);

        mBoundApplication = bindData;

        
        if (BRNetworkSecurityConfigProvider.getRealClass() != null) {
            Security.removeProvider("AndroidNSSP");
            BRNetworkSecurityConfigProvider.get().install(packageContext);
        }
        Application application;
        try {
            onBeforeCreateApplication(packageName, processName, packageContext);
            // Tool guests (MT Manager): instantiate the guest
            // AppComponentFactory with the guest classloader and preload
            // native libs only now -- after boundApplication identity,
            // VirtualRuntime and IOCore are set to the guest, so
            // JNI_OnLoad/RegisterNatives sees guest package/process and
            // binds to this loader's classes. Earlier preload registered
            // nothing (native <clinit> still missing, plain fallback).
            if (isToolGuestPackage(packageName)) {
                try {
                    // Native protect code reads identity from the
                    // context / LoadedApk (package name, code path)
                    // during JNI_OnLoad and refuses RegisterNatives
                    // when it still sees the host. Present the
                    // guest identity before factory + preload.
                    try {
                        BRContextImpl.get(packageContext)
                                ._set_mBasePackageName(packageName);
                    } catch (Throwable ignored) {
                    }
                    try {
                        top.niunaijun.blackbox.utils.Reflector
                                .with(loadedApk)
                                .field("mPackageName")
                                .set(packageName);
                    } catch (Throwable ignored) {
                    }
                    ClassLoader guestCl = BRLoadedApk.get(loadedApk).getClassLoader();
                    Object factory = null;
                    try {
                        java.lang.reflect.Method getAppFactory = loadedApk.getClass()
                                .getDeclaredMethod("getAppFactory");
                        getAppFactory.setAccessible(true);
                        factory = getAppFactory.invoke(loadedApk);
                    } catch (Throwable t) {
                        Slog.w(TAG, "getAppFactory failed for " + packageName + ": " + t);
                    }
                    Slog.d(TAG, "Tool guest factory pkg=" + packageName
                            + " factory=" + (factory != null ? factory.getClass().getName() : "null")
                            + " factoryCl=" + (factory != null
                                    ? System.identityHashCode(factory.getClass().getClassLoader()) : 0)
                            + " guestCl=" + System.identityHashCode(guestCl)
                            + " sameCl=" + (factory != null
                                    && factory.getClass().getClassLoader() == guestCl));
                    preloadToolGuestNativeLibs(guestCl, applicationInfo);
                    ClassLoader clAfter = BRLoadedApk.get(loadedApk).getClassLoader();
                    if (clAfter != guestCl) {
                        Slog.w(TAG, "Guest classloader changed during preload for "
                                + packageName + "; preloading into new loader");
                        preloadToolGuestNativeLibs(clAfter, applicationInfo);
                    }
                } catch (Throwable t) {
                    Slog.w(TAG, "Tool guest factory/preload failed for " + packageName, t);
                }
            }
            
            
            try {
                application = BRLoadedApk.get(loadedApk).makeApplication(false, null);
            } catch (Exception makeAppException) {
                Slog.e(TAG, "Failed to makeApplication, trying fallback approach", makeAppException);
                application = null;
            }
            
            
            if (application == null) {
                Slog.w(TAG, "makeApplication returned null, attempting fallback creation");
                
                
                try {
                    application = BRLoadedApk.get(loadedApk).makeApplication(true, null);
                } catch (Exception e) {
                    Slog.e(TAG, "Fallback makeApplication also failed", e);
                }
                
                
                if (application == null) {
                    Slog.w(TAG, "Creating minimal application context as fallback");
                    try {
                        
                        application = (Application) packageContext;
                        if (application == null) {
                            Slog.e(TAG, "Even package context is null, this is critical");
                            throw new RuntimeException("Unable to create application context");
                        }
                    } catch (Exception contextException) {
                        Slog.e(TAG, "Failed to create fallback application context", contextException);
                        throw new RuntimeException("Unable to makeApplication - all fallback attempts failed", contextException);
                    }
                }
            }
            
            if (application == null) {
                Slog.e(TAG, "makeApplication application Error! All attempts failed");
                throw new RuntimeException("Unable to create application - all creation methods failed");
            }
            
            Slog.d(TAG, "makeApplication result pkg=" + packageName
                    + " expected=" + applicationInfo.className
                    + " actual=" + application.getClass().getName()
                    + (applicationInfo.className != null
                            && !applicationInfo.className.equals(
                                    application.getClass().getName())
                            ? "  <-- MISMATCH (plain/fallback Application; "
                                    + "guest attachBaseContext dex loading "
                                    + "will not run)" : ""));
            if (applicationInfo.className != null
                    && !applicationInfo.className.equals(application.getClass().getName())
                    && isToolGuestPackage(packageName)) {
                // Plain fallback means guest attachBaseContext (dex/native
                // init) never ran. Retry through the guest factory directly
                // now that libs are preloaded into the guest loader.
                try {
                    ClassLoader guestCl = BRLoadedApk.get(loadedApk).getClassLoader();
                    Object factory = null;
                    try {
                        java.lang.reflect.Method getAppFactory = loadedApk.getClass()
                                .getDeclaredMethod("getAppFactory");
                        getAppFactory.setAccessible(true);
                        factory = getAppFactory.invoke(loadedApk);
                    } catch (Throwable ignored) {
                    }
                    Application guestApp = null;
                    if (factory instanceof android.app.AppComponentFactory) {
                        guestApp = ((android.app.AppComponentFactory) factory)
                                .instantiateApplication(guestCl, applicationInfo.className);
                    }
                    if (guestApp == null) {
                        guestApp = (Application) Class.forName(
                                applicationInfo.className, true, guestCl).newInstance();
                    }
                    if (guestApp != null
                            && applicationInfo.className.equals(guestApp.getClass().getName())) {
                        try {
                            java.lang.reflect.Method attach = Application.class
                                    .getDeclaredMethod("attach", Context.class);
                            attach.setAccessible(true);
                            attach.invoke(guestApp, packageContext);
                        } catch (Throwable t) {
                            Slog.w(TAG, "Guest Application attach: " + t);
                        }
                        try {
                            top.niunaijun.blackbox.utils.Reflector.with(loadedApk)
                                    .field("mApplication").set(guestApp);
                        } catch (Throwable ignored) {
                        }
                        application = guestApp;
                        Slog.d(TAG, "Tool guest Application recovered via factory for "
                                + packageName);
                    }
                } catch (Throwable t) {
                    Slog.w(TAG, "Tool guest Application factory retry failed for "
                            + packageName, t);
                }
            }
            mInitialApplication = application;
            BRActivityThread.get(BlackBoxCore.mainThread())._set_mInitialApplication(mInitialApplication);
            ContextCompat.fix((Context) BRActivityThread.get(BlackBoxCore.mainThread()).getSystemContext());
            ContextCompat.fix(mInitialApplication);
            installProviders(mInitialApplication, bindData.processName, bindData.providers);

            onBeforeApplicationOnCreate(packageName, processName, application);
            AppInstrumentation.get().callApplicationOnCreate(application);
            onAfterApplicationOnCreate(packageName, processName, application);

            HookManager.get().checkEnv(HCallbackProxy.class);
        } catch (Exception e) {
            Slog.e(TAG, "Critical error in handleBindApplication", e);
            throw new RuntimeException("Unable to makeApplication", e);
        }
    }

    private static void ensureApacheLegacyOnSharedLibraryPath(ApplicationInfo info) {
        if (info == null) {
            return;
        }

        String jarToUse = pickApacheLegacyJarPath();
        if (jarToUse == null) {
            return;
        }

        java.util.LinkedHashSet<String> libs = new java.util.LinkedHashSet<>();
        if (info.sharedLibraryFiles != null) {
            for (String s : info.sharedLibraryFiles) {
                if (s != null && s.length() > 0) {
                    libs.add(s);
                }
            }
        }
        libs.add(jarToUse);
        info.sharedLibraryFiles = libs.toArray(new String[0]);
    }

    private static String pickApacheLegacyJarPath() {
        final String apacheLegacyJar = "/system/framework/org.apache.http.legacy.jar";
        final String apacheLegacyBootJar = "/system/framework/org.apache.http.legacy.boot.jar";

        if (top.niunaijun.blackbox.utils.BzFileUtils.isExist(apacheLegacyJar)) {
            return apacheLegacyJar;
        }
        if (top.niunaijun.blackbox.utils.BzFileUtils.isExist(apacheLegacyBootJar)) {
            return apacheLegacyBootJar;
        }
        return null;
    }

    private static void injectJarIntoClassLoader(ClassLoader target, String jarPath, Context context) {
        if (target == null || jarPath == null || jarPath.length() == 0) {
            return;
        }

        try {
            Object pathList = top.niunaijun.blackbox.utils.Reflector.on("dalvik.system.BaseDexClassLoader")
                    .field("pathList")
                    .get(target);
            if (pathList == null) {
                return;
            }

            java.util.ArrayList<java.io.File> files = new java.util.ArrayList<>();
            files.add(new java.io.File(jarPath));

            java.util.ArrayList<java.io.IOException> suppressed = new java.util.ArrayList<>();
            java.io.File optimizedDir = null;
            try {
                if (context != null) {
                    optimizedDir = context.getCodeCacheDir();
                }
            } catch (Throwable ignored) {
            }

            Object[] newElements = makeDexElements(pathList, files, optimizedDir, suppressed);
            if (newElements == null || newElements.length == 0) {
                return;
            }

            expandFieldArray(pathList, "dexElements", newElements);
        } catch (Throwable t) {
            Slog.w(TAG, "Failed to inject jar into classloader: " + t.getMessage());
        }
    }

    /**
     * Find dex archives disguised as native libraries (libdex_*.so
     * files that are really ZIPs containing classes*.dex, as shipped
     * by TikTok) and add them to the guest classloader's dexElements.
     *
     * Sources, in order:
     * 1. Files already extracted into nativeLibraryDir.
     * 2. For TikTok variants only (native libs not extracted, so (1)
     *    finds nothing): lib/<abi>/libdex*.so entries inside base.apk
     *    and the splits, extracted once into the host code cache.
     *    Gated to known packages because scanning every split zip of
     *    every guest at bind time is wasteful; (1) already covers
     *    any guest whose libs are extracted.
     */
    /** ApplicationInfo.classLoaderName is a hidden field (not in the
     *  public SDK), so read it reflectively for diagnostics only. */
    private static String getClassLoaderName(ApplicationInfo info) {
        try {
            java.lang.reflect.Field f =
                    ApplicationInfo.class.getField("classLoaderName");
            Object v = f.get(info);
            return v == null ? "null" : v.toString();
        } catch (Throwable ignored) {
            return "n/a";
        }
    }

    private static boolean isToolGuestPackage(String packageName) {
        return "bin.mt.plus".equals(packageName)
                || "bin.mt.plus.canary".equals(packageName)
                || "ru.zdevs.zarchiver".equals(packageName)
                || "com.folderv.file".equals(packageName);
    }

    private static int toolLibPriority(String name) {
        if (name == null) return 50;
        String n = name.toLowerCase();
        if (n.contains("protect")) return 0;
        if (n.startsWith("libmt")) return 1;
        if (n.contains("hook") || n.contains("lsplant")) return 90;
        return 50;
    }

    private static void preloadToolGuestNativeLibs(ClassLoader guestCl,
                                                   ApplicationInfo info) {
        if (guestCl == null || info == null || !isToolGuestPackage(info.packageName)) {
            return;
        }
        java.io.File libDir = info.nativeLibraryDir != null
                ? new java.io.File(info.nativeLibraryDir) : null;
        java.io.File[] libs = libDir != null ? libDir.listFiles() : null;
        boolean hasSo = false;
        if (libs != null) {
            for (java.io.File f : libs) {
                if (f.getName().endsWith(".so")) { hasSo = true; break; }
            }
        }
        if (!hasSo) {
            // Extract from base + splits into a writable guest lib dir.
            try {
                java.io.File dest = libDir;
                if (dest == null || !dest.canWrite()) {
                    dest = new java.io.File(
                            BlackBoxCore.getContext().getCodeCacheDir(),
                            "tool-guest-libs/" + info.packageName);
                }
                dest.mkdirs();
                if (info.sourceDir != null) {
                    top.niunaijun.blackbox.utils.NativeUtils.copyNativeLib(
                            new java.io.File(info.sourceDir), dest);
                }
                if (info.splitSourceDirs != null) {
                    for (String split : info.splitSourceDirs) {
                        if (split != null) {
                            top.niunaijun.blackbox.utils.NativeUtils.copyNativeLib(
                                    new java.io.File(split), dest);
                        }
                    }
                }
                info.nativeLibraryDir = dest.getAbsolutePath();
                libDir = dest;
                libs = dest.listFiles();
                Slog.d(TAG, "Tool guest " + info.packageName
                        + " native libs extracted to " + dest
                        + " count=" + (libs != null ? libs.length : 0));
            } catch (Throwable t) {
                Slog.w(TAG, "Tool guest native extract failed for "
                        + info.packageName, t);
            }
        }
        if (libs == null || libs.length == 0) {
            Slog.w(TAG, "Tool guest " + info.packageName
                    + " has no native libs in " + info.nativeLibraryDir);
            return;
        }
        // Registration libs first (MT protect/mt*), hook libs last:
        // alphabetical loaded libhook/liblsplant before libmtprotect,
        // so protect's RegisterNatives could be skipped/hooked.
        java.util.Arrays.sort(libs, (a, b) -> {
            int pa = toolLibPriority(a.getName());
            int pb = toolLibPriority(b.getName());
            return pa != pb ? Integer.compare(pa, pb)
                    : a.getName().compareTo(b.getName());
        });
        // Load into the *guest* classloader so native methods on guest
        // classes resolve. Runtime.loadLibrary0(ClassLoader, String)
        // is hidden; fall back to load0 / System.load by path.
        java.lang.reflect.Method loadLibrary0 = null;
        java.lang.reflect.Method load0 = null;
        try {
            loadLibrary0 = Runtime.class.getDeclaredMethod(
                    "loadLibrary0", ClassLoader.class, String.class);
            loadLibrary0.setAccessible(true);
        } catch (Throwable ignored) {
        }
        try {
            load0 = Runtime.class.getDeclaredMethod(
                    "load0", ClassLoader.class, String.class);
            load0.setAccessible(true);
        } catch (Throwable ignored) {
        }
        // A few passes so inter-library dependencies resolve in any order.
        java.util.List<java.io.File> pending = new java.util.ArrayList<>();
        boolean isMt = info.packageName != null
                && info.packageName.startsWith("bin.mt.plus");
        for (java.io.File f : libs) {
            if (!f.isFile() || !f.getName().endsWith(".so")) continue;
            String n = f.getName().toLowerCase();
            // MT: preload ONLY the registration libs
            // (libmtprotect + libmt*). Its hook/lsplant/umeng/
            // gif/term libs are loaded by MT itself after
            // protect init in attachBaseContext; loading them
            // first (build-115/116) hooks RegisterNatives and
            // the Application <clinit> native stays missing.
            if (isMt && !(n.contains("protect")
                    || n.startsWith("libmt"))) {
                Slog.d(TAG, "Tool guest " + info.packageName
                        + " skipping preload (guest loads it) "
                        + f.getName());
                continue;
            }
            if (n.contains("lsplant")) continue;
            pending.add(f);
        }
        for (int pass = 0; pass < 3 && !pending.isEmpty(); pass++) {
            java.util.Iterator<java.io.File> it = pending.iterator();
            while (it.hasNext()) {
                java.io.File lib = it.next();
                String name = lib.getName();
                String shortName = name.startsWith("lib") && name.endsWith(".so")
                        ? name.substring(3, name.length() - 3) : null;
                try {
                    if (load0 != null) {
                        load0.invoke(Runtime.getRuntime(), guestCl,
                                lib.getAbsolutePath());
                    } else if (loadLibrary0 != null && shortName != null) {
                        loadLibrary0.invoke(Runtime.getRuntime(), guestCl, shortName);
                    } else {
                        System.load(lib.getAbsolutePath());
                    }
                    Slog.d(TAG, "Tool guest " + info.packageName
                            + " preloaded native lib " + name);
                    it.remove();
                } catch (Throwable t) {
                    Throwable cause = t instanceof java.lang.reflect.InvocationTargetException
                            && ((java.lang.reflect.InvocationTargetException) t).getCause() != null
                            ? ((java.lang.reflect.InvocationTargetException) t).getCause() : t;
                    if (pass == 2) {
                        Slog.w(TAG, "Tool guest " + info.packageName
                                + " preload failed " + name + ": " + cause);
                    }
                }
            }
        }
    }

    private static void injectDisguisedDexLibraries(ClassLoader target,
                                                    ApplicationInfo info,
                                                    Context context) {
        if (target == null || info == null) {
            return;
        }
        java.util.LinkedHashMap<String, File> dexArchives =
                new java.util.LinkedHashMap<>();

        if (info.nativeLibraryDir != null) {
            File[] libs = new File(info.nativeLibraryDir).listFiles();
            if (libs != null) {
                for (File lib : libs) {
                    if (isDisguisedDexName(lib.getName())
                            && isZipContainingDex(lib)) {
                        dexArchives.put(lib.getName(), lib);
                    }
                }
            }
        }

        if (dexArchives.isEmpty() && isTikTokPackage(info.packageName)) {
            extractDisguisedDexFromApks(info, dexArchives);
        }

        if (dexArchives.isEmpty()) {
            Slog.d(TAG, "No disguised dex libraries for " + info.packageName);
            return;
        }

        try {
            Object pathList = top.niunaijun.blackbox.utils.Reflector
                    .on("dalvik.system.BaseDexClassLoader")
                    .field("pathList")
                    .get(target);
            if (pathList == null) {
                Slog.w(TAG, "Guest classloader has no pathList; cannot inject "
                        + dexArchives.keySet());
                return;
            }
            java.util.ArrayList<File> files =
                    new java.util.ArrayList<>(dexArchives.values());
            java.util.ArrayList<java.io.IOException> suppressed =
                    new java.util.ArrayList<>();
            File optimizedDir = null;
            try {
                if (context != null) {
                    optimizedDir = context.getCodeCacheDir();
                }
            } catch (Throwable ignored) {
            }
            Object[] newElements = makeDexElements(pathList, files, optimizedDir, suppressed);
            for (java.io.IOException e : suppressed) {
                Slog.w(TAG, "Disguised dex open failed for " + info.packageName
                        + ": " + e.getMessage());
            }
            if (newElements == null || newElements.length == 0) {
                Slog.w(TAG, "Disguised dex injection produced no elements for "
                        + info.packageName + " from " + dexArchives.keySet());
                return;
            }
            expandFieldArray(pathList, "dexElements", newElements);
            Slog.d(TAG, "Injected " + newElements.length
                    + " disguised dex element(s) into guest classloader for "
                    + info.packageName + ": " + dexArchives.keySet());
        } catch (Throwable t) {
            Slog.w(TAG, "Disguised dex injection failed for " + info.packageName, t);
        }
    }

    private static boolean isTikTokPackage(String packageName) {
        return "com.zhiliaoapp.musically".equals(packageName)
                || "com.ss.android.ugc.trill".equals(packageName)
                || "com.ss.android.ugc.aweme".equals(packageName);
    }

    private static boolean isDisguisedDexName(String name) {
        return name != null && name.startsWith("libdex") && name.endsWith(".so");
    }

    /** True if the file is a ZIP containing at least one classes*.dex. */
    private static boolean isZipContainingDex(File file) {
        if (file == null || !file.isFile() || file.length() < 4) {
            return false;
        }
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(file)) {
            java.util.Enumeration<? extends java.util.zip.ZipEntry> entries =
                    zip.entries();
            while (entries.hasMoreElements()) {
                String name = entries.nextElement().getName();
                if (name.startsWith("classes") && name.endsWith(".dex")
                        && name.indexOf('/') < 0) {
                    return true;
                }
            }
        } catch (Throwable ignored) {
            // Not a zip (real native library) or unreadable.
        }
        return false;
    }

    private static void extractDisguisedDexFromApks(
            ApplicationInfo info,
            java.util.LinkedHashMap<String, File> out) {
        File extractDir;
        try {
            File cache = BlackBoxCore.getContext().getCodeCacheDir();
            extractDir = new File(cache,
                    "blackbox-libdex/" + info.packageName);
            if (!extractDir.exists() && !extractDir.mkdirs()) {
                Slog.w(TAG, "Cannot create libdex extract dir " + extractDir);
                return;
            }
        } catch (Throwable t) {
            Slog.w(TAG, "libdex extract dir unavailable", t);
            return;
        }

        java.util.ArrayList<String> apks = new java.util.ArrayList<>();
        if (info.sourceDir != null) {
            apks.add(info.sourceDir);
        }
        if (info.splitSourceDirs != null) {
            apks.addAll(Arrays.asList(info.splitSourceDirs));
        }

        for (String apkPath : apks) {
            if (apkPath == null) {
                continue;
            }
            try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(apkPath)) {
                java.util.Enumeration<? extends java.util.zip.ZipEntry> entries =
                        zip.entries();
                while (entries.hasMoreElements()) {
                    java.util.zip.ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    // lib/<abi>/libdex*.so
                    if (!name.startsWith("lib/") || entry.isDirectory()) {
                        continue;
                    }
                    String baseName = name.substring(name.lastIndexOf('/') + 1);
                    if (!isDisguisedDexName(baseName)
                            || out.containsKey(baseName)) {
                        continue;
                    }
                    File dest = new File(extractDir, baseName + ".jar");
                    if (!dest.isFile() || dest.length() != entry.getSize()) {
                        extractZipEntry(zip, entry, dest);
                    }
                    if (isZipContainingDex(dest)) {
                        // Android 14+ requires dynamically loaded code
                        // to be read-only.
                        dest.setReadOnly();
                        out.put(baseName, dest);
                        Slog.d(TAG, "Extracted disguised dex " + baseName
                                + " from " + apkPath);
                    } else {
                        Slog.d(TAG, "Skipping " + baseName + " from " + apkPath
                                + ": not a dex archive");
                    }
                }
            } catch (Throwable t) {
                Slog.w(TAG, "Scanning " + apkPath + " for libdex failed", t);
            }
        }
    }

    private static void extractZipEntry(java.util.zip.ZipFile zip,
                                        java.util.zip.ZipEntry entry,
                                        File dest) throws java.io.IOException {
        File tmp = new File(dest.getParentFile(), dest.getName() + ".tmp");
        try (java.io.InputStream in = zip.getInputStream(entry);
             java.io.OutputStream os = new java.io.FileOutputStream(tmp)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
                os.write(buffer, 0, read);
            }
        }
        if (dest.exists() && !dest.delete()) {
            // Previous extract may be read-only from an earlier run.
            dest.setWritable(true);
            dest.delete();
        }
        if (!tmp.renameTo(dest)) {
            throw new java.io.IOException("rename failed: " + tmp + " -> " + dest);
        }
    }

    private static Object[] makeDexElements(Object dexPathList,
                                            java.util.ArrayList<java.io.File> files,
                                            java.io.File optimizedDirectory,
                                            java.util.ArrayList<java.io.IOException> suppressed) throws Exception {
        Class<?> cls = dexPathList.getClass();

        try {
            java.lang.reflect.Method m = cls.getDeclaredMethod(
                    "makePathElements",
                    java.util.List.class,
                    java.io.File.class,
                    java.util.List.class
            );
            m.setAccessible(true);
            Object r = m.invoke(dexPathList, files, optimizedDirectory, suppressed);
            return (Object[]) r;
        } catch (NoSuchMethodException ignored) {
        }

        java.lang.reflect.Method m = cls.getDeclaredMethod(
                "makeDexElements",
                java.util.ArrayList.class,
                java.io.File.class,
                java.util.ArrayList.class
        );
        m.setAccessible(true);
        Object r = m.invoke(dexPathList, files, optimizedDirectory, suppressed);
        return (Object[]) r;
    }

    private static void expandFieldArray(Object instance, String fieldName, Object[] extraElements)
            throws NoSuchFieldException, IllegalAccessException {
        java.lang.reflect.Field jlrField = instance.getClass().getDeclaredField(fieldName);
        jlrField.setAccessible(true);
        Object[] original = (Object[]) jlrField.get(instance);
        if (original == null) {
            jlrField.set(instance, extraElements);
            return;
        }

        Object[] combined = (Object[]) java.lang.reflect.Array.newInstance(
                original.getClass().getComponentType(),
                original.length + extraElements.length
        );
        System.arraycopy(original, 0, combined, 0, original.length);
        System.arraycopy(extraElements, 0, combined, original.length, extraElements.length);
        jlrField.set(instance, combined);
    }
    
    
    private void initializeJarEnvironment() {
        try {
            Slog.d(TAG, "Initializing JAR environment for DEX loading");
            
            
            JarManager jarManager = JarManager.getInstance();
            if (!jarManager.isReady()) {
                Slog.d(TAG, "JarManager not ready, initializing synchronously");
                jarManager.initializeSync();
            }
            
            
            File emptyJar = jarManager.getEmptyJar();
            if (emptyJar == null || !emptyJar.exists()) {
                Slog.w(TAG, "Empty JAR not available, attempting to recreate");
                jarManager.clearCache();
                jarManager.initializeSync();
                emptyJar = jarManager.getEmptyJar();
            }
            
            if (emptyJar != null && emptyJar.exists()) {
                Slog.d(TAG, "Empty JAR verified: " + emptyJar.getAbsolutePath());
            } else {
                Slog.w(TAG, "Empty JAR still not available after retry");
            }
            
        } catch (Exception e) {
            Slog.e(TAG, "Error initializing JAR environment", e);
        }
    }
    
    
    private Application createApplicationWithFallback(android.content.pm.ApplicationInfo appInfo) {
        try {
            
            Application application = createApplication(appInfo);
            if (application != null) {
                Slog.d(TAG, "Application created successfully: " + appInfo.className);
                return application;
            }
        } catch (Exception e) {
            Slog.w(TAG, "Failed to create application normally: " + e.getMessage());
        }
        
        try {
            
            Slog.d(TAG, "Attempting fallback application creation");
            ClassLoader classLoader = getClassLoader(appInfo);
            if (classLoader == null) {
                Slog.w(TAG, "ClassLoader is null, using system class loader");
                classLoader = ClassLoader.getSystemClassLoader();
            }
            
            Class<?> appClass = classLoader.loadClass(appInfo.className);
            Application application = (Application) appClass.newInstance();
            
            
            ensureApplicationBaseContext(application, appInfo);
            
            Slog.d(TAG, "Fallback application creation successful");
            return application;
            
        } catch (Exception e) {
            Slog.e(TAG, "Fallback application creation failed: " + e.getMessage());
            
            
            try {
                Slog.d(TAG, "Creating minimal application wrapper");
                Application wrapper = new Application() {
                    @Override
                    public void onCreate() {
                        super.onCreate();
                        Slog.d(TAG, "Minimal application wrapper onCreate called");
                    }
                };
                
                
                ensureApplicationBaseContext(wrapper, appInfo);
                
                return wrapper;
            } catch (Exception wrapperException) {
                Slog.e(TAG, "Failed to create minimal application wrapper", wrapperException);
                return null;
            }
        }
    }
    
    
    private void installContentProvidersWithFallback(Application application, Object data) {
        try {
            List<android.content.pm.ProviderInfo> providers = getProviderInfoList(data);
            if (providers == null || providers.isEmpty()) {
                Slog.d(TAG, "No content providers to install");
                return;
            }
            
            Slog.d(TAG, "Installing " + providers.size() + " content providers");
            
            for (android.content.pm.ProviderInfo providerInfo : providers) {
                try {
                    installContentProvider(application, providerInfo);
                    Slog.d(TAG, "Successfully installed provider: " + providerInfo.name);
                } catch (Exception e) {
                    Slog.w(TAG, "Failed to install provider " + providerInfo.name + ": " + e.getMessage());
                    
                }
            }
            
        } catch (Exception e) {
            Slog.e(TAG, "Error installing content providers", e);
        }
    }
    
    
    private android.content.pm.ApplicationInfo getApplicationInfo(Object data) {
        try {
            
            if (data != null) {
                try {
                    
                    Method getInfoMethod = data.getClass().getMethod("getInfo");
                    ApplicationInfo appInfo = (ApplicationInfo) getInfoMethod.invoke(data);
                    if (appInfo != null) {
                        return appInfo;
                    }
                } catch (Exception e) {
                    Slog.w(TAG, "Error getting info from custom data object: " + e.getMessage());
                }
            }
            
            
            String packageName = BlackBoxCore.getAppPackageName();
            if (packageName != null) {
                PackageInfo packageInfo = BlackBoxCore.getBPackageManager().getPackageInfo(packageName, 0, getUserId());
                return packageInfo.applicationInfo;
            }
            
            return null;
        } catch (Exception e) {
            Slog.e(TAG, "Error getting application info", e);
            return null;
        }
    }
    
    
    private ClassLoader getClassLoader(android.content.pm.ApplicationInfo appInfo) {
        try {
            String dexPath = buildDexPath(appInfo);
            if (dexPath != null && dexPath.length() > 0) {
                return new dalvik.system.PathClassLoader(dexPath, ClassLoader.getSystemClassLoader());
            }

            return ClassLoader.getSystemClassLoader();
        } catch (Exception e) {
            Slog.w(TAG, "Error getting class loader: " + e.getMessage());
            return ClassLoader.getSystemClassLoader();
        }
    }

    private String buildDexPath(android.content.pm.ApplicationInfo appInfo) {
        if (appInfo == null) {
            return null;
        }

        java.util.LinkedHashSet<String> paths = new java.util.LinkedHashSet<>();

        if (appInfo.sourceDir != null && appInfo.sourceDir.length() > 0) {
            paths.add(appInfo.sourceDir);
        }

        if (appInfo.splitSourceDirs != null) {
            for (String split : appInfo.splitSourceDirs) {
                if (split != null && split.length() > 0) {
                    paths.add(split);
                }
            }
        }

        if (appInfo.sharedLibraryFiles != null) {
            for (String lib : appInfo.sharedLibraryFiles) {
                if (lib != null && lib.length() > 0) {
                    paths.add(lib);
                }
            }
        }

        if (paths.isEmpty()) {
            return null;
        }

        StringBuilder sb = new StringBuilder();
        for (String p : paths) {
            if (sb.length() > 0) {
                sb.append(java.io.File.pathSeparator);
            }
            sb.append(p);
        }
        return sb.toString();
    }

    
    private Application createApplication(android.content.pm.ApplicationInfo appInfo) {
        try {
            
            ClassLoader classLoader = getClassLoader(appInfo);
            Class<?> appClass = classLoader.loadClass(appInfo.className);
            Application application = (Application) appClass.newInstance();
            
            
            ensureApplicationBaseContext(application, appInfo);
            
            return application;
        } catch (Exception e) {
            Slog.e(TAG, "Error creating application: " + e.getMessage());
            return null;
        }
    }
    
    
    private void ensureApplicationBaseContext(Application application, android.content.pm.ApplicationInfo appInfo) {
        try {
            
            if (application.getBaseContext() != null) {
                Slog.d(TAG, "Application already has base context: " + appInfo.className);
                return;
            }
            
            
            Context packageContext = createPackageContext(appInfo);
            if (packageContext == null) {
                Slog.w(TAG, "Could not create package context for application: " + appInfo.className + ", using fallback");
                
                packageContext = createFallbackContext(appInfo.packageName);
            }
            
            
            if (packageContext == null) {
                Slog.e(TAG, "Failed to create any context for application: " + appInfo.className);
                return;
            }
            
            
            try {
                Method attachBaseContext = Application.class.getDeclaredMethod("attachBaseContext", Context.class);
                attachBaseContext.setAccessible(true);
                attachBaseContext.invoke(application, packageContext);
                Slog.d(TAG, "Successfully attached base context to application: " + appInfo.className);
            } catch (Exception e) {
                Slog.w(TAG, "Could not attach base context to application: " + e.getMessage());
            }
            
        } catch (Exception e) {
            Slog.e(TAG, "Error ensuring application base context: " + e.getMessage());
        }
    }
    
    
    private Context createFallbackContext(String packageName) {
        try {
            Context baseContext = BlackBoxCore.getContext();
            if (baseContext == null) {
                Slog.e(TAG, "BlackBoxCore.getContext() is null, cannot create fallback context");
                return null;
            }
            
            
            return new ContextWrapper(baseContext) {
                @Override
                public String getPackageName() {
                    return packageName;
                }
                
                @Override
                public android.content.pm.PackageManager getPackageManager() {
                    try {
                        return baseContext.getPackageManager();
                    } catch (Exception e) {
                        Slog.w(TAG, "Error getting package manager from base context: " + e.getMessage());
                        return null;
                    }
                }
                
                @Override
                public android.content.res.Resources getResources() {
                    try {
                        return baseContext.getResources();
                    } catch (Exception e) {
                        Slog.w(TAG, "Error getting resources from base context: " + e.getMessage());
                        try {
                            return android.content.res.Resources.getSystem();
                        } catch (Exception e2) {
                            Slog.e(TAG, "Error getting system resources: " + e2.getMessage());
                            return null;
                        }
                    }
                }
                
                @Override
                public ClassLoader getClassLoader() {
                    try {
                        return baseContext.getClassLoader();
                    } catch (Exception e) {
                        Slog.w(TAG, "Error getting class loader from base context: " + e.getMessage());
                        try {
                            return ClassLoader.getSystemClassLoader();
                        } catch (Exception e2) {
                            Slog.e(TAG, "Error getting system class loader: " + e2.getMessage());
                            return null;
                        }
                    }
                }
                
                @Override
                public Context getApplicationContext() {
                    try {
                        return baseContext.getApplicationContext();
                    } catch (Exception e) {
                        Slog.w(TAG, "Error getting application context from base context: " + e.getMessage());
                        return this;
                    }
                }
            };
        } catch (Exception e) {
            Slog.e(TAG, "Failed to create fallback context for " + packageName + ": " + e.getMessage());
            return null;
        }
    }
    
    
    private List<android.content.pm.ProviderInfo> getProviderInfoList(Object data) {
        try {
            
            if (data != null) {
                try {
                    
                    Method getProvidersMethod = data.getClass().getMethod("getProviders");
                    List<ProviderInfo> providers = (List<ProviderInfo>) getProvidersMethod.invoke(data);
                    if (providers != null) {
                        return providers;
                    }
                } catch (Exception e) {
                    Slog.w(TAG, "Error getting providers from custom data object: " + e.getMessage());
                }
            }
            
            
            return new ArrayList<>();
        } catch (Exception e) {
            Slog.e(TAG, "Error getting provider info list", e);
            return new ArrayList<>();
        }
    }
    
    
    private void installContentProvider(Application application, android.content.pm.ProviderInfo providerInfo) {
        try {
            
            if (application == null) {
                Slog.w(TAG, "Application is null, cannot install content provider: " + providerInfo.name);
                return;
            }
            
            
            ClassLoader classLoader = application.getClassLoader();
            if (classLoader == null) {
                Slog.w(TAG, "Application class loader is null, using system class loader for: " + providerInfo.name);
                classLoader = ClassLoader.getSystemClassLoader();
            }
            
            
            android.content.ContentProvider provider = (android.content.ContentProvider) classLoader
                .loadClass(providerInfo.name).newInstance();
            
            
            provider.attachInfo(application, providerInfo);
            
            
            
            Slog.d(TAG, "Content provider installed: " + providerInfo.name);
            
        } catch (Exception e) {
            Slog.e(TAG, "Error installing content provider " + providerInfo.name, e);
        }
    }
    
    
    private void setApplication(Application application) {
        try {
            mInitialApplication = application;
            BRActivityThread.get(BlackBoxCore.mainThread())._set_mInitialApplication(application);
            Slog.d(TAG, "Application set in ActivityThread successfully");
        } catch (Exception e) {
            Slog.e(TAG, "Error setting application in ActivityThread", e);
        }
    }

    private void handleSecurityException(SecurityException se, String packageName, String processName, Context packageContext) {
        Slog.w(TAG, "Handling SecurityException for " + packageName);
        
        
        try {
                            Application basicApp = createMinimalApplication(packageContext, packageName);
            if (basicApp != null) {
                mInitialApplication = basicApp;
                BRActivityThread.get(BlackBoxCore.mainThread())._set_mInitialApplication(mInitialApplication);
                ContextCompat.fix(mInitialApplication);
                
                
                Slog.w(TAG, "Created basic application, skipping problematic operations");
                return;
            }
        } catch (Exception e) {
            Slog.e(TAG, "Failed to create basic application after SecurityException: " + e.getMessage());
        }
        
        
        throw new RuntimeException("Unable to handle SecurityException", se);
    }

    private void installProvidersWithErrorHandling(Context context, String processName, List<ProviderInfo> providers) {
        long origId = Binder.clearCallingIdentity();
        try {
            for (ProviderInfo providerInfo : providers) {
                try {
                    if (processName.equals(providerInfo.processName) ||
                            providerInfo.processName.equals(context.getPackageName()) || providerInfo.multiprocess) {
                        installProvider(BlackBoxCore.mainThread(), context, providerInfo, null);
                    }
                } catch (SecurityException se) {
                    Slog.w(TAG, "SecurityException installing provider pkg="
                            + context.getPackageName() + " provider=" + providerInfo.name
                            + " authority=" + providerInfo.authority, se);
                } catch (Throwable t) {
                    Slog.w(TAG, "Error installing provider pkg="
                            + context.getPackageName() + " provider=" + providerInfo.name
                            + " authority=" + providerInfo.authority, t);
                }
            }
        } finally {
            Binder.restoreCallingIdentity(origId);
            try {
                ContentProviderDelegate.init();
            } catch (Exception e) {
                Slog.w(TAG, "Error initializing ContentProviderDelegate: " + e.getMessage());
            }
        }
    }

    public static Context createPackageContext(ApplicationInfo info) {
        try {
            return BlackBoxCore.getContext().createPackageContext(info.packageName,
                    Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY);
        } catch (Exception e) {
            e.printStackTrace();
        }
        return null;
    }

    
    private static Context createMinimalPackageContext(ApplicationInfo info) {
        try {
            
            Context baseContext = BlackBoxCore.getContext();
            
            
            try {
                Context packageContext = baseContext.createPackageContext(info.packageName, 0);
                if (packageContext != null) {
                    Slog.d(TAG, "Successfully created package context with minimal flags for " + info.packageName);
                    return packageContext;
                }
            } catch (Exception e) {
                Slog.w(TAG, "Failed to create package context with minimal flags for " + info.packageName + ": " + e.getMessage());
            }
            
            
            try {
                Context packageContext = baseContext.createPackageContext(info.packageName, Context.CONTEXT_IGNORE_SECURITY);
                if (packageContext != null) {
                    Slog.d(TAG, "Successfully created package context with ignore security for " + info.packageName);
                    return packageContext;
                }
            } catch (Exception e) {
                Slog.w(TAG, "Failed to create package context with ignore security for " + info.packageName + ": " + e.getMessage());
            }
            
            
            try {
                Context packageContext = baseContext.createPackageContext(info.packageName, Context.CONTEXT_INCLUDE_CODE);
                if (packageContext != null) {
                    Slog.d(TAG, "Successfully created package context with include code for " + info.packageName);
                    return packageContext;
                }
            } catch (Exception e) {
                Slog.w(TAG, "Failed to create package context with include code for " + info.packageName + ": " + e.getMessage());
            }
            
        } catch (Exception e) {
            Slog.e(TAG, "Failed to create minimal package context for " + info.packageName + ": " + e.getMessage());
        }
        
        
        Slog.w(TAG, "Using base context as fallback for " + info.packageName);
        return createWrappedBaseContext(info.packageName);
    }

    
    private static Context createWrappedBaseContext(String packageName) {
        try {
            Context baseContext = BlackBoxCore.getContext();
            
            
            return new ContextWrapper(baseContext) {
                @Override
                public String getPackageName() {
                    return packageName;
                }
                
                @Override
                public PackageManager getPackageManager() {
                    return baseContext.getPackageManager();
                }
                
                @Override
                public Resources getResources() {
                    return baseContext.getResources();
                }
                
                @Override
                public ClassLoader getClassLoader() {
                    return baseContext.getClassLoader();
                }
                
                @Override
                public Context getApplicationContext() {
                    return baseContext.getApplicationContext();
                }
            };
        } catch (Exception e) {
            Slog.e(TAG, "Failed to create wrapped base context for " + packageName + ": " + e.getMessage());
            
            return BlackBoxCore.getContext();
        }
    }

    private void installProviders(Context context, String processName, List<ProviderInfo> provider) {
        long origId = Binder.clearCallingIdentity();
        try {
            for (ProviderInfo providerInfo : provider) {
                try {
                    if (processName.equals(providerInfo.processName) ||
                            providerInfo.processName.equals(context.getPackageName()) || providerInfo.multiprocess) {
                        installProvider(BlackBoxCore.mainThread(), context, providerInfo, null);
                    }
                } catch (Throwable t) {
                    // Guests such as TikTok do significant init in content
                    // providers; a silently failed provider surfaces later
                    // as an NPE or a splash/loading screen that never
                    // proceeds. Keep launching (other providers may be
                    // enough), but log package/provider/authority + stack.
                    Slog.e(TAG, "Failed to install provider pkg=" + context.getPackageName()
                            + " provider=" + providerInfo.name
                            + " authority=" + providerInfo.authority
                            + " process=" + processName, t);
                }
            }
        } finally {
            Binder.restoreCallingIdentity(origId);
            try {
                ContentProviderDelegate.init();
            } catch (Throwable t) {
                Slog.e(TAG, "ContentProviderDelegate.init failed for pkg="
                        + context.getPackageName(), t);
            }
        }
    }

    public Object getPackageInfo() {
        return mBoundApplication.info;
    }

    public static void installProvider(Object mainThread, Context context, ProviderInfo providerInfo, Object holder) throws Throwable {
        Method installProvider = Reflector.findMethodByFirstName(mainThread.getClass(), "installProvider");
        if (installProvider != null) {
            installProvider.setAccessible(true);
            installProvider.invoke(mainThread, context, holder, providerInfo, false, true, true);
        }
    }



    @Override
    public IBinder getActivityThread() {
        return BRActivityThread.get(BlackBoxCore.mainThread()).getApplicationThread();
    }

    @Override
    public void bindApplication() {
        if (!isInit()) {
            bindApplication(getAppPackageName(), getAppProcessName());
        }
    }

    @Override
    public void stopService(Intent intent) {
        AppServiceDispatcher.get().stopService(intent);
    }

    @Override
    public void restartJobService(String selfId) throws RemoteException {

    }

    @Override
    public IBinder acquireContentProviderClient(ProviderInfo providerInfo) throws RemoteException {
        if (!isInit()) {
            bindApplication(BActivityThread.getAppConfig().packageName, BActivityThread.getAppConfig().processName);
        }
        String[] split = providerInfo.authority.split(";");
        for (String auth : split) {
            ContentProviderClient contentProviderClient = BlackBoxCore.getContext()
                    .getContentResolver().acquireContentProviderClient(auth);
            IInterface iInterface = BRContentProviderClient.get(contentProviderClient).mContentProvider();
            if (iInterface == null)
                continue;
            return iInterface.asBinder();
        }
        return null;
    }

    @Override
    public IBinder peekService(Intent intent) {
        return AppServiceDispatcher.get().peekService(intent);
    }

    @Override
    public void finishActivity(final IBinder token) {
        mH.post(() -> {
            Map<IBinder, Object> activities = BRActivityThread.get(BlackBoxCore.mainThread()).mActivities();
            if (activities.isEmpty())
                return;
            Object clientRecord = activities.get(token);
            if (clientRecord == null)
                return;
            Activity activity = getActivityByToken(token);

            while (activity.getParent() != null) {
                activity = activity.getParent();
            }

            int resultCode = BRActivity.get(activity).mResultCode();
            Intent resultData = BRActivity.get(activity).mResultData();
            ActivityManagerCompat.finishActivity(token, resultCode, resultData);
            BRActivity.get(activity)._set_mFinished(true);
        });
    }

    @Override
    public void handleNewIntent(final IBinder token, final Intent intent) {
        mH.post(() -> {
            Intent newIntent;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
                newIntent = BRReferrerIntent.get()._new(intent, BlackBoxCore.getHostPkg());
            } else {
                newIntent = intent;
            }
            Object mainThread = BlackBoxCore.mainThread();
            if (BRActivityThread.get(BlackBoxCore.mainThread())._check_performNewIntents(null, null) != null) {
                BRActivityThread.get(mainThread).performNewIntents(
                        token,
                        Collections.singletonList(newIntent)
                );
            } else if (BRActivityThreadNMR1.get(mainThread)._check_performNewIntents(null, null, false) != null) {
                BRActivityThreadNMR1.get(mainThread).performNewIntents(
                        token,
                        Collections.singletonList(newIntent),
                        true);
            } else if (BRActivityThreadQ.get(mainThread)._check_handleNewIntent(null, null) != null) {
                BRActivityThreadQ.get(mainThread).handleNewIntent(token, Collections.singletonList(newIntent));
            }
        });
    }

    @Override
    public void scheduleReceiver(ReceiverData data) throws RemoteException {
        if (!isInit()) {
            bindApplication();
        }
        mH.post(() -> {
            BroadcastReceiver mReceiver = null;
            Intent intent = data.intent;
            ActivityInfo activityInfo = data.activityInfo;
            BroadcastReceiver.PendingResult pendingResult = data.data.build();

            try {
                Context baseContext = mInitialApplication.getBaseContext();
                ClassLoader classLoader = baseContext.getClassLoader();
                intent.setExtrasClassLoader(classLoader);

                mReceiver = (BroadcastReceiver) classLoader.loadClass(activityInfo.name).newInstance();
                BRBroadcastReceiver.get(mReceiver).setPendingResult(pendingResult);
                mReceiver.onReceive(baseContext, intent);
                BroadcastReceiver.PendingResult finish = BRBroadcastReceiver.get(mReceiver).getPendingResult();
                if (finish != null) {
                    finish.finish();
                }
                BlackBoxCore.getBActivityManager().finishBroadcast(data.data);
            } catch (Throwable throwable) {
                throwable.printStackTrace();
                Slog.e(TAG,
                        "Error receiving broadcast " + intent
                                + " in " + mReceiver);
            }
        });
    }

    public static Activity getActivityByToken(IBinder token) {
        Map<IBinder, Object> iBinderObjectMap =
                BRActivityThread.get(BlackBoxCore.mainThread()).mActivities();
        return BRActivityThreadActivityClientRecord.get(iBinderObjectMap.get(token)).activity();
    }

    private void onBeforeCreateApplication(String packageName, String processName, Context context) {
        for (AppLifecycleCallback appLifecycleCallback : BlackBoxCore.get().getAppLifecycleCallbacks()) {
            appLifecycleCallback.beforeCreateApplication(packageName, processName, context, BActivityThread.getUserId());
        }
    }

    private void onBeforeApplicationOnCreate(String packageName, String processName, Application application) {
        for (AppLifecycleCallback appLifecycleCallback : BlackBoxCore.get().getAppLifecycleCallbacks()) {
            appLifecycleCallback.beforeApplicationOnCreate(packageName, processName, application, BActivityThread.getUserId());
        }
    }

    private void onAfterApplicationOnCreate(String packageName, String processName, Application application) {
        for (AppLifecycleCallback appLifecycleCallback : BlackBoxCore.get().getAppLifecycleCallbacks()) {
            appLifecycleCallback.afterApplicationOnCreate(packageName, processName, application, BActivityThread.getUserId());
        }
    }

    
    public static void ensureActivityContext(Activity activity) {
        if (activity == null) {
            return;
        }
        
        try {
            
            Context currentContext = activity.getBaseContext();
            if (currentContext != null) {
                Slog.d(TAG, "Activity already has context: " + activity.getClass().getName());
                return;
            }
            
            Slog.w(TAG, "Activity has null context, ensuring valid context: " + activity.getClass().getName());
            
            
            Context validContext = null;
            try {
                validContext = getApplication();
                if (validContext == null) {
                    validContext = BlackBoxCore.getContext();
                }
            } catch (Exception e) {
                Slog.w(TAG, "Could not get application context: " + e.getMessage());
                validContext = BlackBoxCore.getContext();
            }
            
            if (validContext != null) {
                
                try {
                    Context packageContext = validContext.createPackageContext(
                        activity.getPackageName(),
                        Context.CONTEXT_INCLUDE_CODE | Context.CONTEXT_IGNORE_SECURITY
                    );
                    
                    
                    java.lang.reflect.Method attachBaseContext = Activity.class.getDeclaredMethod("attachBaseContext", Context.class);
                    attachBaseContext.setAccessible(true);
                    attachBaseContext.invoke(activity, packageContext);
                    Slog.d(TAG, "Successfully attached package context to activity: " + activity.getClass().getName());
                } catch (Exception e) {
                    Slog.w(TAG, "Could not attach base context to activity: " + e.getMessage());
                }
            }
        } catch (Exception e) {
            Slog.e(TAG, "Error ensuring activity context: " + e.getMessage());
        }
    }

    
    public static void hookActivityThread() {
        try {
            
            Object activityThread = BlackBoxCore.mainThread();
            if (activityThread != null) {
                
                Instrumentation instrumentation = BRActivityThread.get(activityThread).mInstrumentation();
                if (instrumentation != null) {
                    Slog.d(TAG, "Found ActivityThread instrumentation, ensuring it's our AppInstrumentation");
                    
                    
                    if (!(instrumentation instanceof AppInstrumentation)) {
                        Slog.w(TAG, "ActivityThread instrumentation is not our AppInstrumentation, attempting to replace");
                        
                        
                        try {
                            AppInstrumentation appInstrumentation = AppInstrumentation.get();
                            appInstrumentation.injectHook();
                            Slog.d(TAG, "Successfully replaced ActivityThread instrumentation with AppInstrumentation");
                        } catch (Exception e) {
                            Slog.w(TAG, "Could not replace ActivityThread instrumentation: " + e.getMessage());
                        }
                    } else {
                        Slog.d(TAG, "ActivityThread instrumentation is already our AppInstrumentation");
                    }
                } else {
                    Slog.w(TAG, "ActivityThread instrumentation is null");
                }
            } else {
                Slog.w(TAG, "ActivityThread is null");
            }
        } catch (Exception e) {
            Slog.e(TAG, "Error hooking ActivityThread: " + e.getMessage());
        }
    }

    
    private Application createMinimalApplication(Context packageContext, String packageName) {
        try {
            Slog.d(TAG, "Creating minimal application for " + packageName);
            
            
            Application app = new Application() {
                @Override
                public void onCreate() {
                    super.onCreate();
                    Slog.d(TAG, "Minimal application onCreate called for " + packageName);
                }
                
                @Override
                public String getPackageName() {
                    return packageName;
                }
                
                @Override
                public Context getApplicationContext() {
                    return this;
                }
            };
            
            
            if (packageContext != null) {
                try {
                    Method attachBaseContext = Application.class.getDeclaredMethod("attachBaseContext", Context.class);
                    attachBaseContext.setAccessible(true);
                    attachBaseContext.invoke(app, packageContext);
                    Slog.d(TAG, "Successfully attached base context to minimal application for " + packageName);
                } catch (Exception e) {
                    Slog.w(TAG, "Could not attach base context to minimal application: " + e.getMessage());
                }
            } else {
                Slog.w(TAG, "Package context is null, cannot attach base context to minimal application");
            }
            
            Slog.d(TAG, "Minimal application created successfully for " + packageName);
            return app;
        } catch (Exception e) {
            Slog.e(TAG, "Error creating minimal application for " + packageName, e);
            return null;
        }
    }

    public static class AppBindData {
        String processName;
        ApplicationInfo appInfo;
        List<ProviderInfo> providers;
        Object info;
    }
}
