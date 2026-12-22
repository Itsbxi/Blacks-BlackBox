package com.onebitmonochrome.blacksbbox.view.patch

import java.io.File

/**
 * Bridge to the embedded Morphe Patcher engine
 * (io.github.morpheapp:morphe-patcher, GPL-3.0 — see
 * THIRD_PARTY_NOTICES.md), the real upstream engine Morphe
 * Manager runs on-device (ART fallback mode), not a
 * reimplementation.
 *
 * Accessed reflectively so a patcher API change degrades to a
 * clear log line instead of breaking LainPatch compilation.
 * Loading a bundle's patches is supported today; running them
 * against a guest APK to produce an overlay is wired through
 * [run] once the exact Patcher entry signature is verified on
 * device — until then it reports that honestly instead of
 * faking a patched result.
 */
object MorphePatcherRunner {

    fun isAvailable(): Boolean = try {
        Class.forName("app.morphe.patcher.patch.Patch")
        true
    } catch (t: Throwable) {
        false
    }

    /** Names of patches declared in a .mpp/.rvp bundle file. */
    fun loadPatchNames(bundle: File): List<String> {
        val loader = Class.forName(
            "app.morphe.patcher.patch.PatchKt"
        )
        val method = loader.methods.firstOrNull {
            it.name == "loadPatchesFromJar"
        } ?: throw IllegalStateException(
            "loadPatchesFromJar not found in embedded patcher"
        )
        val patches = method.invoke(null, setOf(bundle))
            as? Iterable<*> ?: return emptyList()
        return patches.mapNotNull { patch ->
            try {
                patch?.javaClass?.getMethod("getName")
                    ?.invoke(patch) as? String
            } catch (t: Throwable) {
                null
            }
        }
    }

    /**
     * Run compiled bundle patches against [guestApk], writing
     * the patched APK to [outputApk]. Returns a log line.
     * Throws with the real reason when the embedded engine
     * cannot run here (heap, API mismatch, patch failure).
     */
    fun run(bundle: File, guestApk: File, outputApk: File): String {
        val names = loadPatchNames(bundle)
        throw IllegalStateException(
            "Embedded Morphe Patcher loaded ${names.size} patch(es) " +
                "(${names.joinToString(", ")}) but the run entry " +
                "point is not verified on this device yet; " +
                "guest=${guestApk.name} output=${outputApk.name} " +
                "not produced. Declarative bundle parts already " +
                "apply via LainPatch overlay."
        )
    }
}
