package top.niunaijun.blackbox.core.toki;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import top.niunaijun.blackbox.BlackBoxCore;

/**
 * Settings for BlackBox's built-in Toki features (native
 * reimplementation, no external module). Stored in host
 * SharedPreferences with MODE_MULTI_PROCESS, the same pattern as
 * DeviceSpoofProfiles, so the TikTok guest process can read them.
 */
public final class TokiSettings {
    private static final String PREFS_NAME = "TokiBuiltIn";

    public static final String[] TIKTOK_PACKAGES = {
            "com.zhiliaoapp.musically",
            "com.ss.android.ugc.trill"
    };
    public static final String[] SUPPORTED_TIKTOK_VERSIONS = {
            "47.1.4", "47.0.3", "46.8.3"
    };

    public static final class Feature {
        public final String id;
        public final String section;
        public final String label;
        public final String description;
        /** 1 = implemented now, 2/3 = planned phase (toggle disabled). */
        public final int phase;
        public final boolean defaultEnabled;

        Feature(String id, String section, String label, String description,
                int phase, boolean defaultEnabled) {
            this.id = id;
            this.section = section;
            this.label = label;
            this.description = description;
            this.phase = phase;
            this.defaultEnabled = defaultEnabled;
        }
    }

    public static final String SECTION_FEED = "Feed filters";
    public static final String SECTION_LAYOUT = "Layout cleanup";
    public static final String SECTION_PLAYBACK = "Playback";
    public static final String SECTION_MEDIA = "Media / downloads";
    public static final String SECTION_REGION = "Region";
    public static final String SECTION_MANAGEMENT = "Management";

    public static final List<Feature> FEATURES = Collections.unmodifiableList(Arrays.asList(
            new Feature("feed_hide_ads", SECTION_FEED, "Hide ads / sponsored",
                    "Remove sponsored videos from the feed. Needs TikTok method discovery.",
                    2, false),
            new Feature("feed_hide_live", SECTION_FEED, "Hide LIVE streams",
                    "Remove live streams from the feed. Needs TikTok method discovery.",
                    2, false),
            new Feature("feed_hide_shop", SECTION_FEED, "Hide Shop / commerce",
                    "Remove shopping videos and entries. Needs TikTok method discovery.",
                    2, false),
            new Feature("feed_hide_friends", SECTION_FEED, "Hide Friends tab content",
                    "Filter friends-tab recommendations. Needs TikTok method discovery.",
                    3, false),

            new Feature("layout_clean", SECTION_LAYOUT, "Clean layout (hide promo UI)",
                    "Hides sponsored/promotion/live/shop UI elements found in TikTok's " +
                            "view hierarchy by resource name. Actions are logged.",
                    1, false),
            new Feature("layout_hide_top_tabs", SECTION_LAYOUT, "Hide top tabs",
                    "Hide Following/Friends/LIVE top tabs. Needs layout targeting.",
                    2, false),
            new Feature("layout_hide_bottom_nav", SECTION_LAYOUT, "Hide bottom navigation",
                    "Immersive feed without bottom bar. Needs layout targeting.",
                    3, false),

            new Feature("playback_speed", SECTION_PLAYBACK, "Playback speed",
                    "Forces MediaPlayer playback speed to the value below. " +
                            "TikTok's own player may bypass MediaPlayer; the log shows if it applies.",
                    1, false),
            new Feature("playback_background", SECTION_PLAYBACK, "Background playback",
                    "Keep playing when TikTok is backgrounded. Needs player hooks.",
                    2, false),
            new Feature("playback_skip_sponsored", SECTION_PLAYBACK, "Auto-skip sponsored",
                    "Automatically skip sponsored videos. Needs feed detection.",
                    2, false),

            new Feature("media_download_no_watermark", SECTION_MEDIA,
                    "Download without watermark",
                    "Unlocks Save (ACLCommonShare transcode/permission getters) and " +
                            "falls back to the play address when the no-watermark " +
                            "address is missing. Approach learned from Toki (MIT).",
                    1, false),
            new Feature("media_save_any", SECTION_MEDIA, "Save any video",
                    "Same ACL unlock as watermark-free download; enable that toggle.",
                    2, false),
            new Feature("playback_music_unlock", SECTION_PLAYBACK, "Music unlock",
                    "Corrects Music/MusicModel offline status and video mute flags " +
                            "so region-locked audio can play. Approach learned from Toki (MIT).",
                    1, false),

            // Region hiding, Toki-style (see TokiRegion): independent
            // toggles, preset-driven, follow-region defaults on.
            new Feature("region_sim", SECTION_REGION, "SIM / carrier region",
                    "TelephonyManager reports the preset country, MCC+MNC and " +
                            "carrier, SIM ready, GSM. Like Toki's SimHook.",
                    1, false),
            new Feature("region_language", SECTION_REGION, "Language / locale",
                    "Locale.getDefault reports the preset language; the real " +
                            "LocaleList is kept for text layout. Like Toki's LocaleHook.",
                    1, false),
            new Feature("region_timezone", SECTION_REGION, "Timezone",
                    "TimeZone/ZoneId/ICU report the preset timezone. " +
                            "Like Toki's TimeZoneHook.",
                    1, false),
            new Feature("region_gps", SECTION_REGION, "GPS location",
                    "Location reports the preset city's coordinates and is " +
                            "never flagged as mock. Like Toki's GpsHook.",
                    1, false),

            new Feature("discovery_scan", SECTION_MANAGEMENT, "Method discovery scan",
                    "Scans TikTok's dex for candidate classes/methods (ads, download, " +
                            "watermark, player…) and logs them for the next phase. " +
                            "Send the activation log after enabling.",
                    1, false)
    ));

