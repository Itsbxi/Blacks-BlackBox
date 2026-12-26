package top.niunaijun.blackbox.core.toki;

import android.app.Activity;
import android.app.Application;
import android.content.pm.ApplicationInfo;
import android.media.MediaPlayer;
import android.media.PlaybackParams;
import android.os.Bundle;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;

import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import dalvik.system.DexFile;
import io.github.libxposed.api.ModuleXposedInterface;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.core.xposed.ModuleManager;

/**
 * Built-in Toki hook framework. Runs inside the TikTok guest process
 * from BlackBox's own code (no external module), reusing the
 * LSPlant-backed ModuleXposedInterface infrastructure.
 *
 * Phase 1 implements playback speed (MediaPlayer), layout cleanup
 * (view-hierarchy resource-name matching) and a dex method-discovery
 * scan whose candidate log drives phase 2 targeting. Every feature
 * installs in isolation: a failure is logged and reported, never
 * breaking TikTok or other features.
 */
public final class TokiHooks {
    private static final String TAG = "TokiBuiltIn";
    private static final String MODULE_ID = "blackbox.toki.builtin";
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final List<String> REPORT =
            Collections.synchronizedList(new ArrayList<>());
    private static volatile int reportUserId = -1;

    private TokiHooks() {
    }

    public static void installIfEnabled(Application application, String packageName, int userId) {
        try {
            if (application == null || !TokiSettings.isTikTokPackage(packageName)) return;
            if (!TokiSettings.isMasterEnabled(userId)) {
                // Not silent: a fresh install (new signing key forces
                // uninstall) wipes Toki settings, and "Toki stopped
                // working" then looks like a code regression. Leave a
                // visible trace naming the actual cause.
                Log.w(TAG, "Toki master toggle is OFF for user " + userId
                        + " - no features installed. If LainBox was "
                        + "reinstalled, Toki settings were reset; "
                        + "re-enable Toki master + features.");
                try {
                    ModuleManager.appendLog("Toki: master toggle OFF for user "
                            + userId + " (settings reset by reinstall? "
                            + "re-enable in Toki screen)");
                } catch (Throwable ignored) {
                }
                return;
            }
            if (!INSTALLED.compareAndSet(false, true)) return;
            reportUserId = userId;
            REPORT.clear();

            String lsPlantError = NativeCore.ensureLsPlantInitialized();
            boolean lsPlantOk = lsPlantError == null || lsPlantError.startsWith("ok");
            String lsPlantLine = "LSPlant init: " + (lsPlantOk
                    ? "ok" + (lsPlantError != null && lsPlantError.length() > 2
                            ? " " + lsPlantError.substring(2).trim() : "")
                    : "FAILED: " + lsPlantError);
            log(lsPlantLine);

            ModuleXposedInterface xposed =
                    new ModuleXposedInterface(MODULE_ID, application, userId, packageName);
            boolean anyRegion = false;
            for (TokiSettings.Feature feature : TokiSettings.FEATURES) {
                if (feature.id.startsWith("region_")
                        && TokiSettings.isFeatureEnabled(userId, feature)) {
                    anyRegion = true;
                    break;
                }
            }
            if (anyRegion) {
                log("Toki region: " + TokiRegion.resolve(userId).describe()
                        + " (built-in, takes precedence over Device Spoofing)");
            }
            // Phase-2 host symbols: cached scan applies immediately;
            // first launch scans in background and installs symbol
            // hooks when done (feed network/adapter hooks do not wait).
            TokiDexScan.Resolved resolved = null;
            boolean needsScan = needsHostScan(userId);
            if (needsScan && lsPlantOk) {
                try {
                    String identity = TokiDexScan.identity(
                            TokiDexScan.codeFiles(application));
                    resolved = TokiDexScan.loadCache(userId, identity);
                    if (resolved != null) {
                        log("Toki scan: cache hit " + resolved.describe());
                        if (!resolved.errors.isEmpty()) {
                            // Partial result (some symbols unresolved on
                            // this TikTok build): rescan in background
                            // with relaxed discovery instead of replaying
                            // the same failure every launch.
                            log("Toki scan: cached result partial, rescanning "
                                    + "in background for unresolved symbols");
                            startBackgroundScan(application, packageName, userId, xposed);
                        }
                    } else {
                        log("Toki scan: no cache for this TikTok build, "
                                + "scanning in background");
                        startBackgroundScan(application, packageName, userId, xposed);
                    }
                } catch (Throwable failure) {
                    log("Toki scan: cache check failed "
                            + failure.getClass().getSimpleName());
                }
            }
            final TokiDexScan.Resolved resolvedSymbols = resolved;
            int installed = 0;
            boolean feedFilterInstalled = false;
            boolean layoutModeInstalled = false;
            for (TokiSettings.Feature feature : TokiSettings.FEATURES) {
                if (!TokiSettings.isFeatureEnabled(userId, feature)) continue;
                if (feature.phase > 2) {
                    log("Toki feature " + feature.id + ": not implemented yet (phase "
                            + feature.phase + ")");
                    continue;
                }
                // Feed-filter toggles share one installer.
                if (feature.id.startsWith("feed_")) {
                    if (feedFilterInstalled) continue;
                    feedFilterInstalled = true;
                    if (!lsPlantOk) {
                        log("Toki feature feed_filter: failed LSPlant unavailable");
                        continue;
                    }
                    try {
                        TokiFeedFilter filter = TokiFeedFilter.install(
                                application, userId, xposed, TokiHooks::logAndSave,
                                resolvedSymbols);
                        activeFeedFilter = filter;
                        installed++;
                        log("Toki feature feed_filter: installed (admission points; "
                                + "filtered counts logged per batch)");
                    } catch (Throwable failure) {
                        log("Toki feature feed_filter: failed "
                                + failure.getClass().getSimpleName() + ": "
                                + failure.getMessage());
                    }
                    continue;
                }
                if (feature.id.equals("layout_hide_top_tabs")
                        || feature.id.equals("layout_hide_bottom_nav")
                        || feature.id.equals("layout_clean_mode")
                        || feature.id.equals("layout_opacity")) {
                    if (layoutModeInstalled) continue;
                    layoutModeInstalled = true;
                    try {
                        String result = TokiPhase2.installLayoutMode(application, userId,
                                featureEnabled(userId, "layout_hide_top_tabs"),
                                featureEnabled(userId, "layout_hide_bottom_nav"),
                                featureEnabled(userId, "layout_clean_mode"),
                                featureEnabled(userId, "layout_opacity"),
                                TokiHooks::logAndSave);
                        installed++;
                        log("Toki feature layout_modes: installed (" + result + ")");
                    } catch (Throwable failure) {
                        log("Toki feature layout_modes: failed "
                                + failure.getClass().getSimpleName() + ": "
                                + failure.getMessage());
                    }
                    continue;
                }
                try {
                    String result = installFeature(
                            feature, application, packageName, userId, xposed, lsPlantOk,
                            resolvedSymbols);
                    installed++;
                    log("Toki feature " + feature.id + ": installed (" + result + ")");
                } catch (Throwable failure) {
                    log("Toki feature " + feature.id + ": failed "
                            + failure.getClass().getSimpleName() + ": "
                            + failure.getMessage());
                }
            }
            log("Toki built-in: " + installed + " feature(s) installed in " + packageName);
            saveReport();
        } catch (Throwable failure) {
            // Built-in features must never break guest startup.
            Log.w(TAG, "Toki built-in install failed", failure);
            try {
                ModuleManager.appendLog("Toki built-in: install failed "
                        + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            } catch (Throwable ignored) {
            }
        }
    }

    private static volatile TokiFeedFilter activeFeedFilter;
    private static final Set<String> SYMBOL_FEATURES_INSTALLED =
            Collections.synchronizedSet(new LinkedHashSet<>());

    private static boolean featureEnabled(int userId, String featureId) {
        for (TokiSettings.Feature feature : TokiSettings.FEATURES) {
            if (feature.id.equals(featureId)) {
                return TokiSettings.isFeatureEnabled(userId, feature);
            }
        }
        return false;
    }

    private static boolean needsHostScan(int userId) {
        String[] ids = {
                "feed_hide_ads", "feed_hide_live", "feed_hide_photo", "feed_hide_ai",
                "feed_hide_cards", "feed_hide_offline", "feed_filter_ranges",
                "feed_filter_keywords", "playback_background", "playback_auto_scroll",
                "author_region", "comment_translate", "playback_speed",
                "media_download_no_watermark", "media_save_any",
                "playback_music_unlock", "layout_hide_top_tabs",
                "layout_hide_bottom_nav", "layout_clean_mode", "discovery_scan"
        };
        for (String id : ids) if (featureEnabled(userId, id)) return true;
        return false;
    }

    private static void startBackgroundScan(Application application, String packageName,
                                            int userId, ModuleXposedInterface xposed) {
        Thread thread = new Thread(() -> {
            try {
                TokiDexScan.Resolved resolved =
                        TokiDexScan.scan(application, TokiHooks::logAndSave);
                TokiDexScan.saveCache(userId, resolved);
                log("Toki scan: complete, cached for next launch; "
                        + "installing symbol hooks now");
                saveReport();
                // Dynamic install for this session.
                TokiFeedFilter filter = activeFeedFilter;
                if (filter != null) {
                    List<String> points = filter.hookResolvedSymbols(resolved);
                    log("Toki feed_filter: symbol admission points added " + points);
                } else if (featureEnabled(userId, "feed_hide_ads")
                        || featureEnabled(userId, "feed_hide_live")
                        || featureEnabled(userId, "feed_hide_photo")
                        || featureEnabled(userId, "feed_hide_ai")
                        || featureEnabled(userId, "feed_hide_cards")
                        || featureEnabled(userId, "feed_hide_offline")
                        || featureEnabled(userId, "feed_filter_ranges")
                        || featureEnabled(userId, "feed_filter_keywords")) {
                    // Feed filter could not install before the scan
                    // (e.g. Aweme renamed): install now with discovered
                    // classes instead of waiting for next launch.
                    try {
                        TokiFeedFilter late = TokiFeedFilter.install(
                                application, userId, xposed,
                                TokiHooks::logAndSave, resolved);
                        activeFeedFilter = late;
                        log("Toki feature feed_filter: installed after scan");
                    } catch (Throwable failure) {
                        log("Toki feature feed_filter: post-scan install failed "
                                + failure.getClass().getSimpleName() + ": "
                                + failure.getMessage());
                    }
                }
                installSymbolFeatures(application, userId, xposed, resolved);
                saveReport();
            } catch (Throwable failure) {
                log("Toki scan: failed " + failure.getClass().getSimpleName()
                        + ": " + failure.getMessage());
                saveReport();
            }
        }, "toki-host-scan");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    /** Symbol-dependent features, installed after scan or from cache. */
    private static void installSymbolFeatures(Application application, int userId,
                                              ModuleXposedInterface xposed,
                                              TokiDexScan.Resolved resolved) {
        if (featureEnabled(userId, "playback_auto_scroll")
                && SYMBOL_FEATURES_INSTALLED.add("playback_auto_scroll")) {
            try {
                String result = TokiPhase2.installAutoScroll(
                        application, xposed, resolved, TokiHooks::logAndSave);
                log("Toki feature playback_auto_scroll: installed (" + result + ")");
            } catch (Throwable failure) {
                SYMBOL_FEATURES_INSTALLED.remove("playback_auto_scroll");
                log("Toki feature playback_auto_scroll: failed "
                        + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            }
        }
        if (featureEnabled(userId, "playback_background")
                && SYMBOL_FEATURES_INSTALLED.add("playback_background")) {
            try {
                String result = TokiPhase2.installBackgroundAudio(
                        application, xposed, resolved, TokiHooks::logAndSave);
                log("Toki feature playback_background: installed (" + result + ")");
            } catch (Throwable failure) {
                SYMBOL_FEATURES_INSTALLED.remove("playback_background");
                log("Toki feature playback_background: failed "
                        + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            }
        }
        if (featureEnabled(userId, "author_region")
                && SYMBOL_FEATURES_INSTALLED.add("author_region")) {
            try {
                String result = TokiPhase2.installAuthorRegion(
                        application, xposed, resolved, TokiHooks::logAndSave);
                log("Toki feature author_region: installed (" + result + ")");
            } catch (Throwable failure) {
                SYMBOL_FEATURES_INSTALLED.remove("author_region");
                log("Toki feature author_region: failed "
                        + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            }
        }
        if (featureEnabled(userId, "comment_translate")
                && SYMBOL_FEATURES_INSTALLED.add("comment_translate")) {
            try {
                String result = TokiPhase2.installCommentTranslate(
                        application, xposed, resolved, TokiHooks::logAndSave);
                log("Toki feature comment_translate: installed (" + result + ")");
            } catch (Throwable failure) {
                SYMBOL_FEATURES_INSTALLED.remove("comment_translate");
                log("Toki feature comment_translate: failed "
                        + failure.getClass().getSimpleName() + ": " + failure.getMessage());
            }
        }
    }

    private static String installFeature(TokiSettings.Feature feature,
                                         Application application,
                                         String packageName,
                                         int userId,
                                         ModuleXposedInterface xposed,
                                         boolean lsPlantOk,
                                         TokiDexScan.Resolved resolved) throws Exception {
        boolean symbolFeature = feature.id.equals("playback_auto_scroll")
                || feature.id.equals("playback_background")
                || feature.id.equals("author_region")
                || feature.id.equals("comment_translate");
        if (symbolFeature && !SYMBOL_FEATURES_INSTALLED.add(feature.id)) {
            return "already installed";
        }
        try {
        switch (feature.id) {
            case "playback_speed":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return installPlaybackSpeed(application, userId, xposed, resolved);
            case "layout_clean":
                return installLayoutClean(application);
            case "media_download_no_watermark":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return installDownloadNoWatermark(application, xposed, resolved);
            case "playback_music_unlock":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return installMusicUnlock(application, xposed, resolved);
            case "region_sim":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return TokiRegion.installSim(xposed, TokiRegion.resolve(userId),
                        TokiHooks::logAndSave);
            case "region_language":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return TokiRegion.installLanguage(xposed, TokiRegion.resolve(userId),
                        TokiHooks::logAndSave);
            case "region_timezone": {
                TokiRegion.Config config = TokiRegion.resolve(userId);
                if (!lsPlantOk) {
                    // setDefault half still applies without hooks.
                    TokiRegion.applyTimeZoneDefault(config);
                    return "setDefault only (LSPlant unavailable) -> " + config.timeZoneId;
                }
                return TokiRegion.installTimeZone(xposed, config, TokiHooks::logAndSave);
            }
            case "region_gps":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return TokiRegion.installGps(xposed, TokiRegion.resolve(userId),
                        TokiHooks::logAndSave);
            case "playback_auto_scroll":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return TokiPhase2.installAutoScroll(
                        application, xposed, resolved, TokiHooks::logAndSave);
            case "playback_background":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return TokiPhase2.installBackgroundAudio(
                        application, xposed, resolved, TokiHooks::logAndSave);
            case "author_region":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return TokiPhase2.installAuthorRegion(
                        application, xposed, resolved, TokiHooks::logAndSave);
            case "comment_translate":
                if (!lsPlantOk) throw new IllegalStateException("LSPlant unavailable");
                return TokiPhase2.installCommentTranslate(
                        application, xposed, resolved, TokiHooks::logAndSave);
            case "media_save_any":
                return "covered by media_download_no_watermark ACL unlock";
            case "playback_skip_sponsored":
                return "covered by feed_hide_ads filtering";
            case "feed_hide_shop":
                return "covered by layout_clean + feed ad/card filtering";
            case "discovery_scan":
                return installDiscoveryScan(application, packageName);
            default:
                throw new IllegalStateException("No installer for " + feature.id);
        }
        } catch (Exception failure) {
            if (symbolFeature) SYMBOL_FEATURES_INSTALLED.remove(feature.id);
            throw failure;
        }
    }

    // ---- Playback speed -------------------------------------------------
    // TikTok primarily uses its own player, but any MediaPlayer-based
    // playback (previews, some surfaces) goes through setPlaybackParams.
    // The log line on first application proves whether it reaches the
    // main feed player on this TikTok version.

    private static String installPlaybackSpeed(Application application, int userId,
                                               ModuleXposedInterface xposed,
                                               TokiDexScan.Resolved resolved) throws Exception {
        final float speed = TokiSettings.getPlaybackSpeed(userId);
        // TikTok's own player: PlayerController keeps a stable class
        // name; its speed setter name is obfuscated, so discover
        // float-arg methods whose name mentions speed and force the
        // argument. Candidates are logged either way.
        int controllerHooks = 0;
        try {
            Class<?> controller = Class.forName(
                    resolved != null ? resolved.symbolOr("MODEL_PLAYER",
                            "com.ss.android.ugc.aweme.feed.controller.PlayerController")
                            : "com.ss.android.ugc.aweme.feed.controller.PlayerController",
                    false, application.getClassLoader());
            for (Method method : controller.getDeclaredMethods()) {
                if (method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == float.class
                        && method.getName().toLowerCase(Locale.ROOT).contains("speed")) {
                    method.setAccessible(true);
                    xposed.hook(method).setId("toki_speed_" + method.getName())
                            .intercept(chain -> chain.proceed(new Object[]{speed}));
                    controllerHooks++;
                    log("Toki playback_speed: hooked PlayerController."
                            + method.getName() + "(float)");
                }
            }
            if (controllerHooks == 0) {
                log("Toki playback_speed: no PlayerController speed setter found; "
                        + "enable discovery scan and send the log");
            }
        } catch (Throwable failure) {
            log("Toki playback_speed: PlayerController unavailable ("
                    + failure.getClass().getSimpleName() + ")");
        }
        // ExoPlayer (media3 / exoplayer2) speed setters, if present.
        int exoHooks = 0;
        for (String exoName : new String[]{
                "androidx.media3.exoplayer.ExoPlayerImpl",
                "com.google.android.exoplayer2.ExoPlayerImpl",
                "androidx.media3.common.Player",
                "com.google.android.exoplayer2.Player"}) {
            try {
                Class<?> exo = Class.forName(exoName, false,
                        application.getClassLoader());
                for (Method method : exo.getDeclaredMethods()) {
                    if (method.getParameterCount() == 1
                            && method.getParameterTypes()[0] == float.class
                            && method.getName().toLowerCase(Locale.ROOT)
                                    .contains("speed")) {
                        method.setAccessible(true);
                        xposed.hook(method).setId("toki_speed_exo_" + method.getName())
                                .intercept(chain -> chain.proceed(new Object[]{speed}));
                        exoHooks++;
                        log("Toki playback_speed: hooked " + exoName + "."
                                + method.getName() + "(float)");
                    }
                }
            } catch (Throwable ignored) {
            }
        }
        Method target = MediaPlayer.class.getMethod(
                "setPlaybackParams", PlaybackParams.class);
        final AtomicBoolean logged = new AtomicBoolean(false);
        xposed.hook(target).setId("toki_playback_speed").intercept(chain -> {
            PlaybackParams params = new PlaybackParams();
            params.setSpeed(speed);
            params.setPitch(1.0f);
            if (logged.compareAndSet(false, true)) {
                log("Toki playback_speed: applied " + speed + "x via MediaPlayer");
                saveReport();
            }
            return chain.proceed(new Object[]{params});
        });
        return "PlayerController speed hooks=" + controllerHooks
                + ", ExoPlayer hooks=" + exoHooks
                + ", MediaPlayer.setPlaybackParams -> " + speed + "x";
    }

    // ---- Watermark-free download -----------------------------------------
    // Approach learned from Toki (MIT, Copyright (c) 2026 MeiYongAI):
    // TikTok's share ACL model decides Save visibility/permission and
    // watermark transcode; forcing its getters unlocks saving, and the
    // Video no-watermark address falls back to the play address.

    private static String installDownloadNoWatermark(
            Application application, ModuleXposedInterface xposed,
            TokiDexScan.Resolved resolved) throws Exception {
        ClassLoader loader = application.getClassLoader();
        int hooks = 0;
        // Each hook isolated: one renamed getter/class in a TikTok
        // update must not kill the rest. Classes come from structural
        // discovery when the scan found them, stable names otherwise.
        Class<?> acl = load(loader, resolved != null
                ? resolved.symbolOr("MODEL_ACL",
                        "com.ss.android.ugc.aweme.feed.model.ACLCommonShare")
                : "com.ss.android.ugc.aweme.feed.model.ACLCommonShare");
        hooks += hookConstant(xposed, acl, "getTranscode", 1);
        hooks += hookConstant(xposed, acl, "getMute", false);
        hooks += hookConstant(xposed, acl, "getCode", 0);
        hooks += hookConstant(xposed, acl, "getShowType", 2);
        hooks += hookConstant(xposed, acl, "getPopupMsg", "");

        Class<?> video = load(loader, resolved != null
                ? resolved.symbolOr("MODEL_VIDEO",
                        "com.ss.android.ugc.aweme.feed.model.Video")
                : "com.ss.android.ugc.aweme.feed.model.Video");
        Method noWatermark = findGetter(video, "getDownloadNoWatermarkAddr",
                "watermark", "addr");
        final Method playAddr = findGetter(video, "getPlayAddr", "play", "addr");
        if (noWatermark != null && playAddr != null) {
            final AtomicBoolean logged = new AtomicBoolean(false);
            xposed.hook(noWatermark).setId("toki_download_addr").intercept(chain -> {
                Object original = chain.proceed();
                if (hasUrls(original)) return original;
                Object fallback = playAddr.invoke(chain.getThisObject());
                if (hasUrls(fallback)) {
                    if (logged.compareAndSet(false, true)) {
                        log("Toki media_download_no_watermark: using play address fallback");
                        saveReport();
                    }
                    return fallback;
                }
                return original;
            });
            hooks++;
        } else {
            log("Toki media_download_no_watermark: Video addr getters not found "
                    + "(noWatermark=" + (noWatermark != null)
                    + " play=" + (playAddr != null) + "); ACL hooks still apply");
        }
        if (hooks == 0) throw new IllegalStateException("No download hooks installed");
        return hooks + " ACL/Video hooks";
    }

    /** No-arg getter by exact name, else unique name containing both
     *  keywords (renamed getter in a TikTok update). */
    private static Method findGetter(Class<?> clazz, String exact,
                                     String keyword1, String keyword2) {
        if (clazz == null) return null;
        try {
            return clazz.getMethod(exact);
        } catch (Throwable ignored) {
        }
        Method found = null;
        for (Method method : clazz.getMethods()) {
            String lower = method.getName().toLowerCase(Locale.ROOT);
            if (method.getParameterCount() == 0
                    && lower.contains(keyword1) && lower.contains(keyword2)) {
                if (found != null) return null; // ambiguous, do not guess
                found = method;
            }
        }
        if (found != null) {
            log("Toki discovery: " + clazz.getSimpleName() + "." + exact
                    + " renamed -> " + found.getName());
        }
        return found;
    }

    private static boolean hasUrls(Object urlModel) {
        if (urlModel == null) return false;
        try {
            Object urls = urlModel.getClass().getMethod("getUrlList").invoke(urlModel);
            return urls instanceof List && !((List<?>) urls).isEmpty();
        } catch (Throwable failure) {
            return false;
        }
    }

    // ---- Music unlock ------------------------------------------------------
    // Approach learned from Toki (MIT): correct offline/music-status
    // getters on the stable-named Music/MusicModel/mute models.

    private static String installMusicUnlock(
            Application application, ModuleXposedInterface xposed,
            TokiDexScan.Resolved resolved) throws Exception {
        ClassLoader loader = application.getClassLoader();
        int hooks = 0;
        Class<?> music = load(loader, resolved != null
                ? resolved.symbolOr("MODEL_MUSIC",
                        "com.ss.android.ugc.aweme.music.model.Music")
                : "com.ss.android.ugc.aweme.music.model.Music");
        Class<?> musicModel = load(loader, resolved != null
                ? resolved.symbolOr("MODEL_MUSIC_MODEL",
                        "com.ss.android.ugc.aweme.shortvideo.model.MusicModel")
                : "com.ss.android.ugc.aweme.shortvideo.model.MusicModel");
        Class<?> mute = load(loader,
                "com.ss.android.ugc.aweme.feed.model.AwemeStatus$VideoMuteInfo");
        hooks += hookConstant(xposed, music, "getMusicStatus", 1);
        hooks += hookConstant(xposed, music, "getOfflineDesc", "");
        hooks += hookConstant(xposed, music, "isPreventDownload", false);
        hooks += hookConstant(xposed, musicModel, "getMusicStatus", 1);
        hooks += hookConstant(xposed, musicModel, "isOffline", false);
        hooks += hookConstant(xposed, mute, "isMute", false);
        hooks += hookConstant(xposed, mute, "getMuteDesc", "");
        if (hooks == 0) throw new IllegalStateException("No music model hooks installed");
        return hooks + " music/mute getter hooks";
    }

    private static Class<?> load(ClassLoader loader, String name) {
        try {
            return Class.forName(name, false, loader);
        } catch (Throwable failure) {
            log("Toki discovery: class not found " + name);
            return null;
        }
    }

    /** Hook a no-arg getter to a constant; 1 if installed, 0 if absent. */
    private static int hookConstant(ModuleXposedInterface xposed, Class<?> clazz,
                                    String methodName, Object value) {
        if (clazz == null) return 0;
        try {
            Method method = clazz.getMethod(methodName);
            xposed.hook(method).setId("toki_" + clazz.getSimpleName() + "_" + methodName)
                    .intercept(chain -> value);
            return 1;
        } catch (Throwable failure) {
            log("Toki hook skipped: " + clazz.getSimpleName() + "." + methodName
                    + " (" + failure.getClass().getSimpleName() + ")");
            return 0;
        }
    }

    // ---- Layout cleanup ---------------------------------------------------
    // Hide promo/ad/live/shop UI by resource-entry-name keywords in the
    // guest view hierarchy. Conservative keywords, every hidden view
    // name logged (capped) so false positives are visible and fixable.

    private static final String[] HIDE_KEYWORDS = {
            "sponsored", "promotion", "promo_banner", "ad_label", "ads_label",
            "advert", "live_badge", "shop_tab", "shopping_tab", "commerce_entry"
    };
    private static final AtomicInteger HIDE_LOG_BUDGET = new AtomicInteger(20);

    private static String installLayoutClean(Application application) {
        application.registerActivityLifecycleCallbacks(
                new Application.ActivityLifecycleCallbacks() {
                    @Override
                    public void onActivityResumed(Activity activity) {
                        try {
                            View decor = activity.getWindow() != null
                                    ? activity.getWindow().getDecorView() : null;
                            if (decor != null) hidePromoViews(decor);
                        } catch (Throwable ignored) {
                        }
                    }

                    @Override public void onActivityCreated(Activity a, Bundle b) {}
                    @Override public void onActivityStarted(Activity a) {}
                    @Override public void onActivityPaused(Activity a) {}
                    @Override public void onActivityStopped(Activity a) {}
                    @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                    @Override public void onActivityDestroyed(Activity a) {}
                });
        return "view-hierarchy keyword hiding on activity resume";
    }

    private static void hidePromoViews(View view) {
        if (view == null) return;
        int id = view.getId();
        if (id != View.NO_ID && view.getVisibility() == View.VISIBLE) {
            try {
                String name = view.getResources().getResourceEntryName(id)
                        .toLowerCase(Locale.ROOT);
                for (String keyword : HIDE_KEYWORDS) {
                    if (name.contains(keyword)) {
                        view.setVisibility(View.GONE);
                        if (HIDE_LOG_BUDGET.getAndDecrement() > 0) {
                            log("Toki layout_clean: hid view '" + name + "'");
                            saveReport();
                        }
                        break;
                    }
                }
            } catch (Throwable ignored) {
                // No resource name for this id; skip.
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                hidePromoViews(group.getChildAt(i));
            }
        }
    }

    // ---- Method discovery scan -------------------------------------------
    // Phase 2 features (ad/feed filtering, watermark-free download)
    // need TikTok-version-specific internal methods. This scan lists
    // candidate classes/methods by keyword from the guest dex files so
    // targeting is based on the user's actual TikTok build, not guesses.

    private static final String[] CLASS_KEYWORDS = {
            "advert", "sponsor", "watermark", "download", "commerce",
            "feed.adapter", "autoscroll", "cleanmode"
    };
    // Stable (non-obfuscated) TikTok model/controller names Toki relies
    // on; presence + method inventory tells us what transfers to this
    // TikTok build.
    private static final String[] KNOWN_CLASSES = {
            "com.ss.android.ugc.aweme.feed.model.Aweme",
            "com.ss.android.ugc.aweme.feed.model.Video",
            "com.ss.android.ugc.aweme.feed.model.ACLCommonShare",
            "com.ss.android.ugc.aweme.feed.controller.PlayerController",
            "com.ss.android.ugc.aweme.feed.adapter.VideoViewCell",
            "com.ss.android.ugc.aweme.music.model.Music",
            "com.ss.android.ugc.feed.platform.panel.autoscroll.AutoScrollComponent",
            "com.ss.android.ugc.feed.platform.cell.component.adaption.FeedCellAdaptionComponentV2"
    };
    private static final String[] METHOD_KEYWORDS = {
            "download", "watermark", "advert", "sponsor", "savevideo", "sharevideo"
    };
    private static final int MAX_CANDIDATE_CLASSES = 80;
    private static final int MAX_LOG_LINES = 140;

    private static String installDiscoveryScan(Application application, String packageName) {
        Thread thread = new Thread(() -> {
            try {
                Thread.sleep(3000);
                runDiscoveryScan(application, packageName);
            } catch (Throwable failure) {
                log("Toki discovery_scan: failed " + failure.getClass().getSimpleName()
                        + ": " + failure.getMessage());
                saveReport();
            }
        }, "toki-discovery");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
        return "dex candidate scan scheduled";
    }

    @SuppressWarnings("deprecation")
    private static void runDiscoveryScan(Application application, String packageName) {
        ApplicationInfo info = application.getApplicationInfo();
        List<String> apkPaths = new ArrayList<>();
        if (info.sourceDir != null) apkPaths.add(info.sourceDir);
        if (info.splitSourceDirs != null) {
            Collections.addAll(apkPaths, info.splitSourceDirs);
        }
        Set<String> candidates = new LinkedHashSet<>();
        int scannedClasses = 0;
        for (String apkPath : apkPaths) {
            if (apkPath == null || !new File(apkPath).isFile()) continue;
            DexFile dex = null;
            try {
                dex = new DexFile(apkPath);
                Enumeration<String> entries = dex.entries();
                while (entries.hasMoreElements()) {
                    String className = entries.nextElement();
                    scannedClasses++;
                    String lower = className.toLowerCase(Locale.ROOT);
                    for (String keyword : CLASS_KEYWORDS) {
                        if (lower.contains(keyword)) {
                            if (candidates.size() < MAX_CANDIDATE_CLASSES) {
                                candidates.add(className);
                            }
                            break;
                        }
                    }
                }
            } catch (Throwable failure) {
                log("Toki discovery_scan: could not scan " + new File(apkPath).getName()
                        + " (" + failure.getClass().getSimpleName() + ")");
            } finally {
                if (dex != null) {
                    try {
                        dex.close();
                    } catch (Throwable ignored) {
                    }
                }
            }
        }
        log("Toki discovery_scan: scanned " + scannedClasses + " classes in "
                + apkPaths.size() + " APK(s), " + candidates.size()
                + " candidate class(es) for " + packageName);

        int lines = 0;
        ClassLoader loader = application.getClassLoader();
        for (String className : candidates) {
            if (lines >= MAX_LOG_LINES) break;
            StringBuilder methods = new StringBuilder();
            try {
                Class<?> clazz = Class.forName(className, false, loader);
                for (Method method : clazz.getDeclaredMethods()) {
                    String lower = method.getName().toLowerCase(Locale.ROOT);
                    for (String keyword : METHOD_KEYWORDS) {
                        if (lower.contains(keyword)) {
                            if (methods.length() > 0) methods.append(", ");
                            methods.append(method.getName())
                                    .append('(')
                                    .append(method.getParameterCount())
                                    .append(')');
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) {
                // Candidate not loadable in isolation; class name alone
                // is still useful targeting data.
            }
            log("Toki discovery candidate: " + className
                    + (methods.length() > 0 ? " methods=[" + methods + "]" : ""));
            lines++;
        }
        for (String known : KNOWN_CLASSES) {
            try {
                Class<?> clazz = Class.forName(known, false, loader);
                StringBuilder names = new StringBuilder();
                for (Method method : clazz.getDeclaredMethods()) {
                    String lower = method.getName().toLowerCase(Locale.ROOT);
                    if (lower.contains("speed") || lower.contains("download")
                            || lower.contains("watermark") || lower.contains("ad")
                            || lower.contains("live") || lower.contains("music")) {
                        if (names.length() > 0) names.append(", ");
                        names.append(method.getName())
                                .append('(').append(method.getParameterCount()).append(')');
                        if (names.length() > 600) break;
                    }
                }
                log("Toki discovery known class present: " + known
                        + (names.length() > 0 ? " methods=[" + names + "]" : ""));
            } catch (Throwable failure) {
                log("Toki discovery known class MISSING: " + known);
            }
        }
        log("Toki discovery_scan: done, send this activation log for phase 2 targeting");
        saveReport();
    }

    private static void log(String message) {
        Log.i(TAG, message);
        REPORT.add(message);
        try {
            ModuleManager.appendLog(message);
        } catch (Throwable ignored) {
        }
    }

    private static void logAndSave(String message) {
        log(message);
        saveReport();
    }

    private static void saveReport() {
        int userId = reportUserId;
        if (userId < 0) return;
        String snapshot;
        synchronized (REPORT) {
            snapshot = String.join("\n", REPORT);
        }
        try {
            TokiSettings.saveReport(userId, snapshot);
        } catch (Throwable ignored) {
        }
    }
}
