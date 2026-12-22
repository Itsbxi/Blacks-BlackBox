package top.niunaijun.blackbox.core.patch;

import android.app.Application;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.libxposed.api.ModuleXposedInterface;
import top.niunaijun.blackbox.core.NativeCore;
import top.niunaijun.blackbox.core.xposed.VirtualRootManager;

/**
 * Applies LainPatch rules inside a guest process at launch.
 *
 * This is the GameGuardian-style overlay the feature is built around:
 * the guest APK file is never modified, rebuilt or re-signed. Rules
 * become LSPlant method hooks (return/nop/arg) or static-field writes
 * (field/freeze) in the already-virtualised process. Removing or
 * disabling a patch and restarting the clone fully reverts it.
 *
 * Patches only run for guests with Virtual Root enabled: the user
 * opts the app into virtual su, and the patch engine rides on that
 * same opt-in (adding a patch in the UI enables Virtual Root for the
 * app). Guests without patches keep the exact baseline startup path.
 */
public final class RuntimePatchEngine {
    private static final String TAG = "LainPatch";
    private static final String MODULE_ID = "lainbox.patch.builtin";
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final long FREEZE_INTERVAL_MS = 500L;
    /** Drop a freeze after this many consecutive failures
     *  (~30 s at the freeze interval) instead of retrying a dead
     *  field forever. */
    private static final int FREEZE_MAX_CONSECUTIVE_FAILURES = 60;
    private static final List<FreezeTask> FREEZE_TASKS = new ArrayList<>();
    private static final AtomicBoolean FREEZE_THREAD_RUNNING =
            new AtomicBoolean(false);

    private static final class FreezeTask {
        final Field field;
        final Object value;
        final String describe;
        int consecutiveFailures;

        FreezeTask(Field field, Object value, String describe) {
            this.field = field;
            this.value = value;
            this.describe = describe;
        }
    }

    private RuntimePatchEngine() {
    }

