package top.niunaijun.blackbox.core.toki;

import android.app.Application;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import io.github.libxposed.api.ModuleXposedInterface;

/**
 * Phase-2 feed filtering, reimplemented from Toki's approach
 * (MeiYongAI/Toki, MIT): one policy applied at every data-admission
 * point — network response (FeedApi), response model (FeedItemList
 * setItems), cold/preloaded cache and recommend model/adapter when
 * the dex scan resolves them, plus runtime adapter discovery via
 * RecyclerView.setAdapter. Ads are filtered on every page; content
 * rules only on For You (scope from feed type / adapter event type;
 * unknown scope = ads only, except the response-model hook which is
 * feed data by construction and applies the full policy).
 */
final class TokiFeedFilter {
    interface Logger {
        void log(String message);
    }

    enum Scope {FOR_YOU, OTHER_FEED, OUTSIDE_FEED}

    static final class Policy {
        boolean removeAds;
        boolean removeLive;
        boolean removePhoto;
        boolean removeAi;
        boolean removeCards;
        boolean removeOffline;
        long viewsMin, viewsMax, likesMin, likesMax;
        long durationMinMs, durationMaxMs;
        List<String> descKeywords = Collections.emptyList();
        List<String> tagKeywords = Collections.emptyList();
        List<String> authorKeywords = Collections.emptyList();

        boolean anyContentRule() {
            return removeLive || removePhoto || removeAi || removeCards || removeOffline
                    || viewsMin > 0 || viewsMax > 0 || likesMin > 0 || likesMax > 0
                    || durationMinMs > 0 || durationMaxMs > 0
                    || !descKeywords.isEmpty() || !tagKeywords.isEmpty()
                    || !authorKeywords.isEmpty();
        }

        boolean applies(Scope scope) {
            return removeAds || (scope == Scope.FOR_YOU && anyContentRule());
        }
    }

    private final Application application;
    private final int userId;
    private final ModuleXposedInterface xposed;
    private final Logger logger;
    private final Policy policy;
    private final Reader reader;
    private final Map<String, AtomicLong> filteredCounts = new ConcurrentHashMap<>();
    private final AtomicLong batches = new AtomicLong();
    private final Set<Class<?>> hookedAdapters =
            Collections.newSetFromMap(new WeakHashMap<>());
    private volatile boolean countsLogged;
    private volatile TokiDexScan.Resolved resolved;
    private final Set<String> hookedSymbols = ConcurrentHashMap.newKeySet();

    private TokiFeedFilter(Application application, int userId,
                           ModuleXposedInterface xposed, Logger logger,
                           Policy policy, Reader reader) {
        this.application = application;
        this.userId = userId;
        this.xposed = xposed;
        this.logger = logger;
        this.policy = policy;
        this.reader = reader;
    }

    static Policy policyFromSettings(int userId) {
        Policy policy = new Policy();
        policy.removeAds = enabled(userId, "feed_hide_ads");
        policy.removeLive = enabled(userId, "feed_hide_live");
        policy.removePhoto = enabled(userId, "feed_hide_photo");
        policy.removeAi = enabled(userId, "feed_hide_ai");
        policy.removeCards = enabled(userId, "feed_hide_cards");
        policy.removeOffline = enabled(userId, "feed_hide_offline");
        if (enabled(userId, "feed_filter_ranges")) {
            policy.viewsMin = TokiSettings.getFeedRange(userId, "feed_views_min");
            policy.viewsMax = TokiSettings.getFeedRange(userId, "feed_views_max");
            policy.likesMin = TokiSettings.getFeedRange(userId, "feed_likes_min");
            policy.likesMax = TokiSettings.getFeedRange(userId, "feed_likes_max");
            policy.durationMinMs =
                    TokiSettings.getFeedRange(userId, "feed_duration_min_sec") * 1000L;
            policy.durationMaxMs =
                    TokiSettings.getFeedRange(userId, "feed_duration_max_sec") * 1000L;
        }
        if (enabled(userId, "feed_filter_keywords")) {
            policy.descKeywords = splitKeywords(
                    TokiSettings.getFeedKeywords(userId, "feed_keywords_desc"));
            policy.tagKeywords = splitKeywords(
                    TokiSettings.getFeedKeywords(userId, "feed_keywords_tag"));
            policy.authorKeywords = splitKeywords(
                    TokiSettings.getFeedKeywords(userId, "feed_keywords_author"));
        }
        return policy;
    }

    private static boolean enabled(int userId, String featureId) {
        for (TokiSettings.Feature feature : TokiSettings.FEATURES) {
            if (feature.id.equals(featureId)) {
                return TokiSettings.isFeatureEnabled(userId, feature);
            }
        }
        return false;
    }

