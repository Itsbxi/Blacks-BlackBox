package top.niunaijun.blackbox.core.toki;

import android.location.Location;
import android.location.LocationManager;
import android.os.SystemClock;
import android.telephony.TelephonyManager;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.ModuleXposedInterface;

/**
 * Built-in Toki region hiding, reimplemented natively in BlackBox.
 *
 * Approach, presets and defaults learned from Toki 1.0.4
 * (MeiYongAI/Toki, MIT License, Copyright (c) 2026 MeiYongAI):
 * four independent in-process hooks in the TikTok guest —
 * SIM/carrier (TelephonyManager), language (Locale.getDefault with
 * LocaleList layout protection), timezone (TimeZone/ZoneId/ICU) and
 * GPS (Location/LocationManager) — driven by a region preset table
 * (ISO, MCC+MNC, carrier, language, timezone, representative-city
 * coordinates). Language/timezone/GPS follow the preset by default
 * and can be overridden with custom values, exactly like Toki.
 *
 * This is self-contained in the Toki features and does not use the
 * Device Spoofing menu. When both are on, these hooks are installed
 * after DeviceSpoofManager.applyToCurrentProcess (which runs in
 * beforeCreateApplication) and win inside the TikTok guest.
 */
public final class TokiRegion {

    public interface Logger {
        void log(String message);
    }

    public static final class Preset {
        public final String englishName;
        public final String isoCode;
        public final String operatorCode;
        public final String operatorName;
        public final String language;
        public final String timeZone;
        public final double latitude;
        public final double longitude;

        Preset(String englishName, String isoCode, String operatorCode,
               String operatorName, String language, String timeZone,
               double latitude, double longitude) {
            this.englishName = englishName;
            this.isoCode = isoCode;
            this.operatorCode = operatorCode;
            this.operatorName = operatorName;
            this.language = language;
            this.timeZone = timeZone;
            this.latitude = latitude;
            this.longitude = longitude;
        }

        public String flagEmoji() {
            return TokiRegion.flagEmoji(isoCode);
        }
    }

