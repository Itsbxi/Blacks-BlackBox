package com.onebitmonochrome.blacksbbox.view.patch

import app.morphe.patcher.Patcher
import app.morphe.patcher.PatcherConfig
import app.morphe.patcher.PatcherProgress
import app.morphe.patcher.patch.Patch
import app.morphe.patcher.patch.loadPatchesFromDex
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.runBlocking
import top.niunaijun.blackbox.core.patch.MorpheBridge
import java.io.File
import java.util.zip.ZipFile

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
        loadPatchesFromDex(setOf(bundle))

    override fun run(
        bundle: File,
        guestApk: File,
        outputDir: File,
        selectedPatches: Set<String>?,
        listener: MorpheBridge.Listener
    ): MorpheBridge.Result {
        require(bundle.isFile) { "Bundle file missing: $bundle" }
        require(guestApk.isFile) { "Guest APK missing: $guestApk" }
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
        if (guestApk.length() > 400L * 1024 * 1024) {
            throw IllegalStateException(
                "Guest APK too large to patch in-process " +
                    "(${guestApk.length() / (1024 * 1024)}MB)"
            )
        }

        val all = loadBundle(bundle)
        val selected = if (selectedPatches.isNullOrEmpty()) {
            all.filter { it.default }.toSet()
                .ifEmpty { all }
        } else {
            // Names may come from dex class-name derivation
            // ("Hide ads") vs the loader's real name ("Hide Ads"):
            // match normalized so selection still works.
            fun norm(name: String?) = name.orEmpty().lowercase()
                .replace(Regex("[^a-z0-9]"), "")
            val wanted = selectedPatches.map { norm(it) }.toSet()
            all.filter { norm(it.name) in wanted }.toSet()
        }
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
        val tempDir = File(outputDir, "morphe-temp")
        val result = MorpheBridge.Result()
        val progress = PatcherProgress { task, done, total ->
            if (listener.cancelled()) {
                throw IllegalStateException("cancelled by user")
            }
            listener.progress(task.name, done, total)
        }
        val config = PatcherConfig(
            apkFile = guestApk,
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
        listener.log(
            "Morphe done: ${result.patchesSucceeded} ok, " +
                "${result.patchesFailed} failed, " +
                "${result.dexFiles.size} dex file(s)"
        )
        return result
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