    private static List<String> splitKeywords(String raw) {
        if (raw == null || raw.trim().isEmpty()) return Collections.emptyList();
        List<String> result = new ArrayList<>();
        for (String part : raw.split("[,\\n]")) {
            String word = part.trim();
            if (!word.isEmpty()) result.add(word);
        }
        return result;
    }

    /**
     * Install all admission-point hooks available right now. Resolved
     * host symbols may be null on first launch (scan still running);
     * call again with scan results to add symbol-based hooks.
     */
    static TokiFeedFilter install(Application application, int userId,
                                  ModuleXposedInterface xposed, Logger logger,
                                  TokiDexScan.Resolved resolved) throws Exception {
        Policy policy = policyFromSettings(userId);
        Reader reader = new Reader(application.getClassLoader(), resolved, logger);
        TokiFeedFilter filter =
                new TokiFeedFilter(application, userId, xposed, logger, policy, reader);
        filter.resolved = resolved;
        List<String> points = new ArrayList<>();
        points.addAll(filter.hookNetworkAndResponse());
        points.addAll(filter.hookAdapterDiscovery());
        if (resolved != null) points.addAll(filter.hookResolvedSymbols(resolved));
        if (points.isEmpty()) {
            throw new IllegalStateException("No feed admission points hooked");
        }
        logger.log("Toki feed_filter: policy ads=" + policy.removeAds
                + " live=" + policy.removeLive + " photo=" + policy.removePhoto
                + " ai=" + policy.removeAi + " cards=" + policy.removeCards
                + " offline=" + policy.removeOffline
                + " ranges=" + (policy.viewsMin + "-" + policy.viewsMax + "/"
                        + policy.likesMin + "-" + policy.likesMax + "/"
                        + policy.durationMinMs + "-" + policy.durationMaxMs + "ms")
                + " keywords=" + policy.descKeywords.size() + "/"
                + policy.tagKeywords.size() + "/" + policy.authorKeywords.size());
        return filter;
    }

    String describePoints(List<String> points) {
        return String.join(", ", points);
    }

    // ---- Admission points -------------------------------------------------

    private List<String> hookNetworkAndResponse() {
        List<String> points = new ArrayList<>();
        ClassLoader loader = application.getClassLoader();
        TokiDexScan.Resolved res = resolved;
        Class<?> responseType = null;
        Method getItems = null;
        Method setItems = null;
        Field preloadAdsField = null;
        try {
            responseType = Class.forName(res != null
                    ? res.symbolOr("MODEL_FEED_LIST",
                            "com.ss.android.ugc.aweme.feed.model.FeedItemList")
                    : "com.ss.android.ugc.aweme.feed.model.FeedItemList", false, loader);
            getItems = findNoArg(responseType, "getItems", "getItemList", "items");
            setItems = findOneArg(responseType, List.class,
                    "setItems", "setItemList", "setData");
            for (Field field : responseType.getDeclaredFields()) {
                String lower = field.getName().toLowerCase(Locale.ROOT);
                if (List.class.isAssignableFrom(field.getType())
                        && lower.contains("preload") && lower.contains("ad")) {
                    field.setAccessible(true);
                    preloadAdsField = field;
                    break;
                }
            }
            if (setItems != null) {
                setItems.setAccessible(true);
                xposed.hook(setItems).setId("toki_feed_set_items").intercept(chain -> {
                    Object items = chain.getArg(0);
                    if (items instanceof List && policy.applies(Scope.FOR_YOU)) {
                        List<?> filtered = filterList((List<?>) items, Scope.FOR_YOU);
                        return chain.proceed(new Object[]{filtered});
                    }
                    return chain.proceed();
                });
                points.add(responseType.getSimpleName() + "." + setItems.getName());
            } else {
                logger.log("Toki feed_filter: FeedItemList setItems not found; "
                        + "network/adapter points still apply");
            }
        } catch (Throwable failure) {
            logger.log("Toki feed_filter: response-model hook failed "
                    + failure.getClass().getSimpleName() + ": " + failure.getMessage());
        }
        // Network admission isolated from response-model hook.
        try {
            if (responseType == null || getItems == null || setItems == null) {
                return points;
            }
            Class<?> api = Class.forName(res != null
                    ? res.symbolOr("MODEL_FEED_API",
                            "com.ss.android.ugc.aweme.feed.api.FeedApi")
                    : "com.ss.android.ugc.aweme.feed.api.FeedApi", false, loader);
            final Method getItemsFinal = getItems;
            final Method setItemsFinal = setItems;
            final Field preloadFinal = preloadAdsField;
            int networkHooks = 0;
            for (Method method : api.getDeclaredMethods()) {
                if (method.getReturnType() != responseType
                        || method.getParameterCount() != 1) continue;
                method.setAccessible(true);
                final Field feedTypeField = findFeedTypeField(method.getParameterTypes()[0]);
                xposed.hook(method).setId("toki_feed_network_" + method.getName())
                        .intercept(chain -> {
                            Object response = chain.proceed();
                            if (response == null) return null;
                            Scope scope = Scope.FOR_YOU;
                            if (feedTypeField != null && chain.getArg(0) != null) {
                                try {
                                    scope = feedTypeField.getInt(chain.getArg(0)) == 0
                                            ? Scope.FOR_YOU : Scope.OTHER_FEED;
                                } catch (Throwable ignored) {
                                }
                            }
                            if (!policy.applies(scope)) return response;
                            Object items = getItemsFinal.invoke(response);
                            if (items instanceof List) {
                                setItemsFinal.invoke(response,
                                        filterList((List<?>) items, scope));
                            }
                            if (preloadFinal != null) {
                                Object ads = preloadFinal.get(response);
                                if (ads instanceof List) {
                                    preloadFinal.set(response,
                                            filterList((List<?>) ads, scope));
                                }
                            }
                            return response;
                        });
                networkHooks++;
                logger.log("Toki feed_filter: hooked FeedApi." + method.getName()
                        + " feedTypeField=" + (feedTypeField == null
                                ? "none (assuming For You)" : feedTypeField.getName()));
            }
            if (networkHooks > 0) points.add("FeedApi network x" + networkHooks);
        } catch (Throwable failure) {
            logger.log("Toki feed_filter: network hook failed "
                    + failure.getClass().getSimpleName() + ": " + failure.getMessage());
        }
        return points;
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

    private static Method findOneArg(Class<?> type, Class<?> param, String... names) {
        for (String name : names) {
            try {
                return type.getMethod(name, param);
            } catch (Throwable ignored) {
            }
        }
        return null;
    }

    private Field findFeedTypeField(Class<?> requestType) {
        try {
            Field field = requestType.getDeclaredField("LIZ");
            if (field.getType() == int.class) {
                field.setAccessible(true);
                return field;
            }
        } catch (Throwable ignored) {
        }
        // Fallback: first int field (logged by caller via name).
        for (Field field : requestType.getDeclaredFields()) {
            if (field.getType() == int.class && !Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true);
                return field;
            }
        }
        return null;
    }