    /** Toki 1.0.4 region preset table (65 regions, A-Z by name). */
    public static final List<Preset> PRESETS = Collections.unmodifiableList(Arrays.asList(
            new Preset("Argentina", "AR", "722310", "Claro AR", "es-AR", "America/Argentina/Buenos_Aires", -34.6037, -58.3816),
            new Preset("Australia", "AU", "50501", "Telstra", "en-AU", "Australia/Sydney", -33.8688, 151.2093),
            new Preset("Austria", "AT", "23201", "A1", "de-AT", "Europe/Vienna", 48.2082, 16.3738),
            new Preset("Bangladesh", "BD", "47001", "Grameenphone", "bn-BD", "Asia/Dhaka", 23.8103, 90.4125),
            new Preset("Belarus", "BY", "257002", "MTS", "be-BY", "Europe/Minsk", 53.9006, 27.5590),
            new Preset("Belgium", "BE", "20601", "Proximus", "nl-BE", "Europe/Brussels", 50.8503, 4.3517),
            new Preset("Brazil", "BR", "72405", "Claro BR", "pt-BR", "America/Sao_Paulo", -23.5505, -46.6333),
            new Preset("Cambodia", "KH", "45601", "Smart", "km-KH", "Asia/Phnom_Penh", 11.5564, 104.9282),
            new Preset("Canada", "CA", "302720", "Rogers", "en-CA", "America/Toronto", 43.6532, -79.3832),
            new Preset("Chile", "CL", "73001", "Entel", "es-CL", "America/Santiago", -33.4489, -70.6693),
            new Preset("Colombia", "CO", "732101", "Claro CO", "es-CO", "America/Bogota", 4.7110, -74.0721),
            new Preset("Czech Republic", "CZ", "23001", "T-Mobile CZ", "cs-CZ", "Europe/Prague", 50.0755, 14.4378),
            new Preset("Denmark", "DK", "23801", "TDC", "da-DK", "Europe/Copenhagen", 55.6761, 12.5683),
            new Preset("Egypt", "EG", "60202", "Vodafone EG", "ar-EG", "Africa/Cairo", 30.0444, 31.2357),
            new Preset("Finland", "FI", "24405", "Elisa", "fi-FI", "Europe/Helsinki", 60.1699, 24.9384),
            new Preset("France", "FR", "20801", "Orange", "fr-FR", "Europe/Paris", 48.8566, 2.3522),
            new Preset("Germany", "DE", "26201", "Telekom", "de-DE", "Europe/Berlin", 52.5200, 13.4050),
            new Preset("Greece", "GR", "20201", "Cosmote", "el-GR", "Europe/Athens", 37.9838, 23.7275),
            new Preset("Hong Kong", "HK", "45412", "CMHK", "zh-HK", "Asia/Hong_Kong", 22.3193, 114.1694),
            new Preset("Hungary", "HU", "21630", "Telekom HU", "hu-HU", "Europe/Budapest", 47.4979, 19.0402),
            new Preset("Iceland", "IS", "27401", "Siminn", "is-IS", "Atlantic/Reykjavik", 64.1466, -21.9426),
            new Preset("India", "IN", "40445", "Airtel", "en-IN", "Asia/Kolkata", 28.6139, 77.2090),
            new Preset("Indonesia", "ID", "51010", "Telkomsel", "id-ID", "Asia/Jakarta", -6.2088, 106.8456),
            new Preset("Ireland", "IE", "27201", "Vodafone IE", "en-IE", "Europe/Dublin", 53.3498, -6.2603),
            new Preset("Israel", "IL", "42501", "Partner", "he-IL", "Asia/Jerusalem", 32.0853, 34.7818),
            new Preset("Italy", "IT", "22201", "TIM", "it-IT", "Europe/Rome", 41.9028, 12.4964),
            new Preset("Japan", "JP", "44010", "NTT DOCOMO", "ja-JP", "Asia/Tokyo", 35.6762, 139.6503),
            new Preset("Kazakhstan", "KZ", "40102", "Kcell", "kk-KZ", "Asia/Almaty", 43.2220, 76.8512),
            new Preset("Kenya", "KE", "63902", "Safaricom", "en-KE", "Africa/Nairobi", -1.2921, 36.8219),
            new Preset("Kuwait", "KW", "41902", "Zain KW", "ar-KW", "Asia/Kuwait", 29.3759, 47.9774),
            new Preset("Laos", "LA", "45701", "LaoTelecom", "lo-LA", "Asia/Vientiane", 17.9757, 102.6331),
            new Preset("Macau", "MO", "45501", "CTM", "zh-MO", "Asia/Macau", 22.1987, 113.5439),
            new Preset("Malaysia", "MY", "50212", "Maxis", "ms-MY", "Asia/Kuala_Lumpur", 3.1390, 101.6869),
            new Preset("Mexico", "MX", "334020", "Telcel", "es-MX", "America/Mexico_City", 19.4326, -99.1332),
            new Preset("Mongolia", "MN", "42899", "Mobicom", "mn-MN", "Asia/Ulaanbaatar", 47.8864, 106.9057),
            new Preset("Morocco", "MA", "60401", "Maroc Telecom", "ar-MA", "Africa/Casablanca", 33.5731, -7.5898),
            new Preset("Myanmar", "MM", "41401", "MPT", "my-MM", "Asia/Yangon", 16.8661, 96.1951),
            new Preset("Netherlands", "NL", "20408", "KPN", "nl-NL", "Europe/Amsterdam", 52.3676, 4.9041),
            new Preset("New Zealand", "NZ", "53001", "Vodafone NZ", "en-NZ", "Pacific/Auckland", -36.8485, 174.7633),
            new Preset("Nigeria", "NG", "62120", "MTN NG", "en-NG", "Africa/Lagos", 6.5244, 3.3792),
            new Preset("Norway", "NO", "24201", "Telenor", "nb-NO", "Europe/Oslo", 59.9139, 10.7522),
            new Preset("Pakistan", "PK", "41001", "Jazz", "ur-PK", "Asia/Karachi", 33.6844, 73.0479),
            new Preset("Peru", "PE", "71610", "Claro PE", "es-PE", "America/Lima", -12.0464, -77.0428),
            new Preset("Philippines", "PH", "51502", "Globe", "en-PH", "Asia/Manila", 14.5995, 120.9842),
            new Preset("Poland", "PL", "26001", "Plus", "pl-PL", "Europe/Warsaw", 52.2297, 21.0122),
            new Preset("Portugal", "PT", "26801", "Vodafone PT", "pt-PT", "Europe/Lisbon", 38.7223, -9.1393),
            new Preset("Qatar", "QA", "42701", "Ooredoo", "ar-QA", "Asia/Qatar", 25.2854, 51.5310),
            new Preset("Romania", "RO", "22601", "Vodafone RO", "ro-RO", "Europe/Bucharest", 44.4268, 26.1025),
            new Preset("Russia", "RU", "25001", "MTS", "ru-RU", "Europe/Moscow", 55.7558, 37.6173),
            new Preset("Saudi Arabia", "SA", "42001", "STC", "ar-SA", "Asia/Riyadh", 24.7136, 46.6753),
            new Preset("Singapore", "SG", "52501", "Singtel", "en-SG", "Asia/Singapore", 1.3521, 103.8198),
            new Preset("South Africa", "ZA", "65501", "Vodacom", "en-ZA", "Africa/Johannesburg", -26.2041, 28.0473),
            new Preset("South Korea", "KR", "45005", "SKTelecom", "ko-KR", "Asia/Seoul", 37.5665, 126.9780),
            new Preset("Spain", "ES", "21407", "Movistar", "es-ES", "Europe/Madrid", 40.4168, -3.7038),
            new Preset("Sweden", "SE", "24001", "Telia", "sv-SE", "Europe/Stockholm", 59.3293, 18.0686),
            new Preset("Switzerland", "CH", "22801", "Swisscom", "de-CH", "Europe/Zurich", 47.3769, 8.5417),
            new Preset("Taiwan", "TW", "46692", "Chunghwa Telecom", "zh-TW", "Asia/Taipei", 25.0330, 121.5654),
            new Preset("Thailand", "TH", "52001", "AIS", "th-TH", "Asia/Bangkok", 13.7563, 100.5018),
            new Preset("Turkey", "TR", "28601", "Turkcell", "tr-TR", "Europe/Istanbul", 41.0082, 28.9784),
            new Preset("Ukraine", "UA", "25501", "Vodafone UA", "uk-UA", "Europe/Kyiv", 50.4501, 30.5234),
            new Preset("United Arab Emirates", "AE", "42402", "du", "ar-AE", "Asia/Dubai", 25.2048, 55.2708),
            new Preset("United Kingdom", "GB", "23410", "O2", "en-GB", "Europe/London", 51.5074, -0.1278),
            new Preset("United States", "US", "310410", "AT&T", "en-US", "America/New_York", 40.7128, -74.0060),
            new Preset("Uzbekistan", "UZ", "43404", "Beeline UZ", "uz-UZ", "Asia/Tashkent", 41.2995, 69.2401),
            new Preset("Vietnam", "VN", "45204", "Viettel", "vi-VN", "Asia/Ho_Chi_Minh", 10.8231, 106.6297)
    ));

