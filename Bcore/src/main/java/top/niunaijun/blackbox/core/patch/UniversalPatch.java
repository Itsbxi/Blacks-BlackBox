package top.niunaijun.blackbox.core.patch;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import io.github.libxposed.api.ModuleXposedInterface;

/**
 * Built-in "Patch" tool: a catalog of universal, per-app patches that
 * need no patch file. Each patch hooks well-known SDK entry points by
 * class + method name (all overloads) inside the guest process, the
 * same LSPlant mechanism as LainPatch rules. Classes the guest does
 * not ship are skipped silently, so one catalog works for every app;
 * the apply log reports how many hooks actually landed.
 *
 * Safety rules:
 * - Only void/boolean/numeric-returning methods are nopped, so a hook
 *   can never hand the guest a null object it would dereference.
 * - Every target installs in isolation; a failure is logged, never
 *   thrown into guest startup.
 * - Patches are opt-in per cloned app and gated on Virtual Root by
 *   RuntimePatchEngine, exactly like patch files. Turning a patch off
 *   and restarting the clone fully reverts it.
 */
public final class UniversalPatch {
    private static final String TAG = "LainPatch";

    public static final class Definition {
        public final String id;
        public final String title;
        public final String description;

        Definition(String id, String title, String description) {
            this.id = id;
            this.title = title;
            this.description = description;
        }
    }

    public static final Definition REMOVE_ADS = new Definition(
            "remove_ads", "Remove Ads",
            "Block AdMob, Unity Ads, AppLovin, IronSource, Facebook, "
                    + "Vungle, Chartboost, InMobi, Pangle and other ad "
                    + "SDKs from loading or showing ads.");
    public static final Definition REMOVE_TRACKING = new Definition(
            "remove_tracking", "Remove Tracking",
            "Stop Firebase Analytics, AppsFlyer, Adjust, Amplitude, "
                    + "Mixpanel, Segment and Facebook event logging.");
    public static final Definition ALLOW_SCREENSHOTS = new Definition(
            "allow_screenshots", "Allow Screenshots",
            "Strip FLAG_SECURE so screenshots and screen recording "
                    + "work in apps that block them.");
    public static final Definition BLOCK_VIBRATION = new Definition(
            "block_vibration", "Block Vibration",
            "Silence vibrator calls from this app.");
    public static final Definition BLOCK_UPDATE_PROMPTS = new Definition(
            "block_update_prompts", "Block Update Prompts",
            "Stop Play in-app update flows and common update-checker "
                    + "libraries from nagging you to update this app.");
    public static final Definition DISABLE_HAPTIC = new Definition(
            "disable_haptic_feedback", "Disable Haptic Feedback",
            "Stop taps and long-presses in this app from buzzing. "
                    + "Use Block Vibration for the motor itself.");
    public static final Definition KEEP_SCREEN_ON = new Definition(
            "keep_screen_on", "Keep Screen On",
            "Keep the display awake while this app is in front.");

    public static final List<Definition> CATALOG = Arrays.asList(
            REMOVE_ADS, REMOVE_TRACKING, ALLOW_SCREENSHOTS,
            BLOCK_VIBRATION, BLOCK_UPDATE_PROMPTS, DISABLE_HAPTIC,
            KEEP_SCREEN_ON);

    private UniversalPatch() {
    }

    public static Definition byId(String id) {
        for (Definition definition : CATALOG) {
            if (definition.id.equals(id)) return definition;
        }
        return null;
    }

    /**
     * Install one universal patch. Returns a one-line summary for the
     * apply log; never throws.
     */
    public static String install(Definition definition, Application application,
                                 ModuleXposedInterface xposed) {
        try {
            if (definition == REMOVE_ADS) {
                return hookTargets(xposed, application.getClassLoader(),
                        AD_TARGETS);
            }
            if (definition == REMOVE_TRACKING) {
                return hookTargets(xposed, application.getClassLoader(),
                        TRACKING_TARGETS);
            }
            if (definition == ALLOW_SCREENSHOTS) {
                return installAllowScreenshots(xposed);
            }
            if (definition == BLOCK_VIBRATION) {
                return hookTargets(xposed, application.getClassLoader(),
                        VIBRATION_TARGETS);
            }
            if (definition == BLOCK_UPDATE_PROMPTS) {
                return hookTargets(xposed, application.getClassLoader(),
                        UPDATE_PROMPT_TARGETS);
            }
            if (definition == DISABLE_HAPTIC) {
                return hookTargets(xposed, application.getClassLoader(),
                        HAPTIC_TARGETS);
            }
            if (definition == KEEP_SCREEN_ON) {
                return installKeepScreenOn(application);
            }
            return "unknown universal patch";
        } catch (Throwable t) {
            Log.w(TAG, "Universal patch " + definition.id + " failed", t);
            return "FAILED: " + t.getClass().getSimpleName()
                    + ": " + t.getMessage();
        }
    }