    public static void installIfEnabled(Application application,
                                        String packageName, int userId) {
        try {
            if (application == null || packageName == null) return;
            List<PatchStore.PatchInfo> patches =
                    PatchStore.list(userId, packageName);
            List<PatchStore.PatchInfo> enabled = new ArrayList<>();
            for (PatchStore.PatchInfo info : patches) {
                if (info.enabled) enabled.add(info);
            }
            EngineScript.Script script = EngineScript.load();
            List<String> universal = EngineScript.universalIds(
                    script,
                    PatchStore.enabledUniversalPatches(userId,
                            packageName),
                    packageName, userId);
            List<LainPatch.Rule> scriptRules = EngineScript
                    .runtimeRules(script, packageName, userId, universal);
            if (enabled.isEmpty() && universal.isEmpty()
                    && scriptRules.isEmpty()) return;
            if (!INSTALLED.compareAndSet(false, true)) return;

            List<String> report = new ArrayList<>();
            report.add("[" + new java.util.Date() + "] Patch apply for " + packageName
                    + " (user " + userId + "), " + enabled.size()
                    + " patch file(s), " + universal.size()
                    + " universal patch(es) enabled");

            if (!VirtualRootManager.isEnabledSafe(userId, packageName)) {
                report.add("SKIPPED: Virtual Root is not enabled for this "
                        + "app. Enable Virtual Root (long-press menu) or "
                        + "re-add the patch, then restart the app.");
                finish(userId, packageName, report);
                return;
            }

            String lsPlantError = NativeCore.ensureLsPlantInitialized();
            boolean lsPlantOk = lsPlantError == null
                    || lsPlantError.startsWith("ok");
            report.add("LSPlant init: " + (lsPlantOk ? "ok"
                    : "FAILED: " + lsPlantError
                    + " (field/freeze rules still apply)"));
            ModuleXposedInterface xposed = lsPlantOk
                    ? new ModuleXposedInterface(MODULE_ID, application,
                            userId, packageName)
                    : null;

            UniversalPatch.setBlockLogTarget(userId, packageName);
            ClassLoader loader = application.getClassLoader();
            List<UniversalPatch.Definition> retryDefinitions =
                    new ArrayList<>();
            if (!universal.isEmpty() && isMainProcess(application,
                            packageName)
                    && universalCrashLoopTripped(userId, packageName,
                            universal, report)) {
                // Auto-disabled by the guard; patch files below still
                // apply, only the universal patches are skipped.
                universal = new ArrayList<>();
            }
            for (String universalId : universal) {
                UniversalPatch.Definition definition =
                        UniversalPatch.byId(universalId);
                if (definition == null) {
                    EngineScript.CustomUniversal custom =
                            EngineScript.customById(script, universalId);
                    if (custom != null) definition = custom.definition();
                }
                if (definition == null) continue;
                UniversalPatch.InstallResult result =
                        UniversalPatch.install(definition, application,
                                xposed);
                report.add("Universal patch '" + definition.title
                        + "': " + result.summary);
                if (!definition.needsSummary().isEmpty()) {
                    report.add("  " + definition.needsSummary()
                            + "; overlay parts in overlay log");
                }
                // Retry only when some catalog classes are absent (late
                // split/dynamic dex); dedupe in UniversalPatch means a
                // retry can only add hooks, never re-register existing
                // ones while the guest is running.
                if ((definition == UniversalPatch.REMOVE_ADS
                        || definition == UniversalPatch.REMOVE_TRACKING)
                        && result.classesFound < result.classesTotal) {
                    retryDefinitions.add(definition);
                }
            }
            if (!retryDefinitions.isEmpty()) {
                scheduleUniversalRetry(retryDefinitions, application,
                        xposed);
            }
            List<FreezeTask> freezes = new ArrayList<>();
            int applied = 0;
            int failed = 0;
            for (PatchStore.PatchInfo info : enabled) {
                LainPatch patch;
                try {
                    patch = PatchStore.loadPatch(info);
                } catch (Throwable t) {
                    report.add("Patch '" + info.name + "': cannot load ("
                            + t.getMessage() + ")");
                    failed++;
                    continue;
                }
                report.add("Patch '" + info.name + "'"
                        + (info.author.isEmpty() ? "" : " by " + info.author)
                        + ": " + patch.rules.size() + " rule(s)");
                if (info.repairStatus != null
                        && !info.repairStatus.isEmpty()) {
                    report.add("  " + info.repairStatus);
                }
                for (String unsupported : patch.unsupported) {
                    report.add("  unsupported: " + unsupported);
                }
                for (String error : patch.errors) {
                    report.add("  parse error: " + error);
                }
                // Needs detection: what this patch file needs, what
                // the pack/engine supplies, and whether the guest
                // classes its runtime hooks target actually exist.
                // Overlay needs are checked in the overlay log.
                List<PatchNeeds.Need> needs = PatchNeeds.analyze(patch,
                        PatchStore.listPackFiles(info));
                report.add("  " + PatchNeeds.summary(needs)
                        + " (overlay needs checked in overlay log)");
                for (PatchNeeds.Need need : needs) {
                    if (need.kind != PatchNeeds.Kind.RUNTIME_HOOK
                            && need.kind
                                    != PatchNeeds.Kind.EXECUTE_DEX) {
                        continue;
                    }
                    if (need.guestClass != null) {
                        try {
                            Class.forName(need.guestClass, false, loader);
                            need.status = PatchNeeds.Status.SUPPLIED;
                            need.detail = "guest has " + need.guestClass;
                        } catch (Throwable missing) {
                            need.status = PatchNeeds.Status.MISSING;
                            need.detail = "guest has no class "
                                    + need.guestClass
                                    + "; hook will fail";
                        }
                    }
                    report.add("  " + need.line());
                }
                for (LainPatch.Rule rule : patch.rules) {
                    if (rule.kind == LainPatch.Kind.OVERLAY
                            || rule.kind == LainPatch.Kind.ADD_DEX) {
                        // Applied earlier, before makeApplication, by
                        // DexOverlayBuilder; see overlay log below.
                        continue;
                    }
                    try {
                        applyRule(rule, application, info.dir, loader,
                                xposed, freezes);
                        applied++;
                        report.add("  ok: " + rule.describe());
                    } catch (Throwable t) {
                        failed++;
                        report.add("  FAILED: " + rule.describe() + " ("
                                + t.getClass().getSimpleName() + ": "
                                + t.getMessage() + ")");
                    }
                }
            }
            for (String error : script.errors) {
                report.add("engine-script error: " + error);
            }
            report.addAll(EngineScript.logLines(script, packageName,
                    userId));
            for (LainPatch.Rule rule : scriptRules) {
                try {
                    applyRule(rule, application, null, loader, xposed,
                            freezes);
                    applied++;
                    report.add("  ok: engine-script "
                            + rule.describe());
                } catch (Throwable t) {
                    failed++;
                    report.add("  FAILED: engine-script "
                            + rule.describe() + " ("
                            + t.getClass().getSimpleName() + ": "
                            + t.getMessage() + ")");
                }
            }
            if (!freezes.isEmpty()) {
                boolean started = startFreezeThread(freezes);
                report.add("Freeze thread: " + freezes.size()
                        + " field(s) re-applied every "
                        + FREEZE_INTERVAL_MS + " ms"
                        + (started ? ""
                                : " (merged into running thread)"));
            }
            report.add("Done: " + applied + " applied, " + failed + " failed");
            finish(userId, packageName, report);
        } catch (Throwable t) {
            Log.e(TAG, "RuntimePatchEngine failed for " + packageName, t);
        }
    }