    public static Preset findByIso(String isoCode) {
        if (isoCode == null) return null;
        String iso = isoCode.trim().toUpperCase(Locale.ROOT);
        for (Preset preset : PRESETS) {
            if (preset.isoCode.equals(iso)) return preset;
        }
        return null;
    }

    public static String flagEmoji(String isoCode) {
        if (isoCode == null) return "";
        String iso = isoCode.trim().toUpperCase(Locale.ROOT);
        if (iso.length() != 2
                || iso.charAt(0) < 'A' || iso.charAt(0) > 'Z'
                || iso.charAt(1) < 'A' || iso.charAt(1) > 'Z') {
            return "";
        }
        return new String(Character.toChars(0x1F1E6 + (iso.charAt(0) - 'A')))
                + new String(Character.toChars(0x1F1E6 + (iso.charAt(1) - 'A')));
    }

    /** Fully resolved region values for one virtual user. */
    public static final class Config {
        public final String isoCode;        // upper case, e.g. DE
        public final String countryName;    // preset name or iso
        public final String operatorCode;   // MCC+MNC
        public final String operatorName;
        public final String languageTag;    // BCP-47, e.g. de-DE
        public final String timeZoneId;     // IANA, e.g. Europe/Berlin
        public final double latitude;
        public final double longitude;
        public final boolean languageFollow;
        public final boolean timeZoneFollow;
        public final boolean gpsFollow;