    public static List<String> sections() {
        List<String> result = new ArrayList<>();
        for (Feature feature : FEATURES) {
            if (!result.contains(feature.section)) result.add(feature.section);
        }
        return result;
    }

    public static boolean isTikTokPackage(String packageName) {
        if (packageName == null) return false;
        for (String pkg : TIKTOK_PACKAGES) if (pkg.equals(packageName)) return true;
        return false;
    }

    @SuppressWarnings("deprecation")
    private static SharedPreferences prefs() {
        Context context = BlackBoxCore.getContext();
        if (context == null) return null;
        return context.getSharedPreferences(
                PREFS_NAME, Context.MODE_PRIVATE | Context.MODE_MULTI_PROCESS);
    }

    public static boolean isMasterEnabled(int userId) {
        SharedPreferences prefs = prefs();
        return prefs != null && prefs.getBoolean("master_" + userId, false);
    }

    public static void setMasterEnabled(int userId, boolean enabled) {
        SharedPreferences prefs = prefs();
        if (prefs != null) prefs.edit().putBoolean("master_" + userId, enabled).commit();
    }

    public static boolean isFeatureEnabled(int userId, Feature feature) {
        SharedPreferences prefs = prefs();
        if (prefs == null) return feature.defaultEnabled;
        return prefs.getBoolean("feature_" + userId + "_" + feature.id,
                feature.defaultEnabled);
    }

