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
        /** 1/2 = implemented, 3 = planned phase (toggle disabled). */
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
                    "Remove sponsored videos from every feed (Aweme isAd/isSoftAd), " +
                            "at network, cache and adapter admission. Like Toki.",
                    2, false),
            new Feature("feed_hide_live", SECTION_FEED, "Hide LIVE streams",
                    "Remove live streams and live replays from For You.",
                    2, false),
            new Feature("feed_hide_photo", SECTION_FEED, "Hide photo posts",
                    "Remove photo/image posts from For You.",
                    2, false),
            new Feature("feed_hide_ai", SECTION_FEED, "Hide AI-generated",
                    "Remove AI-labeled videos and photos from For You.",
                    2, false),
            new Feature("feed_hide_cards", SECTION_FEED, "Hide topic / creator cards",
                    "Remove topic and creator recommendation cards from For You.",
                    2, false),
            new Feature("feed_hide_offline", SECTION_FEED, "Block offline insertion",
                    "Remove offline-inserted videos and disable offline recovery.",
                    2, false),
            new Feature("feed_filter_ranges", SECTION_FEED, "Views / likes / duration filters",
                    "For You only. Set ranges below (0 = no bound).",
                    2, false),
            new Feature("feed_filter_keywords", SECTION_FEED, "Keyword / author filters",
                    "For You only. Comma-separated words matched against " +
                            "description, hashtags and author below.",
                    2, false),
            new Feature("feed_hide_shop", SECTION_FEED, "Hide Shop / commerce",
                    "Layout cleanup hides shop entries; feed commerce cards are " +
                            "covered by ad/card filtering.",
                    2, false),

            new Feature("layout_clean", SECTION_LAYOUT, "Clean layout (hide promo UI)",
                    "Hides sponsored/promotion/live/shop UI elements found in TikTok's " +
                            "view hierarchy by resource name. Actions are logged.",
                    1, false),
            new Feature("layout_hide_top_tabs", SECTION_LAYOUT, "Hide top tabs",
                    "Hide the top tab strip (Following/Friends/LIVE) by resource " +
                            "name and MainTabStrip class.",
                    2, false),
            new Feature("layout_hide_bottom_nav", SECTION_LAYOUT, "Hide bottom navigation",
                    "Immersive feed without bottom bar, by resource name.",
                    2, false),
            new Feature("layout_clean_mode", SECTION_LAYOUT, "Clean mode",
                    "Hide author, description and action buttons for a clean " +
                            "video view. Restart TikTok to restore.",
                    2, false),
            new Feature("layout_opacity", SECTION_LAYOUT, "Control opacity",
                    "Make feed controls semi-transparent (value below).",
                    2, false),

            new Feature("playback_speed", SECTION_PLAYBACK, "Playback speed",
                    "Forces playback speed to the value below via PlayerController " +
                            "and MediaPlayer. The log shows which path applies.",
                    1, false),
            new Feature("playback_background", SECTION_PLAYBACK, "Background audio unlock",
                    "Unlock TikTok's native background-audio experiment group, " +
                            "like Toki. Symbol resolved by dex scan.",
                    2, false),
            new Feature("playback_auto_scroll", SECTION_PLAYBACK, "Auto-scroll unlock",
                    "Unlock native auto-scroll (fyp_auto_scroll experiment, search " +
                            "gate, ads don't block advancing), like Toki.",
                    2, false),
            new Feature("playback_skip_sponsored", SECTION_PLAYBACK, "Auto-skip sponsored",
                    "Covered by Hide ads feed filtering; enable that toggle.",
                    2, false),
            new Feature("playback_music_unlock", SECTION_PLAYBACK, "Music unlock",
                    "Corrects Music/MusicModel offline status and video mute flags " +
                            "so region-locked audio can play. Approach learned from Toki (MIT).",
                    1, false),

            new Feature("media_download_no_watermark", SECTION_MEDIA,
                    "Download without watermark",
                    "Unlocks Save (ACLCommonShare transcode/permission getters) and " +
                            "falls back to the play address when the no-watermark " +
                            "address is missing. Approach learned from Toki (MIT).",
                    1, false),
            new Feature("media_save_any", SECTION_MEDIA, "Save any video",
                    "Same ACL unlock as watermark-free download; enable that toggle.",
                    2, false),
            new Feature("comment_translate", SECTION_MEDIA, "Comment translation unlock",
                    "Unlock TikTok's native comment translation gates (LIZ/LIZJ/LIZIZ), " +
                            "like Toki. Gate class resolved by dex scan.",
                    2, false),
            new Feature("comment_copy", SECTION_MEDIA, "Copy comment text only",
                    "Needs comment controller relation resolution.",
                    3, false),
            new Feature("author_region", SECTION_MEDIA, "Show author region",
                    "Prefix author names with [flag + region code], like Toki.",
                    2, false),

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
                    "Extra diagnostics. Host symbols and model classes resolve " +
                            "automatically per TikTok build (strict + relaxed " +
                            "fingerprints, cached); this logs candidates too.",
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


    // ---- Feed filters (phase 2) ----------------------------------------
    // Range bounds: 0 = unbounded. Duration in seconds in settings.

    public static long getFeedRange(int userId, String key) {
        SharedPreferences prefs = prefs();
        return prefs == null ? 0L : prefs.getLong(key + "_" + userId, 0L);
    }

    public static void setFeedRange(int userId, String key, long value) {
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            prefs.edit().putLong(key + "_" + userId, Math.max(0L, value)).commit();
        }
    }

    public static String getFeedKeywords(int userId, String key) {
        SharedPreferences prefs = prefs();
        return prefs == null ? "" : prefs.getString(key + "_" + userId, "");
    }

    public static void setFeedKeywords(int userId, String key, String value) {
        SharedPreferences prefs = prefs();
        if (prefs != null) {
            prefs.edit().putString(key + "_" + userId,
                    value == null ? "" : value.trim()).commit();
        }
    }

    public static final String[] FEED_RANGE_KEYS = {
            "feed_views_min", "feed_views_max", "feed_likes_min", "feed_likes_max",
            "feed_duration_min_sec", "feed_duration_max_sec"
    };
    public static final String[] FEED_KEYWORD_KEYS = {
            "feed_keywords_desc", "feed_keywords_tag", "feed_keywords_author"
    };

    public static float getLayoutOpacity(int userId) {
        SharedPreferences prefs = prefs();
        float value = prefs == null ? 0.5f : prefs.getFloat("layout_opacity_" + userId, 0.5f);
        return Math.max(0.1f, Math.min(1.0f, value));
    }

    public static void setLayoutOpacity(int userId, float value) {
        SharedPreferences prefs = prefs();
        if (prefs != null) prefs.edit().putFloat("layout_opacity_" + userId, value).commit();
    }

    // ---- Host symbol scan cache -----------------------------------------

    public static String getScanCache(int userId) {
        SharedPreferences prefs = prefs();
        return prefs == null ? "" : prefs.getString("host_scan_" + userId, "");
    }

    public static void setScanCache(int userId, String value) {
        SharedPreferences prefs = prefs();
        if (prefs != null) prefs.edit().putString("host_scan_" + userId, value).commit();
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
        JSONObject feed = new JSONObject();
        for (String key : FEED_RANGE_KEYS) feed.put(key, getFeedRange(userId, key));
        for (String key : FEED_KEYWORD_KEYS) feed.put(key, getFeedKeywords(userId, key));
        feed.put("layout_opacity", (double) getLayoutOpacity(userId));
        root.put("feed", feed);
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
        JSONObject feed = root.optJSONObject("feed");
        if (feed != null) {
            for (String key : FEED_RANGE_KEYS) {
                if (feed.has(key)) setFeedRange(userId, key, feed.optLong(key, 0L));
            }
            for (String key : FEED_KEYWORD_KEYS) {
                if (feed.has(key)) setFeedKeywords(userId, key, feed.optString(key, ""));
            }
            if (feed.has("layout_opacity")) {
                setLayoutOpacity(userId, (float) feed.optDouble("layout_opacity", 0.5));
            }
        }
    }

    private TokiSettings() {
    }
}