        Config(String isoCode, String countryName, String operatorCode,
               String operatorName, String languageTag, String timeZoneId,
               double latitude, double longitude,
               boolean languageFollow, boolean timeZoneFollow, boolean gpsFollow) {
            this.isoCode = isoCode;
            this.countryName = countryName;
            this.operatorCode = operatorCode;
            this.operatorName = operatorName;
            this.languageTag = languageTag;
            this.timeZoneId = timeZoneId;
            this.latitude = latitude;
            this.longitude = longitude;
            this.languageFollow = languageFollow;
            this.timeZoneFollow = timeZoneFollow;
            this.gpsFollow = gpsFollow;
        }

        public String describe() {
            return "preset=" + isoCode + " (" + countryName + ")"
                    + " sim=" + operatorCode + "/" + operatorName
                    + " lang=" + languageTag + (languageFollow ? " (follow)" : " (custom)")
                    + " tz=" + timeZoneId + (timeZoneFollow ? " (follow)" : " (custom)")
                    + " gps=" + latitude + "," + longitude
                    + (gpsFollow ? " (follow)" : " (custom)");
        }
    }

    /**
     * Resolve settings the way Toki does: preset values by default,
     * custom operator/language/timezone/coordinates when provided,
     * Tokyo defaults for unknown ISO codes (en-US / UTC fallbacks for
     * language/timezone resolvers).
     */
    public static Config resolve(int userId) {
        String iso = TokiSettings.getRegionIso(userId);
        if (iso == null || iso.trim().length() != 2) iso = "JP";
        iso = iso.trim().toUpperCase(Locale.ROOT);
        Preset preset = findByIso(iso);

        String customCode = TokiSettings.getRegionCustom(userId, "sim_operator_code", "");
        String customName = TokiSettings.getRegionCustom(userId, "sim_operator_name", "");
        String operatorCode = !customCode.trim().isEmpty()
                ? customCode.trim()
                : (preset != null ? preset.operatorCode : "00000");
        String operatorName = !customName.trim().isEmpty()
                ? customName.trim()
                : (preset != null ? preset.operatorName : iso + " Carrier");

        boolean languageFollow = TokiSettings.isRegionFollow(userId, "language_follow_region");
        String language = languageFollow
                ? (preset != null ? preset.language : "en-US")
                : nonBlank(TokiSettings.getRegionCustom(userId, "custom_language", ""), "ja-JP");

        boolean timeZoneFollow = TokiSettings.isRegionFollow(userId, "timezone_follow_region");
        String timeZone = timeZoneFollow
                ? (preset != null ? preset.timeZone : "UTC")
                : nonBlank(TokiSettings.getRegionCustom(userId, "custom_timezone", ""), "Asia/Tokyo");

        boolean gpsFollow = TokiSettings.isRegionFollow(userId, "gps_follow_region");
        double latitude = gpsFollow
                ? (preset != null ? preset.latitude : 35.6762)
                : parseDouble(TokiSettings.getRegionCustom(userId, "custom_latitude", ""), 35.6762);
        double longitude = gpsFollow
                ? (preset != null ? preset.longitude : 139.6503)
                : parseDouble(TokiSettings.getRegionCustom(userId, "custom_longitude", ""), 139.6503);

        return new Config(iso, preset != null ? preset.englishName : iso,
                operatorCode, operatorName, language, timeZone,
                latitude, longitude, languageFollow, timeZoneFollow, gpsFollow);
    }