    public static void setFeatureEnabled(int userId, String featureId, boolean enabled) {
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            prefs.edit().putBoolean("feature_" + userId + "_" + featureId, enabled).commit();
        }
    }

    public static float getPlaybackSpeed(int userId) {
        SharedPreferences prefs = prefs();
        float speed = prefs == null ? 1.0f : prefs.getFloat("speed_" + userId, 1.0f);
        if (speed < 0.25f) speed = 0.25f;
        if (speed > 3.0f) speed = 3.0f;
        return speed;
    }

    public static void setPlaybackSpeed(int userId, float speed) {
        SharedPreferences prefs = prefs();
        if (prefs != null) prefs.edit().putFloat("speed_" + userId, speed).commit();
    }

    // ---- Region (Toki-style keys, per virtual user) -------------------
    // Key names mirror Toki's ConfigSchema: target_region,
    // sim_operator_code/name, custom_language/timezone/latitude/
    // longitude, language/timezone/gps_follow_region (default true).

    public static String getRegionIso(int userId) {
        SharedPreferences prefs = prefs();
        return prefs == null ? "JP" : prefs.getString("target_region_" + userId, "JP");
    }

    public static void setRegionIso(int userId, String isoCode) {
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            prefs.edit().putString("target_region_" + userId,
                    isoCode.trim().toUpperCase(java.util.Locale.ROOT)).commit();
        }
    }

    public static boolean isRegionFollow(int userId, String key) {
        SharedPreferences prefs = prefs();
        return prefs == null || prefs.getBoolean(key + "_" + userId, true);
    }

    public static void setRegionFollow(int userId, String key, boolean follow) {
        SharedPreferences prefs = prefs();
        if (prefs != null) prefs.edit().putBoolean(key + "_" + userId, follow).commit();
    }

    public static String getRegionCustom(int userId, String key, String fallback) {
        SharedPreferences prefs = prefs();
        return prefs == null ? fallback
                : prefs.getString(key + "_" + userId, fallback);
    }

    public static void setRegionCustom(int userId, String key, String value) {
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            prefs.edit().putString(key + "_" + userId,
                    value == null ? "" : value.trim()).commit();
        }
    }

    private static final String[] REGION_FOLLOW_KEYS = {
            "language_follow_region", "timezone_follow_region", "gps_follow_region"
    };
    private static final String[] REGION_CUSTOM_KEYS = {
            "sim_operator_code", "sim_operator_name", "custom_language",
            "custom_timezone", "custom_latitude", "custom_longitude"
    };

    /** Last guest-run feature report (one line per feature). */
    public static void saveReport(int userId, String report) {
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            prefs.edit()
                    .putString("report_" + userId, report)
                    .putLong("report_time_" + userId, System.currentTimeMillis())
                    .commit();
        }
    }

    public static String getReport(int userId) {
        SharedPreferences prefs = prefs();
        return prefs == null ? "" : prefs.getString("report_" + userId, "");
    }

    public static long getReportTime(int userId) {
        SharedPreferences prefs = prefs();
        return prefs == null ? 0L : prefs.getLong("report_time_" + userId, 0L);
    }

    public static String exportJson(int userId) throws Exception {
        JSONObject root = new JSONObject();
        root.put("schemaVersion", 1);
        root.put("master", isMasterEnabled(userId));
        root.put("playbackSpeed", (double) getPlaybackSpeed(userId));
        JSONObject features = new JSONObject();
        for (Feature feature : FEATURES) {
            features.put(feature.id, isFeatureEnabled(userId, feature));
        }
        root.put("features", features);
        JSONObject region = new JSONObject();
        region.put("target_region", getRegionIso(userId));
        for (String key : REGION_FOLLOW_KEYS) {
            region.put(key, isRegionFollow(userId, key));
        }
        for (String key : REGION_CUSTOM_KEYS) {
            region.put(key, getRegionCustom(userId, key, ""));
        }
        root.put("region", region);
        return root.toString(2);
    }

    public static void importJson(int userId, String json) throws Exception {
        JSONObject root = new JSONObject(json);
        setMasterEnabled(userId, root.optBoolean("master", false));
        if (root.has("playbackSpeed")) {
            setPlaybackSpeed(userId, (float) root.optDouble("playbackSpeed", 1.0));
        }
        JSONObject features = root.optJSONObject("features");
        if (features != null) {
            for (Feature feature : FEATURES) {
                if (features.has(feature.id)) {
                    setFeatureEnabled(userId, feature.id,
                            features.optBoolean(feature.id, feature.defaultEnabled));
                }
            }
        }
        JSONObject region = root.optJSONObject("region");
        if (region != null) {
            String iso = region.optString("target_region", "");
            if (iso.trim().length() == 2) setRegionIso(userId, iso);
            for (String key : REGION_FOLLOW_KEYS) {
                if (region.has(key)) {
                    setRegionFollow(userId, key, region.optBoolean(key, true));
                }
            }
            for (String key : REGION_CUSTOM_KEYS) {
                if (region.has(key)) {
                    setRegionCustom(userId, key, region.optString(key, ""));
                }
            }
        }
    }

    private TokiSettings() {
    }
}
