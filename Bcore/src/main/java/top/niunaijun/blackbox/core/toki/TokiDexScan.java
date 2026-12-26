package top.niunaijun.blackbox.core.toki;

import android.app.Application;
import android.content.pm.ApplicationInfo;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Fingerprint-based host symbol resolution for built-in Toki phase 2.
 *
 * Implements Toki's method-v1 behavioral rules (signature + string /
 * call / invoke / field anchors, called-by relations, unique-candidate
 * requirement) with our own minimal DEX parser — no dexlib2/DexKit
 * dependency. Rules adapted from MeiYongAI/Toki (MIT, see
 * TokiHostRules). Results are cached keyed by dex identity
 * (entry name+size+CRC of every classes*.dex), so the scan runs once
 * per TikTok build; hooks install from cache on later launches, or
 * dynamically when the first scan finishes.
 */
final class TokiDexScan {
    /** Bump when rules/discovery change: cached results from older
     *  discovery logic are discarded and the new TikTok build (or the
     *  same build with new logic) is rescanned automatically. */
    static final int DISCOVERY_VERSION = 2;

    interface Logger {
        void log(String message);
    }

    static final class Resolved {
        final Map<String, String> symbols = new TreeMap<>(); // symbol -> class name
        final Map<String, String> members = new TreeMap<>(); // symbol.role -> method name
        final Map<String, String> errors = new TreeMap<>();
        /** symbol -> how it was found (strict/relaxed/profile + score). */
        final Map<String, String> strategies = new TreeMap<>();
        String identity = "";
        boolean fromCache;

        String symbol(String name) {
            return symbols.get(name);
        }

        String member(String symbol, String role) {
            return members.get(symbol + "." + role);
        }

        String describe() {
            return "resolved=" + symbols.keySet() + " strategies=" + strategies
                    + " errors=" + errors;
        }

        /** Discovered class for a symbol, or the stable-name fallback. */
        String symbolOr(String name, String fallback) {
            String found = symbols.get(name);
            return found != null ? found : fallback;
        }
    }

    private static final class Rule {
        String symbol;
        String signature;
        String role;
        final Set<String> anchors = new HashSet<>();
        java.util.regex.Pattern signaturePattern;
        /** Signature with TikTok-internal object types wildcarded, so a
         *  renamed model class does not kill the rule outright; the
         *  anchors then have to carry the identification. */
        java.util.regex.Pattern relaxedPattern;
        String shape;
    }

    private static final class Candidate {
        String owner;       // descriptor Lcom/foo;
        String methodName;
        String descriptor;  // name(params)return
        String role;
        String symbol;
        final Set<String> calls = new HashSet<>();
        int score;
        int matchedAnchors;
        boolean strict;
    }

    private TokiDexScan() {
    }

    // ---- Entry points ---------------------------------------------------

    static List<File> codeFiles(Application application) {
        ApplicationInfo info = application.getApplicationInfo();
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        if (info.sourceDir != null) paths.add(info.sourceDir);
        if (info.splitSourceDirs != null) paths.addAll(Arrays.asList(info.splitSourceDirs));
        // Splits sometimes fail to open via their recorded paths in the
        // guest (seen in build-37 log); the base APK directory usually
        // contains every split, so enumerate it too.
        if (info.sourceDir != null) {
            File dir = new File(info.sourceDir).getParentFile();
            File[] siblings = dir == null ? null : dir.listFiles();
            if (siblings != null) {
                for (File sibling : siblings) {
                    if (sibling.getName().endsWith(".apk")) paths.add(sibling.getAbsolutePath());
                }
            }
        }
        // TikTok hides dex in libdex_*.so ZIPs in the native lib dir.
        if (info.nativeLibraryDir != null) {
            File[] libs = new File(info.nativeLibraryDir).listFiles();
            if (libs != null) {
                for (File lib : libs) {
                    if (lib.getName().startsWith("libdex")) paths.add(lib.getAbsolutePath());
                }
            }
        }
        List<File> files = new ArrayList<>();
        for (String path : paths) {
            if (path != null) files.add(new File(path));
        }
        return files;
    }