    /** One hook target: a class plus the method names to nop. */
    private static final class Target {
        final String className;
        final String[] methods;

        Target(String className, String... methods) {
            this.className = className;
            this.methods = methods;
        }
    }

    private static final Target[] AD_TARGETS = {
            // Google AdMob
            new Target("com.google.android.gms.ads.MobileAds", "initialize"),
            new Target("com.google.android.gms.ads.AdView", "loadAd"),
            new Target("com.google.android.gms.ads.BaseAdView", "loadAd"),
            new Target("com.google.android.gms.ads.interstitial.InterstitialAd",
                    "load", "show"),
            new Target("com.google.android.gms.ads.rewarded.RewardedAd",
                    "load", "show"),
            new Target("com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAd",
                    "load", "show"),
            new Target("com.google.android.gms.ads.appopen.AppOpenAd",
                    "load", "show"),
            // Unity Ads / Unity Mediation
            new Target("com.unity3d.ads.UnityAds",
                    "initialize", "load", "show", "isReady"),
            new Target("com.unity3d.mediation.InterstitialAd", "load", "show"),
            new Target("com.unity3d.mediation.RewardedAd", "load", "show"),
            new Target("com.unity3d.mediation.BannerAd", "load"),
            // AppLovin MAX
            new Target("com.applovin.sdk.AppLovinSdk", "initializeSdk"),
            new Target("com.applovin.mediation.ads.MaxInterstitialAd",
                    "loadAd", "showAd"),
            new Target("com.applovin.mediation.ads.MaxRewardedAd",
                    "loadAd", "showAd"),
            new Target("com.applovin.mediation.ads.MaxAdView",
                    "loadAd", "startAutoRefresh"),
            new Target("com.applovin.mediation.ads.MaxAppOpenAd",
                    "loadAd", "showAd"),
            // IronSource / LevelPlay
            new Target("com.ironsource.mediationsdk.IronSource",
                    "init", "loadInterstitial", "showInterstitial",
                    "loadRewardedVideo", "showRewardedVideo",
                    "isInterstitialReady", "isRewardedVideoAvailable",
                    "loadBanner", "displayBanner"),
            new Target("com.unity3d.mediation.LevelPlay", "init"),
            // Meta Audience Network
            new Target("com.facebook.ads.AdView", "loadAd"),
            new Target("com.facebook.ads.InterstitialAd", "loadAd", "show"),
            new Target("com.facebook.ads.RewardedVideoAd", "loadAd", "show"),
            new Target("com.facebook.ads.RewardedInterstitialAd",
                    "loadAd", "show"),
            new Target("com.facebook.ads.AudienceNetworkAds", "initialize"),
            // Vungle (old + new SDK)
            new Target("com.vungle.warren.Vungle",
                    "init", "loadAd", "playAd", "canPlayAd"),
            new Target("com.vungle.ads.VungleAds", "init"),
            new Target("com.vungle.ads.InterstitialAd", "load", "play"),
            new Target("com.vungle.ads.RewardedAd", "load", "play"),
            new Target("com.vungle.ads.BannerAd", "load"),
            // Chartboost
            new Target("com.chartboost.sdk.Chartboost",
                    "startWithAppId", "cacheInterstitial", "showInterstitial",
                    "cacheRewardedVideo", "showRewardedVideo", "hasInterstitial",
                    "hasRewardedVideo"),
            // InMobi
            new Target("com.inmobi.sdk.InMobiSdk", "init"),
            new Target("com.inmobi.ads.InMobiInterstitial", "load", "show"),
            new Target("com.inmobi.ads.InMobiBanner", "load"),
            // Pangle / TikTok ads SDK
            new Target("com.bytedance.sdk.openadsdk.TTAdSdk", "init", "start"),
            new Target("com.bytedance.sdk.openadsdk.TTAdNative",
                    "loadInterstitialAd", "loadRewardVideoAd", "loadBannerAd",
                    "loadSplashAd", "loadFeedAd"),
            // AdColony, Tapjoy, StartApp, Mintegral
            new Target("com.adcolony.sdk.AdColony", "configure"),
            new Target("com.tapjoy.Tapjoy", "connect"),
            new Target("com.startapp.sdk.adsbase.StartAppSDK", "init"),
            new Target("com.startapp.sdk.adsbase.StartAppAd",
                    "loadAd", "showAd"),
            new Target("com.mbridge.msdk.MBridgeSDK", "init"),
            // Amazon Ads
            new Target("com.amazon.device.ads.AdRegistration", "setAppKey"),
            new Target("com.amazon.device.ads.AdLayout", "loadAd"),
    };