    /**
     * Earliest universal-patch install: before makeApplication, so
     * before guest ContentProviders (installProviders runs before
     * beforeApplicationOnCreate) and before Application.onCreate.
     * Only Remove Ads needs this head start (ad SDKs can preload in
     * providers); the normal installIfEnabled pass afterwards adds
     * the Application-bound layers (ad-view guard) and dedupes hooks.
     * No-op unless Remove Ads is enabled + Virtual Root opted in.
     */
    public static void installUniversalEarly(android.content.Context context,
                                             String packageName,
                                             int userId) {
        try {
            if (context == null || packageName == null) return;
            List<String> universal = EngineScript.universalIds(
                    EngineScript.load(),
                    PatchStore.enabledUniversalPatches(userId,
                            packageName),
                    packageName, userId);
            if (!universal.contains(UniversalPatch.REMOVE_ADS.id)) return;
            if (!VirtualRootManager.isEnabledSafe(userId, packageName)) {
                return;
            }
            String error = NativeCore.ensureLsPlantInitialized();
            if (error != null && !error.startsWith("ok")) return;
            UniversalPatch.setBlockLogTarget(userId, packageName);
            ModuleXposedInterface xposed = new ModuleXposedInterface(
                    MODULE_ID, context, userId, packageName);
            UniversalPatch.InstallResult result = UniversalPatch.install(
                    UniversalPatch.REMOVE_ADS, context, xposed);
            Log.i(TAG, "Remove Ads early install (pre-Application): "
                    + result.summary);
        } catch (Throwable t) {
            Log.w(TAG, "Remove Ads early install failed", t);
        }
    }

