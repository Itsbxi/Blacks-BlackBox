package com.onebitmonochrome.blacksbbox.view.patch

import app.morphe.patcher.Patcher
import app.morphe.patcher.PatcherConfig
import app.morphe.patcher.PatcherProgress
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.apk.ApkMerger
import app.morphe.patcher.patch.loadPatchesFromDex
import com.android.tools.smali.dexlib2.DexFileFactory
import com.android.tools.smali.dexlib2.Opcodes
import com.android.tools.smali.dexlib2.immutable.ImmutableDexFile
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import com.onebitmonochrome.blacksbbox.app.App
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.patch.MorpheBridge
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Runs the embedded Morphe Patcher engine
 * (io.github.morpheapp:morphe-patcher:2.9.1, GPL-3.0 — see
 * THIRD_PARTY_NOTICES.md) on-device under ART, the same fallback
 * mode Morphe Manager uses, instead of a reimplementation.
 *
 * Guest APK + .mpp/.rvp bundle in; patched dex files and patched
 * resource entries out (written under the caller's output dir).
 * No APK is rebuilt or signed here: LainPatch injects the dex
 * ahead of the guest classloader and registers the resource
 * entries via addAssetPath, exactly like its own overlay.
 *
 * Called reflectively from the (hot-updatable) LainPatch engine
 * through the stable [MorpheBridge] contract, so Bcore needs no
 * compile dependency on this module or on Morphe.
 */
object MorphePatcherRunner : MorpheBridge.Runner {

    // PatchProcessService IPC (dedicated :patch process).
    internal const val MSG_RUN = 1
    internal const val MSG_CANCEL = 2
    internal const val MSG_LOG = 10
    internal const val MSG_PROGRESS = 11
    internal const val MSG_DONE = 12
    internal const val MSG_ERROR = 13
    internal const val MSG_STARTED = 14

    private fun inPatchProcess(context: Context): Boolean = try {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE)
            as ActivityManager
        val name = am.runningAppProcesses
            ?.firstOrNull { it.pid == Process.myPid() }
            ?.processName
        name?.endsWith(":patch") == true
    } catch (t: Throwable) {
        false
    }

    /** Free heap after dropping large transient graphs. */
    private fun gcPoint(listener: MorpheBridge.Listener, where: String) {
        val runtime = Runtime.getRuntime()
        val freeMb = (runtime.maxMemory() - runtime.totalMemory()
            + runtime.freeMemory()) / (1024 * 1024)
        if (freeMb < 128) {
            System.gc()
            val afterMb = (runtime.maxMemory()
                - runtime.totalMemory() + runtime.freeMemory()) /
                (1024 * 1024)
            listener.log(
                "Morphe memory: GC at $where " +
                    "(free ~${freeMb}MB -> ~${afterMb}MB of " +
                    "${runtime.maxMemory() / (1024 * 1024)}MB)"
            )
        }
    }

    fun isAvailable(): Boolean = try {
        Class.forName("app.morphe.patcher.Patcher")
        true
    } catch (t: Throwable) {
        false
    }

    /** Names of patches declared in a .mpp/.rvp bundle file. */
    fun loadPatchNames(bundle: File): List<String> =
        listPatches(bundle).map { it.name }

    override fun listPatches(bundle: File): List<MorpheBridge.PatchInfo> {
        require(bundle.isFile) { "Bundle file missing: $bundle" }
        return loadBundle(bundle).map { patch ->
            MorpheBridge.PatchInfo().apply {
                name = patch.name ?: ""
                description = patch.description ?: ""
                defaultEnabled = patch.default
                compatiblePackages.addAll(
                    compatiblePackagesOf(patch)
                )
            }
        }.filter { it.name.isNotEmpty() }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * Packages a patch declares compatibility with, read
     * reflectively (API shape varies by Morphe version:
     * getCompatibility() -> iterable of Compatibility
     * (packageName, targets), or getCompatiblePackages() ->
     * map/iterable). Empty = universal patch. Multi-app
     * bundles (e.g. 77 patches for 25 apps) rely on this to
     * show/select only the guest app's patches.
     */
    internal fun compatiblePackagesOf(patch: Patch): List<String> {
        val out = LinkedHashSet<String>()
        for (methodName in listOf(
            "getCompatibility", "getCompatiblePackages"
        )) {
            try {
                val method = patch.javaClass.methods.firstOrNull {
                    it.name == methodName && it.parameterCount == 0
                } ?: continue
                collectPackageNames(method.invoke(patch), out, 0)
                if (out.isNotEmpty()) break
            } catch (t: Throwable) {
                // Try the next shape; empty = universal.
            }
        }
        return out.toList()
    }

    private val packageNamePattern = Regex(
        "packageName=([A-Za-z][A-Za-z0-9_]*(?:\\.[A-Za-z0-9_]+)+)"
    )

    private fun collectPackageNames(
        value: Any?, out: MutableSet<String>, depth: Int
    ) {
        if (value == null || depth > 4) return
        when (value) {
            is Map<*, *> -> {
                for ((key, v) in value) {
                    if (key is String && key.contains('.')) {
                        out.add(key)
                    }
                    collectPackageNames(v, out, depth + 1)
                }
            }
            is Iterable<*> -> value.forEach {
                collectPackageNames(it, out, depth + 1)
            }
            is Array<*> -> value.forEach {
                collectPackageNames(it, out, depth + 1)
            }
            is String -> if (value.contains('.')) out.add(value)
            else -> {
                // Compatibility object: getPackageName() / field,
                // else its toString (packageName=..., targets=...).
                var found = false
                try {
                    val getter = value.javaClass.methods
                        .firstOrNull {
                            it.name == "getPackageName" &&
                                it.parameterCount == 0
                        }
                    val pkg = getter?.invoke(value) as? String
                    if (!pkg.isNullOrEmpty()) {
                        out.add(pkg); found = true
                    }
                } catch (t: Throwable) {
                }
                if (!found) {
                    packageNamePattern.findAll(value.toString())
                        .forEach { out.add(it.groupValues[1]) }
                }
            }
        }
    }

    /** True when [patch] may run on [guestPackage]. */
    internal fun isCompatible(
        patch: Patch, guestPackage: String?
    ): Boolean {
        if (guestPackage.isNullOrEmpty()) return true
        val compat = compatiblePackagesOf(patch)
        return compat.isEmpty() || guestPackage in compat
    }

    /** Guest package from its APK manifest (base.apk in a dir). */
    private fun guestPackageOf(guestApk: File): String? = try {
        val apk = if (guestApk.isDirectory) {
            File(guestApk, "base.apk")
        } else {
            guestApk
        }
        @Suppress("DEPRECATION")
        App.getContext().packageManager
            .getPackageArchiveInfo(apk.absolutePath, 0)
            ?.packageName
    } catch (t: Throwable) {
        null
    }

    /**
     * Bundles ship compiled patch classes as dex (for ART) and
     * usually also as .class files (for the desktop JVM). On
     * Android the dex loader is the one that can run them; the
     * jar loader's URLClassLoader cannot load .class files here.
     */
    private fun loadBundle(bundle: File): Set<Patch> =
        loadPatchesFromDex(setOf(filteredBundle(bundle)))

    /**
     * Bundles shade their own copies of libraries the host already
     * provides (Gson, Guava, Kotlin, smali, ...). DexClassLoader is
     * parent-first, so a class the host copy lacks (e.g. Gson's
     * ReflectiveTypeAdapterFactory$2 from a newer Gson) loads from
     * the bundle while its superclass loads from the host: same
     * package name, two runtime packages, IllegalAccessError on
     * package-private access (build-94 TikTok bundle). Strip every
     * host-provided package from the bundle dex so each library
     * resolves from exactly one loader: the host's (pinned current
     * in app/build.gradle). Cached beside the bundle; any failure
     * falls back to the original bundle.
     */
    private val hostPackages = listOf(
        "Lcom/google/gson/", "Lcom/google/common/",
        "Lkotlin/", "Lkotlinx/", "Lorg/jetbrains/",
        "Lcom/android/tools/smali/", "Lorg/jf/",
        "Lorg/bouncycastle/", "Lcom/beust/jcommander/",
        "Lapp/morphe/patcher/", "Lcom/reandroid/",
        "Lcom/android/tools/build/apksig/",
        "Lcom/android/tools/build/apkzlib/"
    )

    private fun filteredBundle(bundle: File): File {
        val parent = bundle.parentFile ?: return bundle
        val filtered = File(
            parent,
            ".filtered-${bundle.length()}-${bundle.lastModified()}-" +
                bundle.name
        )
        if (filtered.isFile && filtered.length() > 0) return filtered
        return try {
            var stripped = 0
            ZipFile(bundle).use { zip ->
                ZipOutputStream(filtered.outputStream()).use { out ->
                    val entries = zip.entries()
                    while (entries.hasMoreElements()) {
                        val entry = entries.nextElement()
                        if (entry.isDirectory) continue
                        val isDex = entry.name.matches(
                            Regex("classes\\d*\\.dex")
                        )
                        out.putNextEntry(ZipEntry(entry.name))
                        if (isDex) {
                            val temp = File.createTempFile(
                                "bundle-dex", ".dex", parent
                            )
                            try {
                                // Stream: bundle dex entries are
                                // never held whole in RAM.
                                zip.getInputStream(entry).use { input ->
                                    temp.outputStream().use {
                                        input.copyTo(it)
                                    }
                                }
                                val dex = DexFileFactory.loadDexFile(
                                    temp, Opcodes.forApi(28)
                                )
                                val kept = dex.classes.filter { def ->
                                    hostPackages.none {
                                        def.type.startsWith(it)
                                    }.also { keep ->
                                        if (!keep) stripped++
                                    }
                                }
                                val outDex = File.createTempFile(
                                    "bundle-dex-out", ".dex", parent
                                )
                                try {
                                    DexFileFactory.writeDexFile(
                                        outDex.absolutePath,
                                        ImmutableDexFile(
                                            Opcodes.forApi(28), kept
                                        )
                                    )
                                    outDex.inputStream().use {
                                        it.copyTo(out)
                                    }
                                } finally {
                                    outDex.delete()
                                }
                            } finally {
                                temp.delete()
                            }
                        } else {
                            zip.getInputStream(entry).use {
                                it.copyTo(out)
                            }
                        }
                        out.closeEntry()
                    }
                }
            }
            if (stripped == 0) bundle else filtered
        } catch (t: Throwable) {
            filtered.delete()
            bundle
        }
    }

    override fun run(
        bundle: File,
        guestApk: File,
        outputDir: File,
        selectedPatches: Set<String>?,
        listener: MorpheBridge.Listener
    ): MorpheBridge.Result {
        // Dedicated :patch process: fresh largeHeap, isolated
        // from UI/guest retention, killed after the run. Only
        // fall back in-process when the service never started;
        // a started run that dies (OOM) is reported, not retried
        // in a heap that would die the same way.
        val context = try {
            App.getContext()
        } catch (t: Throwable) {
            null
        }
        if (context != null && !inPatchProcess(context)) {
            try {
                return runRemote(
                    context, bundle, guestApk, outputDir,
                    selectedPatches, listener
                )
            } catch (t: PatchProcessUnavailable) {
                // Never fall back in-process inside a guest
                // process: overlay auto-retry runs there, the
                // guest heap is already committed, and Morphe
                // decoding a 462MB TikTok OOM-crashes the guest
                // (HushFeed v0.90.0, engine v37). Fail the overlay
                // cleanly so the guest launches unpatched and
                // Build overlay now (host process) can retry.
                val inGuest = try {
                    BlackBoxCore.get().isBlackProcess()
                } catch (ignored: Throwable) {
                    false
                }
                if (inGuest) {
                    throw IllegalStateException(
                        "Morphe patch process unavailable in guest " +
                            "process (${t.message}); not running " +
                            "in-process (would OOM the guest). " +
                            "Use Build overlay now from the Patch " +
                            "screen."
                    )
                }
                listener.log(
                    "Morphe: patch process unavailable " +
                        "(${t.message}); running in-process"
                )
            }
        }
        return runLocal(bundle, guestApk, outputDir,
            selectedPatches, listener)
    }

    private class PatchProcessUnavailable(message: String) :
        Exception(message)

    private fun runRemote(
        context: Context,
        bundle: File,
        guestApk: File,
        outputDir: File,
        selectedPatches: Set<String>?,
        listener: MorpheBridge.Listener
    ): MorpheBridge.Result {
        val lastMessageMs = AtomicLong(System.currentTimeMillis())
        val replyThread = HandlerThread("lainpatch-patch-reply")
        replyThread.start()
        val done = CountDownLatch(1)
        val resultRef = AtomicReference<MorpheBridge.Result?>()
        val errorRef = AtomicReference<Throwable?>()
        val started = AtomicBoolean(false)
        val runAcked = AtomicBoolean(false)
        val runSentMs = AtomicLong(0)
        val lastLogLine = AtomicReference("")
        val replyMessenger = Messenger(
            Handler(replyThread.looper) { msg ->
                lastMessageMs.set(System.currentTimeMillis())
                when (msg.what) {
                    MSG_STARTED -> runAcked.set(true)
                    MSG_LOG -> {
                        val line = msg.data.getString("line") ?: ""
                        if (line.isNotEmpty()) lastLogLine.set(line)
                        listener.log(line)
                    }
                    MSG_PROGRESS -> listener.progress(
                        msg.data.getString("task") ?: "",
                        msg.data.getLong("done"),
                        msg.data.getLong("total")
                    )
                    MSG_DONE -> {
                        val data = msg.data
                        resultRef.set(MorpheBridge.Result().apply {
                            patchesSucceeded =
                                data.getInt("succeeded")
                            patchesFailed = data.getInt("failed")
                            failures.addAll(
                                data.getStringArrayList("failures")
                                    ?: emptyList()
                            )
                            dexFiles.addAll(
                                (data.getStringArrayList("dexFiles")
                                    ?: emptyList()).map { File(it) }
                            )
                            entriesDir = data.getString("entriesDir")
                                ?.let { File(it) }
                            manifestFile =
                                data.getString("manifestFile")
                                    ?.let { File(it) }
                            deletedEntries.addAll(
                                data.getStringArrayList(
                                    "deletedEntries"
                                ) ?: emptyList()
                            )
                        })
                        done.countDown()
                    }
                    MSG_ERROR -> {
                        val data = msg.data
                        val message = (data.getString("errorClass")
                            ?: "Error") + ": " +
                            (data.getString("errorMessage") ?: "")
                        errorRef.set(
                            if (data.getBoolean("oom")) {
                                OutOfMemoryError(message)
                            } else {
                                IllegalStateException(message)
                            }
                        )
                        done.countDown()
                    }
                }
                true
            }
        )
        // Binder death is NOT proof of OOM: on 2026-12-26 the
        // :patch process died <1s after bind with ~504MB heap
        // free because Android rejected its foreground
        // notification (channel dropped by the virtual
        // notification proxy), and the old code reported
        // "OutOfMemoryError (likely OOM)" + fewer-patches advice
        // for a startup crash. Only a death after the run ack,
        // well into the run, is even consistent with OOM/LMK --
        // and still not proven, so it is IllegalState, not OOM.
        // A real OOM is reported by the service itself via
        // MSG_ERROR oom=true and stays OutOfMemoryError.
        fun processDied(where: String): IllegalStateException {
            val elapsedMs = if (runSentMs.get() > 0) {
                System.currentTimeMillis() - runSentMs.get()
            } else {
                0
            }
            return if (!runAcked.get() || elapsedMs < 10_000) {
                IllegalStateException(
                    "patch process died during startup (" + where +
                        ", " + elapsedMs + "ms after run sent, " +
                        "ack=" + runAcked.get() + "; not OOM -- " +
                        "likely foreground-service/notification " +
                        "or early crash, see logcat " +
                        "CannotPostForegroundService" +
                        "NotificationException)")
            } else {
                IllegalStateException(
                    "patch process died during Morphe run (" +
                        where + ", after " + elapsedMs / 1000 +
                        "s, last log: " + lastLogLine.get() +
                        "; cause unknown, possible OOM/LMK kill); " +
                        "UI/guest survived")
            }
        }
        val connected = CountDownLatch(1)
        val serviceRef = AtomicReference<Messenger?>()
        val connection = object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName?, service: IBinder?
            ) {
                serviceRef.set(Messenger(service))
                // Binder death fires even when
                // onServiceDisconnected does not (virtual bind
                // proxy): a :patch process OOM/LMK-killed
                // mid-run must fail the build cleanly instead
                // of the caller waiting forever behind a
                // building.marker that reads as "crashed".
                try {
                    service?.linkToDeath({
                        if (started.get() && done.count > 0) {
                            errorRef.compareAndSet(null,
                                processDied("binder death"))
                            done.countDown()
                        }
                    }, 0)
                } catch (ignored: Throwable) {
                }
                connected.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (started.get() && done.count > 0) {
                    // Process died: report it with the startup
                    // vs mid-run distinction, never retry in
                    // this process's heap.
                    errorRef.compareAndSet(null,
                        processDied("service disconnected"))
                    done.countDown()
                }
                connected.countDown()
            }
        }
        try {
            // Explicit HOST component: in a guest process the
            // context package is the guest's, so
            // Intent(context, PatchProcessService::class.java)
            // would name <guest>/...PatchProcessService, which
            // the host-bind bypass in IActivityManagerProxy
            // (host package match) never recognised.
            val intent = Intent().setComponent(
                ComponentName(
                    BlackBoxCore.getHostPkg(),
                    PatchProcessService::class.java.name
                )
            )
            val bound = try {
                // Callback MUST NOT go to the main looper:
                // guest overlay builds run on the guest main
                // thread (bindApplication), so a main-looper
                // onServiceConnected can never run while this
                // thread awaits the latch -- bind "timed out"
                // every time in-guest (engine v38 HushFeed log),
                // even though the :patch process started.
                // Deliver it on the reply thread instead.
                if (Build.VERSION.SDK_INT >= 26) {
                    // API 26+ overload is
                    // bindService(intent, flags, executor, connection)
                    // -- there is no public Handler overload. The
                    // executor posts the callback onto the reply
                    // thread's looper, off the guest main thread.
                    val replyHandler = Handler(replyThread.looper)
                    context.bindService(
                        intent,
                        Context.BIND_AUTO_CREATE,
                        Executor { command ->
                            replyHandler.post(command)
                        },
                        connection
                    )
                } else {
                    context.bindService(
                        intent, connection,
                        Context.BIND_AUTO_CREATE
                    )
                }
            } catch (t: Throwable) {
                throw PatchProcessUnavailable(
                    "${t.javaClass.simpleName}: ${t.message}"
                )
            }
            if (!bound) {
                throw PatchProcessUnavailable(
                    "bindService returned false for " +
                        intent.component
                )
            }
            if (!connected.await(15, TimeUnit.SECONDS)
                || serviceRef.get() == null
            ) {
                throw PatchProcessUnavailable(
                    "bind timed out for " + intent.component +
                        " (context pkg=" + context.packageName + ")"
                )
            }
            listener.log(
                "Morphe: running in dedicated :patch process " +
                    "(fresh largeHeap, freed after run)"
            )
            started.set(true)
            runSentMs.set(System.currentTimeMillis())
            serviceRef.get()?.send(
                Message.obtain(null, MSG_RUN).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putString("bundle", bundle.absolutePath)
                        putString("guest", guestApk.absolutePath)
                        putString("outputDir",
                            outputDir.absolutePath)
                        if (!selectedPatches.isNullOrEmpty()) {
                            putStringArrayList("selected",
                                ArrayList(selectedPatches))
                        }
                    }
                }
            )
            var cancelSent = false
            while (!done.await(500, TimeUnit.MILLISECONDS)) {
                // Heartbeat: log/progress lines reset this.
                // 5 silent minutes = wedged/dead patch process;
                // fail cleanly (guest launches unpatched, next
                // launch retries) instead of hanging to the
                // overlay deadline and dying with the guest.
                if (System.currentTimeMillis() - lastMessageMs.get()
                    > 5 * 60 * 1000L
                ) {
                    errorRef.compareAndSet(null,
                        IllegalStateException(
                            "patch process silent for 5 minutes " +
                                "(wedged or killed); aborting " +
                                "Morphe run"))
                    break
                }
                if (!cancelSent && listener.cancelled()) {
                    cancelSent = true
                    try {
                        serviceRef.get()?.send(
                            Message.obtain(null, MSG_CANCEL)
                        )
                    } catch (ignored: Throwable) {
                    }
                }
            }
            errorRef.get()?.let { throw it }
            return resultRef.get()
                ?: throw IllegalStateException(
                    "patch process returned no result"
                )
        } finally {
            try {
                context.unbindService(connection)
            } catch (ignored: Throwable) {
            }
            replyThread.quitSafely()
        }
    }

    internal fun runLocal(
        bundle: File,
        guestApk: File,
        outputDir: File,
        selectedPatches: Set<String>?,
        listener: MorpheBridge.Listener
    ): MorpheBridge.Result {
        require(bundle.isFile) { "Bundle file missing: $bundle" }
        require(guestApk.exists()) { "Guest APK missing: $guestApk" }
        // OOM guard: Morphe decodes every guest dex + resource
        // table in-process. Refuse early with a clear reason
        // instead of dying mid-build and tripping the overlay
        // crash-loop guard.
        val runtime = Runtime.getRuntime()
        val maxHeapMb = runtime.maxMemory() / (1024 * 1024)
        val freeHeapMb = (runtime.maxMemory() - runtime.totalMemory()
            + runtime.freeMemory()) / (1024 * 1024)
        listener.log(
            "Morphe Patcher 2.9.1 (ART): guest=${guestApk.name} " +
                "(${guestApk.length() / (1024 * 1024)}MB), " +
                "bundle=${bundle.name}, heap max=${maxHeapMb}MB " +
                "free~=${freeHeapMb}MB"
        )
        if (maxHeapMb < 256) {
            throw IllegalStateException(
                "Heap too small for Morphe Patcher (max ${maxHeapMb}MB); " +
                    "enable largeHeap / use Build overlay now in the " +
                    "host process"
            )
        }
        val guestBytes = if (guestApk.isDirectory) {
            guestApk.walkTopDown().filter { it.isFile }
                .sumOf { it.length() }
        } else {
            guestApk.length()
        }
        if (guestBytes > 900L * 1024 * 1024) {
            throw IllegalStateException(
                "Guest APK too large to patch in-process " +
                    "(${guestBytes / (1024 * 1024)}MB)"
            )
        }

        val all = loadBundle(bundle)
        val declaredCount = all.size
        fun norm(name: String?) = name.orEmpty().lowercase()
            .replace(Regex("[^a-z0-9]"), "")
        // Multi-app bundle: only patches compatible with this
        // guest (or universal) may be shown/selected/run.
        // Duplicate names for different apps ("Remove ads" x4)
        // resolve to this guest's copy only.
        val guestPackage = guestPackageOf(guestApk)
        var compatible = all.filter {
            isCompatible(it, guestPackage)
        }.toSet()
        if (guestPackage != null &&
            compatible.size < declaredCount
        ) {
            listener.log(
                "Morphe: bundle has $declaredCount patch(es) " +
                    "for multiple apps; showing/selecting only " +
                    "${compatible.size} for $guestPackage " +
                    "(${declaredCount - compatible.size} for " +
                    "other apps hidden)"
            )
        }
        var pool = compatible.ifEmpty { all }
        var picked = if (selectedPatches.isNullOrEmpty()) {
            pool.filter { it.default }.toSet()
                .ifEmpty { pool }
        } else {
            // Names may come from dex class-name derivation
            // ("Hide ads") vs the loader's real name ("Hide Ads"):
            // match normalized so selection still works.
            val wanted = selectedPatches.map { norm(it) }.toSet()
            val matched = pool.filter {
                norm(it.name) in wanted
            }.toSet()
            val dropped = selectedPatches.filter { name ->
                matched.none { norm(it.name) == norm(name) }
            }
            if (dropped.isNotEmpty()) {
                listener.log(
                    "Morphe: ignoring selected patch(es) not " +
                        "for $guestPackage: $dropped"
                )
            }
            matched
        }
        // Expand dependencies explicitly (extension, settings
        // defaults, ...): a manually picked patch whose dependency
        // is missing patches nothing or crashes the guest, and the
        // log must show what was added and why.
        val selected = expandDependencies(picked, listener)
        // The in-app settings page (e.g. Metra settings inside
        // TikTok) comes from the bundle's "Settings" patch, which
        // is default-on but NOT a dependency of the feature
        // patches: picking patches by hand without it silently
        // drops the settings page. Say so in the log.
        val settingsPatch = pool.firstOrNull {
            norm(it.name) == "settings"
        }
        if (settingsPatch != null && settingsPatch !in selected) {
            listener.log(
                "Morphe WARNING: 'Settings' patch not selected; " +
                    "the in-app settings page will NOT appear. " +
                    "Check Settings too, or clear the selection " +
                    "to use bundle defaults."
            )
        }
        logCompatibleTargets(pool, listener)
        if (selected.isEmpty()) {
            throw IllegalStateException(
                "No selected patches found in ${bundle.name} " +
                    "(declared: ${all.mapNotNull { it.name }})"
            )
        }
        // Release unselected patch objects (136-patch bundles:
        // only the picked set + dependencies stay reachable).
        @Suppress("UNCHECKED_CAST")
        (all as? MutableSet<Patch>)?.retainAll(selected)
        // Drop every other reference to unselected patches so
        // their class graphs can be collected before Morphe
        // decodes the guest (168-patch HushFeed bundle).
        compatible = emptySet()
        pool = emptySet()
        picked = emptySet()
        System.gc()
        gcPoint(listener, "bundle load")
        val namedSelected = selected.mapNotNull { it.name }
            .filter { it.isNotEmpty() }.sorted()
        val internalDeps = selected.size - namedSelected.size
        listener.log(
            "Morphe patches selected (${namedSelected.size} named" +
                (if (internalDeps > 0) {
                    " + $internalDeps internal dependencies"
                } else {
                    ""
                }) +
                " = ${selected.size}/$declaredCount): " +
                namedSelected.joinToString(", ")
        )

        outputDir.mkdirs()
        // Directory guest = base+split modules staged by the
        // engine. Merge into one APK for the patcher; on any
        // merge failure fall back to base.apk alone (logged).
        var effectiveGuest = guestApk
        if (guestApk.isDirectory) {
            // Shared across overlay cache keys: outputDir is
            // per-selection, so changing the patch selection
            // used to re-merge 462MB of splits (memory spike +
            // minutes) every time. appDir is outputDir's
            // grandparent; the module fingerprint below still
            // guards guest version changes.
            val mergedDir = File(
                outputDir.parentFile?.parentFile ?: outputDir,
                "morphe-merged"
            ).apply { mkdirs() }
            val merged = File(mergedDir, "guest-merged.apk")
            // Partial cache: merging 22 splits writes a 462MB
            // APK and spikes memory; reuse it while the staged
            // modules (name+size+mtime) are unchanged, so a
            // retry after OOM/failure skips the merge entirely.
            val modules = guestApk.listFiles()
                ?.filter { it.isFile }?.sortedBy { it.name }
                ?: emptyList()
            val fingerprint = modules.joinToString("|") {
                "${it.name}:${it.length()}:${it.lastModified()}"
            }
            val fingerprintFile = File(mergedDir,
                "guest-merged.fingerprint")
            if (merged.isFile && merged.length() > 0
                && fingerprintFile.isFile
                && fingerprintFile.readText() == fingerprint
            ) {
                effectiveGuest = merged
                listener.log(
                    "Morphe: reusing cached merged guest APK " +
                        "(${merged.length() / (1024 * 1024)}MB)"
                )
            } else try {
                listener.log(
                    "Morphe: merging base+" +
                        (guestApk.listFiles()?.size?.minus(1) ?: 0) +
                        " split APK(s)..."
                )
                ApkMerger().merge(guestApk, merged)
                fingerprintFile.writeText(fingerprint)
                effectiveGuest = merged
                gcPoint(listener, "split merge")
                listener.log(
                    "Morphe: merged guest APK " +
                        "(${merged.length() / (1024 * 1024)}MB)"
                )
            } catch (t: Throwable) {
                val base = File(guestApk, "base.apk")
                listener.log(
                    "Morphe: split merge failed " +
                        "(${t.javaClass.simpleName}: ${t.message}); " +
                        "patching base APK only, patches needing " +
                        "split dex/resources may fail"
                )
                if (base.isFile) effectiveGuest = base
            }
        }
        val tempDir = File(outputDir, "morphe-temp")
        val result = MorpheBridge.Result()
        val progress = PatcherProgress { task, done, total ->
            if (listener.cancelled()) {
                throw IllegalStateException("cancelled by user")
            }
            listener.progress(task.name, done, total)
        }
        val config = PatcherConfig(
            apkFile = effectiveGuest,
            temporaryFilesPath = tempDir,
            progress = progress
        )
        Patcher(config).use { patcher ->
            patcher += selected
            runBlocking {
                patcher { patch ->
                    if (listener.cancelled()) {
                        throw IllegalStateException("cancelled by user")
                    }
                    listener.log("Morphe executing: " +
                        (patch.name ?: "(internal dependency)"))
                }.collect { patchResult ->
                    val exception = patchResult.exception
                    if (exception == null) {
                        result.patchesSucceeded++
                        listener.log(
                            "Morphe patch OK: " +
                                (patchResult.patch.name
                                    ?: "(internal dependency)")
                        )
                    } else {
                        result.patchesFailed++
                        val line = "${patchResult.patch.name}: " +
                            (exception.message
                                ?: exception.javaClass.simpleName)
                        result.failures.add(line)
                        listener.log("Morphe patch FAILED: $line")
                    }
                }
            }
            if (listener.cancelled()) {
                throw IllegalStateException("cancelled by user")
            }
            gcPoint(listener, "patches executed")
            // Compile patched dex + resources. This ends patching;
            // outputs are extracted, never assembled into an APK.
            val patched = patcher.get()
            val dexDir = File(outputDir, "dex").apply { mkdirs() }
            for (dex in patched.dexFiles) {
                val out = File(dexDir, File(dex.name).name)
                dex.stream.use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
                result.dexFiles.add(out)
                listener.log(
                    "Morphe patched dex: ${out.name} " +
                        "(${out.length()} bytes)"
                )
            }
            val entriesDir = File(outputDir, "entries")
                .apply { mkdirs() }
            result.entriesDir = entriesDir
            val resources = patched.resources
            resources.resourcesApk?.let { resourcesApk ->
                if (resourcesApk.isFile) {
                    extractEntries(resourcesApk, entriesDir, listener)
                }
            }
            resources.otherResources?.let { other ->
                if (other.isDirectory) {
                    copyTree(other, entriesDir)
                    listener.log(
                        "Morphe other resources copied from ${other.name}"
                    )
                }
            }
            result.deletedEntries.addAll(resources.deleteResources)
            val manifest = File(entriesDir, "AndroidManifest.xml")
            if (manifest.isFile) result.manifestFile = manifest
        }
        // Temp holds decoded guest copies; never keep them.
        tempDir.deleteRecursively()
        logDexDiagnostics(result, listener)
        listener.log(
            "Morphe done: ${result.patchesSucceeded} ok, " +
                "${result.patchesFailed} failed, " +
                "${result.dexFiles.size} dex file(s)"
        )
        return result
    }

    /**
     * Selected patches plus their transitive dependencies.
     * Read reflectively so a Morphe API rename degrades to
     * "patcher resolves dependencies itself" instead of a
     * compile/runtime break.
     */
    private fun expandDependencies(
        picked: Set<Patch>,
        listener: MorpheBridge.Listener
    ): Set<Patch> {
        val result = LinkedHashSet(picked)
        val queue = ArrayDeque(picked)
        val added = mutableListOf<String>()
        while (queue.isNotEmpty()) {
            val patch = queue.removeFirst()
            for (dependency in dependenciesOf(patch)) {
                if (result.add(dependency)) {
                    queue.addLast(dependency)
                    dependency.name?.let { added.add(it) }
                }
            }
        }
        if (added.isNotEmpty()) {
            listener.log(
                "Morphe dependencies added: " +
                    added.sorted().joinToString(", ")
            )
        }
        return result
    }

    private fun dependenciesOf(patch: Patch): List<Patch> = try {
        val method = patch.javaClass.methods.firstOrNull {
            it.name == "getDependencies" && it.parameterCount == 0
        } ?: return emptyList()
        (method.invoke(patch) as? Iterable<*>)
            ?.filterIsInstance<Patch>() ?: emptyList()
    } catch (t: Throwable) {
        emptyList()
    }

    /**
     * Bundle target app versions (reflective): fingerprints are
     * built for these, so a different guest version is the usual
     * reason a patch (Settings included) fails to apply.
     */
    private fun logCompatibleTargets(
        all: Set<Patch>,
        listener: MorpheBridge.Listener
    ) {
        val targets = sortedSetOf<String>()
        for (patch in all) {
            try {
                val method = patch.javaClass.methods.firstOrNull {
                    (it.name == "getCompatiblePackages" ||
                        it.name == "getCompatibility") &&
                        it.parameterCount == 0
                } ?: continue
                val value = method.invoke(patch) ?: continue
                val text = value.toString()
                if (text.isNotEmpty() && text != "{}" &&
                    text != "[]"
                ) {
                    targets.add(
                        if (text.length > 160) {
                            text.substring(0, 160) + "…"
                        } else {
                            text
                        }
                    )
                }
            } catch (t: Throwable) {
                // Diagnostics only; never fail the run for it.
            }
        }
        if (targets.isNotEmpty()) {
            listener.log(
                "Morphe bundle target version(s): " +
                    targets.joinToString(" | ") +
                    " (guest on a different version = fingerprint " +
                    "failures, incl. Settings)"
            )
        }
    }

    /**
     * Prove the extension/settings code actually landed in the
     * patched dex, instead of guessing from patch OK lines.
     */
    private fun logDexDiagnostics(
        result: MorpheBridge.Result,
        listener: MorpheBridge.Listener
    ) {
        var extension = false
        var settingsHook = false
        // Stream each dex in chunks with an overlap tail:
        // patched dex total hundreds of MB and must never be
        // read whole into RAM just for diagnostics.
        for (dex in result.dexFiles) {
            if (extension && settingsHook) break
            try {
                dex.inputStream().buffered().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    var tail = ""
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        val text = tail + String(
                            buffer, 0, read, Charsets.ISO_8859_1
                        )
                        if ("app/morphe/extension" in text ||
                            "app/revanced/extension" in text
                        ) {
                            extension = true
                        }
                        if ("TikTokActivityHook" in text ||
                            "morphe_settings" in text ||
                            "SettingsActivity" in text
                        ) {
                            settingsHook = true
                        }
                        if (extension && settingsHook) break
                        tail = text.takeLast(64)
                    }
                }
            } catch (t: Throwable) {
                // Diagnostics only.
            }
        }
        listener.log(
            "Morphe output check: extension classes in patched " +
                "dex=$extension, settings hook=$settingsHook" +
                if (!settingsHook) {
                    " — no in-app settings page in this output; " +
                        "check 'Settings' patch selected and OK " +
                        "above, and guest version vs target"
                } else {
                    ""
                }
        )
        val settingsFailure = result.failures.firstOrNull {
            it.startsWith("Settings:", ignoreCase = true) ||
                it.startsWith("Settings ", ignoreCase = true)
        }
        if (settingsFailure != null) {
            listener.log(
                "Morphe WARNING: Settings patch failed " +
                    "($settingsFailure); in-app settings page " +
                    "will not appear until it applies (usually " +
                    "guest version != bundle target version)."
            )
        }
    }

    /** Extract a compiled resources.apk into overlay entries. */
    private fun extractEntries(
        zipFile: File,
        entriesDir: File,
        listener: MorpheBridge.Listener
    ) {
        var count = 0
        ZipFile(zipFile).use { zip ->
            val entries = zip.entries()
            while (entries.hasMoreElements()) {
                val entry = entries.nextElement()
                if (entry.isDirectory) continue
                val name = entry.name.replace('\\', '/')
                // Dex/signing entries never belong in the resource
                // overlay; dex comes from PatcherResult.dexFiles.
                if (name.matches(Regex("classes\\d*\\.dex")) ||
                    name.startsWith("META-INF/")
                ) {
                    continue
                }
                val out = safeChild(entriesDir, name) ?: continue
                out.parentFile?.mkdirs()
                zip.getInputStream(entry).use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
                count++
            }
        }
        listener.log("Morphe resource entries extracted: $count")
    }

    private fun copyTree(from: File, to: File) {
        from.walkTopDown().forEach { file ->
            if (file.isFile) {
                val relative = file.relativeTo(from).path
                val out = safeChild(to, relative) ?: return@forEach
                out.parentFile?.mkdirs()
                file.inputStream().use { input ->
                    out.outputStream().use { input.copyTo(it) }
                }
            }
        }
    }

    private fun safeChild(parent: File, path: String): File? {
        val child = File(parent, path)
        val parentPath = parent.canonicalPath
        return if (child.canonicalPath.startsWith(parentPath + File.separator)) {
            child
        } else {
            null
        }
    }
}