    private static final Target[] TRACKING_TARGETS = {
            new Target("com.google.firebase.analytics.FirebaseAnalytics",
                    "logEvent", "setUserProperty", "setUserId",
                    "setAnalyticsCollectionEnabled", "setSessionTimeoutDuration"),
            new Target("com.appsflyer.AppsFlyerLib",
                    "logEvent", "start", "setUserEmails", "setCustomerUserId"),
            new Target("com.adjust.sdk.Adjust",
                    "onCreate", "trackEvent", "trackAdRevenue"),
            new Target("com.amplitude.api.AmplitudeClient",
                    "logEvent", "logRevenue", "setUserId", "setUserProperties"),
            new Target("com.amplitude.android.Amplitude", "track"),
            new Target("com.mixpanel.android.mpmetrics.MixpanelAPI",
                    "track", "identify", "alias"),
            new Target("com.segment.analytics.Analytics",
                    "track", "screen", "identify", "group", "alias"),
            new Target("com.facebook.appevents.AppEventsLogger",
                    "logEvent", "logPurchase", "activateApp"),
            new Target("com.google.firebase.crashlytics.FirebaseCrashlytics",
                    "log", "recordException", "setUserId", "setCustomKey"),
    };

    private static final Target[] VIBRATION_TARGETS = {
            new Target("android.os.Vibrator", "vibrate"),
            new Target("android.os.VibratorManager", "vibrate"),
    };

    // Only the flow-starting calls are nopped. The info/task calls
    // (getAppUpdateInfo etc.) return objects, so the safe-return
    // filter in hookTargets skips them and the guest never gets a
    // null Task to dereference; an app that checks first simply
    // never gets to show the prompt. Listener registration is left
    // alone for the same reason.
    private static final Target[] UPDATE_PROMPT_TARGETS = {
            // Google Play in-app updates (interface + known impl name;
            // absent classes are skipped silently)
            new Target("com.google.android.play.core.appupdate.AppUpdateManager",
                    "startUpdateFlow", "startUpdateFlowForResult",
                    "completeUpdate"),
            new Target("com.google.android.play.core.appupdate.internal.AppUpdateManagerImpl",
                    "startUpdateFlow", "startUpdateFlowForResult",
                    "completeUpdate"),
            // AppUpdater (javiersantos)
            new Target("com.github.javiersantos.appupdater.AppUpdater",
                    "start"),
            new Target("com.github.javiersantos.appupdater.AppUpdaterUtils",
                    "start"),
            // Siren
            new Target("com.github.jknair.siren.Siren",
                    "checkVersion", "checkVersionByType"),
            // React Native CodePush (checkForUpdate returns a Promise
            // and is filtered out; sync() is the prompt entry point)
            new Target("com.microsoft.codepush.react.CodePush",
                    "sync", "checkForUpdate"),
    };

    // View.performHapticFeedback(int[, int]) returns boolean; nopping
    // it reports "no haptic performed", which callers already handle
    // (devices without a vibrator behave the same way).
    private static final Target[] HAPTIC_TARGETS = {
            new Target("android.view.View", "performHapticFeedback"),
    };

