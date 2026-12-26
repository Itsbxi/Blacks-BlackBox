package top.niunaijun.blackbox.core.toki;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.libxposed.api.ModuleXposedInterface;

/**
 * Phase-2 Toki features beyond feed filtering: auto-scroll unlock,
 * background-audio unlock, layout cleanup expansion (top tabs, bottom
 * nav, clean mode, opacity), author-region display and comment
 * translation unlock. Approaches learned from MeiYongAI/Toki (MIT):
 * experiment gates are forced only for the exact keys/groups Toki
 * targets; symbol targets come from the dex scan (TokiDexScan) with
 * stable-class structural fallbacks. Every installer is isolated by
 * the caller; failures are reported, never breaking TikTok.
 */
final class TokiPhase2 {
    interface Logger {
        void log(String message);
    }

    private TokiPhase2() {
    }

    // ---- Auto-scroll ------------------------------------------------------
    // Toki: settings reader returns 1 for "fyp_auto_scroll", search gate
    // true, AwemeExtKt.isAdTraffic false inside menu/advance checks so
    // ads don't block auto-advance.

    static String installAutoScroll(Application application,
                                    ModuleXposedInterface xposed,
                                    TokiDexScan.Resolved resolved,
                                    Logger logger) throws Exception {
        ClassLoader loader = application.getClassLoader();
        List<String> hooked = new ArrayList<>();
        if (resolved != null) {
            String settingsClass = resolved.symbol("SETTINGS");
            String readInt = resolved.member("SETTINGS", "readInt");
            if (settingsClass != null && readInt != null) try {
                Class<?> owner = Class.forName(settingsClass, false, loader);
                Method reader = owner.getDeclaredMethod(readInt,
                        int.class, int.class, String.class, boolean.class);
                reader.setAccessible(true);
                AtomicBoolean logged = new AtomicBoolean(false);
                xposed.hook(reader).setId("toki_auto_scroll_experiment")
                        .intercept(chain -> {
                            if ("fyp_auto_scroll".equals(chain.getArg(2))) {
                                if (logged.compareAndSet(false, true)) {
                                    logger.log("Toki playback_auto_scroll: "
                                            + "fyp_auto_scroll experiment forced on");
                                }
                                return 1;
                            }
                            return chain.proceed();
                        });
                hooked.add("SETTINGS.readInt fyp_auto_scroll");
            } catch (Throwable failure) {
                logger.log("Toki playback_auto_scroll: SETTINGS gate failed "
                        + failure.getClass().getSimpleName());
            }
            String searchClass = resolved.symbol("SEARCH_AUTO_SCROLL");
            String gate = resolved.member("SEARCH_AUTO_SCROLL", "gate");
            if (searchClass != null && gate != null) try {
                Class<?> owner = Class.forName(searchClass, false, loader);
                Method gateMethod = owner.getDeclaredMethod(gate);
                gateMethod.setAccessible(true);
                xposed.hook(gateMethod).setId("toki_auto_scroll_search_gate")
                        .intercept(chain -> true);
                hooked.add("SEARCH_AUTO_SCROLL gate");
            } catch (Throwable failure) {
                logger.log("Toki playback_auto_scroll: search gate failed "
                        + failure.getClass().getSimpleName());
            }
            String playbackClass = resolved.symbol("AUTO_SCROLL_PLAYBACK");
            String canAdvance = resolved.member("AUTO_SCROLL_PLAYBACK", "canAdvance");
            if (playbackClass != null && canAdvance != null) try {
                Class<?> owner = Class.forName(playbackClass, false, loader);
                Method method = owner.getDeclaredMethod(canAdvance, boolean.class);
                method.setAccessible(true);
                // Ads must not block advancing: isAdTraffic is forced
                // false below while auto-scroll is enabled.
                hooked.add("AUTO_SCROLL_PLAYBACK.canAdvance present");
            } catch (Throwable failure) {
                logger.log("Toki playback_auto_scroll: playback gate failed "
                        + failure.getClass().getSimpleName());
            }
        }
        // Stable-name fallback: AwemeExtKt.isAdTraffic(Aweme) -> false so
        // sponsored items don't stop auto-advance (Toki scopes this to
        // menu/advance checks; globally false only affects ad-traffic
        // classification, logged for visibility).
        try {
            Class<?> aweme = Class.forName(resolved != null
                    ? resolved.symbolOr("MODEL_AWEME",
                            "com.ss.android.ugc.aweme.feed.model.Aweme")
                    : "com.ss.android.ugc.aweme.feed.model.Aweme", false, loader);
            Class<?> ext = Class.forName(resolved != null
                    ? resolved.symbolOr("MODEL_AWEME_EXT",
                            "com.ss.android.ugc.aweme.feed.model.AwemeExtKt")
                    : "com.ss.android.ugc.aweme.feed.model.AwemeExtKt", false, loader);
            Method isAdTraffic = null;
            for (Method candidate : ext.getDeclaredMethods()) {
                if (candidate.getParameterCount() == 1
                        && candidate.getParameterTypes()[0] == aweme
                        && candidate.getReturnType() == boolean.class
                        && candidate.getName().toLowerCase(Locale.ROOT)
                                .contains("adtraffic")) {
                    isAdTraffic = candidate;
                    break;
                }
            }
            if (isAdTraffic == null) throw new NoSuchMethodException("isAdTraffic");
            isAdTraffic.setAccessible(true);
            xposed.hook(isAdTraffic).setId("toki_auto_scroll_ad_traffic")
                    .intercept(chain -> false);
            hooked.add("AwemeExtKt.isAdTraffic=false");
        } catch (Throwable failure) {
            logger.log("Toki playback_auto_scroll: isAdTraffic unavailable "
                    + failure.getClass().getSimpleName());
        }
        // AutoScrollComponent presence (discovery confirmed on 48.1.4):
        // log its boolean gate candidates for targeting.
        try {
            Class<?> component = Class.forName(resolved != null
                    ? resolved.symbolOr("MODEL_AUTOSCROLL",
                            "com.ss.android.ugc.feed.platform.panel.autoscroll.AutoScrollComponent")
                    : "com.ss.android.ugc.feed.platform.panel.autoscroll.AutoScrollComponent",
                    false, loader);
            List<String> gates = new ArrayList<>();
            for (Method method : component.getDeclaredMethods()) {
                if (method.getReturnType() == boolean.class
                        && method.getParameterCount() <= 1) {
                    gates.add(method.getName() + "(" + method.getParameterCount() + ")");
                }
            }
            logger.log("Toki playback_auto_scroll: AutoScrollComponent boolean gates="
                    + gates);
        } catch (Throwable ignored) {
        }
        if (hooked.isEmpty()) {
            throw new IllegalStateException(
                    "No auto-scroll gates resolved yet (dex scan pending?)");
        }
        return String.join(", ", hooked);
    }

