package top.niunaijun.blackbox.core.patch;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;

import io.github.libxposed.api.ModuleXposedInterface;

/**
 * Built-in "Patch" tool: a catalog of universal, per-app patches that
 * need no patch file. Each patch hooks well-known SDK entry points by
 * class + method name (all overloads) inside the guest process, the
 * same LSPlant mechanism as LainPatch rules. Classes the guest does
 * not ship are skipped silently, so one catalog works for every app;
 * the apply log reports how many hooks actually landed.
 *
 * Safety rules (learned from guest freeze/boot-loop reports):
 * - Only void/boolean/numeric-returning methods are nopped, so a hook
 *   can never hand the guest a null object it would dereference.
 * - SDK init/initialize/start/configure/connect methods are NEVER
 *   nopped: guests commonly gate their splash/startup on the init
 *   callback, so swallowing it hangs the app forever, and ad-view
 *   constructors may throw when their SDK was never initialized.
 *   Let SDKs initialize; block only load/show/log entry points.
 * - Remove Ads callback overloads (e.g. AdMob InterstitialAd.load
 *   with an InterstitialAdLoadCallback) are intercepted and failed
 *   through the guest's own callback, asynchronously on the main
 *   thread, exactly like a no-fill response: the app continues its
 *   flow and no ad ever loads. Simply skipping those overloads let
 *   real ads through; simply nopping them froze splash flows.
 *   Show calls likewise report dismissal/failure to the stored
 *   FullScreenContentCallback instead of displaying anything.
 *   Other patches still never touch callback overloads.
 * - Abstract/interface methods are never hooked (e.g. Vibrator's
 *   abstract vibrate, AppUpdateManager interface): LSPlant hooks on
 *   them are unreliable and can disturb dispatch for every impl.
 * - A method is hooked at most once per process (HOOKED_IDS), so the
 *   late-SDK retry only adds newly appeared classes instead of
 *   re-registering every hook while the guest is running.
 * - Every target installs in isolation; a failure is logged, never
 *   thrown into guest startup. RuntimePatchEngine additionally
 *   auto-disables universal patches after repeated launches that
 *   never finish Application.onCreate (crash/freeze loop guard).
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

    /** Result of one install attempt, for logging + retry decisions. */
    public static final class InstallResult {
        public final String summary;
        /** Target classes present in the guest / total in catalog. */
        public final int classesFound;
        public final int classesTotal;
        /** Hooks newly installed by this call (retries add only new). */
        public final int hooksInstalled;

        InstallResult(String summary, int classesFound, int classesTotal,
                      int hooksInstalled) {
            this.summary = summary;
            this.classesFound = classesFound;
            this.classesTotal = classesTotal;
            this.hooksInstalled = hooksInstalled;
        }
    }

    /** Hook ids already installed in this process; never re-register. */
    private static final Set<String> HOOKED_IDS =
            ConcurrentHashMap.newKeySet();

    /**
     * Install one universal patch. Never throws. Safe to call again
     * later (late-loaded SDK dexes): already-hooked methods are
     * skipped, only newly appeared classes get hooks.
     */
    public static InstallResult install(Definition definition,
                                        Application application,
                                        ModuleXposedInterface xposed) {
        try {
            if (definition == REMOVE_ADS) {
                return hookTargets(xposed, application.getClassLoader(),
                        AD_TARGETS, true);
            }
            if (definition == REMOVE_TRACKING) {
                return hookTargets(xposed, application.getClassLoader(),
                        TRACKING_TARGETS, false);
            }
            if (definition == ALLOW_SCREENSHOTS) {
                return installAllowScreenshots(xposed);
            }
            if (definition == BLOCK_VIBRATION) {
                return hookTargets(xposed, application.getClassLoader(),
                        VIBRATION_TARGETS, false);
            }
            if (definition == BLOCK_UPDATE_PROMPTS) {
                return hookTargets(xposed, application.getClassLoader(),
                        UPDATE_PROMPT_TARGETS, false);
            }
            if (definition == DISABLE_HAPTIC) {
                return hookTargets(xposed, application.getClassLoader(),
                        HAPTIC_TARGETS, false);
            }
            if (definition == KEEP_SCREEN_ON) {
                return installKeepScreenOn(application);
            }
            return new InstallResult("unknown universal patch", 0, 0, 0);
        } catch (Throwable t) {
            Log.w(TAG, "Universal patch " + definition.id + " failed", t);
            return new InstallResult("FAILED: "
                    + t.getClass().getSimpleName() + ": " + t.getMessage(),
                    0, 0, 0);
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
            // Google AdMob (load/show failed via guest callbacks;
            // listener setters only record the callback, then proceed)
            new Target("com.google.android.gms.ads.AdView",
                    "loadAd", "setAdListener"),
            new Target("com.google.android.gms.ads.BaseAdView",
                    "loadAd", "setAdListener"),
            new Target("com.google.android.gms.ads.AdLoader",
                    "loadAd", "loadAds"),
            new Target("com.google.android.gms.ads.interstitial.InterstitialAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.rewarded.RewardedAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.rewardedinterstitial.RewardedInterstitialAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.appopen.AppOpenAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.admanager.AdManagerInterstitialAd",
                    "load", "show", "setFullScreenContentCallback"),
            new Target("com.google.android.gms.ads.admanager.AdManagerAdView",
                    "loadAd", "setAdListener"),
            new Target("com.google.android.gms.ads.nativead.NativeAdView",
                    "setNativeAd"),
            // Unity Ads / Unity Mediation
            new Target("com.unity3d.ads.UnityAds", "load", "show", "isReady"),
            new Target("com.unity3d.mediation.InterstitialAd", "load", "show"),
            new Target("com.unity3d.mediation.RewardedAd", "load", "show"),
            new Target("com.unity3d.mediation.BannerAd", "load"),
            // AppLovin MAX
            new Target("com.applovin.mediation.ads.MaxInterstitialAd",
                    "loadAd", "showAd", "setListener"),
            new Target("com.applovin.mediation.ads.MaxRewardedAd",
                    "loadAd", "showAd", "setListener"),
            new Target("com.applovin.mediation.ads.MaxAdView",
                    "loadAd", "startAutoRefresh"),
            new Target("com.applovin.mediation.ads.MaxAppOpenAd",
                    "loadAd", "showAd"),
            // IronSource / LevelPlay
            new Target("com.ironsource.mediationsdk.IronSource",
                    "loadInterstitial", "showInterstitial",
                    "loadRewardedVideo", "showRewardedVideo",
                    "isInterstitialReady", "isRewardedVideoAvailable",
                    "loadBanner", "displayBanner"),
            // Meta Audience Network
            new Target("com.facebook.ads.AdView", "loadAd", "setAdListener"),
            new Target("com.facebook.ads.InterstitialAd",
                    "loadAd", "show", "setAdListener"),
            new Target("com.facebook.ads.RewardedVideoAd",
                    "loadAd", "show", "setAdListener"),
            new Target("com.facebook.ads.RewardedInterstitialAd",
                    "loadAd", "show"),
            // Vungle (old + new SDK)
            new Target("com.vungle.warren.Vungle", "loadAd", "playAd", "canPlayAd"),
            new Target("com.vungle.ads.InterstitialAd", "load", "play"),
            new Target("com.vungle.ads.RewardedAd", "load", "play"),
            new Target("com.vungle.ads.BannerAd", "load"),
            // Chartboost
            new Target("com.chartboost.sdk.Chartboost",
                    "cacheInterstitial", "showInterstitial",
                    "cacheRewardedVideo", "showRewardedVideo", "hasInterstitial",
                    "hasRewardedVideo"),
            // InMobi
            new Target("com.inmobi.ads.InMobiInterstitial", "load", "show"),
            new Target("com.inmobi.ads.InMobiBanner", "load"),
            // Pangle / TikTok ads SDK
            new Target("com.bytedance.sdk.openadsdk.TTAdNative",
                    "loadInterstitialAd", "loadRewardVideoAd", "loadBannerAd",
                    "loadSplashAd", "loadFeedAd"),
            // StartApp (AdColony/Tapjoy/Mintegral expose only init/
            // configure/connect entry points, which are never nopped;
            // their ad loads go through mediation load/show above)
            new Target("com.startapp.sdk.adsbase.StartAppAd",
                    "loadAd", "showAd"),
            // Amazon Ads
            new Target("com.amazon.device.ads.AdLayout", "loadAd"),
    };

    private static final Target[] TRACKING_TARGETS = {
            new Target("com.google.firebase.analytics.FirebaseAnalytics",
                    "logEvent", "setUserProperty", "setUserId",
                    "setAnalyticsCollectionEnabled", "setSessionTimeoutDuration"),
            new Target("com.appsflyer.AppsFlyerLib",
                    "logEvent", "setUserEmails", "setCustomerUserId"),
            new Target("com.adjust.sdk.Adjust", "trackEvent", "trackAdRevenue"),
            new Target("com.amplitude.api.AmplitudeClient",
                    "logEvent", "logRevenue", "setUserId", "setUserProperties"),
            new Target("com.amplitude.android.Amplitude", "track"),
            new Target("com.mixpanel.android.mpmetrics.MixpanelAPI",
                    "track", "identify", "alias"),
            new Target("com.segment.analytics.Analytics",
                    "track", "screen", "identify", "group", "alias"),
            new Target("com.facebook.appevents.AppEventsLogger",
                    "logEvent", "logPurchase"),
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

    /** Method names that must never be nopped (see class doc). */
    private static final Set<String> NEVER_NOP = new HashSet<>(Arrays.asList(
            "init", "initialize", "initializeSdk", "start", "configure",
            "connect", "onCreate", "activateApp", "setAppKey",
            "startWithAppId"));

    private static InstallResult hookTargets(ModuleXposedInterface xposed,
                                             ClassLoader loader,
                                             Target[] targets,
                                             boolean failCallbacks) {
        if (xposed == null) {
            return new InstallResult("FAILED: LSPlant unavailable",
                    0, targets.length, 0);
        }
        int hooked = 0;
        int callbackHooks = 0;
        int classesFound = 0;
        List<String> hookedClasses = new ArrayList<>();
        for (Target target : targets) {
            Class<?> clazz;
            try {
                clazz = Class.forName(target.className, false, loader);
            } catch (Throwable missing) {
                continue; // Guest does not ship this SDK; normal.
            }
            classesFound++;
            Set<String> names = new HashSet<>(Arrays.asList(target.methods));
            Method[] methods;
            try {
                methods = clazz.getDeclaredMethods();
            } catch (Throwable t) {
                // Signature types missing from this guest (partial SDK):
                // skip this class, never fail the whole patch/startup.
                Log.w(TAG, "Universal patch: cannot inspect "
                        + target.className, t);
                continue;
            }
            int hookedHere = 0;
            for (Method method : methods) {
                if (!names.contains(method.getName())) continue;
                if (NEVER_NOP.contains(method.getName())) continue;
                if (Modifier.isAbstract(method.getModifiers())) continue;
                if (!isSafeReturn(method.getReturnType())) continue;
                boolean callback = hasCallbackParam(method);
                // Only Remove Ads may touch callback overloads, and
                // only by failing them through the guest callback.
                if (callback && !failCallbacks) continue;
                String hookId = "lainbox_universal_"
                        + target.className + "#" + method.getName()
                        + Arrays.toString(method.getParameterTypes());
                if (!HOOKED_IDS.add(hookId)) continue; // already hooked
                try {
                    method.setAccessible(true);
                    final Method hookedMethod = method;
                    final String targetClass = target.className;
                    final boolean callbackHook = callback;
                    xposed.hook(method)
                            .setId(hookId)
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
                                if (failCallbacks) {
                                    Object handled = interceptAdCall(
                                            targetClass, hookedMethod,
                                            chain.getThisObject(),
                                            chain.getArgs());
                                    if (handled != NOT_HANDLED) {
                                        return handled;
                                    }
                                    // Listener setter: recorded above,
                                    // let the real setter run.
                                    return chain.proceed();
                                }
                                return RuntimePatchEngine
                                        .defaultValue(hookedMethod.getReturnType());
                            });
                    hooked++;
                    if (callbackHook) callbackHooks++;
                    hookedHere++;
                } catch (Throwable failure) {
                    HOOKED_IDS.remove(hookId);
                    Log.w(TAG, "Universal hook failed: " + target.className
                            + "#" + method.getName(), failure);
                }
            }
            if (hookedHere > 0) {
                String simple = target.className.substring(
                        target.className.lastIndexOf('.') + 1);
                hookedClasses.add(simple + " x" + hookedHere);
                Log.i(TAG, "Universal hooks: " + target.className
                        + " (" + hookedHere + " method(s))");
            }
        }
        String summary = hooked + " new hook(s)"
                + (callbackHooks > 0
                        ? " (" + callbackHooks + " callback-fail)" : "")
                + ", " + classesFound + "/"
                + targets.length + " SDK class(es) present"
                + (hookedClasses.isEmpty() ? ""
                        : " [" + String.join(", ", hookedClasses) + "]");
        return new InstallResult(summary, classesFound, targets.length,
                hooked);
    }

    // ---- Remove Ads callback failure --------------------------------
    // Ad loads are failed through the guest's own callback (like a
    // no-fill response) instead of being skipped (ads showed) or
    // nopped silently (splash flows waiting on the callback froze).

    private static final Object NOT_HANDLED = new Object();
    private static final String BLOCKED_MSG =
            "Ad blocked by LainBox Remove Ads";

    /** Listener/callback recorded per ad instance by its setter. */
    private static final java.util.Map<Object, Object> AD_CALLBACKS =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static volatile Handler mainHandler;

    private static Handler mainHandler() {
        Handler handler = mainHandler;
        if (handler == null) {
            handler = new Handler(Looper.getMainLooper());
            mainHandler = handler;
        }
        return handler;
    }

    /**
     * Handle one intercepted ad-SDK call. Returns the value to hand
     * back to the guest, or NOT_HANDLED for listener setters (the
     * real setter should still run after recording the callback).
     */
    private static Object interceptAdCall(String className, Method method,
                                          Object thisObject,
                                          List<Object> args) {
        String name = method.getName();
        try {
            if (isListenerSetter(name)) {
                Object callback = findCallbackArg(method, args);
                if (thisObject != null && callback != null) {
                    AD_CALLBACKS.put(thisObject, callback);
                }
                return NOT_HANDLED;
            }
            boolean show = name.contains("show") || name.contains("Show")
                    || name.contains("play") || name.contains("Play")
                    || name.contains("display") || name.contains("Display");
            // Banner/native views: hide so no empty ad slot remains.
            if (thisObject instanceof View) {
                final View view = (View) thisObject;
                mainHandler().post(() -> {
                    try {
                        view.setVisibility(View.GONE);
                    } catch (Throwable ignored) {
                    }
                });
            }
            Object callback = findCallbackArg(method, args);
            // e.g. RewardedAd.show(activity, earnedRewardListener):
            // that listener has no failure method, so fall through
            // to the stored FullScreenContentCallback dismissal.
            if ((callback == null || !hasFailureMethod(callback, show))
                    && thisObject != null) {
                Object stored = AD_CALLBACKS.get(thisObject);
                if (stored != null) callback = stored;
            }
            if (callback != null) {
                scheduleFailure(callback, show, args);
            }
            // No callback to fail: plain nop is safe (nothing waits).
            return RuntimePatchEngine.defaultValue(method.getReturnType());
        } catch (Throwable t) {
            Log.w(TAG, "Remove Ads intercept " + className + "#" + name, t);
            return RuntimePatchEngine.defaultValue(method.getReturnType());
        }
    }

    private static boolean isListenerSetter(String name) {
        return name.startsWith("set")
                && (name.contains("Listener") || name.contains("Callback"));
    }

    /** The listener/callback argument of a call, or null. */
    private static Object findCallbackArg(Method method, List<Object> args) {
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length && i < args.size(); i++) {
            Object arg = args.get(i);
            if (arg == null) continue;
            String paramName = params[i].getName();
            if (paramName.contains("Listener")
                    || paramName.contains("Callback")
                    || (params[i].isInterface()
                            && !paramName.startsWith("java.")
                            && !paramName.startsWith("android."))) {
                return arg;
            }
        }
        return null;
    }

    private static final String[] LOAD_FAILURE_METHODS = {
            "onAdFailedToLoad", "onUnityAdsFailedToLoad",
            "onAdLoadFailed", "onLoadFailed", "onFailedToLoad",
            "onAdFailed", "onError", "onFailure", "onFailed"};
    private static final String[] SHOW_FAILURE_METHODS = {
            // Dismissal first: it is the signal every guest flow
            // continues on; failed-to-show is only logged by some.
            "onAdDismissedFullScreenContent", "onUnityAdsShowFailure",
            "onAdFailedToShowFullScreenContent", "onAdShowFailed",
            "onShowFailed", "onAdDismissed", "onDismissed",
            "onError", "onFailure", "onFailed"};

    /**
     * Invoke the guest callback's failure method on the main thread,
     * asynchronously: ad SDKs deliver callbacks on main, and posting
     * (instead of calling inline) avoids re-entering guest code
     * before its load/show call has even returned.
     */
    private static void scheduleFailure(final Object callback,
                                        final boolean show,
                                        final List<Object> originalArgs) {
        final List<Object> snapshot = new ArrayList<>(originalArgs);
        mainHandler().post(() -> {
            try {
                if (!invokeFailure(callback, show, snapshot)) {
                    Log.w(TAG, "Remove Ads: no failure method on "
                            + callback.getClass().getName());
                }
            } catch (Throwable t) {
                Log.w(TAG, "Remove Ads failure callback", t);
            }
        });
    }


    private static boolean hasFailureMethod(Object callback, boolean show) {
        String[] wanted = show ? SHOW_FAILURE_METHODS : LOAD_FAILURE_METHODS;
        for (Class<?> c = callback.getClass(); c != null;
             c = c.getSuperclass()) {
            Method[] methods;
            try {
                methods = c.getDeclaredMethods();
            } catch (Throwable ignored) {
                continue;
            }
            for (Method method : methods) {
                for (String name : wanted) {
                    if (method.getName().equals(name)
                            && !Modifier.isAbstract(method.getModifiers())) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean invokeFailure(Object callback, boolean show,
                                         List<Object> originalArgs) {
        String[] wanted = show ? SHOW_FAILURE_METHODS : LOAD_FAILURE_METHODS;
        List<Method> candidates = new ArrayList<>();
        for (Class<?> c = callback.getClass(); c != null;
             c = c.getSuperclass()) {
            try {
                Collections.addAll(candidates, c.getDeclaredMethods());
            } catch (Throwable ignored) {
            }
        }
        try {
            Collections.addAll(candidates,
                    callback.getClass().getMethods());
        } catch (Throwable ignored) {
        }
        for (String name : wanted) {
            for (Method candidate : candidates) {
                if (!candidate.getName().equals(name)) continue;
                if (Modifier.isAbstract(candidate.getModifiers())) continue;
                if (Modifier.isStatic(candidate.getModifiers())) continue;
                try {
                    Object[] callArgs = buildCallbackArgs(
                            candidate.getParameterTypes(), originalArgs);
                    candidate.setAccessible(true);
                    candidate.invoke(callback, callArgs);
                    return true;
                } catch (Throwable t) {
                    Log.w(TAG, "Remove Ads callback " + name + " failed", t);
                    // Try the next overload/name rather than giving up:
                    // a delivered failure is what unblocks the guest.
                }
            }
        }
        return false;
    }

    private static Object[] buildCallbackArgs(Class<?>[] params,
                                              List<Object> originalArgs) {
        Object[] out = new Object[params.length];
        boolean usedOriginalString = false;
        for (int i = 0; i < params.length; i++) {
            Class<?> param = params[i];
            if (param == String.class && !usedOriginalString) {
                // e.g. Unity placementId: echo the guest's own id.
                for (Object original : originalArgs) {
                    if (original instanceof String) {
                        out[i] = original;
                        usedOriginalString = true;
                        break;
                    }
                }
                if (out[i] != null) continue;
            }
            out[i] = fillArg(param);
        }
        return out;
    }

    /** A plausible value for one callback parameter. */
    private static Object fillArg(Class<?> param) {
        if (param == String.class) return BLOCKED_MSG;
        if (param == int.class || param == Integer.class) return 3;
        if (param == long.class || param == Long.class) return 0L;
        if (param == boolean.class || param == Boolean.class) {
            return Boolean.FALSE;
        }
        if (param == float.class || param == Float.class) return 0f;
        if (param == double.class || param == Double.class) return 0d;
        if (param.isEnum()) {
            Object[] constants = param.getEnumConstants();
            if (constants == null || constants.length == 0) return null;
            for (Object constant : constants) {
                String name = ((Enum<?>) constant).name();
                if (name.contains("UNKNOWN") || name.contains("INTERNAL")
                        || name.contains("NO_FILL")
                        || name.contains("ERROR")) {
                    return constant;
                }
            }
            return constants[0];
        }
        if (param.getName().contains("AdError")
                || param.getName().endsWith("LoadAdError")) {
            return makeAdError(param);
        }
        return null;
    }

    /**
     * Construct an SDK error object (AdMob LoadAdError/AdError and
     * lookalikes) reflectively: widest constructor, code 3 (no-fill),
     * blocked message, null cause/response info. Guests routinely
     * dereference the error, so null is only a last resort.
     */
    private static Object makeAdError(Class<?> type) {
        if (type.isInterface()
                || Modifier.isAbstract(type.getModifiers())) {
            return null;
        }
        Constructor<?>[] constructors;
        try {
            constructors = type.getDeclaredConstructors();
        } catch (Throwable t) {
            return null;
        }
        // Widest constructor first (newer SDKs add cause/responseInfo).
        java.util.Arrays.sort(constructors, (a, b) ->
                Integer.compare(b.getParameterCount(),
                        a.getParameterCount()));
        for (Constructor<?> constructor : constructors) {
            try {
                Class<?>[] params = constructor.getParameterTypes();
                Object[] args = new Object[params.length];
                boolean firstString = true;
                for (int i = 0; i < params.length; i++) {
                    if (params[i] == String.class) {
                        args[i] = firstString ? BLOCKED_MSG
                                : "com.google.android.gms.ads";
                        firstString = false;
                    } else {
                        args[i] = fillArg(params[i]);
                    }
                }
                constructor.setAccessible(true);
                return constructor.newInstance(args);
            } catch (Throwable ignored) {
                // Try the next constructor shape.
            }
        }
        return null;
    }

    /**
     * True if any parameter looks like a listener/callback. Nopping
     * such an overload swallows the callback the guest may be waiting
     * on (init/load completion), which freezes startup/splash flows;
     * Remove Ads instead fails it via interceptAdCall.
     * Interface parameters are treated as callbacks: universal targets
     * have no legitimate interface-typed non-callback parameters.
     */
    private static boolean hasCallbackParam(Method method) {
        for (Class<?> param : method.getParameterTypes()) {
            String name = param.getName();
            if (name.contains("Listener") || name.contains("Callback")) {
                return true;
            }
            // SDK-defined interfaces are callbacks in practice; platform
            // interfaces (java.util.Map in AppsFlyer.logEvent, etc.) are
            // plain data parameters and must not block the hook.
            if (param.isInterface()
                    && !name.startsWith("java.")
                    && !name.startsWith("android.")) {
                return true;
            }
        }
        return false;
    }

    /** Nopping must never return a null object to the guest. */
    private static boolean isSafeReturn(Class<?> type) {
        return type == void.class || type.isPrimitive();
    }

    /** Reentrancy guard for the Window flag hooks (hot framework path). */
    private static final ThreadLocal<Boolean> IN_FLAG_HOOK =
            new ThreadLocal<>();

    private static InstallResult installAllowScreenshots(
            ModuleXposedInterface xposed) throws Exception {
        if (xposed == null) {
            return new InstallResult("FAILED: LSPlant unavailable", 0, 1, 0);
        }
        int hooked = 0;
        Method setFlags = Window.class.getDeclaredMethod(
                "setFlags", int.class, int.class);
        if (HOOKED_IDS.add("lainbox_universal_screenshot_setFlags")) {
            setFlags.setAccessible(true);
            xposed.hook(setFlags)
                    .setId("lainbox_universal_screenshot_setFlags")
                    .intercept(chain -> {
                        try {
                            if (Boolean.TRUE.equals(IN_FLAG_HOOK.get())) {
                                return chain.proceed();
                            }
                            List<Object> args = chain.getArgs();
                            if (args.size() < 2
                                    || !(args.get(0) instanceof Integer)
                                    || !(args.get(1) instanceof Integer)) {
                                return chain.proceed();
                            }
                            int flags = (Integer) args.get(0);
                            int mask = (Integer) args.get(1);
                            int secure = WindowManager.LayoutParams
                                    .FLAG_SECURE;
                            if ((flags & secure) == 0
                                    && (mask & secure) == 0) {
                                return chain.proceed(); // untouched hot path
                            }
                            IN_FLAG_HOOK.set(Boolean.TRUE);
                            try {
                                return chain.proceed(new Object[]{
                                        flags & ~secure, mask & ~secure});
                            } finally {
                                IN_FLAG_HOOK.remove();
                            }
                        } catch (Throwable t) {
                            // Never break window creation for a screenshot
                            // convenience patch. Note: if proceed() itself
                            // threw, the backend rethrows it; only our own
                            // arg handling is guarded here by construction.
                            Log.w(TAG, "AllowScreenshots setFlags hook", t);
                            throw t;
                        }
                    });
            hooked++;
        }
        Method addFlags = Window.class.getDeclaredMethod("addFlags", int.class);
        if (HOOKED_IDS.add("lainbox_universal_screenshot_addFlags")) {
            addFlags.setAccessible(true);
            xposed.hook(addFlags)
                    .setId("lainbox_universal_screenshot_addFlags")
                    .intercept(chain -> {
                        if (Boolean.TRUE.equals(IN_FLAG_HOOK.get())) {
                            return chain.proceed();
                        }
                        List<Object> args = chain.getArgs();
                        if (args.size() < 1
                                || !(args.get(0) instanceof Integer)) {
                            return chain.proceed();
                        }
                        int flags = (Integer) args.get(0);
                        int secure = WindowManager.LayoutParams.FLAG_SECURE;
                        if ((flags & secure) == 0) {
                            return chain.proceed();
                        }
                        IN_FLAG_HOOK.set(Boolean.TRUE);
                        try {
                            return chain.proceed(
                                    new Object[]{flags & ~secure});
                        } finally {
                            IN_FLAG_HOOK.remove();
                        }
                    });
            hooked++;
        }
        return new InstallResult(hooked
                + " new hook(s) (FLAG_SECURE stripped)", 1, 1, hooked);
    }

    private static final java.util.concurrent.atomic.AtomicBoolean
            KEEP_SCREEN_ON_REGISTERED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

    private static InstallResult installKeepScreenOn(
            Application application) {
        if (!KEEP_SCREEN_ON_REGISTERED.compareAndSet(false, true)) {
            return new InstallResult(
                    "activity callback already registered", 1, 1, 0);
        }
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
        return new InstallResult(
                "activity callback registered (FLAG_KEEP_SCREEN_ON)",
                1, 1, 1);
    }

    /** Ids of catalog patches, for persistence/UI iteration. */
    public static List<String> catalogIds() {
        List<String> ids = new ArrayList<>();
        for (Definition definition : CATALOG) ids.add(definition.id);
        return ids;
    }
}