    private static String hookTargets(ModuleXposedInterface xposed,
                                      ClassLoader loader, Target[] targets) {
        if (xposed == null) return "FAILED: LSPlant unavailable";
        int hooked = 0;
        int classesFound = 0;
        for (Target target : targets) {
            Class<?> clazz;
            try {
                clazz = Class.forName(target.className, false, loader);
            } catch (Throwable missing) {
                continue; // Guest does not ship this SDK; normal.
            }
            classesFound++;
            Set<String> names = new HashSet<>(Arrays.asList(target.methods));
            for (Method method : clazz.getDeclaredMethods()) {
                if (!names.contains(method.getName())) continue;
                if (!isSafeReturn(method.getReturnType())) continue;
                try {
                    method.setAccessible(true);
                    final Method hookedMethod = method;
                    xposed.hook(method)
                            .setId("lainbox_universal_"
                                    + target.className + "#" + method.getName()
                                    + java.util.Arrays.toString(
                                            method.getParameterTypes()))
                            .intercept(chain -> {
                                // Collection toggles must be forced
                                // off, not merely nopped (nopping keeps
                                // the SDK default, which is on).
                                if (hookedMethod.getName()
                                        .equals("setAnalyticsCollectionEnabled")
                                        && chain.getArgs().size() > 0) {
                                    Object[] args = chain.getArgs().toArray();
                                    args[0] = Boolean.FALSE;
                                    return chain.proceed(args);
                                }
                                return RuntimePatchEngine
                                        .defaultValue(hookedMethod.getReturnType());
                            });
                    hooked++;
                } catch (Throwable failure) {
                    Log.w(TAG, "Universal hook failed: " + target.className
                            + "#" + method.getName(), failure);
                }
            }
        }
        return hooked + " hook(s) across " + classesFound
                + " SDK class(es) present in this app";
    }

    /** Nopping must never return a null object to the guest. */
    private static boolean isSafeReturn(Class<?> type) {
        return type == void.class || type.isPrimitive();
    }

    private static String installAllowScreenshots(
            ModuleXposedInterface xposed) throws Exception {
        if (xposed == null) return "FAILED: LSPlant unavailable";
        int hooked = 0;
        Method setFlags = Window.class.getDeclaredMethod(
                "setFlags", int.class, int.class);
        setFlags.setAccessible(true);
        xposed.hook(setFlags)
                .setId("lainbox_universal_screenshot_setFlags")
                .intercept(chain -> {
                    Object[] args = chain.getArgs().toArray();
                    args[0] = ((Integer) args[0])
                            & ~WindowManager.LayoutParams.FLAG_SECURE;
                    args[1] = ((Integer) args[1])
                            & ~WindowManager.LayoutParams.FLAG_SECURE;
                    return chain.proceed(args);
                });
        hooked++;
        Method addFlags = Window.class.getDeclaredMethod("addFlags", int.class);
        addFlags.setAccessible(true);
        xposed.hook(addFlags)
                .setId("lainbox_universal_screenshot_addFlags")
                .intercept(chain -> {
                    Object[] args = chain.getArgs().toArray();
                    args[0] = ((Integer) args[0])
                            & ~WindowManager.LayoutParams.FLAG_SECURE;
                    return chain.proceed(args);
                });
        hooked++;
        return hooked + " hook(s) (FLAG_SECURE stripped)";
    }

    private static String installKeepScreenOn(Application application) {
        application.registerActivityLifecycleCallbacks(
                new Application.ActivityLifecycleCallbacks() {
                    @Override
                    public void onActivityCreated(Activity activity, Bundle state) {
                        try {
                            activity.getWindow().addFlags(
                                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override
                    public void onActivityStarted(Activity activity) {
                    }

                    @Override
                    public void onActivityResumed(Activity activity) {
                        try {
                            activity.getWindow().addFlags(
                                    WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override
                    public void onActivityPaused(Activity activity) {
                    }

                    @Override
                    public void onActivityStopped(Activity activity) {
                    }

                    @Override
                    public void onActivitySaveInstanceState(Activity activity,
                                                            Bundle state) {
                    }

                    @Override
                    public void onActivityDestroyed(Activity activity) {
                    }
                });
        return "activity callback registered (FLAG_KEEP_SCREEN_ON)";
    }

    /** Ids of catalog patches, for persistence/UI iteration. */
    public static List<String> catalogIds() {
        List<String> ids = new ArrayList<>();
        for (Definition definition : CATALOG) ids.add(definition.id);
        return ids;
    }
}