    /**
     * Runtime adapter discovery: when a RecyclerView gets an adapter
     * whose class structurally matches TikTok's feed adapter
     * (setData(List) + BaseFeedPageParams field), hook its admission
     * methods by signature. Covers builds where the dex scan has not
     * resolved FEED_ADAPTER yet.
     */
    private List<String> hookAdapterDiscovery() {
        List<String> points = new ArrayList<>();
        try {
            Class<?> recyclerView = Class.forName(
                    "androidx.recyclerview.widget.RecyclerView", false,
                    application.getClassLoader());
            Class<?> adapterType = Class.forName(
                    "androidx.recyclerview.widget.RecyclerView$Adapter", false,
                    application.getClassLoader());
            Method setAdapter = recyclerView.getMethod("setAdapter", adapterType);
            xposed.hook(setAdapter).setId("toki_feed_adapter_discovery")
                    .intercept(chain -> {
                        Object adapter = chain.getArg(0);
                        if (adapter != null) maybeHookAdapter(adapter.getClass());
                        return chain.proceed();
                    });
            points.add("RecyclerView adapter discovery");
        } catch (Throwable failure) {
            logger.log("Toki feed_filter: adapter discovery unavailable "
                    + failure.getClass().getSimpleName());
        }
        return points;
    }

    private void maybeHookAdapter(Class<?> adapterClass) {
        synchronized (hookedAdapters) {
            if (hookedAdapters.contains(adapterClass)) return;
            hookedAdapters.add(adapterClass);
        }
        try {
            ClassLoader loader = application.getClassLoader();
            Class<?> paramsType = null;
            try {
                paramsType = Class.forName(resolved != null
                        ? resolved.symbolOr("MODEL_FEED_PARAMS",
                                "com.ss.android.ugc.aweme.feed.model.BaseFeedPageParams")
                        : "com.ss.android.ugc.aweme.feed.model.BaseFeedPageParams",
                        false, loader);
            } catch (Throwable ignored) {
            }
            Field pageParams = null;
            for (Class<?> type = adapterClass; type != null; type = type.getSuperclass()) {
                for (Field field : type.getDeclaredFields()) {
                    // Exact params type, or structural: field type has
                    // a no-arg getEventType() (params class renamed).
                    if ((paramsType != null && field.getType() == paramsType)
                            || hasNoArgMethod(field.getType(), "getEventType")) {
                        pageParams = field;
                        break;
                    }
                }
                if (pageParams != null) break;
            }
            if (pageParams == null) return;
            pageParams.setAccessible(true);
            Method setData = findMethod(adapterClass, "setData", List.class);
            if (setData == null) setData = findMethod(adapterClass, "setItems", List.class);
            if (setData == null) setData = findMethod(adapterClass, "updateData", List.class);
            if (setData == null) return;
            Method eventType = pageParams.getType().getMethod("getEventType");
            final Field paramsField = pageParams;
            setData.setAccessible(true);
            xposed.hook(setData).setId("toki_feed_adapter_setdata_"
                    + adapterClass.getSimpleName()).intercept(chain -> {
                Scope scope = scopeOf(chain.getThisObject(), paramsField, eventType);
                Object items = chain.getArg(0);
                if (items instanceof List && policy.applies(scope)) {
                    return chain.proceed(new Object[]{
                            filterList((List<?>) items, scope)});
                }
                return chain.proceed();
            });
            // Single-item admission: (int, Aweme) void methods.
            int singles = 0;
            for (Method method : adapterClass.getDeclaredMethods()) {
                if (method.getParameterCount() == 2
                        && method.getParameterTypes()[0] == int.class
                        && method.getParameterTypes()[1] == reader.awemeType
                        && method.getReturnType() == void.class) {
                    method.setAccessible(true);
                    xposed.hook(method).setId("toki_feed_adapter_single_"
                            + adapterClass.getSimpleName() + "_" + method.getName())
                            .intercept(chain -> {
                                Scope scope = scopeOf(chain.getThisObject(),
                                        paramsField, eventType);
                                Object item = chain.getArg(1);
                                if (item != null && policy.applies(scope)) {
                                    String reason = reason(reader.read(item, scope), scope);
                                    if (reason != null) {
                                        countFiltered(reason);
                                        return null;
                                    }
                                }
                                return chain.proceed();
                            });
                    singles++;
                }
            }
            logger.log("Toki feed_filter: adapter discovered " + adapterClass.getName()
                    + " setData + " + singles + " single-item method(s) hooked");
        } catch (Throwable failure) {
            logger.log("Toki feed_filter: adapter hook failed for "
                    + adapterClass.getName() + " " + failure.getClass().getSimpleName());
        }
    }

