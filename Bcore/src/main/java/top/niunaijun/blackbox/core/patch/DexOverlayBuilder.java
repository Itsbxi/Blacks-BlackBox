package top.niunaijun.blackbox.core.patch;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Process;
import android.content.pm.ApplicationInfo;
import android.util.Log;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.StringWriter;
import java.io.Writer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import com.android.tools.smali.baksmali.Baksmali;
import com.android.tools.smali.baksmali.BaksmaliOptions;
import com.android.tools.smali.dexlib2.DexFileFactory;
import com.android.tools.smali.dexlib2.Opcodes;
import com.android.tools.smali.dexlib2.iface.Annotation;
import com.android.tools.smali.dexlib2.iface.AnnotationElement;
import com.android.tools.smali.dexlib2.iface.ClassDef;
import com.android.tools.smali.dexlib2.iface.ExceptionHandler;
import com.android.tools.smali.dexlib2.iface.TryBlock;
import com.android.tools.smali.dexlib2.iface.DexFile;
import com.android.tools.smali.dexlib2.iface.Field;
import com.android.tools.smali.dexlib2.iface.Method;
import com.android.tools.smali.dexlib2.iface.MethodImplementation;
import com.android.tools.smali.dexlib2.iface.MethodParameter;
import com.android.tools.smali.dexlib2.iface.instruction.Instruction;
import com.android.tools.smali.dexlib2.iface.instruction.DualReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.instruction.ReferenceInstruction;
import com.android.tools.smali.dexlib2.iface.reference.CallSiteReference;
import com.android.tools.smali.dexlib2.iface.reference.FieldReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodHandleReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodProtoReference;
import com.android.tools.smali.dexlib2.iface.reference.MethodReference;
import com.android.tools.smali.dexlib2.iface.reference.StringReference;
import com.android.tools.smali.dexlib2.iface.reference.TypeReference;
import com.android.tools.smali.dexlib2.iface.value.AnnotationEncodedValue;
import com.android.tools.smali.dexlib2.iface.value.ArrayEncodedValue;
import com.android.tools.smali.dexlib2.iface.value.EncodedValue;
import com.android.tools.smali.dexlib2.iface.value.EnumEncodedValue;
import com.android.tools.smali.dexlib2.iface.value.FieldEncodedValue;
import com.android.tools.smali.dexlib2.iface.value.MethodEncodedValue;
import com.android.tools.smali.dexlib2.iface.value.StringEncodedValue;
import com.android.tools.smali.dexlib2.iface.value.TypeEncodedValue;
import com.android.tools.smali.smali.Smali;
import com.android.tools.smali.smali.SmaliOptions;

import top.niunaijun.blackbox.core.xposed.VirtualRootManager;

/**
 * LainPatch phase 2+3: run APK Editor patch scripts at runtime.
 *
 * The guest APK is never modified, rebuilt or re-signed. Script steps
 * execute in order (with MATCH_ASSIGN variables and MATCH_GOTO/GOTO/
 * DUMMY branching) against overlays:
 *   - Smali MATCH_REPLACE / ADD_FILES .smali / MERGE smali: targeted
 *     guest classes are disassembled (baksmali, cached), edited, and
 *     only patched/added classes are assembled (smali) into an
 *     overlay dex prepended to the guest classloader before
 *     makeApplication, shadowing originals.
 *   - ADD_FILES / MERGE dex: injected into the guest classloader.
 *   - ADD_FILES / REMOVE_FILES / MERGE / text MATCH_REPLACE on
 *     assets/res entries: collected into an overlay zip registered
 *     with the guest AssetManager via addAssetPath. Removal is an
 *     empty shadow entry (best effort; original entry still exists
 *     in the APK).
 *   - ADD_FILES lib/*.so: extracted and prepended to the guest
 *     classloader native library directories.
 * Binary AndroidManifest.xml editing runs MATCH/REPLACE rules on
 * the decoded manifest and merges the activity diff (added /
 * removed / launcher / meta-data) into the virtual package
 * manager. Compiled res XML (layouts etc.) and simple res/values
 * are edited via ResourcePatch: binary AXML decode/edit/re-encode
 * plus a generated overlay resources.arsc redefining the edited
 * entry IDs in the overlay zip (see ResourcePatch).
 */
public final class DexOverlayBuilder {
    private static final String TAG = "LainPatch";
    private static final int MAX_STEPS = 10000;
    /**
     * Bump whenever overlay/manifest semantics change. It is part of
     * the cache key, so overlays built by an older engine (e.g.
     * before manifest meta-data/removal support) are rebuilt instead
     * of silently reused.
     */
    static final int ENGINE_VERSION = 42;

    /** Serialises overlay work within this process; the file lock
     *  below serialises it across guest/UI processes. */
    private static final Object OVERLAY_LOCK = new Object();
    private static final long LOCK_WAIT_APPLY_MS = 30000L;
    private static final long LOCK_WAIT_BUILD_ONLY_MS = 180000L;
    private static final String ATTEMPTS_FILE = "overlay-apply-attempts";
    private static final int MAX_APPLY_ATTEMPTS = 3;
    private static final long ATTEMPT_WINDOW_MS = 5L * 60L * 1000L;
    /** Guest launch must never hang/ANR behind a first overlay
     *  build: after this, launch unpatched and require an explicit
     *  "Build overlay now" (which gets the long budget + Cancel). */
    private static final long APPLY_BUILD_TIMEOUT_MS = 90000L;
    private static final long BUILD_ONLY_TIMEOUT_MS = 15L * 60L * 1000L;
    /** Per-file regex budget; catastrophic patterns are skipped
     *  for that file instead of freezing the whole build. */
    private static final long REGEX_FILE_TIMEOUT_MS = 20000L;
    /** Wildcard scans skip absurd single classes (targeted exact
     *  files are still processed). */
    private static final long MAX_WILDCARD_SMALI_BYTES = 3L * 1024L * 1024L;
    // Engine-script config overrides (set per run from
    // EngineScript; -1 = bundled defaults above).
    private static volatile long scriptRegexTimeoutMs = -1;
    private static volatile long scriptMaxWildcardSmaliBytes = -1;
    private static volatile int scriptNeedsDetection = -1;
    private static volatile int scriptSkipMissingSteps = -1;
    private static volatile int scriptStrictNeeds = -1;

    private static long regexTimeoutMs() {
        return scriptRegexTimeoutMs > 0 ? scriptRegexTimeoutMs
                : REGEX_FILE_TIMEOUT_MS;
    }

    private static long maxWildcardSmaliBytes() {
        return scriptMaxWildcardSmaliBytes > 0
                ? scriptMaxWildcardSmaliBytes
                : MAX_WILDCARD_SMALI_BYTES;
    }

    private static final AtomicBoolean BUILDING = new AtomicBoolean(false);
    /** Gate builds/watchers started for a blocked guest launch. */
    private static final java.util.Set<String> GATE_BUILDS =
            java.util.Collections.synchronizedSet(
                    new java.util.HashSet<String>());
    private static final java.util.Set<String> GATE_WATCHERS =
            java.util.Collections.synchronizedSet(
                    new java.util.HashSet<String>());
    /** Key whose gate build THIS thread owns. The gate thread
     *  re-checks state after buildOnly returns; without this it
     *  saw its own GATE_BUILDS entry, reported "building" to
     *  itself, and waited on itself forever at 100% complete
     *  (build-148 Proton screenshot). */
    private static final ThreadLocal<String> GATE_OWNER =
            new ThreadLocal<>();
    private static volatile String progressKey = "";
    private static volatile File progressFile;
    private static volatile String lastProgressFileText = "";
    private static final AtomicBoolean CANCEL_REQUESTED =
            new AtomicBoolean(false);

    public static boolean isBuilding() {
        return BUILDING.get();
    }

    /** Live overlay-build progress for the Patch Files bar.
     *  percent is 0-100, monotonic within one build, 100 only on
     *  done/cache-hit. state: idle|building|done|cancelled|
     *  failed|skipped. phase is a short human label. */
    public static final class BuildProgress {
        public final int percent;
        public final String phase;
        public final String state;

        BuildProgress(int percent, String phase, String state) {
            this.percent = percent;
            this.phase = phase;
            this.state = state;
        }
    }

    // Completed-work percent plus an in-flight segment that is
    // time-interpolated (baksmali/assembly have no per-item
    // callback, so the bar creeps toward the segment end instead
    // of freezing, then snaps to the real value on completion).
    private static volatile int progressBasePercent;
    private static volatile int progressSegmentEndPercent;
    private static volatile long progressSegmentStartMs;
    private static volatile long progressSegmentExpectedMs;
    private static volatile String progressPhase = "";
    private static volatile String progressState = "idle";
    private static volatile int progressShownPercent;

    public static BuildProgress currentProgress() {
        int percent = progressBasePercent;
        if ("building".equals(progressState)
                && progressSegmentExpectedMs > 0
                && progressSegmentEndPercent > percent) {
            long elapsed = System.currentTimeMillis()
                    - progressSegmentStartMs;
            double fraction = Math.min(0.95,
                    (double) elapsed / progressSegmentExpectedMs);
            percent = percent + (int) Math.round(
                    (progressSegmentEndPercent - percent) * fraction);
        }
        percent = Math.max(0, Math.min(100, percent));
        // Never backwards within a build.
        if ("building".equals(progressState)) {
            percent = Math.max(percent, progressShownPercent);
            progressShownPercent = percent;
        }
        return new BuildProgress(percent, progressPhase, progressState);
    }

    static int percentFor(double doneUnits, double totalUnits,
                          int lastPercent) {
        if (totalUnits <= 0) return Math.max(0, lastPercent);
        int percent = (int) Math.floor(
                100.0 * doneUnits / totalUnits);
        percent = Math.max(0, Math.min(99, percent));
        return Math.max(percent, Math.min(99, lastPercent));
    }

    private static synchronized void setProgress(int basePercent,
                                                 int segmentEndPercent,
                                                 long segmentExpectedMs,
                                                 String phase,
                                                 String state) {
        if ("building".equals(state)
                && "building".equals(progressState)) {
            basePercent = Math.max(basePercent, progressBasePercent);
        }
        progressBasePercent = Math.max(0,
                Math.min(100, basePercent));
        progressSegmentEndPercent = Math.max(progressBasePercent,
                Math.min(100, segmentEndPercent));
        progressSegmentStartMs = System.currentTimeMillis();
        progressSegmentExpectedMs = segmentExpectedMs;
        progressPhase = phase == null ? "" : phase;
        progressState = state;
        if (!"building".equals(state)) {
            progressShownPercent = progressBasePercent;
        }
        writeProgressFile();
    }

    private static void writeProgressFile() {
        File file = progressFile;
        if (file == null) return;
        try {
            BuildProgress p = currentProgress();
            String text = "key=" + progressKey + "\nstate=" + p.state
                    + "\npercent=" + p.percent + "\nphase="
                    + p.phase.replace("\n", " ") + "\nupdated="
                    + System.currentTimeMillis() + "\n";
            // Phase/percent only: updated= changes every call.
            String comparable = text.substring(0,
                    text.lastIndexOf("updated="));
            if (comparable.equals(lastProgressFileText)
                    && "building".equals(p.state)) return;
            lastProgressFileText = comparable;
            File parent = file.getParentFile();
            if (parent != null) parent.mkdirs();
            writeText(file, text);
        } catch (Throwable ignored) {
        }
    }

    private static void progressReset(String phase) {
        progressShownPercent = 0;
        setProgress(0, 3, 3000L, phase, "building");
    }

    private static void progressFinish(String phase, String state) {
        int percent = "done".equals(state) ? 100
                : currentProgress().percent;
        setProgress(percent, percent, 0L, phase, state);
    }

    /** Cooperative cancel for "Build overlay now"; checked between
     *  steps/files and inside regex matching. Baksmali itself is
     *  not interruptible, so cancel lands after the current dex. */
    public static void requestCancelBuild() {
        CANCEL_REQUESTED.set(true);
    }

    static final class BuildAborted extends RuntimeException {
        BuildAborted(String message) { super(message); }
    }

    static final class RegexTimeout extends RuntimeException {
        RegexTimeout(String message) { super(message); }
    }

    /** CharSequence that aborts regex matching past a deadline.
     *  The regex engine calls charAt() constantly, so checking
     *  there bounds even catastrophic backtracking. */
    private static final class TimedCharSequence implements CharSequence {
        private final String text;
        private final long deadlineMs;
        private int accesses;

        TimedCharSequence(String text, long deadlineMs) {
            this.text = text;
            this.deadlineMs = deadlineMs;
        }

        private void check() {
            if ((++accesses & 8191) == 0) {
                if (CANCEL_REQUESTED.get()) {
                    throw new BuildAborted("cancelled by user");
                }
                if (System.currentTimeMillis() > deadlineMs) {
                    throw new RegexTimeout("regex timed out after "
                            + regexTimeoutMs() / 1000 + "s on one file");
                }
            }
        }

        @Override public int length() { return text.length(); }
        @Override public char charAt(int index) {
            check();
            return text.charAt(index);
        }
        @Override public CharSequence subSequence(int start, int end) {
            return text.subSequence(start, end);
        }
        @Override public String toString() { return text; }
    }

    private static void checkAborted(long deadlineMs) {
        if (CANCEL_REQUESTED.get()) {
            throw new BuildAborted("cancelled by user");
        }
        if (System.currentTimeMillis() > deadlineMs) {
            throw new BuildAborted("overlay build timed out");
        }
    }

    private DexOverlayBuilder() {
    }

    private static final class PatchSteps {
        PatchStore.PatchInfo info;
        List<LainPatch.Step> steps;
        /** Parsed patch file (imported patches only). */
        LainPatch parsed;
        /** Non-null for synthetic universal-patch overlay needs. */
        UniversalPatch.Definition universal;
        /** Cache-key material for synthetic (engine-script) steps. */
        String cacheMaterial;
    }

    public static void installIfEnabled(ApplicationInfo info,
                                        String packageName, int userId,
                                        ClassLoader guestClassLoader,
                                        Context context) {
        run(info, packageName, userId, guestClassLoader, context, true);
    }

    /** Build (or rebuild) the overlay without launching the guest. */
    public static void buildOnly(ApplicationInfo info,
                                 String packageName, int userId,
                                 Context context) {
        run(info, packageName, userId, null, context, false);
    }

    private static List<PatchSteps> loadPatchSteps(
            EngineScript.Script script, String packageName,
            int userId, List<String> loadNotes) {
        List<PatchSteps> patches = new ArrayList<>();
        for (PatchStore.PatchInfo patchInfo
                : PatchStore.list(userId, packageName)) {
            if (!patchInfo.enabled) continue;
            LainPatch patch;
            try {
                patch = PatchStore.loadPatch(patchInfo);
            } catch (Throwable t) {
                // One broken patch must not fail the whole
                // script / block the other patches.
                loadNotes.add("Patch '" + patchInfo.name
                        + "' skipped: cannot load ("
                        + t.getMessage() + ")");
                continue;
            }
            if (patchInfo.repairStatus != null
                    && !patchInfo.repairStatus.isEmpty()) {
                loadNotes.add("Patch '" + patchInfo.name + "': "
                        + patchInfo.repairStatus);
            }
            if (patch.steps.isEmpty()) continue;
            PatchSteps entry = new PatchSteps();
            entry.info = patchInfo;
            entry.steps = patch.steps;
            entry.parsed = patch;
            patches.add(entry);
        }
        // Universal patches may declare overlay needs (smali,
        // added files/assets, manifest, dex). Turn each enabled
        // one into synthetic steps so the same cache/lock/
        // timeout/manifest-diff machinery runs them; per-guest
        // detection in build() applies only needed parts.
        for (String universalId : EngineScript.universalIds(
                script,
                PatchStore.enabledUniversalPatches(userId,
                        packageName),
                packageName, userId)) {
            UniversalPatch.Definition definition =
                    UniversalPatch.byId(universalId);
            if (definition == null) {
                EngineScript.CustomUniversal custom =
                        EngineScript.customById(script, universalId);
                if (custom != null) definition = custom.definition();
            }
            if (definition == null || !definition.hasOverlayNeeds()) {
                continue;
            }
            PatchSteps entry = new PatchSteps();
            entry.info = new PatchStore.PatchInfo();
            entry.info.id = "universal-" + definition.id;
            entry.info.name = "Universal: " + definition.title;
            entry.info.enabled = true;
            entry.universal = definition;
            entry.steps = definition.overlaySteps();
            patches.add(entry);
        }
        // Engine-script matchReplace actions become synthetic
        // overlay steps through the same machinery/cache.
        List<LainPatch.Step> scriptSteps = EngineScript
                .overlaySteps(script, packageName, userId);
        if (!scriptSteps.isEmpty()) {
            PatchSteps entry = new PatchSteps();
            entry.info = new PatchStore.PatchInfo();
            entry.info.id = "engine-script";
            entry.info.name = "Engine script";
            entry.info.enabled = true;
            try {
                entry.info.dir = EngineScript.scriptFile()
                        .getParentFile();
            } catch (Throwable ignored) {
            }
            entry.steps = scriptSteps;
            entry.cacheMaterial = "engine-script\n" + script.text;
            patches.add(entry);
        }
        return patches;
    }

    // ---- Launch gate -------------------------------------------------
    // A guest with overlay patches must not launch until its
    // overlay cache is finished. BlackBoxCore.startActivity (every
    // host launch path) asks here first; a cache miss starts the
    // build in the host process and the caller shows the gate
    // popup instead of launching. A guest that somehow binds
    // anyway (service/provider/notification bypass) is stopped in
    // run() below with the same popup. States:
    // ready | building | needed | failed.

    public static String overlayGateState(ApplicationInfo info,
                                          String packageName,
                                          int userId, Context context,
                                          boolean startBuild) {
        try {
            if (info == null || packageName == null) return "ready";
            EngineScript.Script script = EngineScript.load();
            List<PatchSteps> patches = loadPatchSteps(script,
                    packageName, userId, new ArrayList<>());
            if (patches.isEmpty()) return "ready";
            if (!VirtualRootManager.isEnabledSafe(userId,
                    packageName)) {
                return "ready";
            }
            File appDir = PatchStore.appDir(userId, packageName);
            File cacheDir = new File(appDir,
                    "overlay-" + cacheKey(info, patches));
            String key = userId + ":" + packageName;
            // Finished cache wins even while our own gate thread
            // is still registered (it checks state right after
            // buildOnly returns); an explicit rebuild deletes
            // done.marker and writes building.marker, so a ready
            // cache with no building marker is genuinely done.
            if (cacheReady(appDir, cacheDir, patches)) {
                return "ready";
            }
            // Progress says done and the done marker exists:
            // ready even if a stale building.marker or a missing
            // manifest diff makes cacheReady() say no. The
            // progress file is written after done.marker, so
            // this cannot fire mid-build; a genuine rebuild
            // resets progress to "building" first.
            String[] progress = readProgressFile(appDir);
            if ("done".equals(progress[0])
                    && new File(cacheDir, "done.marker").isFile()) {
                return "ready";
            }
            boolean building = isGateBuilding(key, appDir, cacheDir);
            if (building) {
                if (startBuild) watchGateCompletion(info,
                        packageName, userId, context);
                return "building";
            }
            boolean failed = new File(cacheDir,
                    "build-failed.marker").isFile()
                    || "failed".equals(readProgressFile(appDir)[0])
                    || "cancelled".equals(
                            readProgressFile(appDir)[0]);
            if (!startBuild) return failed ? "failed" : "needed";
            startGateBuild(info, packageName, userId, context);
            return "building";
        } catch (Throwable t) {
            Log.e(TAG, "Overlay gate check failed for "
                    + packageName, t);
            // Never brick a clone on a gate-check bug.
            return "ready";
        }
    }

    public static BuildProgress overlayGateProgress(int userId,
                                                    String packageName) {
        String key = userId + ":" + packageName;
        if (key.equals(progressKey)
                && !"idle".equals(progressState)) {
            return currentProgress();
        }
        try {
            String[] file = readProgressFile(
                    PatchStore.appDir(userId, packageName));
            int percent = 0;
            try {
                percent = Integer.parseInt(file[1]);
            } catch (Throwable ignored) {
            }
            return new BuildProgress(percent, file[2], file[0]);
        } catch (Throwable t) {
            return currentProgress();
        }
    }