    private static String nonBlank(String value, String fallback) {
        return value == null || value.trim().isEmpty() ? fallback : value.trim();
    }

    private static double parseDouble(String value, double fallback) {
        try {
            return Double.parseDouble(value.trim());
        } catch (Throwable failure) {
            return fallback;
        }
    }

    // ---- SIM / carrier ----------------------------------------------------
    // Toki SimHook: hook every TelephonyManager overload by name so
    // subId variants are covered too.

    private static final AtomicBoolean SIM_SAMPLE_LOGGED = new AtomicBoolean(false);

    public static String installSim(ModuleXposedInterface xposed, Config config,
                                    Logger logger) {
        final String countryIso = config.isoCode.toLowerCase(Locale.ROOT);
        int hooks = 0;
        for (Method method : TelephonyManager.class.getDeclaredMethods()) {
            if (Modifier.isAbstract(method.getModifiers())) continue;
            final Object value;
            switch (method.getName()) {
                case "getSimCountryIso":
                case "getNetworkCountryIso":
                    value = countryIso;
                    break;
                case "getSimOperator":
                case "getNetworkOperator":
                    value = config.operatorCode;
                    break;
                case "getSimOperatorName":
                case "getNetworkOperatorName":
                    value = config.operatorName;
                    break;
                case "getSimState":
                    value = TelephonyManager.SIM_STATE_READY;
                    break;
                case "hasIccCard":
                    value = Boolean.TRUE;
                    break;
                case "getPhoneType":
                    value = TelephonyManager.PHONE_TYPE_GSM;
                    break;
                default:
                    continue;
            }
            final String methodName = method.getName();
            try {
                method.setAccessible(true);
                xposed.hook(method).setId("toki_region_sim_" + methodName
                        + "_" + method.getParameterCount()).intercept(chain -> {
                    if (SIM_SAMPLE_LOGGED.compareAndSet(false, true)) {
                        logger.log("Toki region_sim sample: TelephonyManager."
                                + methodName + "() -> " + value);
                    }
                    return value;
                });
                hooks++;
            } catch (Throwable failure) {
                logger.log("Toki region_sim hook skipped: " + methodName
                        + " (" + failure.getClass().getSimpleName() + ")");
            }
        }
        if (hooks == 0) throw new IllegalStateException("No TelephonyManager hooks installed");
        return hooks + " TelephonyManager hooks -> " + countryIso + "/"
                + config.operatorCode + "/" + config.operatorName;
    }

    // ---- Language -----------------------------------------------------------
    // Toki LocaleHook: intercept Locale.getDefault (business layer)
    // but return the real system LocaleList from
    // LocaleList.getDefault/getAdjustedDefault (layout protection),
    // and never call Locale.setDefault (JNI propagation breaks
    // Minikin font fallback).

    private static final AtomicBoolean LANGUAGE_SAMPLE_LOGGED = new AtomicBoolean(false);