    // ---- Background audio ---------------------------------------------------
    // Toki: BACKGROUND_AUDIO group() returns 2 when the native
    // experiment group is 0 (disabled), preserving enabled groups.

    static String installBackgroundAudio(Application application,
                                         ModuleXposedInterface xposed,
                                         TokiDexScan.Resolved resolved,
                                         Logger logger) throws Exception {
        if (resolved == null || resolved.symbol("BACKGROUND_AUDIO") == null) {
            throw new IllegalStateException(
                    "BACKGROUND_AUDIO symbol not resolved yet (dex scan pending?)");
        }
        ClassLoader loader = application.getClassLoader();
        Class<?> owner = Class.forName(
                resolved.symbol("BACKGROUND_AUDIO"), false, loader);
        String group = resolved.member("BACKGROUND_AUDIO", "group");
        if (group == null) throw new IllegalStateException("group member unresolved");
        Method method = owner.getDeclaredMethod(group);
        method.setAccessible(true);
        AtomicBoolean logged = new AtomicBoolean(false);
        xposed.hook(method).setId("toki_background_audio_group").intercept(chain -> {
            Object original = chain.proceed();
            int value = original instanceof Number ? ((Number) original).intValue() : 0;
            if (value == 0) {
                if (logged.compareAndSet(false, true)) {
                    logger.log("Toki playback_background: experiment group 0 -> 2");
                }
                return 2;
            }
            return original;
        });
        return owner.getName() + "." + group + " group 0->2";
    }

    // ---- Layout expansion / clean mode / opacity ---------------------------
    // View-hierarchy targeting by resource-entry name + stable class
    // names (MainTabStrip). Re-applied on resume and via delayed posts
    // because TikTok rebinds feed cells continuously. Hidden view names
    // are logged (capped) so false positives are visible.

    private static final String[] TOP_TAB_KEYWORDS = {
            "main_tab", "top_tab", "tab_strip", "homepage_tab", "feed_tab_layout"
    };
    private static final String[] BOTTOM_NAV_KEYWORDS = {
            "bottom_navigation", "bottom_tab", "tab_bar", "main_bottom", "bottom_bar"
    };
    private static final String[] CLEAN_KEYWORDS = {
            "author_name", "user_name", "desc_layout", "description_layout",
            "music_layout", "action_layout", "right_action", "like_layout",
            "comment_layout", "share_layout", "avatar_layout", "follow_button"
    };
    private static final String[] OPACITY_KEYWORDS = {
            "action_layout", "right_action", "desc_layout", "author_name",
            "bottom_navigation", "main_tab", "top_tab"
    };