    private Scope scopeOf(Object adapter, Field paramsField, Method eventType) {
        try {
            Object params = paramsField.get(adapter);
            if (params == null) return Scope.OUTSIDE_FEED;
            Object event = eventType.invoke(params);
            return scopeFromEventType(event == null ? null : event.toString());
        } catch (Throwable failure) {
            return Scope.OUTSIDE_FEED;
        }
    }

    static Scope scopeFromEventType(String eventType) {
        if (eventType == null) return Scope.OUTSIDE_FEED;
        switch (eventType) {
            case "homepage_hot":
                return Scope.FOR_YOU;
            case "homepage_follow":
            case "homepage_friends":
            case "homepage_nearby":
            case "homepage_long_video":
            case "homepage_popular":
            case "homepage_now":
            case "homepage_explore":
            case "homepage_series":
            case "general_search":
            case "challenge_from":
                return Scope.OTHER_FEED;
            default:
                return Scope.OUTSIDE_FEED;
        }
    }

    private static boolean hasNoArgMethod(Class<?> type, String name) {
        try {
            type.getMethod(name);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Method findMethod(Class<?> type, String name, Class<?>... params) {
        for (Class<?> current = type; current != null; current = current.getSuperclass()) {
            try {
                return current.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    /** Symbol-based admission points from the dex scan (Toki parity). */
    List<String> hookResolvedSymbols(TokiDexScan.Resolved resolved) {
        this.resolved = resolved;
        List<String> points = new ArrayList<>();
        ClassLoader loader = application.getClassLoader();
        // Cold/preloaded cache reads returning FeedItemList.
        for (String symbol : Arrays.asList("COLD_FEED", "PRELOADED_FEED")) {
            if (!hookedSymbols.add(symbol)) continue;
            try {
                String className = resolved.symbol(symbol);
                String member = resolved.member(symbol, "read");
                if (className == null || member == null) continue;
                Class<?> owner = Class.forName(className, false, loader);
                for (Method method : owner.getDeclaredMethods()) {
                    if (!method.getName().equals(member)
                            || method.getParameterCount() != 0) continue;
                    method.setAccessible(true);
                    xposed.hook(method).setId("toki_feed_" + symbol.toLowerCase(Locale.ROOT))
                            .intercept(chain -> {
                                Object response = chain.proceed();
                                filterResponse(response, Scope.FOR_YOU);
                                return response;
                            });
                    points.add(symbol + " cache");
                    logger.log("Toki feed_filter: hooked " + symbol + " "
                            + className + "." + member);
                }
            } catch (Throwable failure) {
                logger.log("Toki feed_filter: " + symbol + " hook failed "
                        + failure.getClass().getSimpleName());
            }
        }
        // Offline recovery gate.
        if (policy.removeOffline && hookedSymbols.add("OFFLINE_RECOVERY")) {
            try {
                String className = resolved.symbol("OFFLINE_RECOVERY");
                String member = resolved.member("OFFLINE_RECOVERY", "enabled");
                if (className != null && member != null) {
                    Class<?> owner = Class.forName(className, false, loader);
                    Method gate = owner.getDeclaredMethod(member);
                    gate.setAccessible(true);
                    xposed.hook(gate).setId("toki_feed_offline_gate")
                            .intercept(chain -> false);
                    points.add("OFFLINE_RECOVERY gate");
                }
            } catch (Throwable failure) {
                logger.log("Toki feed_filter: offline gate hook failed "
                        + failure.getClass().getSimpleName());
            }
        }
        // Recommend model writes.
        if (hookedSymbols.add("RECOMMEND_MODEL")) try {
            String className = resolved.symbol("RECOMMEND_MODEL");
            if (className != null) {
                Class<?> model = Class.forName(className, false, loader);
                int hooks = 0;
                hooks += hookModelWrite(model, "setItems",
                        new Class<?>[]{List.class}, 0);
                String append = resolved.member("RECOMMEND_MODEL", "append");
                if (append != null) {
                    hooks += hookModelWrite(model, append,
                            new Class<?>[]{List.class}, 0);
                }
                String update = resolved.member("RECOMMEND_MODEL", "update");
                if (update != null) {
                    hooks += hookModelWrite(model, update,
                            new Class<?>[]{List.class, boolean.class}, 0);
                }
                String batch = resolved.member("RECOMMEND_MODEL", "batch");
                if (batch != null) {
                    hooks += hookModelWrite(model, batch,
                            new Class<?>[]{int.class, int.class, List.class}, 2);
                }
                hooks += hookModelWrite(model, "insertItemList",
                        new Class<?>[]{List.class, int.class}, 0);
                if (hooks > 0) {
                    points.add("RECOMMEND_MODEL writes x" + hooks);
                    logger.log("Toki feed_filter: hooked RECOMMEND_MODEL "
                            + className + " writes=" + hooks);
                }
            }
        } catch (Throwable failure) {
            logger.log("Toki feed_filter: recommend model hook failed "
                    + failure.getClass().getSimpleName());
        }
        // Feed adapter by resolved symbol (in addition to discovery).
        if (hookedSymbols.add("FEED_ADAPTER")) try {
            String className = resolved.symbol("FEED_ADAPTER");
            if (className != null) {
                Class<?> adapter = Class.forName(className, false, loader);
                synchronized (hookedAdapters) {
                    hookedAdapters.remove(adapter);
                }
                maybeHookAdapter(adapter);
                points.add("FEED_ADAPTER symbol");
            }
        } catch (Throwable failure) {
            logger.log("Toki feed_filter: feed adapter symbol hook failed "
                    + failure.getClass().getSimpleName());
        }
        return points;
    }

    private int hookModelWrite(Class<?> model, String name, Class<?>[] params, int listArg) {
        try {
            Method method = findMethod(model, name, params);
            if (method == null) return 0;
            method.setAccessible(true);
            xposed.hook(method).setId("toki_feed_model_" + name).intercept(chain -> {
                Object items = chain.getArg(listArg);
                if (items instanceof List && policy.applies(Scope.FOR_YOU)) {
                    Object[] args = chain.getArgs().toArray();
                    List<?> filtered = filterList((List<?>) items, Scope.FOR_YOU);
                    if (method.getName().equals("insertItemList")
                            && !((List<?>) items).isEmpty() && filtered.isEmpty()) {
                        return false;
                    }
                    args[listArg] = filtered;
                    return chain.proceed(args);
                }
                return chain.proceed();
            });
            return 1;
        } catch (Throwable failure) {
            return 0;
        }
    }

    private void filterResponse(Object response, Scope scope) {
        if (response == null || !policy.applies(scope)) return;
        try {
            Method getItems = findNoArg(response.getClass(),
                    "getItems", "getItemList", "items");
            Method setItems = findOneArg(response.getClass(), List.class,
                    "setItems", "setItemList", "setData");
            if (getItems == null || setItems == null) return;
            Object items = getItems.invoke(response);
            if (items instanceof List) {
                setItems.invoke(response, filterList((List<?>) items, scope));
            }
        } catch (Throwable ignored) {
        }
    }

    // ---- Policy -----------------------------------------------------------

    List<Object> filterList(List<?> items, Scope scope) {
        batches.incrementAndGet();
        List<Object> accepted = new ArrayList<>(items.size());
        Map<String, Long> rejected = new java.util.LinkedHashMap<>();
        for (Object item : items) {
            if (item == null) continue;
            if (!reader.awemeType.isInstance(item)) {
                accepted.add(item);
                continue;
            }
            String reason;
            try {
                reason = reason(reader.read(item, scope), scope);
            } catch (Throwable failure) {
                // Never drop content we cannot read.
                accepted.add(item);
                continue;
            }
            if (reason == null) {
                accepted.add(item);
            } else {
                rejected.merge(reason, 1L, Long::sum);
                countFiltered(reason);
            }
        }
        if (!rejected.isEmpty()) {
            logger.log("Toki feed_filter: scope=" + scope + " in=" + items.size()
                    + " out=" + accepted.size() + " rejected=" + rejected
                    + " totals=" + countsSnapshot());
        }
        return accepted;
    }

    private void countFiltered(String reason) {
        filteredCounts.computeIfAbsent(reason, k -> new AtomicLong()).incrementAndGet();
    }

    String countsSnapshot() {
        Map<String, Long> snapshot = new java.util.TreeMap<>();
        filteredCounts.forEach((k, v) -> snapshot.put(k, v.get()));
        return snapshot.toString();
    }

    String reason(Reader.Entry entry, Scope scope) {
        if (policy.removeAds && entry.ad) return "ad";
        if (scope != Scope.FOR_YOU) return null;
        if (policy.removeCards && entry.topicCard) return "topic_card";
        if (policy.removeCards && (entry.awemeType == 4004 || entry.cardType == 49)) {
            return "creator_card";
        }
        if (policy.removeLive && entry.live) return "live";
        if (policy.removePhoto && entry.photo) return "photo";
        if (policy.removeOffline && entry.offline) return "offline";
        if (policy.removeAi && !entry.live
                && (entry.aiLabelType >= 1 && entry.aiLabelType <= 2
                        || "short_drama_aigc".equals(entry.aiCreatorSegment))) {
            return "ai_generated";
        }
        if (excludes(policy.viewsMin, policy.viewsMax, entry.views)) return "views";
        if (excludes(policy.likesMin, policy.likesMax, entry.likes)) return "likes";
        if (!entry.photo && !entry.live
                && (policy.durationMinMs > 0 || policy.durationMaxMs > 0)
                && entry.durationMs <= 0) return "duration_unknown";
        if (!entry.photo
                && excludes(policy.durationMinMs, policy.durationMaxMs, entry.durationMs)) {
            return "duration";
        }
        if (matches(Arrays.asList(entry.description, entry.contentDescription),
                policy.descKeywords, "")) return "keyword_desc";
        if (matches(entry.tags, policy.tagKeywords, "#")) return "keyword_tag";
        if (matches(entry.authors, policy.authorKeywords, "@")) return "keyword_author";
        return null;
    }

    private static boolean excludes(long min, long max, long value) {
        return (min > 0 && value < min) || (max > 0 && value > max);
    }

    private static boolean matches(List<String> values, List<String> words, String prefix) {
        for (String raw : words) {
            String word = raw.trim();
            if (word.startsWith(prefix) && !prefix.isEmpty()) {
                word = word.substring(prefix.length()).trim();
            }
            if (word.isEmpty()) continue;
            String needle = word.toLowerCase(Locale.ROOT);
            for (String value : values) {
                if (value != null
                        && value.toLowerCase(Locale.ROOT).contains(needle)) return true;
            }
        }
        return false;
    }

    // ---- Aweme model reader (stable names, Toki-informed) ----------------

    static final class Reader {
        final Class<?> awemeType;
        private final Method isAd;
        private final Method isSoftAd;
        private final Method type;
        private final Method card;
        private final Method cardType;
        private final Method lynxTemplate;
        private final Method mainChannel;
        private final Method mainUrl;
        private final Method bizChannel;
        private final Method bizUrl;
        private final Method replay;
        private final Method aigcInfo;
        private final Method aiLabelType;
        private final Method aiModeration;
        private final java.lang.reflect.Field aiCreatorSegment;
        private final Method offline;
        private final Method statistics;
        private final Method views;
        private final Method likes;
        private final Method video;
        private final Method duration;
        private final Method realDuration;
        private final Method description;
        private final Method contentDescription;
        private final Method extras;
        private final Method contentExtras;
        private final Method hashtag;
        private final Method author;
        private final Method nickname;
        private final Method handle;

        static final class Entry {
            boolean ad;
            boolean live;
            boolean photo;
            boolean offline;
            boolean topicCard;
            int awemeType;
            int cardType = -1;
            int aiLabelType;
            String aiCreatorSegment;
            long views;
            long likes;
            long durationMs;
            String description = "";
            String contentDescription = "";
            List<String> tags = Collections.emptyList();
            List<String> authors = Collections.emptyList();
        }

        Reader(ClassLoader loader, TokiDexScan.Resolved resolved,
               Logger logger) throws Exception {
            // Aweme class from structural discovery, stable name fallback.
            // Every getter is optional: one renamed getter in a TikTok
            // update disables only its own signal (logged), never the
            // whole feed filter.
            awemeType = Class.forName(resolved != null
                    ? resolved.symbolOr("MODEL_AWEME",
                            "com.ss.android.ugc.aweme.feed.model.Aweme")
                    : "com.ss.android.ugc.aweme.feed.model.Aweme", false, loader);
            isAd = optional(awemeType, logger, "isAd", "getIsAd", "isAdvertisement");
            isSoftAd = optional(awemeType, logger, "isSoftAd", "getIsSoftAd");
            type = optional(awemeType, logger, "getAwemeType", "getType");
            card = optional(awemeType, logger, "getCardInsertInfo");
            cardType = card == null ? null
                    : optional(card.getReturnType(), logger, "getCardType");
            lynxTemplate = card == null ? null
                    : optional(card.getReturnType(), logger, "getLynxTemplate");
            mainChannel = lynxTemplate == null ? null : optional(
                    lynxTemplate.getReturnType(), logger, "getMainEntranceChannel");
            mainUrl = lynxTemplate == null ? null : optional(
                    lynxTemplate.getReturnType(), logger, "getMainEntranceLynxUrl");
            bizChannel = lynxTemplate == null ? null : optional(
                    lynxTemplate.getReturnType(), logger, "getBizChannel");
            bizUrl = lynxTemplate == null ? null : optional(
                    lynxTemplate.getReturnType(), logger, "getBizDynamicUrl");
            replay = optional(awemeType, logger, "isLiveReplay", "getIsLiveReplay");
            aigcInfo = optional(awemeType, logger, "getAigcInfo");
            aiLabelType = aigcInfo == null ? null : optional(
                    aigcInfo.getReturnType(), logger, "getAIGCLabelType");
            aiModeration = optional(awemeType, logger, "getModerationAigcInfo");
            java.lang.reflect.Field segment = null;
            if (aiModeration != null) {
                try {
                    segment = aiModeration.getReturnType()
                            .getField("moderationCreatorSegment");
                } catch (Throwable ignored) {
                }
            }
            aiCreatorSegment = segment;
            Method offlineMethod = null;
            try {
                Class<?> ext = Class.forName(resolved != null
                        ? resolved.symbolOr("MODEL_AWEME_EXT",
                                "com.ss.android.ugc.aweme.feed.model.AwemeExtKt")
                        : "com.ss.android.ugc.aweme.feed.model.AwemeExtKt",
                        false, loader);
                offlineMethod = ext.getMethod("isOfflineVideo", awemeType);
            } catch (Throwable failure) {
                logger.log("Toki feed_filter: isOfflineVideo unavailable, "
                        + "offline signal off");
            }
            offline = offlineMethod;
            statistics = optional(awemeType, logger, "getStatistics");
            views = statistics == null ? null : optional(
                    statistics.getReturnType(), logger, "getPlayCount", "getViewCount");
            likes = statistics == null ? null : optional(
                    statistics.getReturnType(), logger, "getDiggCount", "getLikeCount");
            video = optional(awemeType, logger, "getVideo");
            duration = video == null ? null : optional(
                    video.getReturnType(), logger, "getDuration");
            realDuration = video == null ? null : optional(
                    video.getReturnType(), logger, "getPilotLength");
            description = optional(awemeType, logger, "getDesc", "getDescription");
            contentDescription = optional(awemeType, logger, "getContentDesc");
            extras = optional(awemeType, logger, "getTextExtra");
            contentExtras = optional(awemeType, logger, "getContentDescExtra");
            Method hashtagMethod = null;
            try {
                Class<?> textExtra = Class.forName(resolved != null
                        ? resolved.symbolOr("MODEL_TEXT_EXTRA",
                                "com.ss.android.ugc.aweme.model.TextExtraStruct")
                        : "com.ss.android.ugc.aweme.model.TextExtraStruct",
                        false, loader);
                hashtagMethod = textExtra.getMethod("getHashTagName");
            } catch (Throwable failure) {
                logger.log("Toki feed_filter: getHashTagName unavailable, "
                        + "hashtag signal off");
            }
            hashtag = hashtagMethod;
            author = optional(awemeType, logger, "getAuthor");
            nickname = author == null ? null : optional(
                    author.getReturnType(), logger, "getNickname", "getNickName");
            handle = author == null ? null : optional(
                    author.getReturnType(), logger, "getUniqueId", "getUniqueID");
        }

        private static Method optional(Class<?> type, Logger logger, String... names) {
            for (String name : names) {
                try {
                    return type.getMethod(name);
                } catch (Throwable ignored) {
                }
            }
            logger.log("Toki feed_filter: getter missing " + type.getSimpleName()
                    + "." + names[0] + " (signal off, rest still works)");
            return null;
        }

        private static Object invokeOrNull(Method method, Object target) {
            if (method == null || target == null) return null;
            try {
                return method.invoke(target);
            } catch (Throwable failure) {
                return null;
            }
        }

        private static boolean boolOrFalse(Method method, Object target) {
            Object value = invokeOrNull(method, target);
            return value instanceof Boolean && (Boolean) value;
        }

        private static int intOr(Method method, Object target, int fallback) {
            Object value = invokeOrNull(method, target);
            return value instanceof Number ? ((Number) value).intValue() : fallback;
        }

        private static long longOrZero(Method method, Object target) {
            Object value = invokeOrNull(method, target);
            return value instanceof Number ? ((Number) value).longValue() : 0L;
        }

        Entry read(Object aweme, Scope scope) throws Exception {
            Entry entry = new Entry();
            entry.ad = boolOrFalse(isAd, aweme) || boolOrFalse(isSoftAd, aweme);
            if (scope != Scope.FOR_YOU) return entry;
            entry.awemeType = intOr(type, aweme, 0);
            Object cardInfo = invokeOrNull(card, aweme);
            if (cardInfo != null) {
                entry.cardType = intOr(cardType, cardInfo, -1);
                Object template = invokeOrNull(lynxTemplate, cardInfo);
                if (template != null) {
                    entry.topicCard = isGameInterestTemplate(
                            (String) invokeOrNull(mainChannel, template),
                            (String) invokeOrNull(mainUrl, template))
                            || isGameInterestTemplate(
                                    (String) invokeOrNull(bizChannel, template),
                                    (String) invokeOrNull(bizUrl, template));
                }
            }
            if ((entry.awemeType >= 104 && entry.awemeType <= 105
                    && (entry.cardType == 34 || entry.cardType == 35
                            || entry.cardType == 38))
                    || entry.awemeType == 601) {
                entry.topicCard = true;
            }
            entry.live = entry.awemeType == 101 || boolOrFalse(replay, aweme);
            entry.photo = entry.awemeType == 150;
            entry.offline = offline != null && offlineInvoke(aweme);
            Object aiInfo = invokeOrNull(aigcInfo, aweme);
            if (aiInfo != null) {
                entry.aiLabelType = intOr(aiLabelType, aiInfo, 0);
                Object moderation = invokeOrNull(aiModeration, aweme);
                if (moderation != null && aiCreatorSegment != null) {
                    try {
                        entry.aiCreatorSegment =
                                (String) aiCreatorSegment.get(moderation);
                    } catch (Throwable ignored) {
                    }
                }
            }
            Object stats = invokeOrNull(statistics, aweme);
            if (stats != null) {
                entry.views = longOrZero(views, stats);
                entry.likes = longOrZero(likes, stats);
            }
            Object videoValue = invokeOrNull(video, aweme);
            if (videoValue != null) {
                entry.durationMs = Math.max(0L, Math.max(
                        longOrZero(duration, videoValue),
                        longOrZero(realDuration, videoValue)));
            }
            entry.description = stringOrEmpty(invokeOrNull(description, aweme));
            entry.contentDescription =
                    stringOrEmpty(invokeOrNull(contentDescription, aweme));
            List<String> tags = new ArrayList<>();
            collectTags(tags, invokeOrNull(extras, aweme));
            collectTags(tags, invokeOrNull(contentExtras, aweme));
            entry.tags = tags;
            Object user = invokeOrNull(author, aweme);
            if (user != null) {
                List<String> authors = new ArrayList<>();
                String nick = (String) invokeOrNull(nickname, user);
                String unique = (String) invokeOrNull(handle, user);
                if (nick != null) authors.add(nick);
                if (unique != null) authors.add(unique);
                entry.authors = authors;
            }
            return entry;
        }

        private boolean offlineInvoke(Object aweme) {
            try {
                Object value = offline.invoke(null, aweme);
                return value instanceof Boolean && (Boolean) value;
            } catch (Throwable failure) {
                return false;
            }
        }

        private void collectTags(List<String> tags, Object extrasList) throws Exception {
            if (extrasList instanceof List) {
                for (Object extra : (List<?>) extrasList) {
                    if (extra == null || hashtag == null) continue;
                    String tag = (String) hashtag.invoke(extra);
                    if (tag != null) tags.add(tag);
                }
            }
        }

        private static String stringOrEmpty(Object value) {
            return value == null ? "" : value.toString();
        }

        /** Game-interest card template identity (Toki FeedCardTemplate). */
        private static boolean isGameInterestTemplate(String channel, String url) {
            if (url == null || url.trim().isEmpty()) return false;
            String path = url;
            int query = path.indexOf('?');
            if (query >= 0) path = path.substring(0, query);
            while (path.startsWith("/")) path = path.substring(1);
            String resource =
                    "tiktok_live_interaction_game_fyp/pages/interest_card/template.js";
            return path.equals(resource) || path.endsWith("/" + resource)
                    || ("tiktok_live_interaction_game_fyp".equals(channel)
                            && path.equals("pages/interest_card/template.js"));
        }
    }
}