    public static String installLanguage(ModuleXposedInterface xposed, Config config,
                                         Logger logger) {
        // Capture the real LocaleList before any hook is installed.
        final android.os.LocaleList realLocaleList = android.os.LocaleList.getDefault();
        final Locale activeLocale = Locale.forLanguageTag(
                config.languageTag.replace('_', '-'));
        int hooks = 0;
        for (Method method : Locale.class.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            if (!"getDefault".equals(method.getName())) continue;
            try {
                method.setAccessible(true);
                xposed.hook(method).setId("toki_region_locale_getDefault_"
                        + method.getParameterCount()).intercept(chain -> {
                    if (LANGUAGE_SAMPLE_LOGGED.compareAndSet(false, true)) {
                        logger.log("Toki region_language sample: Locale.getDefault() -> "
                                + activeLocale + " (real LocaleList kept: "
                                + realLocaleList + ")");
                    }
                    return activeLocale;
                });
                hooks++;
            } catch (Throwable failure) {
                logger.log("Toki region_language hook skipped: Locale.getDefault"
                        + " (" + failure.getClass().getSimpleName() + ")");
            }
        }
        for (Method method : android.os.LocaleList.class.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            if (!"getDefault".equals(method.getName())
                    && !"getAdjustedDefault".equals(method.getName())) continue;
            try {
                method.setAccessible(true);
                xposed.hook(method).setId("toki_region_localelist_" + method.getName())
                        .intercept(chain -> realLocaleList);
                hooks++;
            } catch (Throwable failure) {
                logger.log("Toki region_language hook skipped: LocaleList."
                        + method.getName()
                        + " (" + failure.getClass().getSimpleName() + ")");
            }
        }
        if (hooks == 0) throw new IllegalStateException("No Locale hooks installed");
        return hooks + " Locale/LocaleList hooks -> " + config.languageTag;
    }

    // ---- Timezone -------------------------------------------------------------
    // Toki TimeZoneHook: TimeZone.setDefault plus getDefault hooks on
    // java.util.TimeZone, java.time.ZoneId and android.icu.util.TimeZone.

    private static final AtomicBoolean TIMEZONE_SAMPLE_LOGGED = new AtomicBoolean(false);

    /** Apply without hooks (works even if LSPlant is unavailable). */
    public static void applyTimeZoneDefault(Config config) {
        TimeZone.setDefault(TimeZone.getTimeZone(config.timeZoneId));
        System.setProperty("user.timezone", config.timeZoneId);
    }

    public static String installTimeZone(ModuleXposedInterface xposed, Config config,
                                         Logger logger) {
        applyTimeZoneDefault(config);
        final TimeZone activeTimeZone = TimeZone.getTimeZone(config.timeZoneId);
        final ZoneId activeZoneId = ZoneId.of(config.timeZoneId);
        int hooks = 0;
        hooks += hookStatic(xposed, TimeZone.class, "getDefault", activeTimeZone,
                "toki_region_timezone", logger);
        hooks += hookStatic(xposed, ZoneId.class, "systemDefault", activeZoneId,
                "toki_region_zoneid", logger);
        try {
            Object icuTimeZone = android.icu.util.TimeZone.getTimeZone(config.timeZoneId);
            hooks += hookStatic(xposed, android.icu.util.TimeZone.class, "getDefault",
                    icuTimeZone, "toki_region_icu_timezone", logger);
        } catch (Throwable failure) {
            logger.log("Toki region_timezone: ICU timezone unavailable ("
                    + failure.getClass().getSimpleName() + ")");
        }
        if (!TIMEZONE_SAMPLE_LOGGED.get()) {
            // Sample from our own call site: after hooks, getDefault
            // must report the spoofed zone.
            logger.log("Toki region_timezone sample: TimeZone.getDefault() -> "
                    + TimeZone.getDefault().getID());
            TIMEZONE_SAMPLE_LOGGED.set(true);
        }
        return hooks + " timezone hooks + setDefault -> " + config.timeZoneId;
    }

    private static int hookStatic(ModuleXposedInterface xposed, Class<?> clazz,
                                  String methodName, Object value, String id,
                                  Logger logger) {
        int hooks = 0;
        for (Method method : clazz.getDeclaredMethods()) {
            if (!Modifier.isStatic(method.getModifiers())) continue;
            if (!methodName.equals(method.getName())) continue;
            if (method.getParameterCount() != 0) continue;
            try {
                method.setAccessible(true);
                xposed.hook(method).setId(id).intercept(chain -> value);
                hooks++;
            } catch (Throwable failure) {
                logger.log("Toki region hook skipped: " + clazz.getSimpleName()
                        + "." + methodName
                        + " (" + failure.getClass().getSimpleName() + ")");
            }
        }
        return hooks;
    }