    static String identity(List<File> files) {
        List<String> parts = new ArrayList<>();
        for (File file : files) {
            try (ZipFile zip = new ZipFile(file)) {
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                List<String> code = new ArrayList<>();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (isDexEntry(entry.getName())) {
                        code.add(entry.getName() + ":" + entry.getSize() + ":" + entry.getCrc());
                    }
                }
                if (!code.isEmpty()) {
                    java.util.Collections.sort(code);
                    parts.add(sha256(String.join("\n", code)));
                }
            } catch (Throwable ignored) {
                // Unreadable container: excluded from identity, scan logs it.
            }
        }
        java.util.Collections.sort(parts);
        return sha256(String.join("\n", parts));
    }

    private static boolean isDexEntry(String name) {
        String base = name.substring(name.lastIndexOf('/') + 1);
        return base.matches("classes([2-9]|[1-9][0-9]+)?\\.dex");
    }

    static Resolved loadCache(int userId, String identity) {
        String raw = TokiSettings.getScanCache(userId);
        if (raw == null || raw.isEmpty()) return null;
        Resolved resolved = new Resolved();
        resolved.identity = identity;
        resolved.fromCache = true;
        for (String line : raw.split("\n")) {
            String[] kv = line.split("=", 2);
            if (kv.length != 2) continue;
            if (kv[0].equals("identity")) {
                if (!kv[1].equals(identity)) return null;
            } else if (kv[0].equals("discovery")) {
                if (!kv[1].equals(String.valueOf(DISCOVERY_VERSION))) return null;
            } else if (kv[0].startsWith("strategy.")) {
                resolved.strategies.put(kv[0].substring(9), kv[1]);
            } else if (kv[0].startsWith("member.")) {
                resolved.members.put(kv[0].substring(7), kv[1]);
            } else if (kv[0].startsWith("error.")) {
                resolved.errors.put(kv[0].substring(6), kv[1]);
            } else {
                resolved.symbols.put(kv[0], kv[1]);
            }
        }
        return resolved.symbols.isEmpty() && resolved.errors.isEmpty() ? null : resolved;
    }

    static void saveCache(int userId, Resolved resolved) {
        StringBuilder out = new StringBuilder();
        out.append("identity=").append(resolved.identity).append('\n');
        out.append("discovery=").append(DISCOVERY_VERSION).append('\n');
        for (Map.Entry<String, String> e : resolved.strategies.entrySet()) {
            out.append("strategy.").append(e.getKey()).append('=')
                    .append(e.getValue().replace('\n', ' ')).append('\n');
        }
        for (Map.Entry<String, String> e : resolved.symbols.entrySet()) {
            out.append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        for (Map.Entry<String, String> e : resolved.members.entrySet()) {
            out.append("member.").append(e.getKey()).append('=').append(e.getValue()).append('\n');
        }
        for (Map.Entry<String, String> e : resolved.errors.entrySet()) {
            out.append("error.").append(e.getKey()).append('=')
                    .append(e.getValue().replace('\n', ' ')).append('\n');
        }
        TokiSettings.setScanCache(userId, out.toString());
    }

    // ---- Scan -------------------------------------------------------------

    static Resolved scan(Application application, Logger logger) {
        List<Rule> rules = parseRules();
        Map<String, List<Rule>> bySignature = new HashMap<>();
        List<Rule> patternRules = new ArrayList<>();
        Set<String> symbolsWanted = new LinkedHashSet<>();
        for (Rule rule : rules) {
            symbolsWanted.add(rule.symbol);
            if (rule.signaturePattern != null) patternRules.add(rule);
            else bySignature.computeIfAbsent(rule.signature, k -> new ArrayList<>()).add(rule);
        }
        Map<String, Set<Candidate>> candidates = new TreeMap<>();
        for (String symbol : symbolsWanted) candidates.put(symbol, new LinkedHashSet<>());
        Set<String> commentGateClasses = new LinkedHashSet<>();
        Map<String, String[]> commentGateMembers = new HashMap<>();
        Map<String, Integer> commentGateScores = new HashMap<>();
        Map<String, List<ModelCandidate>> modelCandidates = new HashMap<>();

        List<File> files = codeFiles(application);
        int dexCount = 0;
        int classCount = 0;
        int failedContainers = 0;
        for (File file : files) {
            try (ZipFile zip = new ZipFile(file)) {
                java.util.Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (!isDexEntry(entry.getName())) continue;
                    byte[] bytes;
                    try (InputStream in = zip.getInputStream(entry)) {
                        bytes = readAll(in, (int) entry.getSize());
                    }
                    Dex dex = new Dex(bytes);
                    dexCount++;
                    classCount += dex.scan(bySignature, patternRules, rules, candidates,
                            commentGateClasses, commentGateMembers, commentGateScores,
                            modelCandidates);
                }
            } catch (Throwable failure) {
                failedContainers++;
                logger.log("Toki scan: could not read " + file.getName()
                        + " (" + failure.getClass().getSimpleName() + ")");
            }
        }
        logger.log("Toki scan: " + dexCount + " dex, " + classCount + " classes, "
                + failedContainers + " unreadable container(s)");

        Resolved resolved = new Resolved();
        resolved.identity = identity(files);
        // called-by pruning, mirroring Toki: a candidate whose role must
        // be called by another role in the same class is dropped when no
        // such caller candidate exists.
        for (String symbol : symbolsWanted) {
            Set<Candidate> found = candidates.get(symbol);
            Map<String, Set<String>> callers = new HashMap<>();
            Set<String> roles = new HashSet<>();
            for (Rule rule : rules) {
                if (!rule.symbol.equals(symbol)) continue;
                roles.add(rule.role);
                for (String anchor : rule.anchors) {
                    if (anchor.startsWith("called-by:")) {
                        callers.computeIfAbsent(rule.role, k -> new HashSet<>())
                                .add(anchor.substring(10));
                    }
                }
            }
            boolean changed;
            do {
                Set<Candidate> current = new HashSet<>(found);
                changed = found.removeIf(target -> callers
                        .getOrDefault(target.role, java.util.Collections.emptySet()).stream()
                        .anyMatch(role -> current.stream().noneMatch(caller ->
                                caller.owner.equals(target.owner) && caller.role.equals(role)
                                        && caller.calls.contains(
                                                target.owner + "->" + target.descriptor))));
            } while (changed);
            // Strict first: every anchor exact, unique owner (old logic).
            Set<Candidate> strictFound = new LinkedHashSet<>();
            for (Candidate c : found) if (c.strict) strictFound.add(c);
            Candidate[] strictPick = pickUnique(strictFound, roles);
            if (strictPick != null) {
                accept(resolved, symbol, strictPick, "strict");
                continue;
            }
            // Relaxed: TikTok renamed a model/string/call target, so some
            // anchors only match fuzzily. Accept only a clear winner:
            // every role present in one owner, strong total evidence,
            // and a margin over the runner-up owner. Ambiguity still
            // fails safe (feature off, reason logged), never guesses.
            Map<String, Map<String, Candidate>> bestByOwner = new TreeMap<>();
            Map<String, Integer> ownerScore = new TreeMap<>();
            for (Candidate c : found) {
                Map<String, Candidate> byRole =
                        bestByOwner.computeIfAbsent(c.owner, k -> new TreeMap<>());
                Candidate prev = byRole.get(c.role);
                if (prev == null || c.score > prev.score) byRole.put(c.role, c);
            }
            bestByOwner.values().removeIf(m -> !m.keySet().containsAll(roles));
            for (Map.Entry<String, Map<String, Candidate>> e : bestByOwner.entrySet()) {
                int total = 0;
                for (Candidate c : e.getValue().values()) total += c.score;
                ownerScore.put(e.getKey(), total);
            }
            List<Map.Entry<String, Integer>> ranked =
                    new ArrayList<>(ownerScore.entrySet());
            ranked.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            int minScore = Math.max(6, roles.size() * 4);
            if (!ranked.isEmpty() && ranked.get(0).getValue() >= minScore
                    && (ranked.size() == 1
                            || ranked.get(0).getValue() - ranked.get(1).getValue() >= 3)) {
                Map<String, Candidate> pick = bestByOwner.get(ranked.get(0).getKey());
                accept(resolved, symbol,
                        pick.values().toArray(new Candidate[0]),
                        "relaxed score=" + ranked.get(0).getValue()
                                + (ranked.size() > 1
                                        ? " runnerUp=" + ranked.get(1).getValue() : ""));
            } else {
                resolved.errors.put(symbol, "candidates=" + bestByOwner.size()
                        + " bestScore=" + (ranked.isEmpty() ? 0 : ranked.get(0).getValue())
                        + " needed>=" + minScore + " with margin");
            }
        }
        // Structural model discovery: stable model classes renamed in a
        // TikTok update are found by their method/field fingerprint.
        for (Map.Entry<String, List<ModelCandidate>> e : modelCandidates.entrySet()) {
            List<ModelCandidate> list = e.getValue();
            list.sort((a, b) -> Integer.compare(b.score, a.score));
            if (!list.isEmpty() && list.get(0).score >= MODEL_MIN_SCORE
                    && (list.size() == 1 || list.get(0).score - list.get(1).score >= 4)) {
                ModelCandidate best = list.get(0);
                resolved.symbols.put(e.getKey(),
                        best.owner.substring(1, best.owner.length() - 1).replace('/', '.'));
                resolved.strategies.put(e.getKey(),
                        "profile score=" + best.score + " " + best.evidence);
            } else if (!list.isEmpty()) {
                resolved.errors.put(e.getKey(), "profile candidates=" + list.size()
                        + " bestScore=" + list.get(0).score);
            }
        }
        if (commentGateClasses.size() == 1) {
            String owner = commentGateClasses.iterator().next();
            resolved.symbols.put("COMMENT_TRANSLATION",
                    owner.substring(1, owner.length() - 1).replace('/', '.'));
            resolved.strategies.put("COMMENT_TRANSLATION", "strict gate trio");
            String[] members = commentGateMembers.get(owner);
            if (members != null) {
                resolved.members.put("COMMENT_TRANSLATION.gateBool", members[0]);
                resolved.members.put("COMMENT_TRANSLATION.gate1", members[1]);
                resolved.members.put("COMMENT_TRANSLATION.gate2", members[2]);
            }
        } else if (!commentGateScores.isEmpty()) {
            // Relaxed: gate trio with renamed methods, identified by
            // translation strings inside the gate methods.
            List<Map.Entry<String, Integer>> ranked =
                    new ArrayList<>(commentGateScores.entrySet());
            ranked.sort((a, b) -> Integer.compare(b.getValue(), a.getValue()));
            if (ranked.get(0).getValue() >= 2
                    && (ranked.size() == 1
                            || ranked.get(0).getValue() > ranked.get(1).getValue())) {
                String owner = ranked.get(0).getKey();
                resolved.symbols.put("COMMENT_TRANSLATION",
                        owner.substring(1, owner.length() - 1).replace('/', '.'));
                resolved.strategies.put("COMMENT_TRANSLATION",
                        "relaxed gate trio+translation strings score="
                                + ranked.get(0).getValue());
                String[] members = commentGateMembers.get(owner);
                if (members != null) {
                    resolved.members.put("COMMENT_TRANSLATION.gateBool", members[0]);
                    resolved.members.put("COMMENT_TRANSLATION.gate1", members[1]);
                    resolved.members.put("COMMENT_TRANSLATION.gate2", members[2]);
                }
            } else {
                resolved.errors.put("COMMENT_TRANSLATION",
                        "candidates=" + commentGateScores.size());
            }
        } else {
            resolved.errors.put("COMMENT_TRANSLATION", "candidates=0");
        }
        logger.log("Toki scan: " + resolved.describe());
        return resolved;
    }


    private static void accept(Resolved resolved, String symbol,
                               Candidate[] picks, String strategy) {
        String owner = picks[0].owner;
        resolved.symbols.put(symbol,
                owner.substring(1, owner.length() - 1).replace('/', '.'));
        resolved.strategies.put(symbol, strategy);
        for (Candidate c : picks) {
            resolved.members.put(symbol + "." + c.role, c.methodName);
        }
    }

    /** Old strict rule: one owner, exactly one candidate per role. */
    private static Candidate[] pickUnique(Set<Candidate> found, Set<String> roles) {
        Map<String, Map<String, Set<Candidate>>> owners = new TreeMap<>();
        for (Candidate c : found) {
            owners.computeIfAbsent(c.owner, k -> new TreeMap<>())
                    .computeIfAbsent(c.role, k -> new LinkedHashSet<>()).add(c);
        }
        owners.values().removeIf(m -> !m.keySet().containsAll(roles));
        if (owners.size() != 1) return null;
        List<Candidate> picks = new ArrayList<>();
        for (Map.Entry<String, Set<Candidate>> e
                : owners.values().iterator().next().entrySet()) {
            if (e.getValue().size() != 1) return null;
            picks.add(e.getValue().iterator().next());
        }
        return picks.toArray(new Candidate[0]);
    }

    // ---- Structural model profiles ---------------------------------------
    // Stable TikTok model classes, identified by method/field names so a
    // class rename in a TikTok update is rediscovered automatically.
    // Columns: symbol, exact class descriptor (bonus), method names,
    // field names. A class needs several of the names; the exact-name
    // class wins ties by a large bonus, a renamed class must win on
    // fingerprint alone with a margin.

    private static final int MODEL_MIN_SCORE = 12;

    private static final class ModelCandidate {
        String owner;
        int score;
        String evidence = "";
    }

    private static final String[][] MODEL_PROFILES = {
            {"MODEL_AWEME", "Lcom/ss/android/ugc/aweme/feed/model/Aweme;",
                    "isAd,isSoftAd,getAwemeType,getAuthor,getVideo,getDesc,"
                            + "getStatistics,getCardInsertInfo,isLiveReplay,getAigcInfo",
                    ""},
            {"MODEL_VIDEO", "Lcom/ss/android/ugc/aweme/feed/model/Video;",
                    "getPlayAddr,getDownloadNoWatermarkAddr,getDuration,getPilotLength",
                    ""},
            {"MODEL_ACL", "Lcom/ss/android/ugc/aweme/feed/model/ACLCommonShare;",
                    "getTranscode,getMute,getCode,getShowType,getPopupMsg", ""},
            {"MODEL_MUSIC", "Lcom/ss/android/ugc/aweme/music/model/Music;",
                    "getMusicStatus,getOfflineDesc,isPreventDownload", ""},
            {"MODEL_MUSIC_MODEL", "Lcom/ss/android/ugc/aweme/shortvideo/model/MusicModel;",
                    "getMusicStatus,isOffline", ""},
            {"MODEL_USER", "Lcom/ss/android/ugc/aweme/profile/model/User;",
                    "getRegion,getNickname,getUniqueId,isAdFake", ""},
            {"MODEL_FEED_LIST", "Lcom/ss/android/ugc/aweme/feed/model/FeedItemList;",
                    "getItems,setItems", "preloadAds"},
            {"MODEL_FEED_API", "Lcom/ss/android/ugc/aweme/feed/api/FeedApi;",
                    "", ""},
            {"MODEL_FEED_PARAMS",
                    "Lcom/ss/android/ugc/aweme/feed/model/BaseFeedPageParams;",
                    "getEventType", ""},
            {"MODEL_AWEME_EXT", "Lcom/ss/android/ugc/aweme/feed/model/AwemeExtKt;",
                    "isAdTraffic,isOfflineVideo", ""},
            {"MODEL_TEXT_EXTRA", "Lcom/ss/android/ugc/aweme/model/TextExtraStruct;",
                    "getHashTagName", ""},
            {"MODEL_PLAYER",
                    "Lcom/ss/android/ugc/aweme/feed/controller/PlayerController;",
                    "", ""},
            {"MODEL_AUTOSCROLL",
                    "Lcom/ss/android/ugc/feed/platform/panel/autoscroll/AutoScrollComponent;",
                    "", ""},
    };

    private static void scoreModelProfiles(String owner, Set<String> methodNames,
                                           Set<String> fieldNames,
                                           Map<String, List<ModelCandidate>> out) {
        String lowerOwner = owner.toLowerCase(java.util.Locale.ROOT);
        for (String[] profile : MODEL_PROFILES) {
            int score = 0;
            List<String> hits = new ArrayList<>();
            if (owner.equals(profile[1])) score += 30;
            for (String name : profile[2].split(",")) {
                if (!name.isEmpty() && methodNames.contains(name)) {
                    score += 6;
                    hits.add(name);
                }
            }
            for (String name : profile[3].split(",")) {
                if (!name.isEmpty() && fieldNames.contains(name)) {
                    score += 6;
                    hits.add("field:" + name);
                }
            }
            // Name-shape bonuses for classes whose fingerprint is thin.
            switch (profile[0]) {
                case "MODEL_FEED_API":
                    if (lowerOwner.contains("feed") && lowerOwner.contains("api")) score += 8;
                    break;
                case "MODEL_PLAYER":
                    if (lowerOwner.contains("player")
                            && lowerOwner.contains("controller")) score += 8;
                    for (String name : methodNames) {
                        if (name.toLowerCase(java.util.Locale.ROOT).contains("speed")) {
                            score += 6;
                            hits.add(name);
                            break;
                        }
                    }
                    break;
                case "MODEL_AUTOSCROLL":
                    if (lowerOwner.contains("autoscroll")) score += 8;
                    break;
                default:
                    break;
            }
            if (score >= 8) {
                ModelCandidate candidate = new ModelCandidate();
                candidate.owner = owner;
                candidate.score = score;
                candidate.evidence = hits.toString();
                out.computeIfAbsent(profile[0], k -> new ArrayList<>()).add(candidate);
            }
        }
    }

    /**
     * Anchor evidence score: exact anchor 3, fuzzy (renamed owner,
     * string contained) 2, invoke-kind+signature 1. Returns
     * {score, matchedAnchorCount, allExact?1:0}.
     */
    private static int[] scoreAnchors(Rule rule, Set<String> evidence) {
        int score = 0;
        int matched = 0;
        boolean allExact = true;
        for (String anchor : rule.anchors) {
            if (anchor.startsWith("called-by:")) continue;
            if (evidence.contains(anchor)) {
                score += 3;
                matched++;
                continue;
            }
            allExact = false;
            int fuzzy = fuzzyAnchorScore(anchor, evidence);
            if (fuzzy > 0) {
                score += fuzzy;
                matched++;
            }
        }
        return new int[]{score, matched, allExact ? 1 : 0};
    }

    private static int fuzzyAnchorScore(String anchor, Set<String> evidence) {
        if (anchor.startsWith("string:")) {
            String wanted = anchor.substring(7).toLowerCase(java.util.Locale.ROOT);
            if (wanted.length() < 6) return 0;
            for (String item : evidence) {
                if (!item.startsWith("string:")) continue;
                String found = item.substring(7).toLowerCase(java.util.Locale.ROOT);
                if (found.contains(wanted) || wanted.contains(found)) return 2;
                // Shared distinctive token (e.g. experiment key renamed
                // with a suffix) still counts as weak evidence.
                for (String token : wanted.split("[^a-z0-9]+")) {
                    if (token.length() >= 8 && found.contains(token)) return 1;
                }
            }
            return 0;
        }
        if (anchor.startsWith("call:")) {
            // Owner renamed: same method name + signature called.
            String tail = anchor.substring(anchor.indexOf("->") + 2);
            return evidence.contains("callname:" + tail) ? 2 : 0;
        }
        if (anchor.startsWith("field:")) {
            String tail = anchor.substring(anchor.indexOf("->") + 2);
            return evidence.contains("fieldname:" + tail) ? 2 : 0;
        }
        if (anchor.startsWith("invoke:")) {
            int second = anchor.indexOf(':', 7);
            if (second < 0) return 0;
            String kind = anchor.substring(7, second);
            String rest = anchor.substring(second + 1);
            if (rest.startsWith("obfuscated:") || rest.startsWith("self:")) return 0;
            String tail = rest.substring(rest.indexOf("->") + 2);
            return evidence.contains("invokekind:" + kind + ":" + tail) ? 1 : 0;
        }
        return 0;
    }

    private static List<Rule> parseRules() {
        List<Rule> rules = new ArrayList<>();
        for (String line : TokiHostRules.RULES) {
            String[] columns = line.split("\t", -1);
            if (columns.length != 5) continue;
            Rule rule = new Rule();
            rule.symbol = columns[0];
            rule.signature = columns[2];
            rule.role = columns[4];
            rule.anchors.addAll(Arrays.asList(columns[3].split("\\|", -1)));
            if (rule.signature.contains("LX/*;")) {
                rule.signaturePattern = java.util.regex.Pattern.compile(
                        java.util.regex.Pattern.quote(rule.signature)
                                .replace("LX/*;", "\\ELX/[^;\\[()]+;\\Q"));
            }
            rule.relaxedPattern = relaxedSignaturePattern(rule.signature);
            rule.shape = signatureShape(rule.signature);
            rules.add(rule);
        }
        return rules;
    }


    /** Wildcard TikTok-internal object types in a signature. Framework
     *  types (java/android/androidx, String, List, View) stay exact. */
    private static java.util.regex.Pattern relaxedSignaturePattern(String signature) {
        StringBuilder regex = new StringBuilder();
        int i = 0;
        while (i < signature.length()) {
            char c = signature.charAt(i);
            if (c == 'L') {
                int end = signature.indexOf(';', i);
                String type = signature.substring(i, end + 1);
                if (type.startsWith("Ljava/") || type.startsWith("Landroid/")
                        || type.startsWith("Landroidx/")) {
                    regex.append(java.util.regex.Pattern.quote(type));
                } else {
                    regex.append("L[^;\\[()]+;");
                }
                i = end + 1;
            } else {
                regex.append(java.util.regex.Pattern.quote(String.valueOf(c)));
                i++;
            }
        }
        return java.util.regex.Pattern.compile(regex.toString());
    }


    /** Signature with every object type collapsed to L; — cheap
     *  prefilter so relaxed matching only runs on same-shaped methods. */
    private static String signatureShape(String signature) {
        signature = signature.replace("LX/*;", "L;");
        StringBuilder shape = new StringBuilder();
        int i = 0;
        while (i < signature.length()) {
            char c = signature.charAt(i);
            if (c == 'L') {
                shape.append("L;");
                i = signature.indexOf(';', i) + 1;
            } else {
                shape.append(c);
                i++;
            }
        }
        return shape.toString();
    }

    private static byte[] readAll(InputStream in, int size) throws java.io.IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(Math.max(size, 8192));
        byte[] chunk = new byte[65536];
        int count;
        while ((count = in.read(chunk)) != -1) buffer.write(chunk, 0, count);
        return buffer.toByteArray();
    }

    static String sha256(String value) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : digest) hex.append(String.format("%02x", b & 0xff));
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }

    // ---- Minimal DEX parser ----------------------------------------------

    private static final class Dex {
        private final byte[] data;
        private final int stringIdsSize;
        private final int stringIdsOff;
        private final int typeIdsOff;
        private final int protoIdsOff;
        private final int fieldIdsOff;
        private final int methodIdsSize;
        private final int methodIdsOff;
        private final int classDefsSize;
        private final int classDefsOff;
        private final String[] typeNames;
        private final String[] methodSignatures; // (params)return
        private final String[] methodOwners;
        private final String[] methodNames;
        private final Map<Integer, String> stringCache = new HashMap<>();

        Dex(byte[] data) {
            this.data = data;
            if (data.length < 112 || data[0] != 'd' || data[1] != 'e' || data[2] != 'x') {
                throw new IllegalArgumentException("not a dex file");
            }
            stringIdsSize = u32(56);
            stringIdsOff = u32(60);
            int typeIdsSize = u32(64);
            typeIdsOff = u32(68);
            protoIdsOff = u32(76);
            fieldIdsOff = u32(84);
            methodIdsSize = u32(88);
            methodIdsOff = u32(92);
            classDefsSize = u32(96);
            classDefsOff = u32(100);
            typeNames = new String[typeIdsSize];
            for (int i = 0; i < typeIdsSize; i++) {
                typeNames[i] = string(u32(typeIdsOff + i * 4));
            }
            methodSignatures = new String[methodIdsSize];
            methodOwners = new String[methodIdsSize];
            methodNames = new String[methodIdsSize];
        }

        private int u16(int off) {
            return (data[off] & 0xff) | ((data[off + 1] & 0xff) << 8);
        }

        private int u32(int off) {
            return (data[off] & 0xff) | ((data[off + 1] & 0xff) << 8)
                    | ((data[off + 2] & 0xff) << 16) | ((data[off + 3] & 0xff) << 24);
        }

        private String string(int index) {
            if (index < 0 || index >= stringIdsSize) return "";
            String cached = stringCache.get(index);
            if (cached != null) return cached;
            int off = u32(stringIdsOff + index * 4);
            int[] pos = {off};
            uleb(pos); // utf16 length
            int start = pos[0];
            int end = start;
            while (end < data.length && data[end] != 0) end++;
            String value = decodeMutf8(start, end);
            stringCache.put(index, value);
            return value;
        }

        private String decodeMutf8(int start, int end) {
            StringBuilder out = new StringBuilder(end - start);
            int i = start;
            while (i < end) {
                int b = data[i] & 0xff;
                if (b < 0x80) {
                    out.append((char) b);
                    i++;
                } else if ((b & 0xe0) == 0xc0 && i + 1 < end) {
                    out.append((char) (((b & 0x1f) << 6) | (data[i + 1] & 0x3f)));
                    i += 2;
                } else if ((b & 0xf0) == 0xe0 && i + 2 < end) {
                    out.append((char) (((b & 0x0f) << 12)
                            | ((data[i + 1] & 0x3f) << 6) | (data[i + 2] & 0x3f)));
                    i += 3;
                } else {
                    out.append((char) b);
                    i++;
                }
            }
            return out.toString();
        }

        private int uleb(int[] pos) {
            int result = 0;
            int shift = 0;
            int b;
            do {
                b = data[pos[0]++] & 0xff;
                result |= (b & 0x7f) << shift;
                shift += 7;
            } while ((b & 0x80) != 0 && shift < 35);
            return result;
        }

        private String protoSignature(int protoIdx) {
            int off = protoIdsOff + protoIdx * 12;
            String returnType = typeNames[u16(off + 4)] ;
            int paramsOff = u32(off + 8);
            StringBuilder sig = new StringBuilder("(");
            if (paramsOff != 0) {
                int size = u32(paramsOff);
                for (int i = 0; i < size; i++) {
                    sig.append(typeNames[u16(paramsOff + 4 + i * 2)]);
                }
            }
            return sig.append(')').append(returnType).toString();
        }

        private void ensureMethod(int methodIdx) {
            if (methodSignatures[methodIdx] != null) return;
            int off = methodIdsOff + methodIdx * 8;
            methodOwners[methodIdx] = typeNames[u16(off)];
            methodSignatures[methodIdx] = protoSignature(u16(off + 2));
            methodNames[methodIdx] = string(u32(off + 4));
        }

        private String fieldDescriptor(int fieldIdx) {
            int off = fieldIdsOff + fieldIdx * 8;
            return typeNames[u16(off)] + "->" + string(u32(off + 4))
                    + ":" + typeNames[u16(off + 2)];
        }

        private String fieldType(int fieldIdx) {
            return typeNames[u16(fieldIdsOff + fieldIdx * 8 + 2)];
        }

        private String fieldOwner(int fieldIdx) {
            return typeNames[u16(fieldIdsOff + fieldIdx * 8)];
        }

        int scan(Map<String, List<Rule>> bySignature, List<Rule> patternRules,
                 List<Rule> allRules,
                 Map<String, Set<Candidate>> candidates, Set<String> commentGateClasses,
                 Map<String, String[]> commentGateMembers,
                 Map<String, Integer> commentGateScores,
                 Map<String, List<ModelCandidate>> modelCandidates) {
            int classes = 0;
            for (int i = 0; i < classDefsSize; i++) {
                int defOff = classDefsOff + i * 32;
                String owner = typeNames[u16(defOff)];
                int classDataOff = u32(defOff + 24);
                if (classDataOff == 0) continue;
                classes++;
                int[] pos = {classDataOff};
                int staticFields = uleb(pos);
                int instanceFields = uleb(pos);
                int directMethods = uleb(pos);
                int virtualMethods = uleb(pos);
                Set<String> fieldNames = new HashSet<>();
                int fieldIdx = 0;
                for (int f = 0; f < staticFields + instanceFields; f++) {
                    if (f == staticFields) fieldIdx = 0;
                    fieldIdx += uleb(pos);
                    uleb(pos); // access flags
                    try {
                        fieldNames.add(string(u32(fieldIdsOff + fieldIdx * 8 + 4)));
                    } catch (Throwable ignored) {
                    }
                }
                Set<String> classMethodNames = new HashSet<>();
                Set<String> gateMethods = null;
                // Boolean gate trio for comment translation, any names.
                String gateBool = null;
                List<String[]> gatePlain = new ArrayList<>(); // name, codeOff, access
                int methodIdx = 0;
                for (int m = 0; m < directMethods + virtualMethods; m++) {
                    if (m == directMethods) methodIdx = 0;
                    methodIdx += uleb(pos);
                    int access = uleb(pos);
                    int codeOff = u32At(pos);
                    ensureMethod(methodIdx);
                    String name = methodNames[methodIdx];
                    String signature = methodSignatures[methodIdx];
                    classMethodNames.add(name);
                    if (codeOff == 0) continue;
                    if ((name.equals("LIZ") && signature.equals("(Z)Z"))
                            || (name.equals("LIZJ") && signature.equals("()Z"))
                            || (name.equals("LIZIZ") && signature.equals("()Z"))) {
                        if (gateMethods == null) gateMethods = new HashSet<>();
                        gateMethods.add(name);
                    }
                    if (signature.equals("(Z)Z") && gateBool == null) gateBool = name;
                    if (signature.equals("()Z")) {
                        gatePlain.add(new String[]{name,
                                String.valueOf(codeOff), String.valueOf(access)});
                    }
                    List<Rule> matched = new ArrayList<>();
                    List<Rule> exact = bySignature.get(signature);
                    if (exact != null) matched.addAll(exact);
                    for (Rule rule : patternRules) {
                        if (rule.signaturePattern.matcher(signature).matches()
                                && !matched.contains(rule)) {
                            matched.add(rule);
                        }
                    }
                    // Relaxed signature: internal model types wildcarded.
                    // Only rules whose anchors can identify the method are
                    // considered, and scoring below filters hard.
                    String shape = signatureShape(signature);
                    for (Rule rule : allRules) {
                        if (!matched.contains(rule) && rule.shape.equals(shape)
                                && rule.relaxedPattern.matcher(signature).matches()) {
                            matched.add(rule);
                        }
                    }
                    if (matched.isEmpty()) continue;
                    matched.removeIf(rule -> !headerMatches(rule, owner, name, access));
                    if (matched.isEmpty()) continue;
                    Set<String> evidence = evidence(owner, name, signature, access, codeOff);
                    for (Rule rule : matched) {
                        int[] scored = scoreAnchors(rule, evidence);
                        int anchorCount = 0;
                        for (String anchor : rule.anchors) {
                            if (!anchor.startsWith("called-by:")) anchorCount++;
                        }
                        boolean exactSignature = rule.signature.equals(signature)
                                || (rule.signaturePattern != null
                                        && rule.signaturePattern.matcher(signature).matches());
                        boolean strict = exactSignature && scored[2] == 1
                                && scored[1] == anchorCount;
                        // Keep strict candidates always; relaxed ones need
                        // real evidence so generic signatures do not flood.
                        if (!strict && (scored[1] < Math.min(anchorCount, 2)
                                || scored[0] < 4)) {
                            continue;
                        }
                        Candidate candidate = new Candidate();
                        candidate.owner = owner;
                        candidate.methodName = name;
                        candidate.descriptor = name + signature;
                        candidate.role = rule.role;
                        candidate.symbol = rule.symbol;
                        candidate.score = scored[0] + (exactSignature ? 3 : 0);
                        candidate.matchedAnchors = scored[1];
                        candidate.strict = strict;
                        for (String item : evidence) {
                            if (item.startsWith("call:")) {
                                candidate.calls.add(item.substring(5));
                            }
                        }
                        candidates.get(rule.symbol).add(candidate);
                    }
                }
                scoreModelProfiles(owner, classMethodNames, fieldNames, modelCandidates);
                if (gateMethods != null && gateMethods.size() == 3) {
                    commentGateClasses.add(owner);
                    commentGateMembers.put(owner, new String[]{"LIZ", "LIZJ", "LIZIZ"});
                } else if (gateBool != null && gatePlain.size() >= 2) {
                    // Renamed gates: require translation strings inside
                    // the plain boolean gates as identifying evidence.
                    int hits = 0;
                    List<String> plainNames = new ArrayList<>();
                    for (String[] gate : gatePlain) {
                        Set<String> evidence = evidence(owner, gate[0], "()Z",
                                Integer.parseInt(gate[2]), Integer.parseInt(gate[1]));
                        boolean translation = false;
                        for (String item : evidence) {
                            if (item.startsWith("string:")
                                    && item.toLowerCase(java.util.Locale.ROOT)
                                            .contains("translat")) {
                                translation = true;
                                break;
                            }
                        }
                        if (translation) {
                            hits++;
                            plainNames.add(gate[0]);
                        }
                    }
                    if (hits >= 1 && plainNames.size() >= 1) {
                        // Need two plain gates; second may be the other
                        // translation-free gate in the same class.
                        List<String> names = new ArrayList<>(plainNames);
                        for (String[] gate : gatePlain) {
                            if (names.size() >= 2) break;
                            if (!names.contains(gate[0])) names.add(gate[0]);
                        }
                        if (names.size() >= 2) {
                            commentGateScores.put(owner, hits);
                            commentGateMembers.put(owner, new String[]{
                                    gateBool, names.get(0), names.get(1)});
                        }
                    }
                }
            }
            return classes;
        }

        private int u32At(int[] pos) {
            int value = uleb(pos);
            return value;
        }

        private boolean headerMatches(Rule rule, String owner, String name, int access) {
            for (String anchor : rule.anchors) {
                if (anchor.startsWith("owner:")
                        && !anchor.substring(6).equals(owner)) return false;
                if (anchor.startsWith("name:")
                        && !anchor.substring(5).equals(name)) return false;
            }
            if (name.startsWith("<") && !rule.anchors.contains("name:" + name)) return false;
            return ((access & 8) != 0) == rule.anchors.contains("static");
        }

        private boolean evidenceMatches(Rule rule, Set<String> evidence) {
            for (String anchor : rule.anchors) {
                if (!anchor.startsWith("called-by:") && !evidence.contains(anchor)) {
                    return false;
                }
            }
            return true;
        }

        private Set<String> evidence(String owner, String name, String signature,
                                     int access, int codeOff) {
            Set<String> found = new HashSet<>();
            found.add((access & 8) != 0 ? "static" : "instance");
            found.add("name:" + name);
            found.add("owner:" + owner);
            int registers = u16(codeOff);
            int insnsSize = u32(codeOff + 12);
            int insnsOff = codeOff + 16;
            int paramWords = 0;
            String params = signature.substring(1, signature.indexOf(')'));
            for (int i = 0; i < params.length(); i++) {
                char c = params.charAt(i);
                if (c == 'L') {
                    i = params.indexOf(';', i);
                    paramWords++;
                } else if (c == '[') {
                    while (params.charAt(i) == '[') i++;
                    if (params.charAt(i) == 'L') i = params.indexOf(';', i);
                    paramWords++;
                } else {
                    paramWords += (c == 'J' || c == 'D') ? 2 : 1;
                }
            }
            int receiver = registers - paramWords - 1;
            int pc = 0;
            while (pc < insnsSize) {
                int unit = u16(insnsOff + pc * 2);
                int opcode = unit & 0xff;
                if (opcode == 0) {
                    int payload = (unit >> 8) & 0xff;
                    if (payload == 1) { // packed-switch
                        pc += 4 + u16(insnsOff + (pc + 1) * 2) * 2;
                        continue;
                    } else if (payload == 2) { // sparse-switch
                        pc += 2 + u16(insnsOff + (pc + 1) * 2) * 4;
                        continue;
                    } else if (payload == 3) { // fill-array-data
                        int width = u16(insnsOff + (pc + 1) * 2);
                        int size = u32(insnsOff + (pc + 2) * 2);
                        pc += 4 + (width * size + 1) / 2;
                        continue;
                    }
                    pc += 1;
                    continue;
                }
                int length = opcodeLength(opcode);
                if (pc + length > insnsSize) break;
                int ref = length >= 2 ? u16(insnsOff + (pc + 1) * 2) : 0;
                if (opcode == 0x1a) { // const-string
                    found.add("string:" + string(ref));
                } else if (opcode == 0x1b) { // const-string/jumbo
                    found.add("string:" + string(u32(insnsOff + (pc + 1) * 2)));
                } else if (opcode == 0x1c) { // const-class
                    found.add("class:" + typeNames[ref]);
                } else if (opcode >= 0x52 && opcode <= 0x6d) { // iget/iput/sget/sput
                    if (opcode <= 0x58 || (opcode >= 0x60 && opcode <= 0x66)) {
                        found.add("field:" + fieldDescriptor(ref));
                        String fd = fieldDescriptor(ref);
                        found.add("fieldname:" + fd.substring(fd.indexOf("->") + 2));
                    }
                    if (opcode == 0x5b && fieldOwner(ref).equals(owner)
                            && ((unit >> 12) & 0xf) == receiver) {
                        found.add("write:" + fieldType(ref));
                    }
                } else if ((opcode >= 0x6e && opcode <= 0x72)
                        || (opcode >= 0x74 && opcode <= 0x78)
                        || opcode == 0xfa || opcode == 0xfb) { // invoke-*
                    ensureMethod(ref);
                    String descriptor = methodOwners[ref] + "->"
                            + methodNames[ref] + methodSignatures[ref];
                    found.add("call:" + descriptor);
                    found.add("callname:" + methodNames[ref] + methodSignatures[ref]);
                    found.add("invokekind:" + invokeKind(opcode) + ":"
                            + methodNames[ref] + methodSignatures[ref]);
                    String invoke = "INVOKE_" + invokeKind(opcode);
                    found.add("invoke:" + invoke + ":" + descriptor);
                    if (methodOwners[ref].startsWith("LX/")) {
                        found.add("invoke:" + invoke + ":obfuscated:"
                                + methodSignatures[ref]);
                    }
                    if (methodOwners[ref].equals(owner)) {
                        found.add("invoke:" + invoke + ":self:" + methodSignatures[ref]);
                    }
                }
                pc += length;
            }
            return found;
        }

        private String invokeKind(int opcode) {
            switch (opcode) {
                case 0x6e: case 0x74: return "VIRTUAL";
                case 0x6f: case 0x75: return "SUPER";
                case 0x70: case 0x76: return "DIRECT";
                case 0x71: case 0x77: return "STATIC";
                case 0x72: case 0x78: return "INTERFACE";
                default: return "POLYMORPHIC";
            }
        }

        private int opcodeLength(int opcode) {
            if (opcode <= 0x01) return 1;
            if (opcode == 0x02 || opcode == 0x05 || opcode == 0x08) return 2;
            if (opcode == 0x03 || opcode == 0x06 || opcode == 0x09) return 3;
            if (opcode <= 0x12) return 1;
            if (opcode == 0x13) return 2;
            if (opcode == 0x14) return 3;
            if (opcode == 0x15 || opcode == 0x16) return 2;
            if (opcode == 0x17) return 3;
            if (opcode == 0x18) return 5;
            if (opcode == 0x19 || opcode == 0x1a) return 2;
            if (opcode == 0x1b) return 3;
            if (opcode == 0x1c) return 2;
            if (opcode <= 0x1e) return 1;
            if (opcode <= 0x20) return 2;
            if (opcode == 0x21) return 1;
            if (opcode <= 0x23) return 2;
            if (opcode <= 0x26) return 3;
            if (opcode <= 0x28) return 1;
            if (opcode == 0x29) return 2;
            if (opcode <= 0x2c) return 3;
            if (opcode <= 0x3d) return 2;
            if (opcode <= 0x43) return 1;
            if (opcode <= 0x6d) return 2;
            if (opcode <= 0x72) return 3;
            if (opcode == 0x73) return 1;
            if (opcode <= 0x78) return 3;
            if (opcode <= 0x8f) return 1;
            if (opcode <= 0xaf) return 2;
            if (opcode <= 0xcf) return 1;
            if (opcode <= 0xe2) return 2;
            if (opcode <= 0xf9) return 1;
            if (opcode <= 0xfb) return 4;
            if (opcode <= 0xfd) return 3;
            return 2; // fe, ff
        }
    }
}