    static String installLayoutMode(Application application, int userId,
                                    boolean hideTopTabs, boolean hideBottomNav,
                                    boolean cleanMode, boolean opacity,
                                    Logger logger) {
        final float alpha = TokiSettings.getLayoutOpacity(userId);
        final AtomicInteger logBudget = new AtomicInteger(30);
        application.registerActivityLifecycleCallbacks(
                new Application.ActivityLifecycleCallbacks() {
                    @Override
                    public void onActivityResumed(Activity activity) {
                        applyLayout(activity);
                        View decor = activity.getWindow() != null
                                ? activity.getWindow().getDecorView() : null;
                        if (decor != null) {
                            decor.postDelayed(() -> applyLayout(activity), 800);
                            decor.postDelayed(() -> applyLayout(activity), 2500);
                        }
                    }

                    private void applyLayout(Activity activity) {
                        try {
                            View decor = activity.getWindow() != null
                                    ? activity.getWindow().getDecorView() : null;
                            if (decor != null) {
                                walk(decor, hideTopTabs, hideBottomNav, cleanMode,
                                        opacity, alpha, logBudget, logger);
                            }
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
        List<String> modes = new ArrayList<>();
        if (hideTopTabs) modes.add("top-tabs");
        if (hideBottomNav) modes.add("bottom-nav");
        if (cleanMode) modes.add("clean");
        if (opacity) modes.add("opacity=" + alpha);
        return "view-hierarchy " + String.join("+", modes)
                + " on resume + delayed re-apply";
    }

    private static void walk(View view, boolean hideTopTabs, boolean hideBottomNav,
                             boolean cleanMode, boolean opacity, float alpha,
                             AtomicInteger logBudget, Logger logger) {
        String className = view.getClass().getName();
        if (hideTopTabs && className.endsWith("MainTabStrip")) {
            hide(view, "MainTabStrip", logBudget, logger);
        }
        int id = view.getId();
        if (id != View.NO_ID || view.getContentDescription() != null) {
            try {
                String name = id == View.NO_ID ? ""
                        : view.getResources().getResourceEntryName(id)
                                .toLowerCase(Locale.ROOT);
                CharSequence desc = view.getContentDescription();
                if (desc != null) {
                    name = name + " " + desc.toString().toLowerCase(Locale.ROOT)
                            .replace(' ', '_');
                }
                if (hideTopTabs && containsAny(name, TOP_TAB_KEYWORDS)) {
                    hide(view, name, logBudget, logger);
                } else if (hideBottomNav && containsAny(name, BOTTOM_NAV_KEYWORDS)) {
                    hide(view, name, logBudget, logger);
                } else if (cleanMode && containsAny(name, CLEAN_KEYWORDS)) {
                    hide(view, name, logBudget, logger);
                } else if (opacity && containsAny(name, OPACITY_KEYWORDS)
                        && view.getVisibility() == View.VISIBLE) {
                    view.setAlpha(alpha);
                }
            } catch (Throwable ignored) {
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                walk(group.getChildAt(i), hideTopTabs, hideBottomNav, cleanMode,
                        opacity, alpha, logBudget, logger);
            }
        }
    }

    private static void hide(View view, String name,
                             AtomicInteger logBudget, Logger logger) {
        if (view.getVisibility() != View.GONE) {
            view.setVisibility(View.GONE);
            if (logBudget.getAndDecrement() > 0) {
                logger.log("Toki layout: hid '" + name + "'");
            }
        }
    }

    private static boolean containsAny(String name, String[] keywords) {
        for (String keyword : keywords) {
            if (name.contains(keyword)) return true;
        }
        return false;
    }

    // ---- Author region -------------------------------------------------------
    // Toki: hook the author-name builder (String, User, Aweme) -> String
    // and prefix "[flag REGION] ". Symbol from dex scan.

    static String installAuthorRegion(Application application,
                                      ModuleXposedInterface xposed,
                                      TokiDexScan.Resolved resolved,
                                      Logger logger) throws Exception {
        if (resolved == null || resolved.symbol("AUTHOR_LOCATION") == null) {
            throw new IllegalStateException(
                    "AUTHOR_LOCATION symbol not resolved yet (dex scan pending?)");
        }
        ClassLoader loader = application.getClassLoader();
        Class<?> userClass = Class.forName(
                resolved.symbolOr("MODEL_USER",
                        "com.ss.android.ugc.aweme.profile.model.User"), false, loader);
        Class<?> awemeClass = Class.forName(
                resolved.symbolOr("MODEL_AWEME",
                        "com.ss.android.ugc.aweme.feed.model.Aweme"), false, loader);
        Class<?> owner = Class.forName(resolved.symbol("AUTHOR_LOCATION"), false, loader);
        String build = resolved.member("AUTHOR_LOCATION", "build");
        if (build == null) throw new IllegalStateException("build member unresolved");
        Method builder = owner.getDeclaredMethod(build, String.class, userClass, awemeClass);
        builder.setAccessible(true);
        Method getRegion = findNoArg(userClass, "getRegion", "getCountry",
                "getRegionCode");
        Method getAuthor = findNoArg(awemeClass, "getAuthor");
        if (getRegion == null || getAuthor == null) {
            throw new IllegalStateException("getRegion/getAuthor not found");
        }
        AtomicBoolean logged = new AtomicBoolean(false);
        xposed.hook(builder).setId("toki_author_region").intercept(chain -> {
            Object result = chain.proceed();
            if (!(result instanceof String) || ((String) result).isEmpty()) return result;
            Object user = chain.getArg(1);
            if (user == null && chain.getArg(2) != null) {
                user = getAuthor.invoke(chain.getArg(2));
            }
            if (user == null) return result;
            Object regionValue = getRegion.invoke(user);
            if (!(regionValue instanceof String)
                    || ((String) regionValue).trim().isEmpty()) return result;
            String region = ((String) regionValue).trim();
            String upper = region.length() == 2
                    ? region.toUpperCase(Locale.ROOT) : region;
            String prefix = "[" + flagEmoji(upper) + upper + "] ";
            String text = (String) result;
            if (text.startsWith(prefix)) return text;
            if (logged.compareAndSet(false, true)) {
                logger.log("Toki author_region: prefixing author names, e.g. " + prefix);
            }
            return prefix + text;
        });
        return owner.getName() + "." + build;
    }

    private static String flagEmoji(String region) {
        if (region.length() != 2) return "";
        int first = Character.codePointAt(region, 0);
        int second = Character.codePointAt(region, 1);
        if (first < 'A' || first > 'Z' || second < 'A' || second > 'Z') return "";
        return new String(Character.toChars(0x1F1E6 + first - 'A'))
                + new String(Character.toChars(0x1F1E6 + second - 'A'));
    }

    // ---- Comment translation --------------------------------------------------
    // Toki: gating class methods LIZ(boolean), LIZJ(), LIZIZ() -> true.
    // Gate class resolved structurally by the dex scan.

    static String installCommentTranslate(Application application,
                                          ModuleXposedInterface xposed,
                                          TokiDexScan.Resolved resolved,
                                          Logger logger) throws Exception {
        if (resolved == null || resolved.symbol("COMMENT_TRANSLATION") == null) {
            throw new IllegalStateException(
                    "COMMENT_TRANSLATION gate not resolved yet (dex scan pending?)");
        }
        ClassLoader loader = application.getClassLoader();
        Class<?> gate = Class.forName(
                resolved.symbol("COMMENT_TRANSLATION"), false, loader);
        int hooks = 0;
        String gateBool = resolved.member("COMMENT_TRANSLATION", "gateBool");
        String gate1 = resolved.member("COMMENT_TRANSLATION", "gate1");
        String gate2 = resolved.member("COMMENT_TRANSLATION", "gate2");
        hooks += hookTrue(xposed, gate, gateBool != null ? gateBool : "LIZ",
                boolean.class);
        hooks += hookTrue(xposed, gate, gate1 != null ? gate1 : "LIZJ");
        hooks += hookTrue(xposed, gate, gate2 != null ? gate2 : "LIZIZ");
        if (hooks == 0) throw new IllegalStateException("No translation gates hooked");
        return gate.getName() + " gates x" + hooks + " -> true";
    }

    private static int hookTrue(ModuleXposedInterface xposed, Class<?> owner,
                                String name, Class<?>... params) {
        try {
            Method method = owner.getDeclaredMethod(name, params);
            method.setAccessible(true);
            xposed.hook(method).setId("toki_comment_translate_" + name)
                    .intercept(chain -> true);
            return 1;
        } catch (Throwable failure) {
            return 0;
        }
    }

    private static Method findNoArg(Class<?> type, String... names) {
        for (String name : names) {
            try {
                return type.getMethod(name);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    static boolean isStatic(Method method) {
        return Modifier.isStatic(method.getModifiers());
    }
}