    // ---- GPS ------------------------------------------------------------------
    // Toki GpsHook: Location latitude/longitude getters, mock-provider
    // flag forced false, LocationManager.getLastKnownLocation mutated
    // or synthesized. The (String, LastLocationRequest) overload and
    // Location.isMock() are covered too so Android 13 callers cannot
    // bypass the spoof.

    private static final AtomicBoolean GPS_SAMPLE_LOGGED = new AtomicBoolean(false);

    public static String installGps(ModuleXposedInterface xposed, Config config,
                                    Logger logger) {
        int hooks = 0;
        hooks += hookLocationGetter(xposed, "getLatitude", config.latitude, logger);
        hooks += hookLocationGetter(xposed, "getLongitude", config.longitude, logger);
        hooks += hookLocationGetter(xposed, "isFromMockProvider", Boolean.FALSE, logger);
        hooks += hookLocationGetter(xposed, "isMock", Boolean.FALSE, logger);

        for (Method method : LocationManager.class.getDeclaredMethods()) {
            if (Modifier.isAbstract(method.getModifiers())) continue;
            if (!"getLastKnownLocation".equals(method.getName())) continue;
            if (method.getParameterCount() < 1
                    || method.getParameterTypes()[0] != String.class) continue;
            try {
                method.setAccessible(true);
                xposed.hook(method).setId("toki_region_last_known_"
                        + method.getParameterCount()).intercept(chain -> {
                    Object providerArg = chain.getArg(0);
                    String provider = providerArg instanceof String
                            ? (String) providerArg : LocationManager.GPS_PROVIDER;
                    Location real = null;
                    try {
                        Object result = chain.proceed();
                        if (result instanceof Location) real = (Location) result;
                    } catch (Throwable ignored) {
                        // No permission / no fix: synthesize below.
                    }
                    Location spoofed = real != null ? real : createLocation(provider, config);
                    spoofed.setLatitude(config.latitude);
                    spoofed.setLongitude(config.longitude);
                    if (GPS_SAMPLE_LOGGED.compareAndSet(false, true)) {
                        logger.log("Toki region_gps sample: getLastKnownLocation("
                                + provider + ") -> " + config.latitude
                                + "," + config.longitude);
                    }
                    return spoofed;
                });
                hooks++;
            } catch (Throwable failure) {
                logger.log("Toki region_gps hook skipped: getLastKnownLocation"
                        + " (" + failure.getClass().getSimpleName() + ")");
            }
        }
        if (hooks == 0) throw new IllegalStateException("No Location hooks installed");
        return hooks + " Location/LocationManager hooks -> "
                + config.latitude + "," + config.longitude;
    }

    private static int hookLocationGetter(ModuleXposedInterface xposed, String methodName,
                                          Object value, Logger logger) {
        try {
            Method method = Location.class.getMethod(methodName);
            xposed.hook(method).setId("toki_region_location_" + methodName)
                    .intercept(chain -> value);
            return 1;
        } catch (Throwable failure) {
            logger.log("Toki region_gps hook skipped: Location." + methodName
                    + " (" + failure.getClass().getSimpleName() + ")");
            return 0;
        }
    }

    private static Location createLocation(String provider, Config config) {
        Location location = new Location(provider);
        location.setLatitude(config.latitude);
        location.setLongitude(config.longitude);
        location.setAltitude(35.0);
        location.setAccuracy(5.0f);
        location.setTime(System.currentTimeMillis());
        location.setElapsedRealtimeNanos(SystemClock.elapsedRealtimeNanos());
        return location;
    }

    private TokiRegion() {
    }
}
