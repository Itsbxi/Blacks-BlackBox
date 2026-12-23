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
import top.niunaijun.blackbox.core.patch.MorpheBridge
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

/**
 * Runs the embedded Morphe Patcher engine
 * (io.github.morpheapp:morphe-patcher:2.9.0, GPL-3.0 — see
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
            }
        }.filter { it.name.isNotEmpty() }
            .sortedBy { it.name.lowercase() }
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
                        val bytes = zip.getInputStream(entry)
                            .use { it.readBytes() }
                        val isDex = entry.name.matches(
                            Regex("classes\\d*\\.dex")
                        )
                        out.putNextEntry(ZipEntry(entry.name))
                        if (isDex) {
                            val temp = File.createTempFile(
                                "bundle-dex", ".dex", parent
                            )
                            try {
                                temp.writeBytes(bytes)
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
                                    out.write(outDex.readBytes())
                                } finally {
                                    outDex.delete()
                                }
                            } finally {
                                temp.delete()
                            }
                        } else {
                            out.write(bytes)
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
            "Morphe Patcher 2.9.0 (ART): guest=${guestApk.name} " +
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
        fun norm(name: String?) = name.orEmpty().lowercase()
            .replace(Regex("[^a-z0-9]"), "")
        val picked = if (selectedPatches.isNullOrEmpty()) {
            all.filter { it.default }.toSet()
                .ifEmpty { all }
        } else {
            // Names may come from dex class-name derivation
            // ("Hide ads") vs the loader's real name ("Hide Ads"):
            // match normalized so selection still works.
            val wanted = selectedPatches.map { norm(it) }.toSet()
            all.filter { norm(it.name) in wanted }.toSet()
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
        val settingsPatch = all.firstOrNull {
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
        logCompatibleTargets(all, listener)
        if (selected.isEmpty()) {
            throw IllegalStateException(
                "No selected patches found in ${bundle.name} " +
                    "(declared: ${all.mapNotNull { it.name }})"
            )
        }
        listener.log(
            "Morphe patches selected (${selected.size}/${all.size}): " +
                selected.mapNotNull { it.name }.sorted()
                    .joinToString(", ")
        )

        outputDir.mkdirs()
        // Directory guest = base+split modules staged by the
        // engine. Merge into one APK for the patcher; on any
        // merge failure fall back to base.apk alone (logged).
        var effectiveGuest = guestApk
        if (guestApk.isDirectory) {
            val merged = File(outputDir, "guest-merged.apk")
            try {
                listener.log(
                    "Morphe: merging base+" +
                        (guestApk.listFiles()?.size?.minus(1) ?: 0) +
                        " split APK(s)..."
                )
                ApkMerger().merge(guestApk, merged)
                effectiveGuest = merged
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
                    listener.log("Morphe executing: ${patch.name}")
                }.collect { patchResult ->
                    val exception = patchResult.exception
                    if (exception == null) {
                        result.patchesSucceeded++
                        listener.log(
                            "Morphe patch OK: ${patchResult.patch.name}"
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
                        if (text.length > 200) {
                            text.substring(0, 200) + "…"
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
        for (dex in result.dexFiles) {
            try {
                val text = String(
                    dex.readBytes(), Charsets.ISO_8859_1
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