    /** state, percent, phase, updatedMs from overlay-progress. */
    private static String[] readProgressFile(File appDir) {
        String[] out = {"idle", "0", "", "0"};
        try {
            File file = new File(appDir, "overlay-progress.txt");
            if (!file.isFile()) return out;
            for (String line : readText(file).split("\n")) {
                int eq = line.indexOf('=');
                if (eq <= 0) continue;
                String name = line.substring(0, eq);
                String value = line.substring(eq + 1);
                if ("state".equals(name)) out[0] = value;
                else if ("percent".equals(name)) out[1] = value;
                else if ("phase".equals(name)) out[2] = value;
                else if ("updated".equals(name)) out[3] = value;
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    private static boolean isGateBuilding(String key, File appDir,
                                          File cacheDir) {
        // Our own gate thread asking after buildOnly returned:
        // its GATE_BUILDS entry is itself, not a live builder.
        // Fall through to lock/marker checks, which reflect any
        // other process still building.
        if (!key.equals(GATE_OWNER.get())
                && GATE_BUILDS.contains(key)) return true;
        if (BUILDING.get() && key.equals(progressKey)) return true;
        // Another process holds the overlay lock = building.
        try {
            appDir.mkdirs();
            try (RandomAccessFile raf = new RandomAccessFile(
                    new File(appDir, "overlay.lock"), "rw")) {
                FileLock lock = null;
                try {
                    lock = raf.getChannel().tryLock();
                } catch (OverlappingFileLockException e) {
                    return true;
                }
                if (lock == null) return true;
                lock.release();
            }
        } catch (Throwable ignored) {
        }
        if (new File(cacheDir, "building.marker").isFile()) {
            String[] progress = readProgressFile(appDir);
            long updated = 0;
            try {
                updated = Long.parseLong(progress[3]);
            } catch (Throwable ignored) {
            }
            // Fresh progress = a live builder; stale marker with
            // no lock = crashed builder, allow a retry build.
            return System.currentTimeMillis() - updated < 120000L;
        }
        return false;
    }

    private static void startGateBuild(final ApplicationInfo info,
                                       final String packageName,
                                       final int userId,
                                       final Context context) {
        final String key = userId + ":" + packageName;
        if (!GATE_BUILDS.add(key)) return;
        Thread thread = new Thread(() -> {
            String terminal = "failed";
            GATE_OWNER.set(key);
            try {
                for (int attempt = 0; attempt < 4; attempt++) {
                    buildOnly(info, packageName, userId, context);
                    String state = overlayGateState(info,
                            packageName, userId, context, false);
                    if ("ready".equals(state)
                            || "failed".equals(state)) {
                        terminal = state;
                        break;
                    }
                    // Lock was held by another app's build and
                    // buildOnly gave up waiting: wait, then retry
                    // instead of leaving this guest unbuilt.
                    long deadline = System.currentTimeMillis()
                            + 16L * 60L * 1000L;
                    while ("building".equals(state)
                            && System.currentTimeMillis() < deadline) {
                        Thread.sleep(1000L);
                        state = overlayGateState(info, packageName,
                                userId, context, false);
                    }
                    if ("ready".equals(state)
                            || "failed".equals(state)) {
                        terminal = state;
                        break;
                    }
                }
            } catch (Throwable t) {
                Log.e(TAG, "Gate overlay build failed for "
                        + packageName, t);
            } finally {
                GATE_OWNER.remove();
                GATE_BUILDS.remove(key);
            }
            notifyGateFinished(context, packageName, userId,
                    "ready".equals(terminal));
        }, "lainpatch-gate-build");
        thread.setDaemon(true);
        thread.start();
    }

    /** Explicit build already running: notify/pop up at the end. */
    private static void watchGateCompletion(
            final ApplicationInfo info, final String packageName,
            final int userId, final Context context) {
        final String key = userId + ":" + packageName;
        if (GATE_BUILDS.contains(key)
                || !GATE_WATCHERS.add(key)) {
            return;
        }
        Thread thread = new Thread(() -> {
            String terminal = "failed";
            try {
                long deadline = System.currentTimeMillis()
                        + 20L * 60L * 1000L;
                while (System.currentTimeMillis() < deadline) {
                    String state = overlayGateState(info,
                            packageName, userId, context, false);
                    if ("ready".equals(state)
                            || "failed".equals(state)) {
                        terminal = state;
                        break;
                    }
                    if ("needed".equals(state)) {
                        // Builder died/gave up without a cache:
                        // start the gate build ourselves.
                        GATE_WATCHERS.remove(key);
                        startGateBuild(info, packageName, userId,
                                context);
                        return;
                    }
                    Thread.sleep(1000L);
                }
            } catch (Throwable t) {
                Log.e(TAG, "Gate watcher failed for "
                        + packageName, t);
            } finally {
                GATE_WATCHERS.remove(key);
            }
            notifyGateFinished(context, packageName, userId,
                    "ready".equals(terminal));
        }, "lainpatch-gate-watch");
        thread.setDaemon(true);
        thread.start();
    }

    private static void notifyGateFinished(Context context,
                                           String packageName,
                                           int userId,
                                           boolean ready) {
        try {
            Context host = top.niunaijun.blackbox.BlackBoxCore
                    .getContext();
            if (host == null) host = context;
            if (host == null) return;
            Intent popup = gatePopupIntent(host, packageName,
                    userId, ready ? "finished" : "failed");
            // Popup first (singleTop: updates the waiting dialog
            // if it is still open instead of stacking a second).
            try {
                host.startActivity(popup);
            } catch (Throwable ignored) {
                // Background-start blocked: notification below.
            }
            NotificationManager nm = (NotificationManager)
                    host.getSystemService(
                            Context.NOTIFICATION_SERVICE);
            if (nm == null) return;
            String channelId = "lainpatch-patch";
            if (Build.VERSION.SDK_INT >= 26) {
                nm.createNotificationChannel(new NotificationChannel(
                        channelId, "LainPatch builds",
                        NotificationManager.IMPORTANCE_DEFAULT));
            }
            int flags = PendingIntent.FLAG_UPDATE_CURRENT
                    | (Build.VERSION.SDK_INT >= 23
                            ? PendingIntent.FLAG_IMMUTABLE : 0);
            PendingIntent pending = PendingIntent.getActivity(host,
                    (userId + ":" + packageName).hashCode(), popup,
                    flags);
            Notification.Builder builder = Build.VERSION.SDK_INT >= 26
                    ? new Notification.Builder(host, channelId)
                    : new Notification.Builder(host);
            Notification notification = builder
                    .setSmallIcon(android.R.drawable
                            .stat_sys_download_done)
                    .setContentTitle(ready
                            ? "Overlay finished"
                            : "Overlay build failed")
                    .setContentText(ready
                            ? packageName + " is ready to launch"
                            : packageName
                                    + " could not be patched; tap"
                                    + " to retry")
                    .setContentIntent(pending)
                    .setAutoCancel(true)
                    .build();
            nm.notify(4200 + Math.abs(
                    (userId + ":" + packageName).hashCode() % 1000),
                    notification);
        } catch (Throwable t) {
            Log.w(TAG, "Gate finished notify failed", t);
        }
    }

    private static Intent gatePopupIntent(Context host,
                                          String packageName,
                                          int userId, String mode) {
        Intent popup = new Intent();
        popup.setClassName(host.getPackageName(),
                host.getPackageName()
                        + ".view.patch.OverlayGateActivity");
        popup.putExtra("pkg", packageName);
        popup.putExtra("userId", userId);
        popup.putExtra("mode", mode);
        popup.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        return popup;
    }

    /** Guest bound without the pre-launch gate: popup + stop it. */
    private static void blockGuestLaunch(Context context,
                                         String packageName,
                                         int userId,
                                         List<String> report) {
        report.add("Overlay build not finished: guest launch "
                + "BLOCKED (no unpatched launch). Build started/"
                + "running in host; popup shows progress, then "
                + "Launch now when finished.");
        try {
            Context host = top.niunaijun.blackbox.BlackBoxCore
                    .getContext();
            if (host == null) host = context;
            if (host != null) {
                host.startActivity(gatePopupIntent(host,
                        packageName, userId, "building"));
            }
        } catch (Throwable t) {
            Log.w(TAG, "Gate popup start failed", t);
        }
        finish(userId, packageName, report);
        String process = "";
        try {
            process = android.app.Application.getProcessName();
        } catch (Throwable ignored) {
        }
        String hostPkg = "";
        try {
            hostPkg = top.niunaijun.blackbox.BlackBoxCore
                    .getHostPkg();
        } catch (Throwable ignored) {
        }
        if (process != null && !process.isEmpty()
                && !process.equals(hostPkg)) {
            Process.killProcess(Process.myPid());
        }
    }

    private static void run(ApplicationInfo info,
                            String packageName, int userId,
                            ClassLoader guestClassLoader,
                            Context context, boolean apply) {
        List<String> report = new ArrayList<>();
        EngineScript.Script script = EngineScript.load();
        scriptRegexTimeoutMs = script.regexTimeoutMs;
        scriptMaxWildcardSmaliBytes = script.maxWildcardSmaliBytes;
        scriptNeedsDetection = script.needsDetection;
        scriptSkipMissingSteps = script.skipMissingSteps;
        scriptStrictNeeds = script.strictNeeds;
        long deadlineMs = System.currentTimeMillis()
                + (apply
                        ? (script.applyTimeoutMs > 0
                                ? script.applyTimeoutMs
                                : APPLY_BUILD_TIMEOUT_MS)
                        : (script.overlayBuildTimeoutMs > 0
                                ? script.overlayBuildTimeoutMs
                                : BUILD_ONLY_TIMEOUT_MS));
        int oldPriority = Process.getThreadPriority(Process.myTid());
        boolean buildingMarked = false;
        try {
            // A wildcard smali patch disassembles/scans the whole
            // guest: run at background priority so the host UI (same
            // device, often same process group) stays responsive
            // instead of ANRing, even though buildOnly is already
            // off the main thread.
            try {
                Process.setThreadPriority(
                        Process.THREAD_PRIORITY_BACKGROUND);
            } catch (Throwable ignored) {
            }
            List<String> loadNotes = new ArrayList<>();
            List<PatchSteps> patches = loadPatchSteps(script,
                    packageName, userId, loadNotes);
            int stepCount = 0;
            for (PatchSteps patch : patches) {
                stepCount += patch.steps.size();
            }
            if (patches.isEmpty()) {
                if (!loadNotes.isEmpty()) {
                    report.add("[" + new java.util.Date()
                            + "] LainPatch for " + packageName
                            + " (user " + userId + "), engine v"
                            + ENGINE_VERSION);
                    report.addAll(loadNotes);
                    report.add("No overlay steps to build; other"
                            + " patches/universals are unaffected.");
                }
                return;
            }
            progressKey = userId + ":" + packageName;
            progressFile = new File(PatchStore.appDir(userId,
                    packageName), "overlay-progress.txt");
            lastProgressFileText = "";
            progressReset("Starting overlay build");
            CANCEL_REQUESTED.set(false);
            BUILDING.set(true);
            buildingMarked = true;

            report.add("[" + new java.util.Date() + "] LainPatch script for " + packageName + " (user "
                    + userId + "): " + stepCount + " step(s) from "
                    + patches.size() + " patch(es), engine v"
                    + ENGINE_VERSION);
            report.addAll(loadNotes);
            for (String error : script.errors) {
                report.add("engine-script error: " + error);
            }
            report.addAll(EngineScript.logLines(script, packageName,
                    userId));
            // Write early so a crash/hang during overlay build still
            // leaves a visible log instead of "Nothing yet".
            PatchStore.writeOverlayLog(userId, packageName,
                    String.join("\n", report) + "\nBuilding overlay (first launch"
                    + " can take a while)...");
            if (!VirtualRootManager.isEnabledSafe(userId, packageName)) {
                progressFinish("Skipped: Virtual Root not enabled",
                        "skipped");
                report.add("SKIPPED script: Virtual Root not enabled");
                finish(userId, packageName, report);
                return;
            }

            File appDir = PatchStore.appDir(userId, packageName);
            String cacheKey = cacheKey(info, patches);
            File cacheDir = new File(appDir, "overlay-" + cacheKey);
            // Launch gate: a cache miss on guest bind must NOT
            // launch unpatched (old deferred behaviour) and must
            // NOT build synchronously here either (bindApplication
            // main thread, ANR kill mid-build). The host pre-launch
            // gate normally starts the build + popup before the
            // guest ever binds; this is the bypass path
            // (service/provider/notification): show the gate popup
            // (it starts/watches the host build) and stop this
            // guest process. Host "Build overlay now"
            // (apply=false) is unaffected.
            if (apply && !cacheReady(appDir, cacheDir, patches)) {
                progressFinish("Overlay not finished; launch "
                        + "blocked", "skipped");
                blockGuestLaunch(context, packageName, userId,
                        report);
                return;
            }
            // Several guest processes (main, :push, ...) plus the UI
            // "Build overlay now" can reach here at once and would
            // otherwise build/evict the same cache concurrently.
            // OVERLAY_LOCK serialises this process (and prevents a
            // same-JVM OverlappingFileLockException deadlock); the
            // file lock serialises across processes. The wait is
            // bounded: a guest must not hang forever behind another
            // process's build.
            synchronized (OVERLAY_LOCK) {
                OverlayLock lock = acquireOverlayLock(appDir, cacheDir,
                        patches, apply, report);
                try {
                    runCacheBuildApply(info, packageName, userId,
                            guestClassLoader, context, apply, patches,
                            appDir, cacheDir, lock.held, report,
                            deadlineMs);
                } finally {
                    lock.release();
                }
            }
            if (apply && !cacheReady(appDir, cacheDir, patches)) {
                // Lock/crash/abort path left no finished overlay:
                // block instead of launching unpatched.
                blockGuestLaunch(context, packageName, userId,
                        report);
                return;
            }
        } catch (Throwable t) {
            if ("building".equals(progressState)) {
                progressFinish("Build failed", "failed");
            }
            Log.e(TAG, "Patch script failed for " + packageName, t);
            report.add("Script FAILED: " + t.getClass().getSimpleName()
                    + ": " + t.getMessage());
        } finally {
            if (buildingMarked) BUILDING.set(false);
            try {
                Process.setThreadPriority(oldPriority);
            } catch (Throwable ignored) {
            }
        }
        finish(userId, packageName, report);
    }

    /** Held overlay file lock; {@code held=false} means another
     *  process still had it after the bounded wait (or locking is
     *  unavailable), so only a completed cache may be used. */
    private static final class OverlayLock {
        boolean held;
        RandomAccessFile file;
        FileLock lock;

        void release() {
            try {
                if (lock != null) lock.release();
            } catch (Throwable ignored) {
            }
            try {
                if (file != null) file.close();
            } catch (Throwable ignored) {
            }
            lock = null;
            file = null;
            held = false;
        }
    }

    private static OverlayLock acquireOverlayLock(File appDir,
                                                  File cacheDir,
                                                  List<PatchSteps> patches,
                                                  boolean apply,
                                                  List<String> report) {
        OverlayLock result = new OverlayLock();
        try {
            appDir.mkdirs();
            result.file = new RandomAccessFile(
                    new File(appDir, "overlay.lock"), "rw");
            FileChannel channel = result.file.getChannel();
            long deadline = System.currentTimeMillis()
                    + (apply ? LOCK_WAIT_APPLY_MS
                            : LOCK_WAIT_BUILD_ONLY_MS);
            while (true) {
                try {
                    result.lock = channel.tryLock();
                } catch (OverlappingFileLockException e) {
                    // Same JVM already holds it (re-entrant call);
                    // treat as held elsewhere, never deadlock.
                    result.lock = null;
                }
                if (result.lock != null) {
                    result.held = true;
                    return result;
                }
                // Another process is building. If it finishes the
                // cache while we wait, that completed cache is safe
                // to use read-only without the lock.
                if (cacheReady(appDir, cacheDir, patches)) {
                    report.add("Overlay lock held by another process;"
                            + " using its completed cache");
                    result.release();
                    return result;
                }
                if (CANCEL_REQUESTED.get()) {
                    report.add("Overlay build cancelled by user");
                    result.release();
                    return result;
                }
                if (System.currentTimeMillis() >= deadline) {
                    report.add("Overlay lock still held by another"
                            + " process after bounded wait");
                    result.release();
                    return result;
                }
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    report.add("Overlay lock wait interrupted");
                    result.release();
                    return result;
                }
            }
        } catch (Throwable t) {
            // Locking itself failed (filesystem etc.): proceed
            // without it rather than never patching. held stays
            // true so the normal cache/build path runs.
            report.add("Overlay lock unavailable (" + t.getMessage()
                    + "); proceeding without lock");
            result.release();
            result.held = true;
            return result;
        }
    }


    /** Marker format: engine=<v>\ntime=<epochMs>\nreason=<text>.
     *  Legacy markers ("building"/bare message) parse as engine -1,
     *  so an engine bump invalidates them instead of skipping
     *  forever (build-102: stale crash marker -> unpatched, no
     *  Morphe settings, every launch). */
    private static String markerText(String reason) {
        return "engine=" + ENGINE_VERSION + "\ntime="
                + System.currentTimeMillis() + "\nreason=" + reason + "\n";
    }
    private static int markerEngine(File f) {
        try {
            for (String line : readText(f).split("\n")) {
                if (line.startsWith("engine="))
                    return Integer.parseInt(line.substring(7).trim());
            }
        } catch (Throwable ignored) {}
        return -1;
    }
    private static String markerDescribe(File f) {
        try {
            String t = readText(f).replace("\n", " ").trim();
            return t.isEmpty() ? "(empty marker)" : t;
        } catch (Throwable e) { return "(unreadable marker)"; }
    }
    /** One automatic retry per cache+engine after a crash/timeout
     *  marker, then skip (no crash loop). Returns true to retry. */
    private static boolean claimAutoRetry(File cacheDir, List<String> report,
                                          String what) {
        File retry = new File(cacheDir, "auto-retry.marker");
        if (retry.isFile() && markerEngine(retry) == ENGINE_VERSION) {
            report.add("SKIPPED overlay: " + what + " again after the"
                    + " one automatic retry (engine v" + ENGINE_VERSION
                    + ", " + markerDescribe(retry) + "); launching"
                    + " unpatched. Use Build overlay now in Patch Files"
                    + " to retry with a visible log.");
            progressFinish("Skipped: previous build crashed", "skipped");
            return false;
        }
        try { writeText(retry, markerText(what)); } catch (Throwable ignored) {}
        report.add("Overlay auto-retry: " + what + "; retrying build"
                + " once automatically (engine v" + ENGINE_VERSION + ", "
                + new java.util.Date() + ") instead of skipping forever.");
        return true;
    }

    private static boolean manifestDiffMissing(File appDir, File cacheDir,
                                               List<PatchSteps> patches) {
        // A cache built without its manifest diff (or with the diff
        // since deleted) must not be reused: the virtual package
        // manager would never see the manifest changes. A completed
        // build (build-summary.txt present) with no diff file
        // legitimately produced no manifest changes; only
        // pre-summary caches can be missing a real diff.
        return new File(cacheDir, "done.marker").isFile()
                && hasManifestSteps(patches)
                && !new File(cacheDir, "build-summary.txt").isFile()
                && !new File(cacheDir, ManifestPatch.FILE_NAME).isFile()
                && !new File(appDir, ManifestPatch.FILE_NAME).isFile();
    }

    /** Completed cache that is not mid-rebuild; safe to read
     *  without holding the overlay lock. */
    private static boolean cacheReady(File appDir, File cacheDir,
                                      List<PatchSteps> patches) {
        return new File(cacheDir, "done.marker").isFile()
                && !new File(cacheDir, "building.marker").isFile()
                && !manifestDiffMissing(appDir, cacheDir, patches);
    }

    private static void runCacheBuildApply(ApplicationInfo info,
                                           String packageName, int userId,
                                           ClassLoader guestClassLoader,
                                           Context context, boolean apply,
                                           List<PatchSteps> patches,
                                           File appDir, File cacheDir,
                                           boolean lockHeld,
                                           List<String> report,
                                           long deadlineMs)
            throws Exception {
        File marker = new File(cacheDir, "done.marker");
        File building = new File(cacheDir, "building.marker");
        boolean diffMissing = manifestDiffMissing(appDir, cacheDir,
                patches);
        if (!lockHeld && (!cacheReady(appDir, cacheDir, patches)
                || !apply)) {
            // Another process is still building and there is no
            // completed cache to fall back on - or this is an
            // explicit rebuild, which mutates the cache and so
            // must never run concurrently with another build.
            // Never build the same cache concurrently.
            progressFinish("Another process is building the overlay",
                    "skipped");
            if (apply) {
                report.add("SKIPPED overlay: another process is"
                        + " building it; launching unpatched this"
                        + " time. Relaunch once the build finishes.");
            } else {
                report.add("Overlay build already running in another"
                        + " process; proceeding without rebuilding."
                        + " Check the log again shortly.");
            }
            return;
        }
        // "Build overlay now" (apply=false) is the user's retry
        // button: it must actually rebuild, never replay a cached
        // result. A build whose Morphe run FAILED was previously
        // cached as done, so retrying just replayed the failure
        // forever (build-100 TikTok log: cache hit + cached
        // "Morphe FAILED"). Guest launches (apply=true) still use
        // the cache so a failing bundle does not re-merge/retry
        // on every launch.
        boolean explicitRebuild = !apply && marker.isFile();
        if (marker.isFile() && !diffMissing && apply) {
            progressFinish("Overlay cache ready", "done");
            report.add("Overlay cache hit: " + cacheDir.getName()
                    + " (engine v" + ENGINE_VERSION + ")");
            restoreManifestDiff(appDir, cacheDir, report);
            File summary = new File(cacheDir, "build-summary.txt");
            if (summary.isFile()) {
                boolean cachedFailure = false;
                for (String line : readText(summary).split("\n")) {
                    if (!line.trim().isEmpty()) {
                        report.add("  [cached] " + line.trim());
                        if (line.contains("Morphe FAILED")
                                || line.contains("Script FAILED")) {
                            cachedFailure = true;
                        }
                    }
                }
                if (cachedFailure) {
                    report.add("  [cached] ⚠ cached build had a"
                            + " failure; tap Build overlay now in"
                            + " Patch Files to retry (it rebuilds"
                            + " instead of reusing this cache)");
                }
            }
        } else if (apply && !diffMissing
                && (new File(cacheDir, "build-failed.marker").isFile()
                    || building.isFile())
                && !claimAutoRetry(cacheDir, report,
                        building.isFile()
                            ? "previous build crashed mid-build ("
                                + markerDescribe(building) + ")"
                            : "previous build timed out/cancelled ("
                                + markerDescribe(new File(cacheDir,
                                    "build-failed.marker")) + ")")) {
            return;
        } else {
            report.add("Overlay fresh build: " + cacheDir.getName()
                    + " (engine v" + ENGINE_VERSION + ")"
                    + (diffMissing ? ", manifest diff was missing" : "")
                    + (explicitRebuild
                            ? ", explicit rebuild - cached result"
                                    + " discarded" : ""));
            cacheDir.mkdirs();
            if (!apply) {
                // Explicit rebuild is the retry path.
                new File(cacheDir, "build-failed.marker").delete();
                new File(cacheDir, "auto-retry.marker").delete();
            }
            // Never let outputs from a previous (possibly failed)
            // build leak into this one: a stale overlay.dex /
            // assets zip / morphe-dex would otherwise still apply
            // if this build produces none, and a stale done.marker
            // would mark an aborted rebuild as complete.
            marker.delete();
            new File(cacheDir, "build-summary.txt").delete();
            new File(cacheDir, "overlay.dex").delete();
            new File(cacheDir, "overlay-assets.zip").delete();
            deleteRecursively(new File(cacheDir, "morphe-dex"));
            deleteRecursively(new File(cacheDir, "modified-smali"));
            writeText(building, markerText("building"));
            try {
                build(info, appDir, cacheDir, patches, report,
                        packageName, userId, deadlineMs);
                // Transient Morphe failure (patch process bind
                // timed out/unavailable) must NOT be cached as a
                // completed overlay: v38 cached it as done, so
                // every later launch replayed "[cached] Morphe
                // FAILED" and Settings never applied. Leave no
                // done.marker, record build-failed instead: the
                // next launch gets the one automatic retry
                // (claimAutoRetry), and Build overlay now from
                // the host Patch screen always rebuilds. This
                // launch still applies the declarative fallback.
                boolean transientMorpheFailure = false;
                for (String line : report) {
                    if (line.contains("patch process unavailable")
                            || line.contains("patch process died")
                            || line.contains("bind timed out")
                            || line.contains(
                                    "bindService returned false")) {
                        transientMorpheFailure = true;
                        break;
                    }
                }
                if (transientMorpheFailure) {
                    marker.delete();
                    try {
                        writeText(new File(cacheDir,
                                "build-failed.marker"),
                                markerText("morphe patch process "
                                        + "unavailable (transient); "
                                        + "not cached"));
                    } catch (Throwable ignored) {
                    }
                    report.add("Overlay NOT cached: Morphe patch "
                            + "process was unavailable (transient); "
                            + "next launch auto-retries once, or "
                            + "tap Build overlay now in Patch Files "
                            + "(host process) to retry now.");
                } else {
                    writeText(marker, markerText("ok"));
                    // Successful build (incl. Morphe): clear every
                    // crash/timeout/retry guard so nothing stale
                    // can skip the overlay on a later launch.
                    new File(cacheDir, "build-failed.marker")
                            .delete();
                    new File(cacheDir, "auto-retry.marker").delete();
                }
            } catch (BuildAborted aborted) {
                try {
                    writeText(new File(cacheDir, "build-failed.marker"),
                            markerText(String.valueOf(
                                    aborted.getMessage())));
                } catch (Throwable ignored) {
                }
                progressFinish("cancelled by user".equals(
                        aborted.getMessage()) ? "Build cancelled"
                        : "Build stopped: " + aborted.getMessage(),
                        "cancelled by user".equals(
                                aborted.getMessage())
                                ? "cancelled" : "failed");
                report.add("Overlay build ABORTED: "
                        + aborted.getMessage()
                        + (apply ? "; launching unpatched. Use Build"
                                + " overlay now in Patch Files to"
                                + " retry." : "."));
                return;
            } finally {
                // Only a process death mid-build should leave the
                // marker (crash-loop guard); a caught exception
                // must not disable the overlay forever.
                building.delete();
            }
            evictOldCaches(appDir, cacheDir);
        }
        if (apply) {
            if (recordApplyAttempt(appDir, cacheDir, report)) {
                applyOutputs(cacheDir, guestClassLoader, context,
                        report);
            }
        } else {
            // An explicit rebuild is the user's reset button for
            // the crash-loop guard.
            new File(appDir, ATTEMPTS_FILE).delete();
            report.add("Overlay built only (not applied);"
                    + " launch the app to use it.");
        }
        if ("building".equals(progressState)) {
            progressFinish(apply ? "Overlay applied"
                    : "Overlay build complete", "done");
        }
    }

    /**
     * Crash-loop guard for a bad cached overlay: count apply
     * attempts that never reached guest Application.onCreate
     * (markGuestStarted clears the counter). After
     * MAX_APPLY_ATTEMPTS unsuccessful attempts inside the window,
     * skip the overlay for this launch and reset the counter, so
     * the next launch retries instead of the overlay being
     * permanently disabled. Returns true to apply.
     */
    private static boolean recordApplyAttempt(File appDir, File cacheDir,
                                              List<String> report) {
        File attemptsFile = new File(appDir, ATTEMPTS_FILE);
        long now = System.currentTimeMillis();
        long firstAttempt = now;
        int attempts = 0;
        try {
            if (attemptsFile.isFile()) {
                String[] lines = readText(attemptsFile).split("\n");
                if (lines.length >= 3
                        && cacheDir.getName().equals(lines[0].trim())) {
                    firstAttempt = Long.parseLong(lines[1].trim());
                    attempts = Integer.parseInt(lines[2].trim());
                    if (now - firstAttempt > ATTEMPT_WINDOW_MS
                            || firstAttempt > now) {
                        firstAttempt = now;
                        attempts = 0;
                    }
                }
            }
        } catch (Throwable ignored) {
            firstAttempt = now;
            attempts = 0;
        }
        if (attempts >= MAX_APPLY_ATTEMPTS) {
            attemptsFile.delete();
            report.add("SKIPPED overlay: crash-loop guard - "
                    + attempts + " launch(es) with cache "
                    + cacheDir.getName() + " never reached guest"
                    + " Application.onCreate within 5 minutes."
                    + " Launching without overlay dex/assets this"
                    + " time (manifest diff may still apply);"
                    + " counter reset, next launch retries the"
                    + " overlay. Use Build overlay now or fix/remove"
                    + " the patch if it keeps crashing.");
            Log.w(TAG, "Overlay crash-loop guard tripped for "
                    + cacheDir.getName());
            return false;
        }
        try {
            writeText(attemptsFile, cacheDir.getName() + "\n"
                    + firstAttempt + "\n" + (attempts + 1) + "\n");
        } catch (Throwable t) {
            report.add("Overlay apply-attempt counter not written: "
                    + t.getMessage());
        }
        return true;
    }

    /**
     * Guest Application.onCreate completed: the overlay (if any)
     * did not crash startup, so clear the crash-loop counter.
     * Called for every guest; keep it to one cheap file check.
     */
    public static void markGuestStarted(int userId, String packageName) {
        try {
            if (packageName == null) return;
            File attempts = new File(PatchStore.appDir(userId,
                    packageName), ATTEMPTS_FILE);
            if (attempts.isFile()) attempts.delete();
            RuntimePatchEngine.markGuestStarted(userId, packageName);
        } catch (Throwable ignored) {
        }
    }

    /** Keep only the current overlay cache; old keys hold full
     *  baksmali output and would grow storage without bound. */
    private static void evictOldCaches(File appDir, File keep) {
        try {
            File[] children = appDir.listFiles();
            if (children == null) return;
            for (File child : children) {
                if (child.isDirectory()
                        && child.getName().startsWith("overlay-")
                        && !child.getName().equals(keep.getName())) {
                    deleteRecursively(child);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static void deleteRecursively(File file) {
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) deleteRecursively(child);
        }
        file.delete();
    }

    private static boolean hasManifestSteps(List<PatchSteps> patches) {
        for (PatchSteps patch : patches) {
            for (LainPatch.Step step : patch.steps) {
                if (step.target != null
                        && step.target.contains("AndroidManifest")) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * On a cache hit the manifest diff is not regenerated, so make
     * sure the copy stored with the cache is the one the virtual
     * package manager reads from the app dir.
     */
    private static void restoreManifestDiff(File appDir, File cacheDir,
                                            List<String> report)
            throws Exception {
        File cached = new File(cacheDir, ManifestPatch.FILE_NAME);
        File live = new File(appDir, ManifestPatch.FILE_NAME);
        if (cached.isFile()) {
            byte[] bytes = readBytes(cached);
            if (!live.isFile()
                    || !Arrays.equals(bytes, readBytes(live))) {
                writeBytes(live, bytes);
                report.add("Manifest diff restored from overlay cache");
            }
        } else if (live.isFile() && hasManifestStepsMarker(cacheDir)) {
            // Cache was built by a patch set with no manifest changes;
            // a stale live diff must not keep applying.
            live.delete();
            report.add("Stale manifest diff removed (none in cache)");
        }
    }

    private static boolean hasManifestStepsMarker(File cacheDir) {
        return new File(cacheDir, "build-summary.txt").isFile();
    }

    private static void applyOutputs(File cacheDir, ClassLoader loader,
                                     Context context,
                                     List<String> report) throws Exception {
        // Morphe patched dex first (full guest replacements);
        // LainPatch overlay.dex injected after it wins on overlap.
        File morpheDexDir = new File(cacheDir, "morphe-dex");
        File[] morpheDex = morpheDexDir.listFiles();
        if (morpheDex != null) {
            Arrays.sort(morpheDex);
            for (File dex : morpheDex) {
                if (dex.getName().endsWith(".dex")) {
                    RuntimePatchEngine.injectDexFile(context, loader, dex);
                    report.add("Morphe patched dex prepended: "
                            + dex.getName() + " (" + dex.length()
                            + " bytes)");
                }
            }
        }
        File overlayDex = new File(cacheDir, "overlay.dex");
        if (overlayDex.isFile() && overlayDex.length() > 0) {
            RuntimePatchEngine.injectDexFile(context, loader, overlayDex);
            report.add("Overlay dex prepended (" + overlayDex.length()
                    + " bytes)");
        }
        File extraDexDir = new File(cacheDir, "dex");
        File[] extraDex = extraDexDir.listFiles();
        if (extraDex != null) {
            Arrays.sort(extraDex);
            for (File dex : extraDex) {
                if (dex.getName().endsWith(".dex")) {
                    RuntimePatchEngine.injectDexFile(context, loader, dex);
                    report.add("Injected dex " + dex.getName());
                }
            }
        }
        File assetsZip = new File(cacheDir, "overlay-assets.zip");
        if (assetsZip.isFile() && assetsZip.length() > 0) {
            int result = addAssetPath(context, assetsZip);
            report.add("Overlay assets zip registered via addAssetPath"
                    + " (result=" + result + ", " + assetsZip.length()
                    + " bytes)");
        }
        File libDir = new File(cacheDir, "lib");
        if (libDir.isDirectory()) {
            boolean ok = prependNativeLibraryDir(loader, libDir);
            report.add("Native lib overlay dir prepended: " + ok);
        }
    }

    private static int addAssetPath(Context context, File zip) {
        try {
            Object assets = context.getAssets();
            java.lang.reflect.Method method = assets.getClass()
                    .getMethod("addAssetPath", String.class);
            method.setAccessible(true);
            Object result = method.invoke(assets, zip.getAbsolutePath());
            return result instanceof Integer ? (Integer) result : -1;
        } catch (Throwable t) {
            Log.w(TAG, "addAssetPath failed", t);
            return -1;
        }
    }

    private static boolean prependNativeLibraryDir(ClassLoader loader,
                                                   File libDir) {
        try {
            java.lang.reflect.Field pathListField = findField(loader.getClass(), "pathList");
            pathListField.setAccessible(true);
            Object pathList = pathListField.get(loader);
            java.lang.reflect.Field dirsField = findField(pathList.getClass(),
                    "nativeLibraryDirectories");
            dirsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            List<File> dirs = (List<File>) dirsField.get(pathList);
            List<File> merged = new ArrayList<>();
            merged.add(libDir);
            if (dirs != null) merged.addAll(dirs);
            dirsField.set(pathList, merged);
            // Clear cached native library path elements if present.
            try {
                java.lang.reflect.Field elementsField = findField(pathList.getClass(),
                        "nativeLibraryPathElements");
                elementsField.setAccessible(true);
                java.lang.reflect.Method make = findMethod(pathList.getClass(),
                        "makePathElements", List.class);
                make.setAccessible(true);
                elementsField.set(pathList, make.invoke(pathList, merged));
            } catch (Throwable ignored) {
            }
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "prependNativeLibraryDir failed", t);
            return false;
        }
    }

    // ---- Script execution ------------------------------------------------

    private static final class Work {
        ApplicationInfo info;
        File cacheDir;
        File smaliRoot;
        Map<File, String> modifiedSmali = new LinkedHashMap<>();
        List<File> addedSmali = new ArrayList<>();
        Map<String, byte[]> overlayEntries = new LinkedHashMap<>();
        // File-backed overlay entries (Morphe patched resources):
        // streamed into the zip, never byte[] in heap.
        Map<String, File> overlayEntryFiles = new LinkedHashMap<>();
        Map<String, String> variables = new HashMap<>();
        Set<String> disassembled = new LinkedHashSet<>();
        List<File> guestDexFiles;
        List<String> report;
        String manifestOriginal;
        String manifestPatched;
        File appDir;
        String packageName;
        int userId;
        long deadlineMs;
        long lastProgressFlushMs;
        double progressTotalUnits;
        double progressDoneUnits;
        int progressLastPercent;
        Map<String, List<String>> dexClassPaths = new HashMap<>();
        Set<String> guestClasses;
        Set<String> guestEntries;
        // In-memory dexlib2 index (MT Manager style): class defs by
        // path + lazily built search text, so wildcard steps
        // prefilter without disassembling 16k classes to files.
        ResourcePatch.Arsc guestArsc;
        Map<String, byte[]> modifiedResources =
                new LinkedHashMap<>();
        Map<String, ResourcePatch.OverlayEntry> resourceOverlays =
                new LinkedHashMap<>();
        Map<String, ClassDef> classDefsByPath;
        Map<String, String> classIndexText = new ConcurrentHashMap<>();
        Set<String> disassembledClasses = new LinkedHashSet<>();
    }

    private static void progress(Work work, String message) {
        work.report.add(message);
        long now = System.currentTimeMillis();
        if (now - work.lastProgressFlushMs < 2000L) return;
        work.lastProgressFlushMs = now;
        try {
            PatchStore.writeOverlayLog(work.userId, work.packageName,
                    String.join("\n", work.report)
                            + "\nBuilding overlay... (progress above;"
                            + " Cancel in Patch Files stops it)");
        } catch (Throwable ignored) {
        }
    }

    /** Advance completed work; percent derived from the upfront
     *  estimate (steps + dex classes + scan files), monotonic. */
    private static void progressAdd(Work work, double units,
                                    String phase) {
        synchronized (work) {
        work.progressDoneUnits += units;
        int percent = percentFor(work.progressDoneUnits,
                work.progressTotalUnits, work.progressLastPercent);
        work.progressLastPercent = percent;
        setProgress(percent, percent, 0L, phase, "building");
        }
    }

    /** Start a long segment (disassembly/assembly/scan) whose
     *  units are credited on completion; until then the bar
     *  time-interpolates toward the segment end. */
    private static void progressSegment(Work work, double units,
                                        long expectedMs,
                                        String phase) {
        int base = percentFor(work.progressDoneUnits,
                work.progressTotalUnits, work.progressLastPercent);
        int end = percentFor(work.progressDoneUnits + units,
                work.progressTotalUnits, base);
        work.progressLastPercent = base;
        setProgress(base, end, Math.max(1000L, expectedMs),
                phase, "building");
    }

    /** Upfront work estimate so percent is real, not fake:
     *  fixed overhead (extract/needs/manifest/assembly/zip) +
     *  per-step base + disassembly classes (once) + one scan of
     *  every class per wildcard/smali step. Dex class lists are
     *  cached here and reused by disassembly/needs checks. */
    private static void estimateProgressTotal(Work work,
                                              List<PatchSteps> patches) {
        int steps0 = 0;
        boolean needsClasses = false;
        for (PatchSteps patch : patches) {
            for (LainPatch.Step step : patch.steps) {
                steps0++;
                String t = step.target == null ? ""
                        : step.target.replace('\\', '/');
                if (t.contains("smali")
                        || "LAUNCHER_ACTIVITIES".equals(step.type)
                        || "ACTIVITIES".equals(step.type)) {
                    needsClasses = true;
                }
            }
        }
        long totalClasses = 0;
        for (File dexFile : needsClasses ? work.guestDexFiles
                : java.util.Collections.<File>emptyList()) {
            try {
                List<String> paths = work.dexClassPaths.get(
                        dexFile.getName());
                if (paths == null) {
                    DexFile dex = DexFileFactory.loadDexFile(dexFile,
                            Opcodes.forApi(28));
                    paths = new ArrayList<>();
                    for (ClassDef classDef : dex.getClasses()) {
                        String type = classDef.getType();
                        paths.add(type.substring(1,
                                type.length() - 1));
                    }
                    work.dexClassPaths.put(dexFile.getName(), paths);
                }
                totalClasses += paths.size();
            } catch (Throwable ignored) {
                totalClasses += 1000;
            }
        }
        int steps = 0;
        int scanSteps = 0;
        boolean disassembly = false;
        for (PatchSteps patch : patches) {
            for (LainPatch.Step step : patch.steps) {
                steps++;
                String target = step.target == null ? ""
                        : step.target.replace('\\', '/');
                if ("LAUNCHER_ACTIVITIES".equals(step.type)
                        || "ACTIVITIES".equals(step.type)) {
                    scanSteps++;
                    disassembly = true;
                } else if (target.contains("smali")) {
                    scanSteps++;
                    disassembly = true;
                }
            }
        }
        // Candidate prefilter scans the index (fast); only
        // candidates disassemble, so no whole-dex unit charge.
        work.progressTotalUnits = 120.0 + steps * 10.0
                + scanSteps * (double) Math.max(totalClasses, 1);
        work.report.add("  progress estimate: " + totalClasses
                + " guest class(es), " + steps + " step(s), "
                + scanSteps + " smali scan(s)");
    }

    private static void build(ApplicationInfo info, File appDir,
                              File cacheDir, List<PatchSteps> patches,
                              List<String> report, String packageName,
                              int userId, long deadlineMs)
            throws Exception {
        int reportStart = report.size();
        Work work = new Work();
        work.info = info;
        work.cacheDir = cacheDir;
        work.report = report;
        work.appDir = appDir;
        work.packageName = packageName;
        work.userId = userId;
        work.deadlineMs = deadlineMs;
        File workDir = new File(cacheDir, "work");
        // Candidate smali cache shared across patches for this
        // guest APK version: a second patch reuses disassembly
        // instead of redoing it. Modified classes are written
        // elsewhere at assembly, never back into this cache.
        work.smaliRoot = new File(appDir,
                "smali-cache-" + guestCacheTag(info));
        work.smaliRoot.mkdirs();
        evictOldSmaliCaches(appDir, work.smaliRoot);
        progressSegment(work, 20, 5000L, "Extracting guest dex");
        work.guestDexFiles = extractGuestDex(info, workDir, report);
        estimateProgressTotal(work, patches);
        progressAdd(work, 20, "Checking patch needs");

        for (PatchSteps patch : patches) {
            checkAborted(deadlineMs);
            progress(work, "Patch '" + patch.info.name + "':");
            progressSegment(work, 10, 5000L,
                    "Checking needs: " + patch.info.name);
            if (patch.universal != null) {
                PatchSteps filtered = new PatchSteps();
                filtered.info = patch.info;
                filtered.universal = patch.universal;
                filtered.steps = detectUniversalNeeds(work, patch);
                executeSteps(work, filtered);
            } else if (MorpheOverlay.isBundle(patch.info)) {
                // Compiled Morphe/ReVanced bundle: run the embedded
                // Morphe Patcher on the guest APK and fold patched
                // dex/resources/manifest into this overlay. Only on
                // engine failure do the declarative steps run.
                // Drop the builder's dex index/search text before
                // Morphe loads the whole guest class graph; it is
                // rebuilt on demand for later declarative steps.
                work.classDefsByPath = null;
                work.classIndexText.clear();
                work.guestClasses = null;
                work.dexClassPaths.clear();
                System.gc();
                String[] manifestOut = new String[2];
                boolean ran = MorpheOverlay.run(info, patch.info,
                        cacheDir, work.overlayEntryFiles, manifestOut,
                        new MorpheOverlay.Host() {
                            @Override public void log(String line) {
                                DexOverlayBuilder.progress(work, line);
                            }
                            @Override public void progress(
                                    String phase, int percent) {
                                int shown = Math.max(percent,
                                        work.progressLastPercent);
                                work.progressLastPercent = shown;
                                setProgress(shown, shown, 0L, phase,
                                        "building");
                            }
                            @Override public boolean cancelled() {
                                return CANCEL_REQUESTED.get();
                            }
                            @Override public long deadlineMs() {
                                return deadlineMs;
                            }
                        });
                if (manifestOut[1] != null) {
                    if (work.manifestPatched != null) {
                        progress(work, "  Morphe manifest overrides "
                                + "earlier manifest patch in this build");
                    }
                    work.manifestOriginal = manifestOut[0];
                    work.manifestPatched = manifestOut[1];
                }
                if (!ran) {
                    PatchSteps filtered = new PatchSteps();
                    filtered.info = patch.info;
                    filtered.parsed = patch.parsed;
                    filtered.steps = detectImportedNeeds(work, patch);
                    executeSteps(work, filtered);
                }
            } else {
                PatchSteps filtered = new PatchSteps();
                filtered.info = patch.info;
                filtered.parsed = patch.parsed;
                filtered.steps = detectImportedNeeds(work, patch);
                executeSteps(work, filtered);
            }
        }
        progressAdd(work, 20, "Writing manifest diff");
        if (work.manifestPatched != null) {
            report.add("  " + ManifestPatch.storeDiff(appDir, packageName,
                    work.manifestOriginal, work.manifestPatched));
        } else {
            new File(appDir, ManifestPatch.FILE_NAME).delete();
        }
        // Keep the manifest diff with the cache so a later cache hit
        // can restore it instead of skipping manifest changes.
        File liveDiff = new File(appDir, ManifestPatch.FILE_NAME);
        File cachedDiff = new File(cacheDir, ManifestPatch.FILE_NAME);
        if (liveDiff.isFile()) {
            writeBytes(cachedDiff, readBytes(liveDiff));
        } else if (cachedDiff.exists()) {
            cachedDiff.delete();
        }
        if (!work.addedSmali.isEmpty()) {
            report.add("Merged/added smali class(es): "
                    + work.addedSmali.size());
        }

        // Assemble patched + added smali into overlay dex.
        List<String> inputs = new ArrayList<>();
        File modifiedDir = new File(cacheDir, "modified-smali");
        for (Map.Entry<File, String> entry : work.modifiedSmali.entrySet()) {
            String relative = work.smaliRoot.toURI()
                    .relativize(entry.getKey().toURI()).getPath();
            File out = new File(modifiedDir, relative);
            out.getParentFile().mkdirs();
            writeText(out, entry.getValue());
            inputs.add(out.getAbsolutePath());
        }
        for (File added : work.addedSmali) {
            inputs.add(added.getAbsolutePath());
        }
        checkAborted(deadlineMs);
        if (!inputs.isEmpty()) {
            progress(work, "Assembling overlay dex from "
                    + inputs.size() + " class(es)...");
            progressSegment(work, 60,
                    Math.max(3000L, inputs.size() * 20L),
                    "Assembling overlay dex (" + inputs.size()
                            + " classes)");
            cacheDir.mkdirs();
            // Morphe patched dex (cacheDir/morphe-dex) is injected
            // at install time, ahead of this overlay.dex.
            File overlayDex = new File(cacheDir, "overlay.dex");
            SmaliOptions options = new SmaliOptions();
            options.outputDexFile = overlayDex.getAbsolutePath();
            options.apiLevel = 28;
            options.verboseErrors = true;
            boolean ok = Smali.assemble(options, inputs);
            progressAdd(work, 60, "Overlay dex assembled");
            report.add("Assembled overlay dex from " + inputs.size()
                    + " class(es) (" + work.modifiedSmali.size()
                    + " modified, " + work.addedSmali.size()
                    + " merged/added): " + ok);
            if (!ok && overlayDex.exists()) overlayDex.delete();
        }

        if (!work.resourceOverlays.isEmpty()) {
            byte[] overlayArsc = ResourcePatch.buildOverlayArsc(
                    new ArrayList<>(work.resourceOverlays.values()),
                    work.guestArsc);
            if (work.overlayEntries.containsKey("resources.arsc")
                    || work.overlayEntryFiles.containsKey(
                            "resources.arsc")) {
                report.add("Overlay resources.arsc generated ("
                        + work.resourceOverlays.size()
                        + " entr(ies)); merged resources.arsc"
                        + " replaced by generated one");
            } else {
                report.add("Overlay resources.arsc generated: "
                        + work.resourceOverlays.size()
                        + " entr(ies) redefined, "
                        + work.modifiedResources.size()
                        + " res XML file(s) modified");
            }
            work.overlayEntryFiles.remove("resources.arsc");
            work.overlayEntries.put("resources.arsc", overlayArsc);
        }
        if (!work.overlayEntries.isEmpty()
                || !work.overlayEntryFiles.isEmpty()) {
            cacheDir.mkdirs();
            File assetsZip = new File(cacheDir, "overlay-assets.zip");
            int zipEntries = 0;
            try (ZipOutputStream zip = new ZipOutputStream(
                    new FileOutputStream(assetsZip))) {
                // resources.arsc first and STORED (4-byte aligned
                // at offset 44) so AssetManager can mmap the
                // overlay table like a real APK. Byte-backed
                // (generated) or file-backed (Morphe): CRC and
                // copy are streamed either way.
                byte[] arscBytes =
                        work.overlayEntries.get("resources.arsc");
                File arscFile =
                        work.overlayEntryFiles.get("resources.arsc");
                if (arscBytes != null || arscFile != null) {
                    long arscSize = arscBytes != null
                            ? arscBytes.length : arscFile.length();
                    java.util.zip.CRC32 crc =
                            new java.util.zip.CRC32();
                    if (arscBytes != null) {
                        crc.update(arscBytes);
                    } else {
                        crcFile(arscFile, crc);
                    }
                    ZipEntry arscEntry =
                            new ZipEntry("resources.arsc");
                    arscEntry.setMethod(ZipEntry.STORED);
                    arscEntry.setSize(arscSize);
                    arscEntry.setCompressedSize(arscSize);
                    arscEntry.setCrc(crc.getValue());
                    zip.putNextEntry(arscEntry);
                    if (arscBytes != null) {
                        zip.write(arscBytes);
                    } else {
                        copyFileTo(arscFile, zip);
                    }
                    zip.closeEntry();
                    zipEntries++;
                }
                for (Map.Entry<String, File> entry
                        : work.overlayEntryFiles.entrySet()) {
                    if ("resources.arsc".equals(entry.getKey())
                            || work.overlayEntries.containsKey(
                                    entry.getKey())) {
                        continue;
                    }
                    zip.putNextEntry(new ZipEntry(entry.getKey()));
                    copyFileTo(entry.getValue(), zip);
                    zip.closeEntry();
                    zipEntries++;
                }
                for (Map.Entry<String, byte[]> entry
                        : work.overlayEntries.entrySet()) {
                    if ("resources.arsc".equals(entry.getKey())) {
                        continue;
                    }
                    zip.putNextEntry(new ZipEntry(entry.getKey()));
                    zip.write(entry.getValue());
                    zip.closeEntry();
                    zipEntries++;
                }
            }
            // Release entry bytes before assembly/cache writes.
            work.overlayEntries.clear();
            work.overlayEntryFiles.clear();
            progressAdd(work, 20, "Writing overlay assets");
            report.add("Overlay assets zip: " + zipEntries
                    + " entr(ies) (streamed)");
        }
        // Replay these lines on a cache hit so the log still proves
        // what the cached overlay contains.
        cacheDir.mkdirs();
        progressAdd(work, 20, "Finishing overlay build");
        writeText(new File(cacheDir, "build-summary.txt"),
                String.join("\n",
                        report.subList(reportStart, report.size())));
    }

    /**
     * Universal needs detection: check what this guest actually
     * has (classes in its dexes, text in its decoded manifest)
     * and keep only the overlay parts that fit. Every decision is
     * logged so the apply log proves why a part applied/skipped.
     */
    private static List<LainPatch.Step> detectUniversalNeeds(
            Work work, PatchSteps patch) {
        List<LainPatch.Step> kept = new ArrayList<>();
        Set<String> guestClasses = guestClasses(work);
        String manifestText = null;
        boolean manifestChecked = false;
        for (LainPatch.Step step : patch.steps) {
            UniversalPatch.Need need = step.universalNeed;
            if (need == null) {
                kept.add(step);
                continue;
            }
            String skipReason = null;
            for (String required : need.requiredClasses) {
                if (!guestClasses.contains(required)) {
                    skipReason = "guest has no " + required;
                    break;
                }
            }
            if (skipReason == null && need.anyOfClasses.length > 0) {
                boolean any = false;
                for (String candidate : need.anyOfClasses) {
                    if (guestClasses.contains(candidate)) {
                        any = true;
                        break;
                    }
                }
                if (!any) {
                    skipReason = "guest has none of "
                            + String.join(", ", need.anyOfClasses);
                }
            }
            if (skipReason == null
                    && need.requiredManifestText != null
                    && !need.requiredManifestText.isEmpty()) {
                if (!manifestChecked) {
                    manifestChecked = true;
                    try {
                        byte[] manifest = readGuestEntry(work.info,
                                "AndroidManifest.xml");
                        manifestText = manifest == null ? null
                                : ManifestPatch.decodeAxml(manifest);
                    } catch (Throwable t) {
                        manifestText = null;
                    }
                }
                if (manifestText == null || !manifestText.contains(
                        need.requiredManifestText)) {
                    skipReason = "manifest has no "
                            + need.requiredManifestText;
                }
            }
            if (skipReason == null) {
                work.report.add("  need " + need.kind + " '"
                        + need.description + "': guest matches, applying");
                kept.add(step);
            } else {
                work.report.add("  need " + need.kind + " '"
                        + need.description + "': skipped ("
                        + skipReason + ")");
            }
        }
        return kept;
    }

    /**
     * Imported patch-file needs detection: analyze the patch's
     * steps/rules/pack files, check each need against this guest
     * (dex classes + APK entries, no disassembly), log
     * detected/supplied/missing/unsupported, and drop steps that
     * cannot possibly apply (missing pack file, guest class/entry
     * absent, resources.arsc) so they neither waste a whole-dex
     * scan nor fail silently. Everything the engine can supply
     * itself (overlay dex assembly, manifest diff, asset/native/dex
     * injection) is supplied automatically by the step executors.
     */
    private static List<LainPatch.Step> detectImportedNeeds(
            Work work, PatchSteps patch) {
        if (patch.parsed == null) return patch.steps;
        if (scriptNeedsDetection == 0) {
            work.report.add("  needs detection OFF (engine script):"
                    + " running all steps unchecked");
            return patch.steps;
        }
        List<PatchNeeds.Need> needs = PatchNeeds.analyze(patch.parsed,
                PatchStore.listPackFiles(patch.info));
        // Only pay the guest class scan when a need asks for it.
        Set<String> classes = null;
        Set<String> entries = null;
        for (PatchNeeds.Need need : needs) {
            if (need.status != PatchNeeds.Status.GUEST_CHECK) continue;
            if (need.guestClass != null && classes == null) {
                classes = guestClasses(work);
            }
            if ((need.guestEntry != null
                    || need.guestEntryPattern != null)
                    && entries == null) {
                entries = guestEntries(work);
            }
        }
        List<String> lines = PatchNeeds.checkGuest(needs, classes,
                entries);
        for (LainPatch.Step step : patch.steps) {
            if (step.targetDefaulted) {
                work.report.add("  [" + step.type + "] TARGET empty"
                        + " in patch; defaulted to "
                        + LainPatch.DEFAULT_SMALI_TARGET
                        + " (all smali)");
            }
            if (step.matchWholeFile) {
                work.report.add("  [" + step.type + "] MATCH empty"
                        + " in patch; replacing whole target file "
                        + step.target.trim().split("\n")[0].trim());
            }
        }
        work.report.add("  " + PatchNeeds.summary(needs));
        work.report.addAll(lines);
        Set<LainPatch.Step> skip = PatchNeeds.stepsToSkip(needs);
        if (!skip.isEmpty() && scriptStrictNeeds == 1) {
            work.report.add("  STRICT NEEDS (engine script): "
                    + skip.size() + " step(s) cannot apply; "
                    + "aborting this patch's steps");
            return new ArrayList<>();
        }
        if (!skip.isEmpty() && scriptSkipMissingSteps == 0) {
            work.report.add("  skipMissingSteps OFF (engine script):"
                    + " trying " + skip.size()
                    + " step(s) with missing needs anyway");
            return patch.steps;
        }
        if (skip.isEmpty()) return patch.steps;
        List<LainPatch.Step> kept = new ArrayList<>();
        for (LainPatch.Step step : patch.steps) {
            if (skip.contains(step)) {
                work.report.add("  step skipped (need missing/"
                        + "unsupported): " + step.describe());
            } else {
                kept.add(step);
            }
        }
        return kept;
    }

    /** All entry names in the guest APK(s), without reading them. */
    private static Set<String> guestEntries(Work work) {
        if (work.guestEntries != null) return work.guestEntries;
        Set<String> entries = new LinkedHashSet<>();
        for (String apkPath : apkPaths(work.info)) {
            File apk = new File(apkPath);
            if (!apk.isFile()) continue;
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> all = zip.entries();
                while (all.hasMoreElements()) {
                    ZipEntry entry = all.nextElement();
                    if (!entry.isDirectory()) {
                        entries.add(entry.getName());
                    }
                }
            } catch (Throwable t) {
                work.report.add("  guest entry scan failed for "
                        + apk.getName() + ": " + t.getMessage());
            }
        }
        work.guestEntries = entries;
        return entries;
    }

    /** All class names in the guest dexes, without disassembly. */
    private static Set<String> guestClasses(Work work) {
        if (work.guestClasses != null) return work.guestClasses;
        Set<String> classes = new LinkedHashSet<>();
        for (File dexFile : work.guestDexFiles) {
            try {
                List<String> paths = work.dexClassPaths.get(
                        dexFile.getName());
                if (paths == null) {
                    DexFile dex = DexFileFactory.loadDexFile(dexFile,
                            Opcodes.forApi(28));
                    paths = new ArrayList<>();
                    for (ClassDef classDef : dex.getClasses()) {
                        String type = classDef.getType();
                        paths.add(type.substring(1, type.length() - 1));
                    }
                    work.dexClassPaths.put(dexFile.getName(), paths);
                }
                for (String path : paths) {
                    classes.add(path.replace('/', '.'));
                }
            } catch (Throwable t) {
                work.report.add("  guest class scan failed for "
                        + dexFile.getName() + ": " + t.getMessage());
            }
        }
        work.guestClasses = classes;
        return classes;
    }

    private static void executeSteps(Work work, PatchSteps patch)
            throws Exception {
        List<LainPatch.Step> steps = patch.steps;
        Map<String, Integer> labels = new HashMap<>();
        for (int i = 0; i < steps.size(); i++) {
            if (!steps.get(i).name.isEmpty()
                    && !labels.containsKey(steps.get(i).name)) {
                labels.put(steps.get(i).name, i);
            }
        }
        Set<String> gotoTargets = new LinkedHashSet<>();
        for (LainPatch.Step candidate : steps) {
            if (candidate.gotoName != null
                    && !candidate.gotoName.isEmpty()) {
                gotoTargets.add(candidate.gotoName.trim());
            }
        }
        int pc = 0;
        int executed = 0;
        while (pc >= 0 && pc < steps.size()) {
            if (++executed > MAX_STEPS) {
                work.report.add("  step limit reached, stopping script");
                break;
            }
            LainPatch.Step step = steps.get(pc);
            checkAborted(work.deadlineMs);
            progress(work, "  step " + (pc + 1) + "/" + steps.size()
                    + ": " + step.describe());
            progressSegment(work, 10, 10000L, "Step " + (pc + 1)
                    + "/" + steps.size() + ": " + step.describe());
            int next = pc + 1;
            try {
            // Batch consecutive smali MATCH_REPLACE /
            // LAUNCHER_ACTIVITIES steps into one in-memory pass
            // over the union of candidates (disassemble once,
            // apply all steps per class in order). A step that
            // is a GOTO target starts a new batch so jumps land
            // exactly where the script says.
            if (isBatchableSmaliStep(work, step)) {
                List<LainPatch.Step> batchSteps = new ArrayList<>();
                batchSteps.add(step);
                int look = pc + 1;
                while (look < steps.size()) {
                    LainPatch.Step following = steps.get(look);
                    if (!following.name.isEmpty()
                            && gotoTargets.contains(
                                    following.name.trim())) {
                        break;
                    }
                    if (!isBatchableSmaliStep(work, following)) {
                        break;
                    }
                    batchSteps.add(following);
                    look++;
                }
                if (batchSteps.size() > 1) {
                    progress(work, "  batching " + batchSteps.size()
                            + " consecutive smali step(s) into one"
                            + " in-memory scan");
                    try {
                        executeSmaliBatch(work, batchSteps);
                    } catch (BuildAborted aborted) {
                        throw aborted;
                    } catch (Throwable batchFailure) {
                        // Do not retry subsets of a failed batch:
                        // that re-scans and re-logs the same error
                        // once per remaining step.
                        work.report.add("  batch FAILED: "
                                + batchFailure.getClass()
                                        .getSimpleName() + ": "
                                + batchFailure.getMessage());
                    }
                    executed += batchSteps.size() - 1;
                    progressAdd(work, 10.0 * batchSteps.size(),
                            "Steps " + (pc + 1) + "-" + look + "/"
                            + steps.size() + " done");
                    pc = look;
                    continue;
                }
            }
            switch (step.type) {
                case "DUMMY":
                    break;
                case "GOTO": {
                    Integer target = labels.get(substitute(work, step.gotoName));
                    if (target == null) {
                        work.report.add("  GOTO unknown label "
                                + step.gotoName);
                    } else {
                        next = target;
                    }
                    break;
                }
                case "MATCH_GOTO": {
                    if (matchExists(work, step)) {
                        Integer target = labels.get(
                                substitute(work, step.gotoName));
                        if (target != null) next = target;
                        work.report.add("  MATCH_GOTO " + step.name
                                + ": matched -> " + step.gotoName);
                    } else {
                        work.report.add("  MATCH_GOTO " + step.name
                                + ": no match, continuing");
                    }
                    break;
                }
                case "MATCH_ASSIGN":
                    matchAssign(work, step);
                    break;
                case "LAUNCHER_ACTIVITIES":
                case "ACTIVITIES":
                    launcherActivities(work, step);
                    break;
                case "MATCH_REPLACE":
                    matchReplace(work, patch, step);
                    break;
                case "ADD_FILES":
                    addFiles(work, patch, step);
                    break;
                case "REMOVE_FILES":
                    removeFiles(work, step);
                    break;
                case "MERGE":
                    merge(work, patch, step);
                    break;
                default:
                    work.report.add("  unknown step " + step.describe());
                    break;
            }
            } catch (BuildAborted aborted) {
                throw aborted;
            } catch (Throwable stepFailure) {
                // One bad step (e.g. invalid regex) must not kill
                // the whole script or leave the crash-loop marker.
                work.report.add("  step FAILED: " + step.describe()
                        + " (" + stepFailure.getClass().getSimpleName()
                        + ": " + stepFailure.getMessage() + ")");
            }
            progressAdd(work, 10, "Step " + (pc + 1) + "/"
                    + steps.size() + " done");
            pc = next;
        }
    }

    private static boolean isBatchableSmaliStep(Work work,
                                                LainPatch.Step step) {
        if ("LAUNCHER_ACTIVITIES".equals(step.type)
                || "ACTIVITIES".equals(step.type)) {
            return true;
        }
        if (!"MATCH_REPLACE".equals(step.type)) return false;
        String target = substitute(work, step.target).trim()
                .split("\n")[0].trim();
        return target.replace('\\', '/').contains("smali");
    }

    private static String substitute(Work work, String text) {
        if (text == null) return "";
        String result = text;
        for (Map.Entry<String, String> var : work.variables.entrySet()) {
            result = result.replace("${" + var.getKey() + "}", var.getValue());
        }
        return result;
    }

    private static String targetContent(Work work, LainPatch.Step step)
            throws Exception {
        String target = substitute(work, step.target).trim();
        String first = target.split("\n")[0].trim();
        if (first.replace('\\', '/').contains("smali")) {
            ensureDisassembled(work, first);
            List<File> files = resolveTargetFiles(work.smaliRoot, first);
            StringBuilder content = new StringBuilder();
            for (File file : files) {
                content.append(work.modifiedSmali.containsKey(file)
                        ? work.modifiedSmali.get(file) : readText(file));
                content.append('\n');
            }
            return content.toString();
        }
        if (ResourcePatch.isValuesTarget(first)) {
            return ResourcePatch.decodeValues(guestArsc(work), first);
        }
        if (ResourcePatch.isCompiledXmlTarget(first)) {
            for (String entry : guestEntries(work)) {
                if (!ResourcePatch.globMatches(first, entry)) {
                    continue;
                }
                byte[] bytes = work.modifiedResources.get(entry);
                if (bytes == null) {
                    bytes = readGuestEntry(work.info, entry);
                }
                if (bytes != null) {
                    return ResourcePatch.decodeToText(
                            ResourcePatch.parse(bytes,
                                    guestArsc(work)));
                }
            }
            return "";
        }
        byte[] bytes = readGuestEntry(work.info, first);
        if (bytes == null) return "";
        if (first.contains("AndroidManifest")) {
            return ManifestPatch.decodeAxml(bytes);
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static Matcher findMatch(Work work, LainPatch.Step step,
                                     String content) {
        String match = substitute(work, step.match);
        if (match.isEmpty()) return null;
        if (step.regex) {
            boolean manifest = step.target != null
                    && step.target.contains("AndroidManifest");
            Matcher matcher = Pattern.compile(match,
                    manifest ? 0 : Pattern.DOTALL).matcher(
                    new TimedCharSequence(content, Math.min(
                            work.deadlineMs, System.currentTimeMillis()
                                    + regexTimeoutMs())));
            return matcher.find() ? matcher : null;
        }
        int index = content.indexOf(match);
        if (index < 0) return null;
        // Wrap literal match in a Matcher over quoted pattern.
        Matcher matcher = Pattern.compile(Pattern.quote(match))
                .matcher(content);
        return matcher.find() ? matcher : null;
    }

    private static boolean matchExists(Work work, LainPatch.Step step)
            throws Exception {
        return findFirstMatch(work, step) != null;
    }

    /** First match via candidate prefilter, no giant concat. */
    private static Matcher findFirstMatch(Work work, LainPatch.Step step)
            throws Exception {
        String target = substitute(work, step.target).trim();
        String first = target.split("\n")[0].trim();
        if (first.replace('\\', '/').contains("smali")) {
            LainPatch.Step effective = copyStep(step);
            effective.match = substitute(work, step.match);
            effective.replace = substitute(work, step.replace);
            for (File file : candidateFiles(work, first, effective,
                    false)) {
                checkAborted(work.deadlineMs);
                String content = work.modifiedSmali.containsKey(file)
                        ? work.modifiedSmali.get(file) : readText(file);
                try {
                    Matcher matcher = findMatch(work, step, content);
                    if (matcher != null) return matcher;
                } catch (RegexTimeout ignored) {
                }
            }
            return null;
        }
        return findMatch(work, step, targetContent(work, step));
    }

    private static void matchAssign(Work work, LainPatch.Step step)
            throws Exception {
        Matcher matcher = findFirstMatch(work, step);
        if (matcher == null) {
            work.report.add("  MATCH_ASSIGN " + step.name + ": no match");
            return;
        }
        for (String line : step.assign.split("\n")) {
            int eq = line.indexOf('=');
            if (eq <= 0) continue;
            String name = line.substring(0, eq).trim();
            String value = line.substring(eq + 1).trim();
            value = expandGroups(value, matcher);
            work.variables.put(name, value);
            work.report.add("  MATCH_ASSIGN " + name + " = " + value);
        }
    }

    /**
     * [LAUNCHER_ACTIVITIES] / [ACTIVITIES]: superclass comes from
     * the dexlib2 ClassDef directly; only activity candidates that
     * pass the anchor prefilter are disassembled.
     */
    private static void launcherActivities(Work work, LainPatch.Step step)
            throws Exception {
        executeSmaliBatch(work,
                java.util.Collections.singletonList(step));
    }

    private static boolean isActivityClass(String smali) {
        for (String line : smali.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(".super ")) {
                String superClass = trimmed.substring(7).trim();
                return superClass.contains("Activity;")
                        || superClass.equals("Landroid/app/Activity;");
            }
            if (trimmed.startsWith(".method")) break;
        }
        return false;
    }

    private static void matchReplace(Work work, PatchSteps patch,
                                     LainPatch.Step step) throws Exception {
        String target = substitute(work, step.target).trim()
                .split("\n")[0].trim();
        LainPatch.Step effective = copyStep(step);
        effective.match = substitute(work, step.match);
        effective.replace = substitute(work, step.replace);
        if (target.replace('\\', '/').contains("smali")) {
            executeSmaliBatch(work,
                    java.util.Collections.singletonList(step));
            return;
        }
        if (target.contains("AndroidManifest")) {
            if (work.manifestPatched == null) {
                byte[] manifest = readGuestEntry(work.info,
                        "AndroidManifest.xml");
                if (manifest == null) {
                    work.report.add("  " + step.describe()
                            + ": AndroidManifest.xml not in guest APK");
                    return;
                }
                work.manifestOriginal = ManifestPatch.decodeAxml(manifest);
                work.manifestPatched = work.manifestOriginal;
            }
            // Manifest regexes are written for line-oriented XML:
            // '.' must not cross lines, or a greedy (.+) in e.g. an
            // ad-activity deletion rule swallows every activity
            // between the first and the last ad activity. Rules that
            // want multi-line spans use [\s\S] explicitly.
            ApplyResult result = applyMatchReplace(
                    work.manifestPatched, effective, false, work.deadlineMs);
            if (result.count > 0) work.manifestPatched = result.text;
            work.report.add("  " + step.describe() + ": " + result.count
                    + " replacement(s) in decoded manifest"
                    + (result.count == 0 ? "  <-- NO MATCH" : ""));
            return;
        }
        if (ResourcePatch.isValuesTarget(target)
                || ResourcePatch.isCompiledXmlTarget(target)) {
            matchReplaceResource(work, effective, target);
            return;
        }
        if (target.endsWith(".arsc")) {
            work.report.add("  " + step.describe()
                    + ": direct resources.arsc editing not supported;"
                    + " target res/layout/*.xml or res/values/*.xml"
                    + " instead");
            return;
        }
        // Text entry inside the APK (assets/, res/raw/, ...).
        byte[] original = readGuestEntry(work.info, target);
        if (original == null) {
            work.report.add("  " + step.describe()
                    + ": entry not found in guest APK");
            return;
        }
        String content = new String(original, StandardCharsets.UTF_8);
        ApplyResult result = applyMatchReplace(content, effective, true,
                work.deadlineMs);
        if (result.count > 0) {
            work.overlayEntries.put(target,
                    result.text.getBytes(StandardCharsets.UTF_8));
        }
        work.report.add("  " + step.describe() + ": " + result.count
                + " replacement(s)"
                + (result.count == 0 ? "  <-- NO MATCH" : ""));
    }


    // ---- Binary resources (layouts / values) ----------------------------

    /** Guest resources.arsc (base + splits), parsed once. */
    private static ResourcePatch.Arsc guestArsc(Work work) {
        if (work.guestArsc != null) return work.guestArsc;
        ResourcePatch.Arsc merged = new ResourcePatch.Arsc();
        for (String apkPath : apkPaths(work.info)) {
            File apk = new File(apkPath);
            if (!apk.isFile()) continue;
            try (ZipFile zip = new ZipFile(apk)) {
                ZipEntry entry = zip.getEntry("resources.arsc");
                if (entry == null) continue;
                try (InputStream in = zip.getInputStream(entry)) {
                    merged.merge(ResourcePatch.parseArsc(
                            readAll(in)));
                }
            } catch (Throwable t) {
                work.report.add("  resources.arsc parse failed for "
                        + apk.getName() + ": " + t.getMessage());
            }
        }
        work.guestArsc = merged;
        work.report.add("  guest resources: " + merged.entries.size()
                + " arsc entr(ies), " + merged.byPath.size()
                + " file-backed, package " + merged.packageName);
        return merged;
    }

    private static void registerResourceOverlay(
            Work work, ResourcePatch.Entry guest, int dataType,
            int data, String stringValue) {
        String key = guest.packageId + "/" + guest.typeId + "/"
                + guest.entryId + "|" + guest.configKey();
        ResourcePatch.OverlayEntry overlay =
                work.resourceOverlays.get(key);
        if (overlay == null) {
            overlay = new ResourcePatch.OverlayEntry(guest);
            work.resourceOverlays.put(key, overlay);
        }
        overlay.dataType = dataType;
        overlay.data = data;
        overlay.stringValue = stringValue;
    }

    /**
     * MATCH_REPLACE on compiled res XML / res/values: decode to
     * text, edit, re-encode binary, and redefine the entry in
     * the generated overlay resources.arsc so guest Resources
     * serves the edited file/value for its own IDs.
     */
    private static void matchReplaceResource(
            Work work, LainPatch.Step effective, String target) {
        ResourcePatch.Arsc arsc = guestArsc(work);
        if (ResourcePatch.isValuesTarget(target)) {
            String text = ResourcePatch.decodeValues(arsc, target);
            ApplyResult result = applyMatchReplace(text, effective,
                    false, work.deadlineMs);
            if (result.count == 0) {
                work.report.add("  " + effective.describe() + ": 0"
                        + " replacement(s) in decoded values"
                        + "  <-- NO MATCH");
                return;
            }
            List<String> warnings = new ArrayList<>();
            List<ResourcePatch.OverlayEntry> changed =
                    ResourcePatch.encodeValues(arsc, target,
                            result.text, warnings);
            for (ResourcePatch.OverlayEntry overlay : changed) {
                registerResourceOverlay(work, overlay.guest,
                        overlay.dataType, overlay.data,
                        overlay.stringValue);
            }
            for (String warning : warnings) {
                work.report.add("  values: " + warning);
            }
            work.report.add("  " + effective.describe() + ": "
                    + result.count + " replacement(s) in decoded"
                    + " values, " + changed.size()
                    + " value entr(ies) redefined in overlay arsc");
            return;
        }
        List<String> matches = new ArrayList<>();
        for (String entry : guestEntries(work)) {
            if (ResourcePatch.isCompiledXmlTarget(entry)
                    && ResourcePatch.globMatches(target, entry)) {
                matches.add(entry);
            }
        }
        java.util.Collections.sort(matches);
        if (matches.isEmpty()) {
            work.report.add("  " + effective.describe()
                    + ": no guest res XML matches " + target
                    + "  <-- NO MATCH");
            return;
        }
        int replacements = 0;
        List<String> modified = new ArrayList<>();
        for (String path : matches) {
            checkAborted(work.deadlineMs);
            byte[] bytes = work.modifiedResources.get(path);
            if (bytes == null) {
                bytes = readGuestEntry(work.info, path);
            }
            if (bytes == null) continue;
            ResourcePatch.Doc doc = ResourcePatch.parse(bytes, arsc);
            if (doc.root == null) {
                work.report.add("  resource " + path
                        + ": could not decode binary XML, skipped");
                continue;
            }
            String text = ResourcePatch.decodeToText(doc);
            ApplyResult result = applyMatchReplace(text, effective,
                    false, work.deadlineMs);
            if (result.count == 0) continue;
            ResourcePatch.Doc edited =
                    ResourcePatch.parseText(result.text);
            if (edited.root == null) {
                work.report.add("  resource " + path
                        + ": edited XML did not parse, skipped");
                continue;
            }
            List<String> warnings = new ArrayList<>();
            byte[] encoded = ResourcePatch.encode(edited, doc, arsc,
                    warnings);
            for (String warning : warnings) {
                work.report.add("  resource " + path + ": "
                        + warning);
            }
            work.modifiedResources.put(path, encoded);
            work.overlayEntries.put(path, encoded);
            ResourcePatch.Entry guest = arsc.byPath.get(path);
            if (guest != null) {
                registerResourceOverlay(work, guest,
                        ResourcePatch.TYPE_STRING, 0, path);
            } else {
                work.report.add("  resource " + path
                        + ": no arsc entry defines it; file"
                        + " overlayed only, may not resolve");
            }
            replacements += result.count;
            modified.add(path);
        }
        work.report.add("  " + effective.describe() + ": "
                + replacements + " replacement(s) in "
                + modified.size() + "/" + matches.size()
                + " res XML file(s)"
                + (modified.isEmpty() ? "  <-- NO MATCH"
                        : ": " + String.join(", ",
                                modified.size() > 8
                                        ? modified.subList(0, 8)
                                        : modified)
                                + (modified.size() > 8
                                        ? ", ..." : "")));
    }

    private static LainPatch.Step copyStep(LainPatch.Step step) {
        LainPatch.Step copy = new LainPatch.Step();
        copy.type = step.type;
        copy.name = step.name;
        copy.target = step.target;
        copy.match = step.match;
        copy.replace = step.replace;
        copy.regex = step.regex;
        copy.source = step.source;
        copy.extract = step.extract;
        copy.assign = step.assign;
        copy.gotoName = step.gotoName;
        copy.targetDefaulted = step.targetDefaulted;
        copy.matchWholeFile = step.matchWholeFile;
        return copy;
    }

    private static void addFiles(Work work, PatchSteps patch,
                                 LainPatch.Step step) throws Exception {
        String source = substitute(work, step.source).trim()
                .split("\n")[0].trim();
        String target = substitute(work, step.target).trim()
                .split("\n")[0].trim();
        if (step.universalNeed != null
                && step.universalNeed.content != null) {
            // Universal patch payload is inline in the definition;
            // route by source name (.smali/.dex/.so/asset) exactly
            // like a patch-file ADD_FILES entry.
            addSingleFile(work, source, step.universalNeed.content,
                    target);
            return;
        }
        if (isBareExtension(source)) {
            String resolved = uniquePackFileByExtension(
                    patch.info, source);
            if (resolved != null) {
                work.report.add("  ADD_FILES source '" + source
                        + "' resolved to pack file " + resolved);
                if (target.isEmpty()
                        || isBareExtension(
                                target.substring(
                                        target.lastIndexOf('/') + 1))) {
                    String dir = target.contains("/")
                            ? target.substring(0,
                                    target.lastIndexOf('/') + 1)
                            : "";
                    target = dir + resolved;
                }
                source = resolved;
            }
        }
        File sourceFile = findPatchFile(patch.info.dir, source);
        if (sourceFile == null) {
            work.report.add("  ADD_FILES source not in pack: " + source);
            return;
        }
        if (step.extract && source.toLowerCase().endsWith(".zip")) {
            int count = extractPackZip(work, sourceFile, target);
            work.report.add("  ADD_FILES extract " + source + " -> "
                    + target + ": " + count + " entr(ies)");
            return;
        }
        addSingleFile(work, source, readBytes(sourceFile), target);
    }

    private static void addSingleFile(Work work, String sourceName,
                                      byte[] bytes, String target)
            throws Exception {
        String lower = sourceName.toLowerCase();
        String dest = target;
        if (dest.isEmpty() || dest.endsWith("/")) {
            dest = dest + new File(sourceName).getName();
        }
        if (lower.endsWith(".dex")) {
            File dir = new File(work.cacheDir, "dex");
            dir.mkdirs();
            writeBytes(new File(dir, new File(sourceName).getName()), bytes);
            work.report.add("  ADD_FILES dex " + sourceName);
        } else if (lower.endsWith(".smali")) {
            File out = new File(work.cacheDir,
                    "added-smali/" + dest.replace("smali/", ""));
            out.getParentFile().mkdirs();
            writeBytes(out, bytes);
            work.addedSmali.add(out);
            work.report.add("  ADD_FILES smali " + dest);
        } else if (lower.endsWith(".so")) {
            File dir = new File(work.cacheDir, "lib");
            dir.mkdirs();
            writeBytes(new File(dir, new File(sourceName).getName()), bytes);
            work.report.add("  ADD_FILES native lib " + sourceName);
        } else if (ResourcePatch.isValuesTarget(dest)) {
            ResourcePatch.Arsc arsc = guestArsc(work);
            List<String> warnings = new ArrayList<>();
            List<ResourcePatch.OverlayEntry> changed =
                    ResourcePatch.encodeValues(arsc, dest,
                            new String(bytes,
                                    StandardCharsets.UTF_8),
                            warnings);
            for (ResourcePatch.OverlayEntry overlay : changed) {
                registerResourceOverlay(work, overlay.guest,
                        overlay.dataType, overlay.data,
                        overlay.stringValue);
            }
            for (String warning : warnings) {
                work.report.add("  values: " + warning);
            }
            work.report.add("  ADD_FILES " + sourceName + " -> "
                    + dest + ": " + changed.size()
                    + " value entr(ies) redefined in overlay arsc");
        } else if (ResourcePatch.isCompiledXmlTarget(dest)) {
            ResourcePatch.Arsc arsc = guestArsc(work);
            byte[] encoded = bytes;
            if (!ResourcePatch.isBinaryXml(bytes)) {
                ResourcePatch.Doc doc = ResourcePatch.parseText(
                        new String(bytes, StandardCharsets.UTF_8));
                byte[] guestBytes = readGuestEntry(work.info, dest);
                ResourcePatch.Doc original = guestBytes == null
                        ? null : ResourcePatch.parse(guestBytes,
                                arsc);
                List<String> warnings = new ArrayList<>();
                encoded = ResourcePatch.encode(doc, original, arsc,
                        warnings);
                for (String warning : warnings) {
                    work.report.add("  resource " + dest + ": "
                            + warning);
                }
            }
            work.modifiedResources.put(dest, encoded);
            work.overlayEntries.put(dest, encoded);
            ResourcePatch.Entry guest = arsc.byPath.get(dest);
            if (guest != null) {
                registerResourceOverlay(work, guest,
                        ResourcePatch.TYPE_STRING, 0, dest);
                work.report.add("  ADD_FILES " + sourceName
                        + " -> " + dest
                        + " (binary res XML, arsc entry redefined)");
            } else {
                work.report.add("  ADD_FILES " + sourceName
                        + " -> " + dest + ": no guest arsc entry"
                        + " for this path; new resources cannot"
                        + " resolve, file overlayed only");
            }
        } else {
            work.overlayEntries.put(dest, bytes);
            work.report.add("  ADD_FILES " + sourceName + " -> " + dest
                    + " (overlay assets)");
        }
    }

    private static int extractPackZip(Work work, File zipFile,
                                      String targetPrefix) throws Exception {
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new FileInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                byte[] bytes = readAll(zip);
                String name = entry.getName().replace('\\', '/');
                String dest = targetPrefix.isEmpty() ? name
                        : (targetPrefix.endsWith("/") ? targetPrefix
                        : targetPrefix + "/") + name;
                addSingleFile(work, name, bytes, dest);
                count++;
            }
        }
        return count;
    }

    private static void removeFiles(Work work, LainPatch.Step step)
            throws Exception {
        for (String line : substitute(work, step.target).split("\n")) {
            String target = line.trim();
            if (target.isEmpty()) continue;
            if (target.replace('\\', '/').contains("smali")) {
                work.report.add("  REMOVE_FILES " + target
                        + ": smali class removal cannot shadow-remove;"
                        + " skipped");
                continue;
            }
            if (ResourcePatch.isCompiledXmlTarget(target)) {
                ResourcePatch.Arsc arsc = guestArsc(work);
                int removed = 0;
                for (String entry : guestEntries(work)) {
                    if (!ResourcePatch.globMatches(target, entry)) {
                        continue;
                    }
                    ResourcePatch.Entry guest = arsc.byPath.get(entry);
                    if (guest != null) {
                        registerResourceOverlay(work, guest,
                                ResourcePatch.TYPE_NULL, 0, null);
                        removed++;
                    }
                }
                work.report.add("  REMOVE_FILES " + target + ": "
                        + removed + " res entr(ies) nulled in"
                        + " overlay arsc");
                continue;
            }
            if (target.endsWith("/")) {
                List<String> entries = listGuestEntries(work.info, target);
                for (String entry : entries) {
                    work.overlayEntries.put(entry, new byte[0]);
                }
                work.report.add("  REMOVE_FILES " + target + ": "
                        + entries.size() + " entr(ies) empty-shadowed"
                        + " (best effort)");
            } else {
                work.overlayEntries.put(target, new byte[0]);
                work.report.add("  REMOVE_FILES " + target
                        + ": empty-shadowed (best effort)");
            }
        }
    }

    private static void merge(Work work, PatchSteps patch,
                              LainPatch.Step step) throws Exception {
        String source = substitute(work, step.source).trim()
                .split("\n")[0].trim();
        File sourceFile = findPatchFile(patch.info.dir, source);
        if (sourceFile == null) {
            work.report.add("  MERGE source not in pack: " + source);
            return;
        }
        if (!source.toLowerCase().endsWith(".zip")) {
            work.report.add("  MERGE " + source
                    + ": only zip merge packs supported");
            return;
        }
        int count = 0;
        try (ZipInputStream zip = new ZipInputStream(
                new FileInputStream(sourceFile))) {
            ZipEntry entry;
            while ((entry = zip.getNextEntry()) != null) {
                if (entry.isDirectory()) continue;
                byte[] bytes = readAll(zip);
                String name = entry.getName().replace('\\', '/');
                if (name.equals("resources.arsc")) {
                    work.overlayEntries.put(name, bytes);
                    work.report.add("  MERGE resources.arsc overlayed"
                            + " (IDs may conflict; best effort)");
                } else {
                    addSingleFile(work, name, bytes, name);
                }
                count++;
            }
        }
        work.report.add("  MERGE " + source + ": " + count + " entr(ies)");
    }

    // ---- Smali disassembly ------------------------------------------------

    // ---- Candidate smali scan (dexlib2 index, MT Manager style) ----
    // Old path: baksmali every class to a file, then re-read and
    // regex all 16k+ files per step. New path: index ClassDefs in
    // memory, prefilter by required literal anchors found in class
    // header / field / method / instruction references, disassemble
    // only candidates (filtered DexFile), regex only those, in
    // parallel. Candidate smali is cached per guest APK across
    // patches. If anchors cannot be extracted safely, every target
    // class is a candidate (old behaviour, still one disassembly).

    private static String guestCacheTag(ApplicationInfo info) {
        StringBuilder tag = new StringBuilder();
        for (String path : apkPaths(info)) {
            File file = new File(path);
            tag.append(path).append(':').append(file.length())
                    .append(':').append(file.lastModified()).append(';');
        }
        return Integer.toHexString(tag.toString().hashCode());
    }

    private static void evictOldSmaliCaches(File appDir, File keep) {
        try {
            File[] children = appDir.listFiles();
            if (children == null) return;
            for (File child : children) {
                if (child.isDirectory()
                        && child.getName().startsWith("smali-cache-")
                        && !child.getName().equals(keep.getName())) {
                    deleteRecursively(child);
                }
            }
        } catch (Throwable ignored) {
        }
    }

    private static Map<String, ClassDef> classIndex(Work work) {
        if (work.classDefsByPath != null) return work.classDefsByPath;
        long started = System.currentTimeMillis();
        Map<String, ClassDef> index = new LinkedHashMap<>();
        for (File dexFile : work.guestDexFiles) {
            try {
                DexFile dex = DexFileFactory.loadDexFile(dexFile,
                        Opcodes.forApi(28));
                List<String> paths = new ArrayList<>();
                for (ClassDef classDef : dex.getClasses()) {
                    String type = classDef.getType();
                    String path = type.substring(1, type.length() - 1);
                    index.put(path, classDef);
                    paths.add(path);
                }
                work.dexClassPaths.put(dexFile.getName(), paths);
            } catch (Throwable t) {
                work.report.add("  dex index failed for "
                        + dexFile.getName() + ": " + t.getMessage());
            }
        }
        work.classDefsByPath = index;
        work.report.add("  dex index: " + index.size() + " class(es) in "
                + (System.currentTimeMillis() - started) + "ms");
        return index;
    }

    /** Search text for one class: header, members, and every
     *  string/method/field/type reference in its instructions.
     *  Built lazily, cached for the build. */
    private static String classIndexText(Work work, String path,
                                         ClassDef classDef) {
        String cached = work.classIndexText.get(path);
        if (cached != null) return cached;
        String result = classIndexText(classDef);
        work.classIndexText.put(path, result);
        return result;
    }

    /** Index text for one class (see above); split out for tests. */
    static String classIndexText(ClassDef classDef) {
        StringBuilder text = new StringBuilder(1024);
        // Directive markers guaranteed in baksmali output with our
        // options, so generic patterns (.method, .field, ...)
        // still prefilter instead of scanning every class.
        text.append(".class\n.super\n");
        text.append(classDef.getType()).append('\n');
        if (classDef.getSuperclass() != null) {
            text.append(classDef.getSuperclass()).append('\n');
        }
        for (String iface : classDef.getInterfaces()) {
            text.append(iface).append('\n');
        }
        if (classDef.getSourceFile() != null) {
            text.append(classDef.getSourceFile()).append('\n');
        }
        appendAnnotations(text, classDef.getAnnotations());
        List<Field> fields = new ArrayList<>();
        for (Field f : classDef.getStaticFields()) fields.add(f);
        for (Field f : classDef.getInstanceFields()) fields.add(f);
        if (!fields.isEmpty()) text.append(".field\n");
        for (Field field : fields) {
            text.append(field.getName()).append(' ')
                    .append(field.getType()).append('\n');
            appendAnnotations(text, field.getAnnotations());
            try {
                appendEncodedValue(text, field.getInitialValue(), 0);
            } catch (Throwable ignored) {
            }
        }
        List<Method> methods = new ArrayList<>();
        for (Method m : classDef.getDirectMethods()) methods.add(m);
        for (Method m : classDef.getVirtualMethods()) methods.add(m);
        Set<String> opcodes = new LinkedHashSet<>();
        if (!methods.isEmpty()) text.append(".method\n");
        for (Method method : methods) {
            if (method.getImplementation() != null
                    && text.indexOf(".locals") < 0) {
                text.append(".locals\n");
            }
            text.append(method.getName()).append('(');
            for (MethodParameter param : method.getParameters()) {
                text.append(param.getType());
            }
            text.append(')').append(method.getReturnType())
                    .append('\n');
            appendAnnotations(text, method.getAnnotations());
            for (MethodParameter param : method.getParameters()) {
                appendAnnotations(text, param.getAnnotations());
                if (param.getName() != null) {
                    text.append(param.getName()).append('\n');
                }
            }
            MethodImplementation impl = method.getImplementation();
            if (impl == null) continue;
            // .catch/.catchall exception types appear in smali
            // text but in no instruction reference; without them
            // an anchor on the caught type dropped the class.
            try {
                for (TryBlock<? extends ExceptionHandler> tryBlock
                        : impl.getTryBlocks()) {
                    for (ExceptionHandler handler
                            : tryBlock.getExceptionHandlers()) {
                        if (handler.getExceptionType() == null) {
                            text.append(".catchall\n");
                        } else {
                            text.append(".catch ")
                                    .append(handler.getExceptionType())
                                    .append('\n');
                        }
                    }
                }
            } catch (Throwable ignored) {
            }
            for (Instruction instruction : impl.getInstructions()) {
                opcodes.add(instruction.getOpcode().name
                        .toLowerCase(java.util.Locale.ROOT)
                        .replace('_', '-'));
                if (!(instruction instanceof ReferenceInstruction)) {
                    continue;
                }
                appendReference(text,
                        ((ReferenceInstruction) instruction)
                                .getReference());
                if (instruction instanceof DualReferenceInstruction) {
                    appendReference(text,
                            ((DualReferenceInstruction) instruction)
                                    .getReference2());
                }
            }
        }
        for (String opcode : opcodes) text.append(opcode).append('\n');
        return text.toString();
    }

    /** Every reference kind an instruction can carry, so no type
     *  that appears in smali text is missing from the index. */
    private static void appendReference(StringBuilder text,
                                        Object ref) {
        if (ref instanceof StringReference) {
            text.append(((StringReference) ref).getString())
                    .append('\n');
        } else if (ref instanceof MethodReference) {
            MethodReference mr = (MethodReference) ref;
            text.append(mr.getDefiningClass()).append("->")
                    .append(mr.getName()).append('(');
            for (CharSequence param : mr.getParameterTypes()) {
                text.append(param);
            }
            text.append(')').append(mr.getReturnType()).append('\n');
        } else if (ref instanceof FieldReference) {
            FieldReference fr = (FieldReference) ref;
            text.append(fr.getDefiningClass()).append("->")
                    .append(fr.getName()).append(':')
                    .append(fr.getType()).append('\n');
        } else if (ref instanceof TypeReference) {
            text.append(((TypeReference) ref).getType()).append('\n');
        } else if (ref instanceof MethodProtoReference) {
            MethodProtoReference proto = (MethodProtoReference) ref;
            text.append('(');
            for (CharSequence param : proto.getParameterTypes()) {
                text.append(param);
            }
            text.append(')').append(proto.getReturnType())
                    .append('\n');
        } else if (ref instanceof MethodHandleReference) {
            appendReference(text, ((MethodHandleReference) ref)
                    .getMemberReference());
        } else if (ref instanceof CallSiteReference) {
            CallSiteReference call = (CallSiteReference) ref;
            text.append(call.getMethodName()).append('\n');
            appendReference(text, call.getMethodProto());
            for (EncodedValue arg : call.getExtraArguments()) {
                appendEncodedValue(text, arg, 0);
            }
        }
    }

    /** .annotation types/elements (class/field/method/param):
     *  in smali text, in no instruction reference. */
    private static void appendAnnotations(StringBuilder text,
            java.util.Set<? extends Annotation> annotations) {
        if (annotations == null) return;
        for (Annotation annotation : annotations) {
            text.append(".annotation ")
                    .append(annotation.getType()).append('\n');
            for (AnnotationElement element
                    : annotation.getElements()) {
                text.append(element.getName()).append(' ');
                appendEncodedValue(text, element.getValue(), 0);
            }
        }
    }

    /** Encoded values recursively: string/type/enum/field/method
     *  refs and nested annotation/array values all carry types
     *  or strings that smali text shows. */
    private static void appendEncodedValue(StringBuilder text,
                                           EncodedValue value,
                                           int depth) {
        if (value == null || depth > 8) return;
        if (value instanceof StringEncodedValue) {
            text.append(((StringEncodedValue) value).getValue())
                    .append('\n');
        } else if (value instanceof TypeEncodedValue) {
            text.append(((TypeEncodedValue) value).getValue())
                    .append('\n');
        } else if (value instanceof EnumEncodedValue) {
            appendReference(text,
                    ((EnumEncodedValue) value).getValue());
        } else if (value instanceof FieldEncodedValue) {
            appendReference(text,
                    ((FieldEncodedValue) value).getValue());
        } else if (value instanceof MethodEncodedValue) {
            appendReference(text,
                    ((MethodEncodedValue) value).getValue());
        } else if (value instanceof AnnotationEncodedValue) {
            AnnotationEncodedValue nested =
                    (AnnotationEncodedValue) value;
            text.append(".subannotation ")
                    .append(nested.getType()).append('\n');
            for (AnnotationElement element : nested.getElements()) {
                text.append(element.getName()).append(' ');
                appendEncodedValue(text, element.getValue(),
                        depth + 1);
            }
        } else if (value instanceof ArrayEncodedValue) {
            for (EncodedValue item
                    : ((ArrayEncodedValue) value).getValue()) {
                appendEncodedValue(text, item, depth + 1);
            }
        }
    }

    private static final Set<String> ANCHOR_STOPWORDS =
            new LinkedHashSet<>(Arrays.asList(
                    "method", "field", "class", "super", "public",
                    "private", "protected", "static", "final",
                    "return", "void", "registers", "locals",
                    "invoke", "virtual", "direct", "interface",
                    "constructor", "abstract", "native", "synthetic",
                    "bridge", "varargs", "strictfp", "annotation",
                    "enum", "param", "prologue", "line", "source"));

    /**
     * Required literal anchors as DNF: a list of AND-groups, a
     * class is a candidate if ANY group is fully present in its
     * index text. Alternation branches become separate groups
     * (foo|bar -> [[foo],[bar]]) instead of giving up and
     * scanning all 16k classes. Empty list = no safe prefilter
     * (some branch can match with no literal anchor).
     * Conservative: every anchor in a group must occur verbatim
     * in the class index text for that branch to possibly match.
     */
    static List<List<String>> anchorGroups(LainPatch.Step step) {
        List<List<String>> none = new ArrayList<>();
        if (step == null || step.match == null
                || step.match.isEmpty()) return none;
        if (!step.regex) {
            List<String> tokens = new ArrayList<>();
            for (String token : step.match
                    .split("[^A-Za-z0-9_$/.-]+")) {
                if (token.length() >= 4 && !ANCHOR_STOPWORDS.contains(
                        token.toLowerCase(java.util.Locale.ROOT))
                        && !tokens.contains(token)) {
                    tokens.add(token);
                }
            }
            tokens.sort((a, b) -> b.length() - a.length());
            if (tokens.isEmpty()) return none;
            List<List<String>> groups = new ArrayList<>();
            groups.add(new ArrayList<>(
                    tokens.subList(0, Math.min(3, tokens.size()))));
            return groups;
        }
        return dnfGroups(step.match, 0);
    }

    /** Back-compat: first anchor group, or empty if none. */
    static List<String> requiredAnchors(LainPatch.Step step) {
        List<List<String>> groups = anchorGroups(step);
        return groups.isEmpty() ? new ArrayList<>() : groups.get(0);
    }

    private static List<List<String>> dnfGroups(String pattern,
                                                int depth) {
        List<List<String>> none = new ArrayList<>();
        if (depth > 4) return none;
        List<List<String>> result = new ArrayList<>();
        for (String branch : splitTopLevel(pattern)) {
            List<List<String>> branchGroups =
                    branchAnchorGroups(branch, depth);
            if (branchGroups.isEmpty()) return none;
            result.addAll(branchGroups);
            if (result.size() > 24) return none;
        }
        return result;
    }

    /** Split on top-level '|' (not in groups/classes/escapes). */
    private static List<String> splitTopLevel(String pattern) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        boolean inClass = false;
        int start = 0;
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '\\') { i++; continue; }
            if (inClass) {
                if (c == ']') inClass = false;
                continue;
            }
            if (c == '[') inClass = true;
            else if (c == '(') depth++;
            else if (c == ')') depth--;
            else if (c == '|' && depth == 0) {
                parts.add(pattern.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(pattern.substring(start));
        return parts;
    }

    private static List<List<String>> branchAnchorGroups(
            String branch, int depth) {
        List<List<String>> none = new ArrayList<>();
        StringBuilder outside = new StringBuilder();
        List<List<List<String>>> factors = new ArrayList<>();
        int i = 0;
        while (i < branch.length()) {
            char c = branch.charAt(i);
            if (c == '\\' && i + 1 < branch.length()) {
                outside.append(branch, i, i + 2);
                i += 2;
                continue;
            }
            if (c == '[') {
                int end = branch.indexOf(']', i);
                if (end < 0) end = branch.length() - 1;
                outside.append(' ');
                i = end + 1;
                continue;
            }
            if (c != '(') {
                outside.append(c);
                i++;
                continue;
            }
            int end = matchingParen(branch, i);
            if (end < 0) return none;
            String content = branch.substring(i + 1, end);
            boolean negative = content.startsWith("?!");
            boolean lookaround = negative
                    || content.startsWith("?=")
                    || content.startsWith("?<=")
                    || content.startsWith("?<!");
            if (content.startsWith("?<=")) content = content.substring(3);
            else if (content.startsWith("?<!")) content = content.substring(3);
            else if (content.startsWith("?:")
                    || content.startsWith("?=")
                    || content.startsWith("?!")) {
                content = content.substring(2);
            } else if (content.startsWith("?<")) {
                int gt = content.indexOf('>');
                if (gt > 0) content = content.substring(gt + 1);
            } else if (content.startsWith("?")) {
                int colon = content.indexOf(':');
                if (colon > 0) content = content.substring(colon + 1);
                else content = ""; // (?flags) only
            }
            boolean optional = false;
            if (end + 1 < branch.length()) {
                char q = branch.charAt(end + 1);
                if (q == '?' || q == '*') optional = true;
                if (q == '{' && branch.startsWith("{0", end + 1)) {
                    optional = true;
                }
            }
            if (!optional && !negative && !content.isEmpty()) {
                List<List<String>> sub = dnfGroups(content, depth + 1);
                if (!sub.isEmpty()) factors.add(sub);
                // Empty sub = group can match anchor-free; it
                // simply contributes no required anchors.
            }
            outside.append(' ');
            i = end + 1;
            if (lookaround) {
                // Lookaround anchors are required somewhere in
                // the class text, already added as a factor.
            }
        }
        List<String> base = extractAnchors(outside.toString());
        List<List<String>> result = new ArrayList<>();
        result.add(base);
        for (List<List<String>> factor : factors) {
            List<List<String>> crossed = new ArrayList<>();
            for (List<String> group : result) {
                for (List<String> alt : factor) {
                    List<String> merged = new ArrayList<>(group);
                    for (String anchor : alt) {
                        if (!merged.contains(anchor)) {
                            merged.add(anchor);
                        }
                    }
                    crossed.add(merged);
                    if (crossed.size() > 24) return none;
                }
            }
            result = crossed;
        }
        for (List<String> group : result) {
            if (group.isEmpty()) return none;
            group.sort((a, b) -> b.length() - a.length());
            while (group.size() > 8) group.remove(group.size() - 1);
        }
        return result;
    }

    private static int matchingParen(String text, int open) {
        int depth = 0;
        boolean inClass = false;
        for (int i = open; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\') { i++; continue; }
            if (inClass) {
                if (c == ']') inClass = false;
                continue;
            }
            if (c == '[') inClass = true;
            else if (c == '(') depth++;
            else if (c == ')' && --depth == 0) return i;
        }
        return -1;
    }

    private static final String[] OPCODE_ANCHORS = {
            ".method", ".field", ".class", ".super", ".locals",
            "const-string", "invoke-", "move-result", "new-instance",
            "check-cast", "instance-of", "return", "iget", "iput",
            "sget", "sput", "goto", "if-", "const/", "filled-new-array",
            "throw", "monitor-", "array-length", "packed-switch",
            "sparse-switch"};

    /**
     * Literal runs a regex fragment guarantees verbatim in any
     * match: escapes of punctuation unescape (example\\.com ->
     * example.com, \\/ -> /, \\" -> "), character classes and
     * class escapes (\\d, \\w, ...) break runs, and a char made
     * optional by ?, star or {0,..} is dropped from its run. Anchoring
     * on the raw pattern text instead (example\\.com) never
     * occurs in index text and wrongly dropped every class.
     */
    static List<String> literalRuns(String fragment) {
        List<String> runs = new ArrayList<>();
        StringBuilder run = new StringBuilder();
        int i = 0;
        while (i < fragment.length()) {
            char c = fragment.charAt(i);
            if (c == '\\' && i + 1 < fragment.length()) {
                char e = fragment.charAt(i + 1);
                if (e == 'n') { run.append('\n'); i += 2; continue; }
                if (e == 't') { run.append('\t'); i += 2; continue; }
                if (e == 'r') { run.append('\r'); i += 2; continue; }
                if (e == 'f') { run.append('\f'); i += 2; continue; }
                if (e == 'x' && i + 3 < fragment.length()) {
                    try {
                        run.append((char) Integer.parseInt(
                                fragment.substring(i + 2, i + 4), 16));
                        i += 4;
                        continue;
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (e == 'u' && i + 5 < fragment.length()) {
                    try {
                        run.append((char) Integer.parseInt(
                                fragment.substring(i + 2, i + 6), 16));
                        i += 6;
                        continue;
                    } catch (NumberFormatException ignored) {
                    }
                }
                if (Character.isLetterOrDigit(e)) {
                    // \d \w \s \b \1 ...: not a literal.
                    if (run.length() > 0) {
                        runs.add(run.toString());
                        run.setLength(0);
                    }
                    i += 2;
                    continue;
                }
                run.append(e);
                i += 2;
                continue;
            }
            if (c == '?' || c == '*'
                    || (c == '{' && fragment.startsWith("{0", i))) {
                // Previous char optional: not guaranteed.
                if (run.length() > 0) {
                    run.setLength(run.length() - 1);
                }
                if (run.length() > 0) runs.add(run.toString());
                run.setLength(0);
                i++;
                continue;
            }
            if ("+[](){}|^$.".indexOf(c) >= 0) {
                if (run.length() > 0) {
                    runs.add(run.toString());
                    run.setLength(0);
                }
                if (c == '[') {
                    int end = fragment.indexOf(']', i);
                    i = end < 0 ? fragment.length() : end + 1;
                } else {
                    i++;
                }
                continue;
            }
            run.append(c);
            i++;
        }
        if (run.length() > 0) runs.add(run.toString());
        return runs;
    }

    /** Anchors from group-free pattern text. */
    private static List<String> extractAnchors(String text) {
        List<String> anchors = new ArrayList<>();
        Matcher quoted = Pattern.compile(
                "\"((?:\\\\.|[^\"\\\\]){3,}?)\"")
                .matcher(text);
        while (quoted.find()) {
            for (String run : literalRuns(quoted.group(1))) {
                addAnchor(anchors, run.trim());
            }
        }
        // Escaped slashes (Landroid\/os\/Bundle;) are the same
        // type in smali/index text.
        String unslashed = text.replace("\\/", "/");
        Matcher types = Pattern.compile("L[A-Za-z0-9_$/]+;")
                .matcher(unslashed);
        while (types.find()) addAnchor(anchors, types.group());
        Matcher members = Pattern.compile(
                "->([A-Za-z_$][A-Za-z0-9_$]*)").matcher(unslashed);
        while (members.find()) addAnchor(anchors, members.group(1));
        // Match a call name in pattern text: name\s*\( or name\(
        // (the pattern text itself contains backslash escapes;
        // a bare \\( here would open an unclosed group).
        Matcher calls = Pattern.compile(
                "([A-Za-z_$][A-Za-z0-9_$]{2,})(?:\\\\s[*+?]?)?(?:\\\\\\(|\\()")
                .matcher(text);
        while (calls.find()) addAnchor(anchors, calls.group(1));
        String unescaped = text.replace("\\.", ".")
                .replace("\\/", "/");
        for (String opcode : OPCODE_ANCHORS) {
            if (unescaped.contains(opcode)
                    && !anchors.contains(opcode)) {
                // Index text holds dexlib opcode names
                // (const-4), smali text const/4: map the slash.
                anchors.add(opcode.equals("const/")
                        ? "const-" : opcode);
            }
        }
        // Longest plain tokens (single-token literal runs only;
        // multi-word runs may not appear verbatim in index text).
        String cleaned = unescaped
                .replaceAll("\\\\[dwsDWSbB]", " ")
                .replaceAll("\\\\(.)", "$1");
        List<String> tokens = new ArrayList<>();
        Matcher tokenMatcher = Pattern.compile(
                "[A-Za-z][A-Za-z0-9_$/.-]{5,}").matcher(cleaned);
        while (tokenMatcher.find()) {
            String token = tokenMatcher.group();
            int after = tokenMatcher.end();
            if (after < cleaned.length()
                    && (cleaned.charAt(after) == '?'
                    || cleaned.charAt(after) == '*')) {
                token = token.substring(0, token.length() - 1);
            }
            // A '.' in the regex may match any char (com.example
            // vs com/example): anchor only its longest segment.
            if (token.contains(".")) {
                String longest = "";
                for (String segment : token.split("\\.")) {
                    if (segment.length() > longest.length()) {
                        longest = segment;
                    }
                }
                token = longest;
            }
            if (token.length() >= 6 && !ANCHOR_STOPWORDS.contains(
                    token.toLowerCase(java.util.Locale.ROOT))
                    && !tokens.contains(token)) {
                tokens.add(token);
            }
        }
        tokens.sort((a, b) -> b.length() - a.length());
        for (int i = 0; i < Math.min(2, tokens.size()); i++) {
            addAnchor(anchors, tokens.get(i));
        }
        return anchors;
    }

    private static void addAnchor(List<String> anchors, String value) {
        if (value == null) return;
        String anchor = value.trim();
        if (anchor.length() < 3) return;
        if (ANCHOR_STOPWORDS.contains(
                anchor.toLowerCase(java.util.Locale.ROOT))) return;
        if (!anchors.contains(anchor)) anchors.add(anchor);
    }

    private static int scanThreads() {
        return Math.max(2, Math.min(8,
                Runtime.getRuntime().availableProcessors()));
    }

    private static BaksmaliOptions baksmaliOptions() {
        BaksmaliOptions options = new BaksmaliOptions();
        options.deodex = false;
        options.implicitReferences = false;
        options.parameterRegisters = true;
        options.localsDirective = true;
        options.sequentialLabels = true;
        options.debugInfo = false;
        options.codeOffsets = false;
        options.accessorComments = false;
        options.registerInfo = 0;
        options.inlineResolver = null;
        return options;
    }

    private static final class CandidateSelection {
        List<String> paths = new ArrayList<>();
        int targetClasses;
        List<List<String>> groups = new ArrayList<>();
        long prefilterMs;
    }

    /**
     * Candidate classes for a target+step: parallel prefilter by
     * anchor DNF groups against the dexlib2 index (no
     * disassembly). Logs exactly why candidates=all when it
     * happens (no safe anchor vs anchors too common).
     */
    private static CandidateSelection candidatePaths(Work work,
            String target, LainPatch.Step effective,
            boolean activitiesOnly) throws Exception {
        long started = System.currentTimeMillis();
        Map<String, ClassDef> index = classIndex(work);
        CandidateSelection selection = new CandidateSelection();
        selection.groups = anchorGroups(effective);
        List<Map.Entry<String, ClassDef>> targets = new ArrayList<>();
        for (Map.Entry<String, ClassDef> entry : index.entrySet()) {
            if (!targetMatchesClass(target, entry.getKey())) continue;
            if (activitiesOnly) {
                String superclass = entry.getValue().getSuperclass();
                if (superclass == null
                        || !superclass.contains("Activity;")) {
                    continue;
                }
            }
            targets.add(entry);
        }
        selection.targetClasses = targets.size();
        if (selection.groups.isEmpty()) {
            for (Map.Entry<String, ClassDef> entry : targets) {
                selection.paths.add(entry.getKey());
            }
            progressAdd(work, targets.size(), "Prefilter complete");
        } else {
            // Parallel: building index text walks every
            // instruction; single-threaded that alone took
            // minutes on 16k classes.
            ExecutorService pool =
                    Executors.newWorkStealingPool(scanThreads());
            AtomicInteger scanned = new AtomicInteger();
            try {
                List<Future<Boolean>> futures = new ArrayList<>();
                for (Map.Entry<String, ClassDef> entry : targets) {
                    futures.add(pool.submit(
                            new Callable<Boolean>() {
                        @Override public Boolean call() {
                            try {
                                Process.setThreadPriority(
                                        Process.THREAD_PRIORITY_DEFAULT);
                            } catch (Throwable ignored) {
                            }
                            int n = scanned.incrementAndGet();
                            if (n % 500 == 0) {
                                progressAdd(work, 500,
                                        "Prefiltering classes " + n
                                        + "/" + targets.size());
                            }
                            String path = entry.getKey();
                            File file = new File(work.smaliRoot,
                                    path + ".smali");
                            if (work.modifiedSmali.containsKey(file)) {
                                return true;
                            }
                            String text = classIndexText(work, path,
                                    entry.getValue());
                            for (List<String> group
                                    : selection.groups) {
                                boolean all = true;
                                for (String anchor : group) {
                                    if (!text.contains(anchor)) {
                                        all = false;
                                        break;
                                    }
                                }
                                if (all) return true;
                            }
                            return false;
                        }
                    }));
                }
                for (int i = 0; i < targets.size(); i++) {
                    checkAborted(work.deadlineMs);
                    if (futures.get(i).get()) {
                        selection.paths.add(targets.get(i).getKey());
                    }
                }
                progressAdd(work, targets.size() % 500,
                        "Prefilter complete");
            } finally {
                pool.shutdownNow();
            }
        }
        selection.prefilterMs = System.currentTimeMillis() - started;
        String why;
        if (selection.groups.isEmpty()) {
            why = " (NO safe anchor: generic/alternation branch"
                    + " without literal, full in-memory scan)";
        } else if (selection.paths.size()
                >= selection.targetClasses
                && selection.targetClasses > 0) {
            why = " (anchors too common: " + selection.groups + ")";
        } else {
            why = " anchors=" + selection.groups;
        }
        progress(work, "  candidates " + selection.paths.size()
                + "/" + selection.targetClasses + " class(es)" + why
                + ", prefilter " + selection.prefilterMs + "ms");
        return selection;
    }

    /**
     * Candidate smali files (legacy file path for
     * findFirstMatch/targetContent): prefilter, then disassemble
     * only candidates not already cached/modified.
     */
    private static List<File> candidateFiles(Work work, String target,
                                             LainPatch.Step effective,
                                             boolean activitiesOnly)
            throws Exception {
        CandidateSelection selection = candidatePaths(work, target,
                effective, activitiesOnly);
        disassembleCandidates(work, selection.paths);
        List<File> files = new ArrayList<>();
        for (String path : selection.paths) {
            File file = new File(work.smaliRoot, path + ".smali");
            if (file.isFile() || work.modifiedSmali.containsKey(file)) {
                if (file.length() > maxWildcardSmaliBytes()
                        && selection.paths.size() > 1
                        && !work.modifiedSmali.containsKey(file)) {
                    continue;
                }
                files.add(file);
            }
        }
        return files;
    }

    /** Disassemble only candidate classes via a filtered DexFile;
     *  already-cached candidate files are reused across patches. */
    private static void disassembleCandidates(Work work,
                                              List<String> paths)
            throws Exception {
        List<ClassDef> todo = new ArrayList<>();
        Map<String, ClassDef> index = classIndex(work);
        for (String path : paths) {
            File file = new File(work.smaliRoot, path + ".smali");
            if (file.isFile() && file.length() > 0) {
                work.disassembledClasses.add(path);
                continue;
            }
            ClassDef classDef = index.get(path);
            if (classDef != null) todo.add(classDef);
        }
        if (todo.isEmpty()) return;
        checkAborted(work.deadlineMs);
        long started = System.currentTimeMillis();
        progress(work, "  disassembling " + todo.size()
                + " candidate class(es)...");
        progressSegment(work, todo.size(),
                Math.max(2000L, todo.size() * 3L),
                "Disassembling " + todo.size() + " candidates");
        final List<ClassDef> classes = todo;
        DexFile filtered = new DexFile() {
            @Override public Set<? extends ClassDef> getClasses() {
                return new LinkedHashSet<>(classes);
            }
            @Override public Opcodes getOpcodes() {
                return Opcodes.forApi(28);
            }
        };
        boolean ok = Baksmali.disassembleDexFile(filtered,
                work.smaliRoot, scanThreads(), baksmaliOptions());
        checkAborted(work.deadlineMs);
        progressAdd(work, todo.size(), "Candidates disassembled");
        work.report.add("  Disassembled " + todo.size()
                + " candidate(s): " + ok + " in "
                + (System.currentTimeMillis() - started) + "ms");
    }

    // ---- In-memory disassembly (no 16k file write/read) ----
    // Reflective so a baksmali API change falls back to the file
    // path instead of breaking compilation/runtime.
    private static volatile Boolean inMemoryDisassemblyOk;
    private static java.lang.reflect.Constructor<?> classDefCtor;
    private static java.lang.reflect.Constructor<?> writerCtor;
    private static java.lang.reflect.Method classDefWriteTo;

    private static synchronized boolean initInMemoryDisassembly() {
        if (inMemoryDisassemblyOk != null) {
            return inMemoryDisassemblyOk;
        }
        try {
            Class<?> cdClass = Class.forName(
                    "com.android.tools.smali.baksmali.Adaptors"
                    + ".ClassDefinition");
            classDefCtor = cdClass.getConstructor(
                    BaksmaliOptions.class, ClassDef.class);
            for (java.lang.reflect.Method method
                    : cdClass.getMethods()) {
                if (method.getName().equals("writeTo")
                        && method.getParameterTypes().length == 1) {
                    classDefWriteTo = method;
                    break;
                }
            }
            if (classDefWriteTo == null) {
                throw new NoSuchMethodException("writeTo");
            }
            writerCtor = classDefWriteTo.getParameterTypes()[0]
                    .getConstructor(Writer.class);
            inMemoryDisassemblyOk = true;
        } catch (Throwable t) {
            inMemoryDisassemblyOk = false;
        }
        return inMemoryDisassemblyOk;
    }

    private static String disassembleInMemory(ClassDef classDef,
            BaksmaliOptions options) throws Exception {
        Object definition = classDefCtor.newInstance(options, classDef);
        StringWriter out = new StringWriter(4096);
        Object writer = writerCtor.newInstance(out);
        classDefWriteTo.invoke(definition, writer);
        try {
            writer.getClass().getMethod("flush").invoke(writer);
        } catch (Throwable ignored) {
        }
        return out.toString();
    }

    private static final class BatchStep {
        LainPatch.Step step;
        LainPatch.Step effective;
        String target;
        boolean activitiesOnly;
        Set<String> candidateSet = new LinkedHashSet<>();
        int candidateCount;
        int replacements;
        int timeouts;
        Pattern compiled;
    }

    private static final class BatchResult {
        File file;
        String text;
        int[] counts;
        int[] timeouts;
        boolean skippedLarge;
        boolean failed;
    }

    /**
     * One pass over the union of candidate classes for a batch
     * of consecutive smali MATCH_REPLACE / LAUNCHER_ACTIVITIES
     * steps: each class is disassembled in memory once (or read
     * from the shared cache / modified map), all batch steps
     * apply to it in order, only modified text is kept. No
     * per-step file write/read, regex precompiled once per step,
     * work-stealing pool at default priority.
     */
    private static void executeSmaliBatch(Work work,
            List<LainPatch.Step> steps) throws Exception {
        long batchStarted = System.currentTimeMillis();
        List<BatchStep> batch = new ArrayList<>();
        LinkedHashSet<String> union = new LinkedHashSet<>();
        for (LainPatch.Step step : steps) {
            BatchStep batchStep = new BatchStep();
            batchStep.step = step;
            batchStep.effective = copyStep(step);
            batchStep.effective.match = substitute(work, step.match);
            batchStep.effective.replace =
                    substitute(work, step.replace);
            batchStep.activitiesOnly =
                    "LAUNCHER_ACTIVITIES".equals(step.type)
                    || "ACTIVITIES".equals(step.type);
            batchStep.target = batchStep.activitiesOnly ? "smali"
                    : substitute(work, step.target).trim()
                            .split("\n")[0].trim();
            batchStep.compiled = compileStepPattern(
                    batchStep.effective, true);
            if (batchStep.effective.regex
                    && batchStep.compiled == null
                    && batchStep.effective.match != null
                    && !batchStep.effective.match.isEmpty()) {
                // Invalid regex: fail this step once, clearly,
                // instead of throwing per class / per retry.
                String error;
                try {
                    Pattern.compile(batchStep.effective.match);
                    error = "uncompilable pattern";
                } catch (Throwable t) {
                    error = t.getMessage();
                }
                work.report.add("  step FAILED: " + step.describe()
                        + " (invalid regex: " + error + ")");
                continue;
            }
            CandidateSelection selection = candidatePaths(work,
                    batchStep.target, batchStep.effective,
                    batchStep.activitiesOnly);
            batchStep.candidateSet.addAll(selection.paths);
            batchStep.candidateCount = selection.paths.size();
            union.addAll(selection.paths);
            batch.add(batchStep);
        }
        if (batch.isEmpty()) return;
        List<String> paths = new ArrayList<>(union);
        Map<String, ClassDef> index = classIndex(work);

        // Probe in-memory disassembly on one uncached class;
        // fall back to the file path if the API is unavailable.
        boolean useMemory = initInMemoryDisassembly();
        if (useMemory) {
            for (String path : paths) {
                File file = new File(work.smaliRoot, path + ".smali");
                if (work.modifiedSmali.containsKey(file)
                        || file.isFile()) continue;
                try {
                    String probe = disassembleInMemory(
                            index.get(path), baksmaliOptions());
                    if (probe == null || probe.isEmpty()) {
                        useMemory = false;
                    }
                } catch (Throwable t) {
                    useMemory = false;
                    work.report.add("  in-memory disassembly"
                            + " unavailable (" + t.getClass()
                            .getSimpleName() + "), file fallback");
                }
                break;
            }
        }
        if (!useMemory) {
            for (BatchStep batchStep : batch) {
                long started = System.currentTimeMillis();
                List<File> files = candidateFiles(work,
                        batchStep.target, batchStep.effective,
                        batchStep.activitiesOnly);
                int[] counts = applyToFiles(work, files,
                        batchStep.effective);
                reportBatchStep(work, batchStep, counts[0], counts[1],
                        files.size(), started);
            }
            return;
        }

        progressSegment(work, paths.size(),
                Math.max(2000L, paths.size() * 2L),
                "Scanning " + paths.size() + " candidate classes ("
                + batch.size() + " step(s), in-memory)");
        ExecutorService pool =
                Executors.newWorkStealingPool(scanThreads());
        AtomicInteger done = new AtomicInteger();
        ThreadLocal<BaksmaliOptions> options =
                new ThreadLocal<BaksmaliOptions>() {
                    @Override protected BaksmaliOptions initialValue() {
                        return baksmaliOptions();
                    }
                };
        int skippedLarge = 0;
        int failed = 0;
        try {
            List<Future<BatchResult>> futures = new ArrayList<>();
            for (String path : paths) {
                futures.add(pool.submit(new Callable<BatchResult>() {
                    @Override public BatchResult call() {
                        try {
                            Process.setThreadPriority(
                                    Process.THREAD_PRIORITY_DEFAULT);
                        } catch (Throwable ignored) {
                        }
                        BatchResult result = new BatchResult();
                        result.file = new File(work.smaliRoot,
                                path + ".smali");
                        result.counts = new int[batch.size()];
                        result.timeouts = new int[batch.size()];
                        try {
                            checkAborted(work.deadlineMs);
                            boolean modified = work.modifiedSmali
                                    .containsKey(result.file);
                            String text;
                            if (modified) {
                                text = work.modifiedSmali
                                        .get(result.file);
                            } else if (result.file.isFile()
                                    && result.file.length() > 0) {
                                text = readText(result.file);
                            } else {
                                text = disassembleInMemory(
                                        index.get(path),
                                        options.get());
                            }
                            if (text.length()
                                    > maxWildcardSmaliBytes()
                                    && paths.size() > 1
                                    && !modified) {
                                result.skippedLarge = true;
                                return result;
                            }
                            boolean changed = false;
                            for (int i = 0; i < batch.size(); i++) {
                                BatchStep batchStep = batch.get(i);
                                if (!batchStep.candidateSet
                                        .contains(path)) {
                                    continue;
                                }
                                try {
                                    ApplyResult applied =
                                            applyMatchReplace(text,
                                            batchStep.effective, true,
                                            work.deadlineMs,
                                            batchStep.compiled);
                                    if (applied.count > 0) {
                                        text = applied.text;
                                        changed = true;
                                        result.counts[i] =
                                                applied.count;
                                    }
                                } catch (RegexTimeout timeout) {
                                    result.timeouts[i]++;
                                }
                            }
                            if (changed) result.text = text;
                        } catch (BuildAborted aborted) {
                            throw aborted;
                        } catch (Throwable t) {
                            result.failed = true;
                        } finally {
                            int n = done.incrementAndGet();
                            if (n % 500 == 0) {
                                progressAdd(work, 500,
                                        "Scanning candidates " + n
                                        + "/" + paths.size());
                            }
                        }
                        return result;
                    }
                }));
            }
            for (int i = 0; i < paths.size(); i++) {
                checkAborted(work.deadlineMs);
                BatchResult result;
                try {
                    result = futures.get(i).get();
                } catch (Exception e) {
                    if (e.getCause() instanceof BuildAborted) {
                        throw (BuildAborted) e.getCause();
                    }
                    failed++;
                    continue;
                }
                if (result.skippedLarge) skippedLarge++;
                if (result.failed) failed++;
                if (result.text != null) {
                    work.modifiedSmali.put(result.file, result.text);
                }
                for (int b = 0; b < batch.size(); b++) {
                    batch.get(b).replacements += result.counts[b];
                    batch.get(b).timeouts += result.timeouts[b];
                }
            }
            progressAdd(work, paths.size() % 500,
                    "Candidate scan complete");
        } finally {
            pool.shutdownNow();
        }
        if (skippedLarge > 0 || failed > 0) {
            work.report.add("  scan skipped " + skippedLarge
                    + " oversized, failed " + failed + " class(es)");
        }
        for (BatchStep batchStep : batch) {
            reportBatchStep(work, batchStep,
                    batchStep.replacements, batchStep.timeouts,
                    batchStep.candidateCount, batchStarted);
        }
    }

    private static void reportBatchStep(Work work,
            BatchStep batchStep, int replacements, int timeouts,
            int candidateCount, long started) {
        work.report.add("  " + batchStep.step.describe() + ": "
                + replacements + " replacement(s), "
                + candidateCount + " candidate class(es), "
                + (System.currentTimeMillis() - started) + "ms"
                + (timeouts > 0 ? ", regex timed out on " + timeouts
                        + " file(s)" : "")
                + (replacements == 0 ? "  <-- NO MATCH" : ""));
    }

    /** Precompile a step's pattern once instead of per file. */
    static Pattern compileStepPattern(LainPatch.Step step,
                                      boolean dotAll) {
        try {
            String match = step.match == null ? "" : step.match;
            if (match.isEmpty()) return null;
            return step.regex
                    ? Pattern.compile(match,
                            dotAll ? Pattern.DOTALL : 0)
                    : flexibleLiteralPattern(match);
        } catch (Throwable t) {
            return null;
        }
    }

    /**
     * Apply MATCH_REPLACE to candidate files in parallel
     * (fallback path). Returns {replacements, regexTimeouts}.
     */
    private static int[] applyToFiles(Work work, List<File> files,
                                      LainPatch.Step effective)
            throws Exception {
        if (files.isEmpty()) return new int[]{0, 0};
        progressSegment(work, files.size(),
                Math.max(2000L, files.size() * 2L),
                "Scanning " + files.size() + " candidate files");
        Pattern compiled = compileStepPattern(effective, true);
        ExecutorService pool =
                Executors.newWorkStealingPool(scanThreads());
        AtomicInteger done = new AtomicInteger();
        try {
            List<Future<ApplyResult>> futures = new ArrayList<>();
            for (File file : files) {
                final String content = work.modifiedSmali
                        .containsKey(file)
                        ? work.modifiedSmali.get(file) : null;
                futures.add(pool.submit(new Callable<ApplyResult>() {
                    @Override public ApplyResult call() throws Exception {
                        try {
                            Process.setThreadPriority(
                                    Process.THREAD_PRIORITY_DEFAULT);
                        } catch (Throwable ignored) {
                        }
                        String text = content != null ? content
                                : readText(file);
                        return applyMatchReplace(text, effective,
                                true, work.deadlineMs, compiled);
                    }
                }));
            }
            int replacements = 0;
            int timeouts = 0;
            for (int i = 0; i < files.size(); i++) {
                checkAborted(work.deadlineMs);
                try {
                    ApplyResult result = futures.get(i).get();
                    if (result.count > 0) {
                        work.modifiedSmali.put(files.get(i),
                                result.text);
                        replacements += result.count;
                    }
                } catch (Exception e) {
                    Throwable cause = e.getCause();
                    if (cause instanceof BuildAborted) {
                        throw (BuildAborted) cause;
                    }
                    if (cause instanceof RegexTimeout) timeouts++;
                    else if (cause != null) {
                        work.report.add("  scan failed "
                                + files.get(i).getName() + ": "
                                + cause.getMessage());
                    }
                }
                if (done.incrementAndGet() % 500 == 0) {
                    progressAdd(work, 500, "Scanning candidates "
                            + done.get() + "/" + files.size());
                }
            }
            progressAdd(work, files.size() % 500,
                    "Candidate scan complete");
            return new int[]{replacements, timeouts};
        } finally {
            pool.shutdownNow();
        }
    }

    /** Legacy whole-dex disassembly, kept as fallback for
     *  targetContent callers that need raw files. */
    private static void ensureDisassembled(Work work, String target)
            throws Exception {
        candidateFiles(work, target, new LainPatch.Step(), false);
    }


    static boolean targetMatchesClass(String target, String classPath) {
        String path = normalizeTarget(target);
        if (path.isEmpty()) return false;
        if (path.equals("smali")) return true; // whole-dex target
        if (path.contains("*")) {
            String prefix = path.substring(0, path.indexOf('*'));
            return classPath.startsWith(prefix);
        }
        if (path.endsWith(".smali")) {
            return path.equals(classPath + ".smali")
                    || path.endsWith("/" + classPath + ".smali");
        }
        String prefix = path.endsWith("/") ? path : path + "/";
        return (classPath + "/").startsWith(prefix)
                || classPath.startsWith(prefix);
    }

    private static String normalizeTarget(String target) {
        if (target == null) return "";
        String path = target.trim().replace('\\', '/');
        int smaliIndex = path.indexOf("smali");
        if (smaliIndex >= 0) {
            int slash = path.indexOf('/', smaliIndex);
            if (slash >= 0) path = path.substring(slash + 1);
        }
        return path;
    }

    private static List<File> resolveTargetFiles(File smaliRoot,
                                                 String target) {
        List<File> result = new ArrayList<>();
        String path = normalizeTarget(target);
        if (path.contains("*")) {
            String prefix = path.substring(0, path.indexOf('*'));
            File dir = new File(smaliRoot, prefix);
            collectSmali(dir.isDirectory() ? dir : dir.getParentFile(),
                    result);
            return result;
        }
        File file = new File(smaliRoot, path);
        if (file.isFile()) {
            result.add(file);
        } else if (file.isDirectory()) {
            collectSmali(file, result);
        }
        return result;
    }

    private static void collectSmali(File dir, List<File> out) {
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return;
        Arrays.sort(children);
        for (File child : children) {
            if (child.isDirectory()) {
                collectSmali(child, out);
            } else if (child.getName().endsWith(".smali")) {
                out.add(child);
            }
        }
    }

    // ---- MATCH/REPLACE ----------------------------------------------------

    static final class ApplyResult {
        String text;
        int count;
    }

    static ApplyResult applyMatchReplace(String content,
                                         LainPatch.Step step) {
        return applyMatchReplace(content, step, true);
    }

    static ApplyResult applyMatchReplace(String content,
                                         LainPatch.Step step,
                                         boolean dotAll) {
        return applyMatchReplace(content, step, dotAll,
                System.currentTimeMillis() + regexTimeoutMs());
    }

    static ApplyResult applyMatchReplace(String content,
                                         LainPatch.Step step,
                                         boolean dotAll,
                                         long deadlineMs) {
        return applyMatchReplace(content, step, dotAll, deadlineMs,
                null);
    }

    static ApplyResult applyMatchReplace(String content,
                                         LainPatch.Step step,
                                         boolean dotAll,
                                         long deadlineMs,
                                         Pattern precompiled) {
        long regexDeadline = Math.min(deadlineMs,
                System.currentTimeMillis() + regexTimeoutMs());
        ApplyResult result = new ApplyResult();
        result.text = content;
        String match = step.match == null ? "" : step.match;
        String replace = step.replace == null ? "" : step.replace;
        if (match.isEmpty()) return result;
        if (!step.regex) {
            int count = 0;
            int index = 0;
            while ((index = content.indexOf(match, index)) >= 0) {
                count++;
                index += match.length();
            }
            if (count > 0) {
                result.text = content.replace(match, replace);
                result.count = count;
                return result;
            }
            // Fallback: whitespace-flexible literal match. The patch
            // parser trims every line, so a literal manifest/smali
            // block loses its indentation and can never match the
            // indented original exactly. Tokens joined by \s+ match
            // any indentation; empty XML elements also match in
            // self-closing or paired form either way round.
            Matcher matcher = (precompiled != null ? precompiled
                    : flexibleLiteralPattern(match))
                    .matcher(new TimedCharSequence(content,
                            regexDeadline));
            StringBuffer buffer = new StringBuffer();
            while (matcher.find()) {
                count++;
                matcher.appendReplacement(buffer,
                        Matcher.quoteReplacement(replace));
            }
            matcher.appendTail(buffer);
            if (count > 0) {
                result.text = buffer.toString();
                result.count = count;
            }
            return result;
        }
        Matcher matcher = (precompiled != null ? precompiled
                : Pattern.compile(match,
                        dotAll ? Pattern.DOTALL : 0)).matcher(
                new TimedCharSequence(content, regexDeadline));
        StringBuffer buffer = new StringBuffer();
        int count = 0;
        while (matcher.find()) {
            count++;
            matcher.appendReplacement(buffer, Matcher.quoteReplacement(
                    expandGroups(replace, matcher)));
        }
        matcher.appendTail(buffer);
        if (count > 0) {
            result.text = buffer.toString();
            result.count = count;
        }
        return result;
    }

    /**
     * Conservative literal prefilter: a plain token that must occur
     * verbatim for the pattern to match. Returns null (no prefilter)
     * for alternations or when no safe token exists, so it can only
     * skip files that could never match.
     */
    static String literalAnchor(LainPatch.Step step) {
        if (step == null || step.match == null) return null;
        String match = step.match;
        if (!step.regex) {
            String firstLine = match.trim().split("\n")[0].trim();
            return firstLine.length() >= 4 ? firstLine : null;
        }
        if (match.contains("|")) return null;
        String[] known = {".method", ".field", ".class", ".super",
                "const-string", "invoke-", "return", "move-result",
                "new-instance", "check-cast", "instance-of",
                "iget", "iput", "sget", "sput", "goto", "if-"};
        for (String token : known) {
            if (match.contains(token)
                    || match.contains(token.replace(".", "\\."))) {
                return token;
            }
        }
        if (match.contains("[") || match.contains("(?")) return null;
        // Longest run of plain literal characters (unescaping \x).
        String best = "";
        StringBuilder run = new StringBuilder();
        for (int i = 0; i < match.length(); i++) {
            char c = match.charAt(i);
            if (c == '\\' && i + 1 < match.length()) {
                char next = match.charAt(i + 1);
                if ("dwsDWSbB".indexOf(next) >= 0) {
                    if (run.length() > best.length()) best = run.toString();
                    run.setLength(0);
                } else {
                    run.append(next);
                }
                i++;
            } else if (".*+?()[]{}^$".indexOf(c) >= 0) {
                // Quantifier makes the previous char optional.
                if ((c == '?' || c == '*') && run.length() > 0) {
                    run.setLength(run.length() - 1);
                }
                if (run.length() > best.length()) best = run.toString();
                run.setLength(0);
            } else {
                run.append(c);
            }
        }
        if (run.length() > best.length()) best = run.toString();
        best = best.trim();
        return best.length() >= 6 ? best : null;
    }

    private static String readHead(File file, int maxBytes)
            throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[maxBytes];
            int read = in.read(buffer);
            if (read <= 0) return "";
            return new String(buffer, 0, read, StandardCharsets.UTF_8);
        }
    }

    private static final Pattern SELF_CLOSING = Pattern.compile(
            "<([A-Za-z][\\w:.-]*)((?:\\s+[^<>]*?)?)\\s*/>");
    private static final Pattern PAIRED_EMPTY = Pattern.compile(
            "<([A-Za-z][\\w:.-]*)((?:\\s+[^<>]*?)?)>\\s*</\\1>");

    static Pattern flexibleLiteralPattern(String match) {
        // Placeholder-protect empty elements so tokenising does not
        // split inside them, then expand to an either-form pattern.
        List<String> elements = new ArrayList<>();
        String protectedMatch = protectEmptyElements(match, elements);
        String[] tokens = protectedMatch.trim().split("\\s+");
        StringBuilder pattern = new StringBuilder();
        for (int i = 0; i < tokens.length; i++) {
            if (i > 0) pattern.append("\\s+");
            String token = tokens[i];
            int placeholder = placeholderIndex(token);
            if (placeholder >= 0 && placeholder < elements.size()) {
                pattern.append(elements.get(placeholder));
            } else {
                // A placeholder can be glued to neighbouring text.
                pattern.append(expandPlaceholders(token, elements));
            }
        }
        return Pattern.compile(pattern.toString());
    }

    private static String protectEmptyElements(String match,
                                               List<String> elements) {
        String result = match;
        Matcher selfClosing = SELF_CLOSING.matcher(result);
        StringBuffer buffer = new StringBuffer();
        while (selfClosing.find()) {
            String tag = selfClosing.group(1);
            String attrs = flexibleAttrs(selfClosing.group(2));
            elements.add("<" + tag + attrs
                    + "(?:\\s*/>|>\\s*</" + tag + ">)");
            selfClosing.appendReplacement(buffer,
                    Matcher.quoteReplacement(
                            "\u0001" + (elements.size() - 1) + "\u0002"));
        }
        selfClosing.appendTail(buffer);
        result = buffer.toString();
        Matcher paired = PAIRED_EMPTY.matcher(result);
        buffer = new StringBuffer();
        while (paired.find()) {
            String tag = paired.group(1);
            String attrs = flexibleAttrs(paired.group(2));
            elements.add("<" + tag + attrs
                    + "(?:\\s*/>|>\\s*</" + tag + ">)");
            paired.appendReplacement(buffer,
                    Matcher.quoteReplacement(
                            "\u0001" + (elements.size() - 1) + "\u0002"));
        }
        paired.appendTail(buffer);
        return buffer.toString();
    }

    private static String flexibleAttrs(String attrs) {
        if (attrs == null || attrs.trim().isEmpty()) return "";
        String[] tokens = attrs.trim().split("\\s+");
        StringBuilder result = new StringBuilder();
        for (String token : tokens) {
            result.append("\\s+").append(Pattern.quote(token));
        }
        return result.toString();
    }

    private static int placeholderIndex(String token) {
        if (token.length() >= 3 && token.charAt(0) == '\u0001'
                && token.charAt(token.length() - 1) == '\u0002') {
            try {
                return Integer.parseInt(
                        token.substring(1, token.length() - 1));
            } catch (NumberFormatException ignored) {
            }
        }
        return -1;
    }

    private static String expandPlaceholders(String token,
                                             List<String> elements) {
        StringBuilder result = new StringBuilder();
        int index = 0;
        while (index < token.length()) {
            int start = token.indexOf('\u0001', index);
            int end = start < 0 ? -1 : token.indexOf('\u0002', start);
            if (start < 0 || end < 0) {
                result.append(Pattern.quote(token.substring(index)));
                break;
            }
            result.append(Pattern.quote(token.substring(index, start)));
            int placeholder = -1;
            try {
                placeholder = Integer.parseInt(
                        token.substring(start + 1, end));
            } catch (NumberFormatException ignored) {
            }
            if (placeholder >= 0 && placeholder < elements.size()) {
                result.append(elements.get(placeholder));
            }
            index = end + 1;
        }
        return result.toString();
    }

    private static String expandGroups(String replace, Matcher matcher) {
        String expanded = replace;
        for (int group = matcher.groupCount(); group >= 0; group--) {
            String value = matcher.group(group) == null
                    ? "" : matcher.group(group);
            expanded = expanded.replace("${GROUP" + group + "}", value);
            expanded = expanded.replace("$" + group, value);
        }
        return expanded.replace("\\n", "\n").replace("\\t", "\t");
    }

    // ---- Guest APK / pack file access -------------------------------------

    private static List<String> apkPaths(ApplicationInfo info) {
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        if (info.sourceDir != null) paths.add(info.sourceDir);
        if (info.splitSourceDirs != null) {
            paths.addAll(Arrays.asList(info.splitSourceDirs));
        }
        return new ArrayList<>(paths);
    }

    private static byte[] readGuestEntry(ApplicationInfo info, String name) {
        for (String apkPath : apkPaths(info)) {
            File apk = new File(apkPath);
            if (!apk.isFile()) continue;
            try (ZipFile zip = new ZipFile(apk)) {
                ZipEntry entry = zip.getEntry(name);
                if (entry != null) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        return readAll(in);
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return null;
    }

    private static List<String> listGuestEntries(ApplicationInfo info,
                                                 String prefix) {
        List<String> result = new ArrayList<>();
        for (String apkPath : apkPaths(info)) {
            File apk = new File(apkPath);
            if (!apk.isFile()) continue;
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    if (!entry.isDirectory()
                            && entry.getName().startsWith(prefix)) {
                        result.add(entry.getName());
                    }
                }
            } catch (IOException ignored) {
            }
        }
        return result;
    }

    private static List<File> extractGuestDex(ApplicationInfo info,
                                              File workDir,
                                              List<String> report)
            throws IOException {
        List<File> result = new ArrayList<>();
        workDir.mkdirs();
        int index = 0;
        for (String apkPath : apkPaths(info)) {
            File apk = new File(apkPath);
            if (!apk.isFile()) continue;
            try (ZipFile zip = new ZipFile(apk)) {
                Enumeration<? extends ZipEntry> entries = zip.entries();
                while (entries.hasMoreElements()) {
                    ZipEntry entry = entries.nextElement();
                    String name = entry.getName();
                    if (!name.matches("classes\\d*\\.dex")) continue;
                    File out = new File(workDir,
                            "guest-" + (index++) + "-" + name);
                    if (!out.isFile() || out.length() != entry.getSize()) {
                        // Stream: readAll held each whole dex in RAM.
                        try (InputStream in = zip.getInputStream(entry);
                             FileOutputStream outStream =
                                     new FileOutputStream(out)) {
                            byte[] buffer = new byte[65536];
                            int read;
                            while ((read = in.read(buffer)) != -1) {
                                outStream.write(buffer, 0, read);
                            }
                        }
                    }
                    result.add(out);
                }
            } catch (IOException e) {
                report.add("Cannot read guest APK " + apkPath + ": "
                        + e.getMessage());
            }
        }
        return result;
    }

    /** ".smali" with no basename: a template placeholder whose
     *  real file must be resolved from the pack. */
    static boolean isBareExtension(String name) {
        if (name == null) return false;
        String base = name.substring(name.lastIndexOf('/') + 1)
                .trim();
        return base.startsWith(".") && base.length() > 1
                && base.indexOf('.', 1) < 0;
    }

    private static String uniquePackFileByExtension(
            PatchStore.PatchInfo info, String extension) {
        String found = null;
        for (String file : PatchStore.listPackFiles(info)) {
            if (file.toLowerCase(java.util.Locale.ROOT)
                    .endsWith(extension.toLowerCase(
                            java.util.Locale.ROOT))) {
                if (found != null) return null; // ambiguous
                found = file;
            }
        }
        return found;
    }

    private static File findPatchFile(File patchDir, String source) {
        File direct = new File(new File(patchDir, "files"), source);
        if (direct.isFile()) return direct;
        String base = source.substring(source.lastIndexOf('/') + 1);
        return findByName(new File(patchDir, "files"), base);
    }

    private static File findByName(File dir, String name) {
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return null;
        for (File child : children) {
            if (child.isDirectory()) {
                File found = findByName(child, name);
                if (found != null) return found;
            } else if (child.getName().equals(name)) {
                return child;
            }
        }
        return null;
    }

    // ---- Misc ---------------------------------------------------------------

    private static String cacheKey(ApplicationInfo info,
                                   List<PatchSteps> patches)
            throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        digest.update(("lainpatch-engine-v" + ENGINE_VERSION)
                .getBytes(StandardCharsets.UTF_8));
        for (String path : apkPaths(info)) {
            File file = new File(path);
            digest.update((path + ":" + file.length() + ":"
                    + file.lastModified()).getBytes(StandardCharsets.UTF_8));
        }
        for (PatchSteps patch : patches) {
            if (patch.universal != null) {
                digest.update(patch.universal.cacheMaterial()
                        .getBytes(StandardCharsets.UTF_8));
                continue;
            }
            if (patch.cacheMaterial != null) {
                digest.update(patch.cacheMaterial
                        .getBytes(StandardCharsets.UTF_8));
                continue;
            }
            File patchFile = new File(patch.info.dir, "patch.txt");
            digest.update(readBytes(patchFile));
            File selection = new File(patch.info.dir,
                    "morphe-selection.txt");
            if (selection.isFile()) {
                digest.update(readBytes(selection));
            }
            // Pack files affect output too.
            List<File> packFiles = new ArrayList<>();
            collectFiles(new File(patch.info.dir, "files"), packFiles);
            for (File file : packFiles) {
                // Name+size+mtime: supplying a missing file (or
                // replacing one) must invalidate the overlay cache.
                digest.update((file.getName() + ":" + file.length()
                        + ":" + file.lastModified())
                        .getBytes(StandardCharsets.UTF_8));
            }
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) {
            hex.append(String.format("%02x", b));
        }
        return hex.substring(0, 16);
    }

    private static void collectFiles(File dir, List<File> out) {
        File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return;
        Arrays.sort(children);
        for (File child : children) {
            if (child.isDirectory()) collectFiles(child, out);
            else out.add(child);
        }
    }

    private static java.lang.reflect.Field findField(Class<?> clazz, String name)
            throws NoSuchFieldException {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException e) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(name);
    }

    private static java.lang.reflect.Method findMethod(Class<?> clazz, String name,
                                     Class<?>... params)
            throws NoSuchMethodException {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException e) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static void finish(int userId, String packageName,
                               List<String> report) {
        if (report.isEmpty()) return;
        StringBuilder text = new StringBuilder();
        for (String line : report) {
            Log.i(TAG, line);
            text.append(line).append('\n');
        }
        PatchStore.writeOverlayLog(userId, packageName, text.toString());
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static void copyFileTo(File file,
                                   java.io.OutputStream out)
            throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                out.write(buffer, 0, read);
            }
        }
    }

    private static void crcFile(File file,
                                java.util.zip.CRC32 crc)
            throws IOException {
        try (FileInputStream in = new FileInputStream(file)) {
            byte[] buffer = new byte[65536];
            int read;
            while ((read = in.read(buffer)) != -1) {
                crc.update(buffer, 0, read);
            }
        }
    }

    private static byte[] readBytes(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            return readAll(in);
        }
    }

    private static String readText(File file) throws IOException {
        return new String(readBytes(file), StandardCharsets.UTF_8);
    }

    private static void writeBytes(File file, byte[] bytes)
            throws IOException {
        File parent = file.getParentFile();
        if (parent != null) parent.mkdirs();
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
    }

    private static void writeText(File file, String text) throws IOException {
        writeBytes(file, text.getBytes(StandardCharsets.UTF_8));
    }
}