    /**
     * Ad/tracking SDKs in split or dynamically delivered dexes may not
     * exist yet at beforeApplicationOnCreate. Re-attempt twice on one
     * shared low-priority daemon thread; UniversalPatch dedupes hook
     * ids, so a retry only hooks classes that appeared since, and it
     * stops as soon as every catalog class has been found.
     */
    private static void scheduleUniversalRetry(
            final List<UniversalPatch.Definition> definitions,
            final Application application,
            final ModuleXposedInterface xposed) {
        if (xposed == null || definitions.isEmpty()) return;
        Thread thread = new Thread(() -> {
            long[] delays = {1500L, 4000L, 9000L, 20000L};
            List<UniversalPatch.Definition> pending =
                    new ArrayList<>(definitions);
            for (long delay : delays) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException e) {
                    return;
                }
                List<UniversalPatch.Definition> stillPending =
                        new ArrayList<>();
                for (UniversalPatch.Definition definition : pending) {
                    try {
                        UniversalPatch.InstallResult result =
                                UniversalPatch.install(definition,
                                        application, xposed);
                        Log.i(TAG, "Universal patch '" + definition.title
                                + "' retry: " + result.summary);
                        if (result.classesFound < result.classesTotal) {
                            stillPending.add(definition);
                        }
                    } catch (Throwable ignored) {
                    }
                }
                pending = stillPending;
                if (pending.isEmpty()) return;
            }
        }, "LainPatchUniversalRetry");
        thread.setDaemon(true);
        thread.setPriority(Thread.MIN_PRIORITY);
        thread.start();
    }

    // ---- Universal-patch crash/freeze-loop guard ----

    private static final String UNIVERSAL_ATTEMPTS_FILE =
            "universal-attempts.txt";
    private static final int UNIVERSAL_MAX_ATTEMPTS = 3;
    private static final long UNIVERSAL_ATTEMPT_WINDOW_MS =
            5L * 60L * 1000L;

    /**
     * Count launches with universal patches enabled that never reached
     * guest Application.onCreate completion (markGuestStarted clears
     * the counter). A hook that crashes or freezes startup would
     * otherwise loop forever; after UNIVERSAL_MAX_ATTEMPTS such
     * launches inside the window, auto-disable the enabled universal
     * patches for this app, report it, and skip them this launch so
     * the guest can start. The user can re-enable them in Patch Files
     * (ideally one at a time to find the culprit). Returns true when
     * tripped.
     */
    private static boolean universalCrashLoopTripped(
            int userId, String packageName, List<String> universal,
            List<String> report) {
        java.io.File appDir = PatchStore.appDir(userId, packageName);
        java.io.File attemptsFile =
                new java.io.File(appDir, UNIVERSAL_ATTEMPTS_FILE);
        String ids = String.join(",", universal);
        long now = System.currentTimeMillis();
        long firstAttempt = now;
        int attempts = 0;
        try {
            if (attemptsFile.isFile()) {
                String[] lines = new String(
                        java.nio.file.Files.readAllBytes(
                                attemptsFile.toPath()),
                        java.nio.charset.StandardCharsets.UTF_8)
                        .split("\n");
                if (lines.length >= 3 && ids.equals(lines[0].trim())) {
                    firstAttempt = Long.parseLong(lines[1].trim());
                    attempts = Integer.parseInt(lines[2].trim());
                    if (now - firstAttempt > UNIVERSAL_ATTEMPT_WINDOW_MS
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
        if (attempts >= UNIVERSAL_MAX_ATTEMPTS) {
            attemptsFile.delete();
            List<String> disabled = new ArrayList<>();
            for (String id : universal) {
                try {
                    PatchStore.setUniversalEnabled(userId, packageName,
                            id, false);
                    UniversalPatch.Definition definition =
                            UniversalPatch.byId(id);
                    disabled.add(definition == null ? id
                            : definition.title);
                } catch (Throwable t) {
                    Log.w(TAG, "Auto-disable universal patch " + id
                            + " failed", t);
                }
            }
            String msg = "AUTO-DISABLED universal patch(es) "
                    + disabled + ": " + attempts + " launch(es) with"
                    + " them enabled never finished Application.onCreate"
                    + " within 5 minutes (crash/freeze loop guard)."
                    + " Launching without universal patches; re-enable"
                    + " one at a time in Patch Files to find the culprit.";
            report.add(msg);
            Log.w(TAG, msg);
            return true;
        }
        try {
            appDir.mkdirs();
            java.nio.file.Files.write(attemptsFile.toPath(),
                    (ids + "\n" + firstAttempt + "\n"
                            + (attempts + 1) + "\n").getBytes(
                            java.nio.charset.StandardCharsets.UTF_8));
        } catch (Throwable t) {
            report.add("Universal attempt counter not written: "
                    + t.getMessage());
        }
        return false;
    }

    /**
     * Only the main process counts toward the loop guard: multi-process
     * guests run installIfEnabled in every process, and counting each
     * would trip the guard within a single healthy launch.
     */
    private static boolean isMainProcess(Application application,
                                         String packageName) {
        try {
            String process = null;
            if (android.os.Build.VERSION.SDK_INT >= 28) {
                process = Application.getProcessName();
            }
            if (process == null) {
                process = new String(java.nio.file.Files.readAllBytes(
                        new java.io.File("/proc/self/cmdline").toPath()),
                        java.nio.charset.StandardCharsets.UTF_8)
                        .replace("\0", "").trim();
            }
            return process == null || process.isEmpty()
                    || process.equals(packageName);
        } catch (Throwable ignored) {
            return true;
        }
    }

    /**
     * Guest Application.onCreate completed: universal patches did not
     * crash/freeze startup, clear the loop-guard counter. Called via
     * DexOverlayBuilder.markGuestStarted for every guest; one cheap
     * file check.
     */
    public static void markGuestStarted(int userId, String packageName) {
        try {
            if (packageName == null) return;
            java.io.File attempts = new java.io.File(
                    PatchStore.appDir(userId, packageName),
                    UNIVERSAL_ATTEMPTS_FILE);
            if (attempts.isFile()) attempts.delete();
        } catch (Throwable ignored) {
        }
    }

    private static void finish(int userId, String packageName,
                               List<String> report) {
        String overlayLog = PatchStore.readOverlayLog(userId, packageName);
        if (!overlayLog.isEmpty()) {
            report.add("--- dex overlay (phase 2) ---");
            for (String line : overlayLog.split("\\n")) {
                if (!line.trim().isEmpty()) report.add(line);
            }
        }
        StringBuilder text = new StringBuilder();
        for (String line : report) {
            Log.i(TAG, line);
            text.append(line).append('\n');
        }
        PatchStore.writeApplyLog(userId, packageName, text.toString());
    }

    private static void applyRule(LainPatch.Rule rule, Application application,
                                  java.io.File patchDir, ClassLoader loader,
                                  ModuleXposedInterface xposed,
                                  List<FreezeTask> freezes) throws Exception {
        if (rule.kind == LainPatch.Kind.ADD_DEX) {
            java.io.File dex = findPatchFile(patchDir, rule.memberName);
            injectDex(application, loader, dex);
            return;
        }
        if (rule.kind == LainPatch.Kind.EXECUTE_DEX) {
            java.io.File dex = findPatchFile(patchDir, rule.memberName);
            executeDex(application, loader, dex, rule);
            return;
        }
        if (rule.kind == LainPatch.Kind.KEY_SWAP) {
            applyKeySwap(rule, loader, xposed);
            return;
        }
        Class<?> clazz = resolveClass(rule.className, loader);
        switch (rule.kind) {
            case CALL_SWAP: {
                Method source = resolveMethod(clazz, rule, loader);
                requireHook(xposed, rule);
                Class<?> swapClass = resolveClass(rule.swapClassName, loader);
                LainPatch.Rule swapRef = new LainPatch.Rule(
                        LainPatch.Kind.CALL_SWAP, rule.swapClassName,
                        rule.swapMemberName, rule.swapDescriptor,
                        -1, null, rule.sourceLine);
                final Method target = resolveMethod(swapClass, swapRef, loader);
                xposed.hook(source)
                        .setId("lainpatch_callswap_" + rule.className + "#" + rule.memberName + rule.descriptor)
                        .intercept(chain -> {
                            Object thisObject = chain.getThisObject();
                            Object receiver = Modifier.isStatic(
                                    target.getModifiers()) ? null
                                    : (thisObject != null
                                    && target.getDeclaringClass()
                                            .isInstance(thisObject)
                                    ? thisObject : null);
                            if (receiver == null && !Modifier.isStatic(
                                    target.getModifiers())) {
                                throw new IllegalStateException(
                                        "callswap target needs an instance"
                                        + " of " + target.getDeclaringClass()
                                                .getName());
                            }
                            return target.invoke(receiver,
                                    chain.getArgs().toArray());
                        });
                break;
            }
            case FIELD_SWAP: {
                Field first = resolveField(clazz, rule);
                Class<?> swapClass = resolveClass(rule.swapClassName, loader);
                LainPatch.Rule swapRef = new LainPatch.Rule(
                        LainPatch.Kind.FIELD_SWAP, rule.swapClassName,
                        rule.swapMemberName, rule.swapDescriptor,
                        -1, null, rule.sourceLine);
                Field second = resolveField(swapClass, swapRef);
                if (!Modifier.isStatic(first.getModifiers())
                        || !Modifier.isStatic(second.getModifiers())) {
                    throw new IllegalArgumentException(
                            "fieldswap supports static fields in phase 4");
                }
                first.setAccessible(true);
                second.setAccessible(true);
                Object firstValue = first.get(null);
                Object secondValue = second.get(null);
                first.set(null, secondValue);
                second.set(null, firstValue);
                break;
            }
            case START_HOOK: {
                Method method = resolveMethod(clazz, rule, loader);
                requireHook(xposed, rule);
                final String action = rule.startAction == null
                        ? "" : rule.startAction.trim();
                final java.util.concurrent.atomic.AtomicBoolean logged =
                        new java.util.concurrent.atomic.AtomicBoolean(false);
                xposed.hook(method)
                        .setId("lainpatch_starthook_" + rule.className + "#" + rule.memberName + rule.descriptor)
                        .intercept(chain -> {
                            if (logged.compareAndSet(false, true)) {
                                Log.i(TAG, "Start hook fired: "
                                        + rule.describe());
                            }
                            if (action.equals("nop")) {
                                return defaultValue(method.getReturnType());
                            }
                            if (action.startsWith("return ")) {
                                return convertValue(
                                        action.substring(7).trim(),
                                        method.getReturnType());
                            }
                            return chain.proceed();
                        });
                break;
            }
            case RETURN:
            case NOP: {
                Method method = resolveMethod(clazz, rule, loader);
                requireHook(xposed, rule);
                final Object value = rule.kind == LainPatch.Kind.NOP
                        ? defaultValue(method.getReturnType())
                        : convertValue(rule.valueText, method.getReturnType());
                xposed.hook(method)
                        .setId("lainpatch_" + rule.className + "#"
                                + rule.memberName + rule.descriptor)
                        .intercept(chain -> value);
                break;
            }
            case ARG: {
                Method method = resolveMethod(clazz, rule, loader);
                requireHook(xposed, rule);
                Class<?>[] params = method.getParameterTypes();
                if (rule.argIndex < 0 || rule.argIndex >= params.length) {
                    throw new IllegalArgumentException("arg index "
                            + rule.argIndex + " out of range ("
                            + params.length + " params)");
                }
                final int index = rule.argIndex;
                final Object value = convertValue(rule.valueText, params[index]);
                xposed.hook(method)
                        .setId("lainpatch_arg_" + rule.className + "#"
                                + rule.memberName + rule.descriptor)
                        .intercept(chain -> {
                            Object[] args = chain.getArgs().toArray();
                            if (index < args.length) args[index] = value;
                            return chain.proceed(args);
                        });
                break;
            }
            case FIELD:
            case FREEZE: {
                Field field = resolveField(clazz, rule);
                if (!Modifier.isStatic(field.getModifiers())) {
                    throw new IllegalArgumentException(
                            "only static fields can be patched in v1");
                }
                field.setAccessible(true);
                final Object value = convertValue(rule.valueText,
                        field.getType());
                field.set(null, value);
                if (rule.kind == LainPatch.Kind.FREEZE) {
                    freezes.add(new FreezeTask(field, value,
                            rule.describe()));
                }
                break;
            }
            default:
                throw new IllegalArgumentException("unknown rule kind");
        }
    }

    /** Locate a file shipped in the patch pack (stored under files/). */
    private static java.io.File findPatchFile(java.io.File patchDir,
                                              String source) throws Exception {
        java.io.File direct = new java.io.File(
                new java.io.File(patchDir, "files"), source);
        if (direct.isFile()) return direct;
        String base = source.substring(source.lastIndexOf('/') + 1);
        java.io.File found = findByName(new java.io.File(patchDir, "files"), base);
        if (found == null) {
            throw new java.io.FileNotFoundException(
                    "Patch file not in pack: " + source);
        }
        return found;
    }

    private static java.io.File findByName(java.io.File dir, String name) {
        java.io.File[] children = dir == null ? null : dir.listFiles();
        if (children == null) return null;
        for (java.io.File child : children) {
            if (child.isDirectory()) {
                java.io.File found = findByName(child, name);
                if (found != null) return found;
            } else if (child.getName().equals(name)) {
                return child;
            }
        }
        return null;
    }

    /**
     * ADD_FILES .dex: prepend the dex to the guest classloader so its
     * classes resolve (and shadow same-named guest classes).
     */
    private static void injectDex(Application application, ClassLoader loader,
                                  java.io.File dex) throws Exception {
        injectDexFile(application, loader, dex);
    }

    /** Prepend a dex file to a guest classloader (overlay + ADD_FILES). */
    public static void injectDexFile(android.content.Context context,
                                     ClassLoader loader,
                                     java.io.File dex) throws Exception {
        Object pathList = getField(loader, "pathList");
        if (pathList == null) {
            throw new IllegalStateException("Guest classloader has no pathList");
        }
        List<java.io.File> files = new ArrayList<>();
        files.add(dex);
        List<java.io.IOException> suppressed = new ArrayList<>();
        java.io.File optimizedDir = null;
        try {
            optimizedDir = context.getCodeCacheDir();
        } catch (Throwable ignored) {
        }
        Object[] newElements = makeDexElements(pathList, files,
                optimizedDir, suppressed);
        if (newElements == null || newElements.length == 0) {
            throw new IllegalStateException("Dex produced no elements: "
                    + dex.getName() + " " + suppressed);
        }
        Field dexElementsField = findField(pathList.getClass(), "dexElements");
        dexElementsField.setAccessible(true);
        Object[] existing = (Object[]) dexElementsField.get(pathList);
        Object[] merged = (Object[]) java.lang.reflect.Array.newInstance(
                existing.getClass().getComponentType(),
                newElements.length + existing.length);
        System.arraycopy(newElements, 0, merged, 0, newElements.length);
        System.arraycopy(existing, 0, merged, newElements.length,
                existing.length);
        dexElementsField.set(pathList, merged);
    }

    private static Object[] makeDexElements(Object pathList,
                                            List<java.io.File> files,
                                            java.io.File optimizedDir,
                                            List<java.io.IOException> suppressed)
            throws Exception {
        String[] names = {"makePathElements", "makeDexElements"};
        for (String name : names) {
            try {
                Method method = findMethod(pathList.getClass(), name,
                        List.class, java.io.File.class, List.class);
                method.setAccessible(true);
                return (Object[]) method.invoke(pathList, files,
                        optimizedDir, suppressed);
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException("makePathElements/makeDexElements");
    }

    /**
     * EXECUTE_DEX: load the script dex with the guest classloader as
     * parent and call MAIN_CLASS.ENTRANCE(String x4). APK Editor passes
     * decoded-app paths; at runtime we pass package, source dir, data
     * dir and the rule PARAM.
     */
    private static void executeDex(Application application, ClassLoader loader,
                                   java.io.File dex, LainPatch.Rule rule)
            throws Exception {
        String optimized = null;
        try {
            optimized = application.getCodeCacheDir().getAbsolutePath();
        } catch (Throwable ignored) {
        }
        dalvik.system.DexClassLoader scriptLoader =
                new dalvik.system.DexClassLoader(dex.getAbsolutePath(),
                        optimized, null, loader);
        Class<?> mainClass = Class.forName(rule.className, true, scriptLoader);
        Method entrance = mainClass.getMethod(rule.descriptor,
                String.class, String.class, String.class, String.class);
        entrance.setAccessible(true);
        Object target = Modifier.isStatic(entrance.getModifiers())
                ? null : mainClass.getDeclaredConstructor().newInstance();
        entrance.invoke(target,
                application.getPackageName(),
                application.getApplicationInfo().sourceDir,
                application.getApplicationInfo().dataDir,
                rule.valueText == null ? "" : rule.valueText.trim());
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = findField(target.getClass(), name);
        field.setAccessible(true);
        return field.get(target);
    }

    private static Field findField(Class<?> clazz, String name)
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

    private static Method findMethod(Class<?> clazz, String name,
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

    /**
     * Key swap: replace a SharedPreferences / Map key at runtime.
     * Hooks the platform SharedPreferences implementation getters and
     * HashMap key lookups; only installed when a keyswap rule exists.
     */
    private static void applyKeySwap(LainPatch.Rule rule, ClassLoader loader,
                                     ModuleXposedInterface xposed)
            throws Exception {
        requireHook(xposed, rule);
        final String from = rule.keyFrom;
        final String to = rule.keyTo;
        int hooks = 0;
        try {
            Class<?> prefsImpl = Class.forName(
                    "android.app.SharedPreferencesImpl", false, loader);
            String[] getters = {"getString", "getInt", "getLong",
                    "getFloat", "getBoolean", "getStringSet", "contains"};
            for (String getter : getters) {
                for (Method method : prefsImpl.getDeclaredMethods()) {
                    if (!method.getName().equals(getter)
                            || method.getParameterCount() == 0
                            || method.getParameterTypes()[0] != String.class) {
                        continue;
                    }
                    method.setAccessible(true);
                    xposed.hook(method)
                            .setId("lainpatch_keyswap_prefs_" + getter + "_" + from + ">" + to)
                            .intercept(chain -> {
                                Object[] args = chain.getArgs().toArray();
                                if (args.length > 0 && from.equals(args[0])) {
                                    args[0] = to;
                                }
                                return chain.proceed(args);
                            });
                    hooks++;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "keyswap SharedPreferences hook failed", t);
        }
        String[] mapMethods = {"get", "put", "containsKey", "remove"};
        for (String name : mapMethods) {
            for (Method method : java.util.HashMap.class
                    .getDeclaredMethods()) {
                if (!method.getName().equals(name)
                        || method.getParameterCount() == 0) {
                    continue;
                }
                method.setAccessible(true);
                xposed.hook(method)
                        .setId("lainpatch_keyswap_map_" + name + "_" + from + ">" + to)
                        .intercept(chain -> {
                            Object[] args = chain.getArgs().toArray();
                            if (args.length > 0 && from.equals(args[0])) {
                                args[0] = to;
                            }
                            return chain.proceed(args);
                        });
                hooks++;
            }
        }
        if (hooks == 0) {
            throw new IllegalStateException("keyswap installed no hooks");
        }
        Log.i(TAG, "Key swap installed: \"" + from + "\" -> \"" + to
                + "\" (" + hooks + " hooks)");
    }

    private static void requireHook(ModuleXposedInterface xposed,
                                    LainPatch.Rule rule) {
        if (xposed == null) {
            throw new IllegalStateException(
                    "LSPlant unavailable, cannot hook " + rule.describe());
        }
    }

    /**
     * Single daemon freeze thread for the whole process. Extra
     * freezes merge into the shared list instead of spawning more
     * threads; a freeze that keeps failing is dropped after
     * FREEZE_MAX_CONSECUTIVE_FAILURES consecutive failures, and the
     * thread exits once no freezes remain. Returns true if this
     * call started the thread.
     */
    private static boolean startFreezeThread(List<FreezeTask> freezes) {
        synchronized (FREEZE_TASKS) {
            FREEZE_TASKS.addAll(freezes);
            if (!FREEZE_THREAD_RUNNING.compareAndSet(false, true)) {
                return false;
            }
        }
        Thread thread = new Thread(() -> {
            while (true) {
                try {
                    Thread.sleep(FREEZE_INTERVAL_MS);
                } catch (InterruptedException e) {
                    synchronized (FREEZE_TASKS) {
                        FREEZE_THREAD_RUNNING.set(false);
                    }
                    return;
                }
                List<FreezeTask> snapshot;
                synchronized (FREEZE_TASKS) {
                    snapshot = new ArrayList<>(FREEZE_TASKS);
                }
                List<FreezeTask> dropped = new ArrayList<>();
                for (FreezeTask task : snapshot) {
                    try {
                        task.field.set(null, task.value);
                        task.consecutiveFailures = 0;
                    } catch (Throwable t) {
                        // Guest may reset class state; keep trying
                        // for a while, then give up on this field.
                        task.consecutiveFailures++;
                        if (task.consecutiveFailures
                                >= FREEZE_MAX_CONSECUTIVE_FAILURES) {
                            dropped.add(task);
                            Log.w(TAG, "Freeze dropped after "
                                    + task.consecutiveFailures
                                    + " consecutive failures: "
                                    + task.describe + " ("
                                    + t.getClass().getSimpleName()
                                    + ": " + t.getMessage() + ")");
                        }
                    }
                }
                synchronized (FREEZE_TASKS) {
                    FREEZE_TASKS.removeAll(dropped);
                    if (FREEZE_TASKS.isEmpty()) {
                        // Clear the guard under the same lock that
                        // startFreezeThread adds under, so a freeze
                        // added concurrently cannot be orphaned
                        // with no thread running.
                        FREEZE_THREAD_RUNNING.set(false);
                        return;
                    }
                }
            }
        }, "LainPatchFreeze");
        thread.setDaemon(true);
        thread.start();
        return true;
    }

    private static Class<?> resolveClass(String name, ClassLoader loader)
            throws ClassNotFoundException {
        try {
            return Class.forName(name, false, loader);
        } catch (ClassNotFoundException e) {
            return Class.forName(name, false,
                    RuntimePatchEngine.class.getClassLoader());
        }
    }

    private static Method resolveMethod(Class<?> clazz, LainPatch.Rule rule,
                                        ClassLoader loader) throws Exception {
        List<String> paramDescriptors =
                LainPatch.parameterDescriptors(rule.descriptor);
        Class<?>[] params = new Class<?>[paramDescriptors.size()];
        for (int i = 0; i < params.length; i++) {
            params[i] = descriptorToClass(paramDescriptors.get(i), loader);
        }
        Class<?> current = clazz;
        while (current != null) {
            try {
                Method method = current.getDeclaredMethod(
                        rule.memberName, params);
                method.setAccessible(true);
                return method;
            } catch (NoSuchMethodException e) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchMethodException(clazz.getName() + "#"
                + rule.memberName + rule.descriptor);
    }

    private static Field resolveField(Class<?> clazz, LainPatch.Rule rule)
            throws Exception {
        Class<?> current = clazz;
        while (current != null) {
            try {
                return current.getDeclaredField(rule.memberName);
            } catch (NoSuchFieldException e) {
                current = current.getSuperclass();
            }
        }
        throw new NoSuchFieldException(clazz.getName() + "#" + rule.memberName);
    }

    static Class<?> descriptorToClass(String descriptor, ClassLoader loader)
            throws ClassNotFoundException {
        switch (descriptor) {
            case "Z": return boolean.class;
            case "B": return byte.class;
            case "C": return char.class;
            case "S": return short.class;
            case "I": return int.class;
            case "J": return long.class;
            case "F": return float.class;
            case "D": return double.class;
            case "V": return void.class;
            default:
                if (descriptor.startsWith("L") && descriptor.endsWith(";")) {
                    String name = descriptor.substring(1,
                            descriptor.length() - 1).replace('/', '.');
                    return resolveClass(name, loader);
                }
                if (descriptor.startsWith("[")) {
                    Class<?> component = descriptorToClass(
                            descriptor.substring(1), loader);
                    return java.lang.reflect.Array.newInstance(component, 0)
                            .getClass();
                }
                throw new ClassNotFoundException(
                        "Unknown type descriptor " + descriptor);
        }
    }

    static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return false;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return (char) 0;
        if (type == short.class) return (short) 0;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        return null;
    }

    static Object convertValue(String text, Class<?> type) {
        if (text == null) return defaultValue(type);
        String value = text.trim();
        if (value.equals("null")) {
            if (type.isPrimitive()) {
                throw new IllegalArgumentException(
                        "null is not valid for " + type.getName());
            }
            return null;
        }
        if (type == String.class || type == CharSequence.class
                || type == Object.class) {
            return unquote(value);
        }
        if (type == boolean.class || type == Boolean.class) {
            if (value.equals("true") || value.equals("1")) return true;
            if (value.equals("false") || value.equals("0")) return false;
            throw new IllegalArgumentException("bad boolean value " + value);
        }
        if (type == char.class || type == Character.class) {
            String unquoted = unquote(value);
            if (unquoted.length() != 1) {
                throw new IllegalArgumentException("bad char value " + value);
            }
            return unquoted.charAt(0);
        }
        if (type == byte.class || type == Byte.class) {
            return Byte.parseByte(stripSuffix(value));
        }
        if (type == short.class || type == Short.class) {
            return Short.parseShort(stripSuffix(value));
        }
        if (type == int.class || type == Integer.class) {
            return Integer.decode(stripSuffix(value));
        }
        if (type == long.class || type == Long.class) {
            return Long.decode(stripSuffix(value));
        }
        if (type == float.class || type == Float.class) {
            return Float.parseFloat(stripSuffix(value));
        }
        if (type == double.class || type == Double.class) {
            return Double.parseDouble(stripSuffix(value));
        }
        throw new IllegalArgumentException(
                "unsupported value type " + type.getName());
    }

    private static String stripSuffix(String value) {
        String result = value.trim();
        if (result.length() > 1) {
            char last = result.charAt(result.length() - 1);
            if (last == 'L' || last == 'l' || last == 'F' || last == 'f'
                    || last == 'D' || last == 'd') {
                // Only strip when the rest is numeric (avoid eating hex).
                String body = result.substring(0, result.length() - 1);
                if (body.matches("[-+]?[0-9][0-9a-fA-FxX._eE+-]*")) {
                    return body;
                }
            }
        }
        return result;
    }

    private static String unquote(String value) {
        if (value.length() >= 2
                && ((value.startsWith("\"") && value.endsWith("\""))
                || (value.startsWith("'") && value.endsWith("'")))) {
            String body = value.substring(1, value.length() - 1);
            return body.replace("\\n", "\n")
                    .replace("\\t", "\t")
                    .replace("\\\"", "\"")
                    .replace("\\'", "'")
                    .replace("\\\\", "\\");
        }
        return value;
    }
}
