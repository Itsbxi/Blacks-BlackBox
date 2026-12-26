package com.onebitmonochrome.blacksbbox.view.patch

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.View
import android.view.Gravity
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.core.content.FileProvider
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.patch.EngineScript
import top.niunaijun.blackbox.core.patch.LogCollector
import top.niunaijun.blackbox.core.patch.MorpheBridge
import top.niunaijun.blackbox.core.patch.PatchEngineUpdater
import top.niunaijun.blackbox.core.patch.PatchRegistry
import top.niunaijun.blackbox.core.patch.PatchStore
import top.niunaijun.blackbox.core.patch.UniversalPatch
import top.niunaijun.blackbox.core.xposed.VirtualRootManager

/**
 * Per-app runtime patch manager (LainPatch).
 *
 * Patches are APK Editor style packs (.zip with patch.txt, or a plain
 * patch.txt) assigned to one cloned app. They are applied inside the
 * guest process at launch — the APK file is never rebuilt or
 * re-signed. Adding a patch enables Virtual Root for the app, which
 * the patch engine requires.
 *
 * All disk/Binder work (patch list, rule previews, logs, universal
 * toggles, Virtual Root state) runs on [Dispatchers.IO]; the main
 * thread only builds views from the loaded snapshot. A generation
 * counter drops stale loads when refreshes overlap.
 */
class PatchManagerActivity : BaseActivity() {

    private var userId: Int = 0
    private var packageName: String = ""
    private var appName: String = ""
    private lateinit var container: LinearLayout
    private lateinit var scrollView: ScrollView

    /** Incremented per refresh; only the newest load may render. */
    private var refreshGeneration = 0

    @Volatile private var overlayBuilding = false
    private var buildStatusView: TextView? = null
    private var buildProgressBar: ProgressBar? = null
    private var buildPercentView: TextView? = null
    private var buildPollJob: Job? = null
    private var loadingStatusView: TextView? = null

    /** Collapsible section state, seeded from prefs, kept across refresh(). */
    private val sectionExpanded = mutableMapOf<String, Boolean>()

    private fun setLoadingPhase(phase: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                loadingStatusView?.text = phase
            }
        }
    }

    /** Never let a UI/load failure crash the screen; log it. */
    private fun logUiFailure(where: String, t: Throwable) {
        try {
            PatchStore.appendApplyLog(
                userId, packageName,
                "Patch screen $where failed (guarded): " +
                    t.javaClass.name + ": " + (t.message ?: "null")
            )
        } catch (ignored: Throwable) {
        }
    }

    /** Main thread: paint the live 0-100% bar from the builder. */
    private fun updateBuildProgress() {
        val progress = PatchEngineUpdater.engine(this).progress()
        buildProgressBar?.apply {
            isIndeterminate = false
            max = 100
            this.progress = progress.percent
        }
        buildPercentView?.text = when (progress.state) {
            "done" -> "100% — ${progress.phase}"
            "cancelled" -> "${progress.percent}% — cancelled"
            "failed" -> "${progress.percent}% — ${progress.phase}"
            "skipped" -> "${progress.percent}% — ${progress.phase}"
            else -> "${progress.percent}% — ${progress.phase}"
        }
    }

    /**
     * Launch the cloned app (same path as tapping it in the app
     * list). Offered at the top of the Patch screen, in the Build
     * Overlay section, and in the dialog shown when an overlay
     * build finishes, so testing a patch never means backing out
     * to the app list first.
     */
    private fun launchApp(button: Button? = null) {
        if (overlayBuilding) {
            Toast.makeText(
                this,
                "Overlay is still building — wait for it to finish, " +
                    "then launch.",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        button?.isEnabled = false
        lifecycleScope.launch {
            val result = try {
                withContext(Dispatchers.IO) {
                    BlackBoxCore.get().launchApk(packageName, userId)
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                logUiFailure("launch app", t)
                false
            }
            if (isFinishing || isDestroyed) return@launch
            button?.isEnabled = true
            if (!result) {
                Toast.makeText(
                    this@PatchManagerActivity,
                    "Could not launch $appName — see Last apply log / " +
                        "Send logs.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** One patch file plus its pre-rendered rule preview lines. */
    private class LoadedPatch(
        val info: PatchStore.PatchInfo,
        val previewLines: List<String>,
        val addFileOptions: List<AddFileOption>,
        /** Morphe patches for THIS guest only (multi-app bundles
         *  hide other apps' patches); null = no bundle info. */
        val visibleMorphePatches: List<String>? = null,
        val hiddenMorpheCount: Int = 0
    )

    /**
     * A file the patch is missing that the user can supply:
     * kind "source" = pack lacks a referenced file (stored under
     * that exact name, e.g. frSplash.png); kind "target" = guest
     * lacks the target file/class (stored in the pack plus an
     * ADD_FILES step supplying [target]).
     */
    private class AddFileOption(
        val display: String,
        val kind: String,
        val packPath: String,
        val target: String
    )

    /** Everything [render] needs, loaded off the main thread. */
    private class RefreshData(
        val rootEnabled: Boolean,
        val universalEnabled: Set<String>,
        val patches: List<LoadedPatch>,
        val log: String,
        val engineInfo: String,
        val engineAutoUpdate: Boolean,
        val customUniversals: List<UniversalPatch.Definition>,
        val library: List<PatchStore.PatchInfo> = emptyList()
    )

    private val importPatch = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                val info = withContext(Dispatchers.IO) {
                    val name = queryDisplayName(uri) ?: "patch.txt"
                    val imported = contentResolver.openInputStream(uri)?.use { input ->
                        PatchStore.importPatch(input, name, userId, packageName)
                    } ?: throw IllegalStateException("Unable to open the selected file")
                    // Patches ride on the Virtual Root opt-in.
                    // (Binder IPC: keep it off the main thread too.)
                    if (!VirtualRootManager.isEnabledSafe(userId, packageName)) {
                        VirtualRootManager.setEnabled(userId, packageName, true)
                    }
                    imported
                }
                if (isFinishing || isDestroyed) return@launch
                Toast.makeText(
                    this@PatchManagerActivity,
                    getString(R.string.patch_imported, info.name, info.ruleCount),
                    Toast.LENGTH_LONG
                ).show()
                setSectionExpanded("installed", true)
                refresh()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                if (isFinishing || isDestroyed) return@launch
                Toast.makeText(
                    this@PatchManagerActivity,
                    getString(R.string.patch_import_failed, t.message ?: ""),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** Patch Bundle Registry results (kept across refreshes). */
    private var registryBundles: List<PatchRegistry.Bundle> = emptyList()
    private var registryStatus: String = ""
    private var registryQuery: String = ""
    private var registryBusy: Boolean = false
    private var registryDownloadKey: String = ""
    private var registryDownloadDone: Long = 0
    private var registryDownloadTotal: Long = -1
    private var registryProgressBar: ProgressBar? = null
    private var registryProgressText: TextView? = null
    private var registryLastProgressUi: Long = 0
    private val registryCancelDownload = AtomicBoolean(false)

    private fun onRegistryProgress(done: Long, total: Long) {
        registryDownloadDone = done
        registryDownloadTotal = total
        val now = System.currentTimeMillis()
        if (now - registryLastProgressUi < 120 && done < total) return
        registryLastProgressUi = now
        runOnUiThread {
            val bar = registryProgressBar ?: return@runOnUiThread
            val label = registryProgressText ?: return@runOnUiThread
            if (total > 0) {
                bar.isIndeterminate = false
                bar.max = 100
                val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                bar.progress = pct
                label.text = "$pct% · " +
                    String.format(Locale.US, "%.1f", done / 1048576.0) +
                    " / " +
                    String.format(Locale.US, "%.1f", total / 1048576.0) +
                    " MB"
            } else {
                bar.isIndeterminate = true
                label.text = String.format(
                    Locale.US, "%.1f", done / 1048576.0
                ) + " MB downloaded…"
            }
        }
    }

    /** Option awaiting the SAF pick, with its patch directory. */
    private var pendingAddFile: Pair<java.io.File, AddFileOption>? = null

    private val addMissingFile = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        val pending = pendingAddFile
        pendingAddFile = null
        if (uri == null || pending == null) return@registerForActivityResult
        val (patchDir, option) = pending
        lifecycleScope.launch {
            try {
                val status = withContext(Dispatchers.IO) {
                    val name = queryDisplayName(uri) ?: option.packPath
                    contentResolver.openInputStream(uri)?.use { input ->
                        PatchStore.addSuppliedFile(
                            patchDir, option.kind, option.packPath,
                            option.target, input, name
                        )
                    } ?: throw IllegalStateException(
                        "Unable to open the selected file"
                    )
                }
                if (isFinishing || isDestroyed) return@launch
                Toast.makeText(
                    this@PatchManagerActivity, status, Toast.LENGTH_LONG
                ).show()
                refresh()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                if (isFinishing || isDestroyed) return@launch
                Toast.makeText(
                    this@PatchManagerActivity,
                    "Add file failed: ${t.message ?: ""}",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    /** Exported log zip awaiting the SAF destination. */
    private var pendingLogZip: java.io.File? = null

    private val exportLogs = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri: Uri? ->
        val zip = pendingLogZip
        pendingLogZip = null
        if (uri == null || zip == null) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        zip.inputStream().use { it.copyTo(out) }
                    } ?: throw IllegalStateException("Cannot open destination")
                }
                Toast.makeText(this@PatchManagerActivity,
                    "Logs exported: ${zip.name}", Toast.LENGTH_LONG).show()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                Toast.makeText(this@PatchManagerActivity,
                    "Export failed: ${t.message ?: ""}",
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LainUi.apply(this)
        userId = intent.getIntExtra(EXTRA_USER_ID, 0)
        packageName = intent.getStringExtra(EXTRA_PACKAGE) ?: ""
        appName = intent.getStringExtra(EXTRA_APP_NAME) ?: packageName
        title = getString(R.string.patch_title, appName)

        window.statusBarColor = LainUi.BG
        window.navigationBarColor = LainUi.BG
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(LainUi.BG)
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        scrollView = ScrollView(this).apply {
            setBackgroundColor(LainUi.BG)
            addView(container)
        }
        setContentView(scrollView)
        // Daily background engine check (toggle in Engine section).
        try {
            PatchEngineUpdater.maybeAutoUpdate(this)
        } catch (t: Throwable) {
            logUiFailure("engine auto-update check", t)
        }
        refresh()
    }

    private var resumedOnce = false

    override fun onResume() {
        super.onResume()
        // Returning from Discovery (download + import) or the file
        // picker must show newly added patches without reopening.
        if (resumedOnce) refresh() else resumedOnce = true
    }

    override fun onDestroy() {
        try {
            if (overlayBuilding) {
                PatchEngineUpdater.engine(this).requestCancelBuild()
            }
        } catch (ignored: Throwable) {
        }
        super.onDestroy()
    }

    private fun refresh() {
        val generation = ++refreshGeneration
        if (container.childCount == 0) {
            // First load only: later refreshes keep the current UI on
            // screen until the new snapshot is ready (no flicker, no
            // scroll jump while toggling).
            container.addView(textView(
                getString(R.string.patch_explanation), 14f, bottomPad = 12
            ))
            loadingStatusView = textView("Loading patches…", 14f, bottomPad = 8)
            container.addView(loadingStatusView)
            container.addView(ProgressBar(
                this, null, android.R.attr.progressBarStyleHorizontal
            ).apply {
                isIndeterminate = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(14)
                )
            })
        }
        lifecycleScope.launch {
            val data = try {
                withContext(Dispatchers.IO) { loadRefreshData() }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                logUiFailure("load", t)
                if (generation == refreshGeneration &&
                    !isFinishing && !isDestroyed
                ) {
                    renderLoadError(t)
                }
                return@launch
            }
            if (generation != refreshGeneration || isFinishing || isDestroyed) {
                return@launch
            }
            try {
                render(data)
            } catch (t: Throwable) {
                logUiFailure("render", t)
                try {
                    renderLoadError(t)
                } catch (ignored: Throwable) {
                }
            }
        }
    }

    /** Runs on Dispatchers.IO. No view access here. */
    private fun loadRefreshData(): RefreshData {
        setLoadingPhase("Loading patches…")
        val rootEnabled = VirtualRootManager.isEnabledSafe(userId, packageName)
        val universalEnabled =
            PatchStore.enabledUniversalPatches(userId, packageName).toSet()
        val patches = PatchStore.list(userId, packageName).map { listed ->
          try {
            setLoadingPhase("Loading patch: ${listed.name}…")
            val lines = previewLines(listed)
            // Preview may auto-repair a corrupted patch.txt and
            // update meta (declared patches, needsReimport):
            // re-read so the row shows the repaired state.
            var info = PatchStore.list(userId, packageName)
                .firstOrNull { it.id == listed.id } ?: listed
            // Real compiled patches from the Morphe loader
            // (bundle metadata often has none inside the .mpp),
            // with per-patch compatible packages. Multi-app
            // bundles: show/select only this guest's patches
            // (plus universal ones); other apps' are hidden.
            val bundle = PatchStore.bundleFile(info)
            var visibleMorphe: List<String>? = null
            var hiddenMorphe = 0
            if (bundle != null) {
                try {
                    // Heavy (dex classloading): cache per bundle
                    // file version, never reload on every refresh.
                    val cacheKey = bundle.absolutePath + ":" +
                        bundle.length() + ":" + bundle.lastModified()
                    val patchInfos = synchronized(morpheNameCache) {
                        morpheNameCache[cacheKey]
                    } ?: MorphePatcherRunner.listPatches(bundle)
                        .also { infos ->
                            synchronized(morpheNameCache) {
                                if (morpheNameCache.size > 16) {
                                    morpheNameCache.clear()
                                }
                                morpheNameCache[cacheKey] = infos
                            }
                        }
                    val realNames = patchInfos.map { it.name }
                    if (realNames.isNotEmpty() &&
                        realNames != info.declaredPatches
                    ) {
                        PatchStore.setDeclaredPatches(
                            info.dir, realNames
                        )
                        info = PatchStore.list(userId, packageName)
                            .firstOrNull { it.id == listed.id }
                            ?: info
                    }
                    val forGuest = patchInfos.filter {
                        it.compatiblePackages.isEmpty() ||
                            packageName in it.compatiblePackages
                    }
                    // Duplicate names across apps collapse to
                    // this guest's copy for display/selection.
                    visibleMorphe = forGuest.map { it.name }
                        .distinct()
                    hiddenMorphe =
                        patchInfos.size - forGuest.size
                    // Prune stale selections for other apps so
                    // they can never run on this guest.
                    val visibleNames = visibleMorphe.orEmpty()
                    val pruned = info.selectedPatches.filter {
                        it in visibleNames
                    }
                    if (pruned.size != info.selectedPatches.size) {
                        PatchStore.setSelectedPatches(
                            info.dir, pruned
                        )
                        info = PatchStore.list(userId, packageName)
                            .firstOrNull { it.id == listed.id }
                            ?: info
                    }
                } catch (t: Throwable) {
                    // Keep metadata/dex-derived names.
                }
            }
            LoadedPatch(
                info,
                lines.filter { !it.startsWith(ADD_FILE_PREFIX) },
                lines.mapNotNull { parseAddFileOption(it) },
                visibleMorphe,
                hiddenMorphe
            )
          } catch (t: Throwable) {
            // One broken/heavy patch must not crash the screen.
            logUiFailure("load patch ${listed.name}", t)
            LoadedPatch(
                listed,
                listOf(
                    "✗ Could not load this patch (guarded): " +
                        t.javaClass.simpleName + ": " +
                        (t.message ?: "null"),
                    "Other patches still work. Delete or " +
                        "re-import this patch if it repeats."
                ),
                emptyList()
            )
          }
        }
        val overlayLog = PatchStore.readOverlayLog(userId, packageName)
        val applyLog = PatchStore.readApplyLog(userId, packageName)
        // Apply log already embeds the overlay log; showing both
        // duplicated everything.
        val combined = when {
            applyLog.contains("dex overlay") -> applyLog
            overlayLog.isNotEmpty() && applyLog.isNotEmpty() ->
                overlayLog + "\n\n" + applyLog
            else -> overlayLog + applyLog
        }
        // Cap what the TextView must lay out on the main thread; the
        // tail is the part that matters after a launch.
        val log = if (combined.length > MAX_LOG_CHARS) {
            "…(earlier log truncated)…\n" +
                combined.substring(combined.length - MAX_LOG_CHARS)
        } else {
            combined
        }
        val customUniversals = try {
            EngineScript.load().customUniversals.map { it.definition() }
        } catch (t: Throwable) {
            emptyList()
        }
        val library = try {
            PatchStore.libraryForApp(packageName)
        } catch (t: Throwable) {
            logUiFailure("library", t); emptyList()
        }
        return RefreshData(
            rootEnabled, universalEnabled, patches, log,
            PatchEngineUpdater.describe(this),
            PatchEngineUpdater.autoUpdateEnabled(this),
            customUniversals, library
        )
    }

    /**
     * Engine preview marker for a missing file the user can add:
     * "➕ Add missing file: <display>\t<kind>\t<packPath>\t<target>".
     */
    private fun parseAddFileOption(line: String): AddFileOption? {
        if (!line.startsWith(ADD_FILE_PREFIX)) return null
        val parts = line.split("\t")
        if (parts.size < 3) return null
        val display = parts[0].removePrefix(ADD_FILE_PREFIX).trim()
        val kind = parts[1].trim()
        val packPath = parts[2].trim()
        val target = if (parts.size > 3) parts[3].trim() else ""
        if (packPath.isEmpty() ||
            (kind != "source" && kind != "target")
        ) {
            return null
        }
        return AddFileOption(display, kind, packPath, target)
    }

    /** Runs on Dispatchers.IO: engine parses + needs-checks. */
    private fun previewLines(info: PatchStore.PatchInfo): List<String> {
        return try {
            PatchEngineUpdater.engine(this).previewLines(info.dir)
        } catch (t: Throwable) {
            listOf("✗ ${t.message}")
        }
    }

    private fun renderLoadError(t: Throwable) {
        container.removeAllViews()
        container.addView(LainUi.topBar(this, "Patch", { finish() },
            "↻" to { refresh() }))
        container.addView(textView(
            getString(R.string.patch_explanation), 14f, bottomPad = 12
        ))
        container.addView(textView(
            "Could not load patches: ${t.message ?: t.javaClass.simpleName}",
            14f, bottomPad = 12
        ))
        container.addView(Button(this).apply {
            text = "Retry"
            setOnClickListener { refresh() }
        })
    }

    /** Main thread only; builds views from the loaded snapshot. */
    private fun render(data: RefreshData) {
        val scrollY = scrollView.scrollY
        container.removeAllViews()
        container.addView(LainUi.topBar(this, "Patch", { finish() },
            "↻" to { refresh() }))
        container.addView(LainUi.headerCard(this, "Patch — $appName",
            getString(R.string.patch_explanation)))
        container.addView(Button(this).apply {
            text = if (overlayBuilding) {
                "▶ Launch $appName (after overlay build)"
            } else {
                "▶ Launch $appName"
            }
            setOnClickListener { launchApp(this) }
        })

        val enabledFiles = data.patches.count { it.info.enabled }
        container.addView(textView(
            "${data.universalEnabled.size} universal patch(es) on · " +
                "${data.patches.size} patch file(s), $enabledFiles enabled",
            13f, bottomPad = 4, bold = true
        ))
        container.addView(textView(
            getString(
                if (data.rootEnabled) R.string.patch_virtual_root_on
                else R.string.patch_virtual_root_off
            ), 14f, bottomPad = 4
        ))

        // Patch engine: hot-updatable dex + in-app editor.
        addCollapsibleSection("engine", "Patch Engine", false) { body ->
        body.addView(textView(data.engineInfo, 14f, bottomPad = 4))
        body.addView(CheckBox(this).apply {
            text = "Auto-update engine (daily check)"
            isChecked = data.engineAutoUpdate
            setOnCheckedChangeListener { _, checked ->
                PatchEngineUpdater.setAutoUpdateEnabled(
                    this@PatchManagerActivity, checked
                )
            }
        })
        body.addView(Button(this).apply {
            text = "Check for engine update"
            setOnClickListener {
                isEnabled = false
                text = "Checking…"
                lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) {
                        PatchEngineUpdater.checkForUpdate(
                            this@PatchManagerActivity
                        )
                    }
                    Toast.makeText(
                        this@PatchManagerActivity, result.message,
                        Toast.LENGTH_LONG
                    ).show()
                    if (!isFinishing && !isDestroyed) refresh()
                }
            }
        })
        body.addView(Button(this).apply {
            text = "Engine Editor (full engine control + patch files)"
            setOnClickListener {
                EngineEditorActivity.start(
                    this@PatchManagerActivity, userId, packageName,
                    appName
                )
            }
        })

        // Universal Patch tool: built-in patches, one tap each,
        // plus universals the user defined in the engine script.
        }

        addCollapsibleSection(
            "universal",
            "Universal Patches (${data.universalEnabled.size} on)",
            false
        ) { body ->
        for (definition in UniversalPatch.CATALOG) {
            body.addView(
                universalRow(definition, definition.id in data.universalEnabled)
            )
        }
        for (definition in data.customUniversals) {
            body.addView(
                universalRow(definition, definition.id in data.universalEnabled)
            )
        }
        body.addView(textView(
            "Add patch file accepts APK Editor .zip / patch.txt " +
                "and Morphe .mpp / ReVanced .rvp bundles " +
                "(declarative parts translated, compiled patches " +
                "reported unsupported). Define your own universal " +
                "patches in Engine Editor.",
            13f, bottomPad = 4
        ))

        }

        addCollapsibleSection("patch_files", "Patch Files", true) { body ->
        body.addView(textView(
            "Downloads and imports are saved in the central " +
                "Patches Manager library and reused for other apps " +
                "without downloading again.",
            13f, bottomPad = 4
        ))
        body.addView(Button(this).apply {
            text = "◎ Open Patches Manager"
            setOnClickListener {
                PatchesManagerActivity.start(this@PatchManagerActivity)
            }
        })
        body.addView(Button(this).apply {
            text = getString(R.string.patch_add)
            setOnClickListener {
                importPatch.launch(arrayOf("application/zip", "text/plain", "*/*"))
            }
        })

        // Patch Bundle Registry: browse Morphe/ReVanced bundles
        // recorded as compatible with this app, download + import.
        }

        addCollapsibleSection("discovery", "Discovery", false) { body ->
        body.addView(Button(this).apply {
            text = "Discovery — browse bundles & apps"
            setOnClickListener {
                DiscoveryActivity.start(
                    this@PatchManagerActivity, userId, packageName
                )
            }
        })
        }

        addCollapsibleSection(
            "registry", "Patch Bundle Registry", false,
            forceExpanded = registryBusy
        ) { body ->
        body.addView(textView(
            "Community Morphe / ReVanced bundles for $packageName " +
                "from the Patch Bundle Registry " +
                "(${PatchRegistry.REGISTRY_URL}). Bundles download " +
                "from their publishers and import like Add patch " +
                "file; compiled patches are reported unsupported.",
            13f, bottomPad = 4
        ))
        val registrySearch = EditText(this).apply {
            hint = "Search registry (optional)"
            setText(registryQuery)
            setSingleLine(true)
        }
        body.addView(registrySearch)
        body.addView(Button(this).apply {
            text = if (registryBusy) "Loading registry…" else
                "Browse registry bundles for this app"
            isEnabled = !registryBusy
            setOnClickListener {
                registryQuery = registrySearch.text.toString()
                registryBusy = true
                registryStatus = "Loading registry…"
                refresh()
                lifecycleScope.launch {
                    try {
                        val bundles = withContext(Dispatchers.IO) {
                            PatchRegistry.fetchBundles(
                                packageName, registryQuery
                            )
                        }
                        registryBundles = bundles
                        registryStatus = if (bundles.isEmpty()) {
                            "No Morphe/ReVanced bundles in the " +
                                "registry for $packageName."
                        } else {
                            "${bundles.size} bundle(s) for " +
                                "$packageName (newest per source):"
                        }
                    } catch (t: CancellationException) {
                        throw t
                    } catch (t: Throwable) {
                        registryStatus =
                            "Registry failed: ${t.message ?: ""}"
                    } finally {
                        registryBusy = false
                    }
                    if (!isFinishing && !isDestroyed) refresh()
                }
            }
        })
        if (registryStatus.isNotEmpty()) {
            body.addView(textView(registryStatus, 13f, bottomPad = 4))
        }
        for (bundle in registryBundles) {
            body.addView(textView(
                bundle.title(), 15f, topPad = 10, bold = true
            ))
            body.addView(textView(
                bundle.subtitle(), 12f, bottomPad = 2, startPad = 8
            ))
            val downloadKey = bundle.downloadUrl.ifEmpty { bundle.title() }
            if (registryDownloadKey == downloadKey) {
                body.addView(textView(
                    "Downloading ${bundle.fileName()}…",
                    14f, topPad = 8, bold = true
                ))
                body.addView(ProgressBar(
                    this, null,
                    android.R.attr.progressBarStyleHorizontal
                ).apply {
                    max = 100
                    isIndeterminate = registryDownloadTotal <= 0
                    if (registryDownloadTotal > 0) {
                        progress = (registryDownloadDone * 100 /
                            registryDownloadTotal).toInt()
                            .coerceIn(0, 100)
                    }
                    registryProgressBar = this
                })
                body.addView(textView("", 13f, bottomPad = 4).apply {
                    registryProgressText = this
                    text = if (registryDownloadTotal > 0) {
                        val pct = (registryDownloadDone * 100 /
                            registryDownloadTotal).toInt()
                            .coerceIn(0, 100)
                        "$pct% · " + String.format(
                            Locale.US, "%.1f",
                            registryDownloadDone / 1048576.0
                        ) + " / " + String.format(
                            Locale.US, "%.1f",
                            registryDownloadTotal / 1048576.0
                        ) + " MB"
                    } else String.format(
                        Locale.US, "%.1f",
                        registryDownloadDone / 1048576.0
                    ) + " MB downloaded…"
                })
                body.addView(Button(this).apply {
                    text = "Cancel download"
                    setOnClickListener {
                        registryCancelDownload.set(true)
                        isEnabled = false
                        text = "Cancelling…"
                    }
                })
                continue
            }
            body.addView(Button(this).apply {
                text = "Download + import ${bundle.fileName()}"
                isEnabled = !registryBusy
                setOnClickListener {
                    registryBusy = true
                    registryDownloadKey = downloadKey
                    registryDownloadDone = 0
                    registryDownloadTotal = -1
                    registryCancelDownload.set(false)
                    refresh()
                    lifecycleScope.launch {
                        try {
                            val info = withContext(Dispatchers.IO) {
                                val imported = PatchRegistry
                                    .downloadAndImport(
                                        bundle, userId, packageName,
                                        { done, total ->
                                            onRegistryProgress(done, total)
                                        },
                                        registryCancelDownload
                                    )
                                if (!VirtualRootManager.isEnabledSafe(
                                        userId, packageName
                                    )
                                ) {
                                    VirtualRootManager.setEnabled(
                                        userId, packageName, true
                                    )
                                }
                                imported
                            }
                            if (!isFinishing && !isDestroyed) {
                                Toast.makeText(
                                    this@PatchManagerActivity,
                                    getString(
                                        R.string.patch_imported,
                                        info.name, info.ruleCount
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        } catch (t: CancellationException) {
                            throw t
                        } catch (t: Throwable) {
                            if (!isFinishing && !isDestroyed) {
                                Toast.makeText(
                                    this@PatchManagerActivity,
                                    getString(
                                        R.string.patch_import_failed,
                                        t.message ?: ""
                                    ),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                        registryBusy = false
                        registryDownloadKey = ""
                        registryProgressBar = null
                        registryProgressText = null
                        if (!isFinishing && !isDestroyed) refresh()
                    }
                }
            })
        }

        }


        addCollapsibleSection(
            "library",
            "Available in Library (${data.library.size})",
            data.library.isNotEmpty()
        ) { body ->
            body.addView(textView(
                "Already downloaded patches for this app " +
                    "(+ universal). Add without redownloading.",
                13f, bottomPad = 4
            ))
            if (data.library.isEmpty()) {
                body.addView(textView(
                    "Nothing in the library for this app yet. " +
                        "Download from Discovery or import a patch — " +
                        "it will appear here for reuse.",
                    14f, topPad = 8
                ))
            }
            val installedLibraryIds = data.patches
                .map { it.info.libraryId }.toSet()
            val installedNames = data.patches
                .map { it.info.name }.toSet()
            for (lib in data.library) {
                val added = lib.id in installedLibraryIds ||
                    lib.name in installedNames
                body.addView(textView(
                    lib.name, 15f, topPad = 10, bold = true
                ))
                body.addView(textView(
                    (if (lib.bundleFile.isNotEmpty()) "Morphe bundle"
                    else if (lib.compatiblePackages.isEmpty()) "Universal"
                    else "Patch file") +
                        " · ${lib.declaredPatches.size} compiled patch(es)" +
                        if (lib.compatiblePackages.isEmpty())
                            " · for every app"
                        else " · for ${lib.compatiblePackages.size} app(s)",
                    12f, bottomPad = 2, startPad = 8
                ))
                body.addView(Button(this).apply {
                    text = if (added) "✓ Added to this app"
                        else "➕ Add to this app (no download)"
                    isEnabled = !added
                    setOnClickListener {
                        isEnabled = false
                        text = "Adding…"
                        lifecycleScope.launch {
                            try {
                                val info = withContext(Dispatchers.IO) {
                                    val addedInfo = PatchStore
                                        .addLibraryToApp(
                                            lib.id, userId, packageName
                                        )
                                    if (!VirtualRootManager
                                            .isEnabledSafe(
                                                userId, packageName
                                            )
                                    ) {
                                        VirtualRootManager.setEnabled(
                                            userId, packageName, true
                                        )
                                    }
                                    addedInfo
                                }
                                Toast.makeText(
                                    this@PatchManagerActivity,
                                    "✓ Added ${info.name} from library",
                                    Toast.LENGTH_LONG
                                ).show()
                                setSectionExpanded("installed", true)
                            } catch (t: CancellationException) {
                                throw t
                            } catch (t: Throwable) {
                                Toast.makeText(
                                    this@PatchManagerActivity,
                                    "Add failed: ${t.message ?: ""}",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                            if (!isFinishing && !isDestroyed) refresh()
                        }
                    }
                })
            }
        }

        addCollapsibleSection(
            "installed",
            "Installed Patches (${data.patches.size})",
            data.patches.isNotEmpty()
        ) { body ->
            if (data.patches.isEmpty()) {
                body.addView(textView(
                    getString(R.string.patch_none), 14f, topPad = 16
                ))
            }
            for (loaded in data.patches) {
                body.addView(patchRow(loaded))
            }
        }


        val universalOverlay = data.universalEnabled.any { id ->
            UniversalPatch.byId(id)?.hasOverlayNeeds() == true ||
                data.customUniversals.any {
                    it.id == id && it.hasOverlayNeeds()
                }
        }
        if (data.patches.any { it.info.enabled } || universalOverlay) {
          addCollapsibleSection(
            "build_overlay", "Build Overlay", true,
            forceExpanded = overlayBuilding
          ) { body ->
            val status = textView(
                if (overlayBuilding) {
                    "Building overlay in background… UI stays usable. " +
                        "Wildcard smali patches disassemble the whole app " +
                        "and can take minutes."
                } else {
                    "Wildcard smali patches can take minutes on first " +
                        "build; progress appears in the log below."
                },
                13f, bottomPad = 4
            )
            buildStatusView = status
            body.addView(status)
            val percentView = textView(
                if (overlayBuilding) "0% — Starting overlay build"
                else "Overlay build progress",
                14f, bottomPad = 2, bold = true
            )
            buildPercentView = percentView
            body.addView(percentView)
            val bar = ProgressBar(
                this, null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
                progress = 0
                isIndeterminate = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(14)
                ).apply { bottomMargin = dp(8) }
            }
            buildProgressBar = bar
            body.addView(bar)
            if (overlayBuilding ||
                PatchEngineUpdater.engine(this).progress().state != "idle"
            ) {
                updateBuildProgress()
            }
            body.addView(Button(this).apply {
                text = if (overlayBuilding) {
                    "Cancel overlay build"
                } else {
                    "Build overlay now"
                }
                setOnClickListener {
                    if (overlayBuilding) {
                        // Cooperative: lands between files/steps, or
                        // after the current dex disassembly.
                        PatchEngineUpdater.engine(this@PatchManagerActivity)
                            .requestCancelBuild()
                        isEnabled = false
                        text = "Cancelling…"
                        buildStatusView?.text =
                            "Cancelling… (finishes current dex first)"
                        buildPercentView?.text =
                            "${PatchEngineUpdater.engine(this@PatchManagerActivity).progress().percent}% — cancelling…"
                        return@setOnClickListener
                    }
                    overlayBuilding = true
                    isEnabled = false
                    text = "Building overlay…"
                    buildStatusView?.text =
                        "Building overlay in background…"
                    buildProgressBar?.progress = 0
                    buildPercentView?.text =
                        "0% — Starting overlay build"
                    // Throttled progress poll: tail of overlay log
                    // only, never a full screen rebuild.
                    buildPollJob?.cancel()
                    buildPollJob = lifecycleScope.launch {
                        var tick = 0
                        while (isActive && overlayBuilding) {
                            delay(500)
                            if (!overlayBuilding) break
                            // Live bar: builder percent is monotonic
                            // 0-100 with time interpolation inside
                            // long disassembly/assembly segments.
                            updateBuildProgress()
                            if (++tick % 4 == 0) {
                                val tail = withContext(Dispatchers.IO) {
                                    PatchStore.readOverlayLog(
                                        userId, packageName
                                    ).lineSequence()
                                        .filter { it.isNotBlank() }
                                        .lastOrNull() ?: ""
                                }
                                if (overlayBuilding && tail.isNotEmpty()) {
                                    buildStatusView?.text =
                                        "Building overlay… $tail"
                                }
                            }
                        }
                    }
                    lifecycleScope.launch {
                        var buildError: String? = null
                        try {
                            withContext(Dispatchers.IO) {
                                try {
                                    val info = packageManager
                                        .getApplicationInfo(packageName, 0)
                                    PatchEngineUpdater
                                        .engine(this@PatchManagerActivity)
                                        .buildOverlay(
                                            info, packageName, userId,
                                            this@PatchManagerActivity
                                        )
                                } catch (t: Throwable) {
                                    buildError = t.javaClass.simpleName +
                                        ": " + t.message
                                    PatchStore.writeOverlayLog(
                                        userId, packageName,
                                        "Build overlay now FAILED: " +
                                            buildError
                                    )
                                }
                            }
                        } finally {
                            overlayBuilding = false
                            buildPollJob?.cancel()
                            updateBuildProgress()
                        }
                        if (!isFinishing && !isDestroyed) {
                            refresh()
                            // Offer to launch straight into the
                            // patched clone instead of making the
                            // user back out to the app list.
                            val progress = PatchEngineUpdater
                                .engine(this@PatchManagerActivity)
                                .progress()
                            val failed = buildError != null ||
                                progress.state == "failed"
                            val cancelled =
                                progress.state == "cancelled"
                            AlertDialog.Builder(
                                this@PatchManagerActivity
                            )
                                .setTitle(
                                    when {
                                        failed ->
                                            "Overlay build failed"
                                        cancelled ->
                                            "Overlay build cancelled"
                                        else ->
                                            "Overlay build finished"
                                    }
                                )
                                .setMessage(
                                    when {
                                        failed ->
                                            (buildError
                                                ?: progress.phase) +
                                                "\n\nLaunching now " +
                                                "starts $appName " +
                                                "without the new " +
                                                "overlay."
                                        cancelled ->
                                            "The build was " +
                                                "cancelled. Launching " +
                                                "now starts $appName " +
                                                "without the new " +
                                                "overlay."
                                        else ->
                                            "100% — ${progress.phase}" +
                                                "\n\nLaunch $appName " +
                                                "now to test the " +
                                                "patch?"
                                    }
                                )
                                .setPositiveButton("▶ Launch app") {
                                        _, _ ->
                                    launchApp()
                                }
                                .setNegativeButton("Stay here", null)
                                .show()
                        }
                    }
                    // Re-render once so the button becomes Cancel.
                    refresh()
                }
            })
            body.addView(Button(this).apply {
                text = "▶ Launch $appName"
                isEnabled = !overlayBuilding
                setOnClickListener { launchApp(this) }
            })
        }

        }

        addCollapsibleSection("send_logs", "Send logs", false) { body ->
        body.addView(textView(
            "Collects apply/overlay/patch/crash logs + device, " +
                "build and engine info into one zip (secrets " +
                "redacted). Nothing is uploaded automatically — " +
                "you pick where it goes, e.g. share it to Muse " +
                "on WhatsApp so the failure can be seen and fixed.",
            13f, bottomPad = 6
        ))
        body.addView(Button(this).apply {
            text = "📤 Send logs (share zip)"
            setOnClickListener { shareLogs() }
        })
        body.addView(Button(this).apply {
            text = "Copy logs"
            setOnClickListener { copyLogs() }
        })
        body.addView(Button(this).apply {
            text = "Export logs zip"
            setOnClickListener { exportLogsZip() }
        })
        body.addView(Button(this).apply {
            text = "GitHub issue draft with logs"
            setOnClickListener { githubIssueDraft() }
        })
        body.addView(Button(this).apply {
            text = "Upload logs to my endpoint…"
            setOnClickListener { uploadLogsDialog() }
        })

        }

        addCollapsibleSection(
            "last_log", getString(R.string.patch_last_apply_log), false
        ) { body ->
        body.addView(textView(
            if (data.log.isEmpty()) {
                getString(R.string.patch_no_log_yet)
            } else {
                data.log
            },
            12f, monospace = data.log.isNotEmpty()
        ).apply {
            if (data.log.isNotEmpty()) {
                setBackgroundColor(LOG_BACKGROUND)
                val pad = dp(8)
                setPadding(pad, pad, pad, pad)
            }
        })
        }

        LainUi.styleTree(this, container)
        // Toggling a patch rebuilds the screen; keep the reader where
        // they were instead of jumping back to the top.
        if (scrollY > 0) {
            container.post { scrollView.scrollTo(0, scrollY) }
        }
    }

    private fun collectLogs(
        action: (LogCollector.Report) -> Unit
    ) {
        lifecycleScope.launch {
            try {
                val report = withContext(Dispatchers.IO) {
                    LogCollector.collect(
                        this@PatchManagerActivity, userId,
                        packageName, appName
                    )
                }
                if (!isFinishing && !isDestroyed) action(report)
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                logUiFailure("collect logs", t)
                Toast.makeText(this@PatchManagerActivity,
                    "Collect logs failed: ${t.message ?: ""}",
                    Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun shareLogs() = collectLogs { report ->
        val uri = FileProvider.getUriForFile(
            this, "${applicationContext.packageName}.fileprovider", report.zipFile
        )
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, report.summary)
            putExtra(Intent.EXTRA_TEXT, report.summary)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(intent, "Send logs"))
    }

    private fun copyLogs() = collectLogs { report ->
        val clipboard = getSystemService(
            ClipboardManager::class.java
        )
        clipboard?.setPrimaryClip(
            ClipData.newPlainText("LainBox logs", report.text)
        )
        Toast.makeText(this, "Logs copied (${report.text.length} chars)",
            Toast.LENGTH_LONG).show()
    }

    private fun exportLogsZip() = collectLogs { report ->
        pendingLogZip = report.zipFile
        exportLogs.launch(report.zipFile.name)
    }

    private fun githubIssueDraft() = collectLogs { report ->
        // Opens a prefilled draft only; the user reviews and
        // submits it themselves. Attach the exported zip there.
        startActivity(Intent(
            Intent.ACTION_VIEW,
            Uri.parse(LogCollector.githubIssueUrl(
                report.summary, report.text))
        ))
    }

    private fun uploadLogsDialog() {
        val prefs = getSharedPreferences("lainpatch_logs", MODE_PRIVATE)
        val input = EditText(this).apply {
            hint = "https://your-server.example/logs"
            setText(prefs.getString("endpoint", ""))
            setSingleLine(true)
        }
        AlertDialog.Builder(this)
            .setTitle("Upload logs?")
            .setMessage(
                "This uploads the log zip (secrets redacted) to " +
                    "the endpoint below, once, only because you " +
                    "tap Upload. No automatic upload ever happens."
            )
            .setView(input)
            .setPositiveButton("Upload") { _, _ ->
                val endpoint = input.text.toString().trim()
                prefs.edit().putString("endpoint", endpoint).apply()
                collectLogs { report ->
                    lifecycleScope.launch {
                        try {
                            val result = withContext(Dispatchers.IO) {
                                LogCollector.upload(
                                    report.zipFile, endpoint)
                            }
                            Toast.makeText(
                                this@PatchManagerActivity, result,
                                Toast.LENGTH_LONG).show()
                        } catch (t: CancellationException) {
                            throw t
                        } catch (t: Throwable) {
                            Toast.makeText(
                                this@PatchManagerActivity,
                                "Upload failed: ${t.message ?: ""}",
                                Toast.LENGTH_LONG).show()
                        }
                    }
                }
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun sectionPrefKey(key: String): String =
        "patch_section_${userId}_${packageName}_$key"

    private fun setSectionExpanded(key: String, expanded: Boolean) {
        sectionExpanded[key] = expanded
        try {
            getSharedPreferences("lainpatch_ui", MODE_PRIVATE).edit()
                .putBoolean(sectionPrefKey(key), expanded).apply()
        } catch (ignored: Throwable) {
        }
    }

    /**
     * Collapsible section: tap the header card to slide the body
     * open/closed (height + fade, arrow rotates). State is
     * remembered per app in prefs and across refresh() rebuilds.
     * [forceExpanded] wins over the remembered state (e.g. while
     * an overlay build / registry load is running).
     */
    private fun addCollapsibleSection(
        key: String,
        title: String,
        defaultExpanded: Boolean,
        forceExpanded: Boolean = false,
        build: (LinearLayout) -> Unit
    ) {
        var expanded = if (forceExpanded) {
            true
        } else {
            sectionExpanded[key] ?: try {
                getSharedPreferences("lainpatch_ui", MODE_PRIVATE)
                    .getBoolean(sectionPrefKey(key), defaultExpanded)
            } catch (ignored: Throwable) {
                defaultExpanded
            }
        }
        sectionExpanded[key] = expanded

        val arrow = textView("▸", 20f, bold = true).apply {
            setTextIsSelectable(false)
            setTextColor(LainUi.MUTED)
            gravity = Gravity.CENTER
            rotation = if (expanded) 90f else 0f
            layoutParams = LinearLayout.LayoutParams(
                dp(36), ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val header = LainUi.card(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(14), dp(12), dp(14))
            isClickable = true
            isFocusable = true
            contentDescription =
                "$title, tap to ${if (expanded) "hide" else "show"}"
        }
        header.addView(textView(title, 18f, bold = true).apply {
            setTextIsSelectable(false)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        header.addView(arrow)

        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = if (expanded) View.VISIBLE else View.GONE
        }
        build(body)

        header.setOnClickListener {
            expanded = !expanded
            setSectionExpanded(key, expanded)
            header.contentDescription =
                "$title, tap to ${if (expanded) "hide" else "show"}"
            arrow.animate().rotation(if (expanded) 90f else 0f)
                .setDuration(220).start()
            animateSectionBody(body, expanded)
        }
        container.addView(header)
        container.addView(body)
    }

    /** Smooth slide: animate body height (and fade) open/closed. */
    private fun animateSectionBody(body: LinearLayout, expand: Boolean) {
        body.animate().cancel()
        if (expand) {
            body.visibility = View.VISIBLE
            val width = container.width -
                container.paddingLeft - container.paddingRight
            if (width <= 0) {
                body.alpha = 1f
                return
            }
            body.measure(
                View.MeasureSpec.makeMeasureSpec(
                    width, View.MeasureSpec.AT_MOST
                ),
                View.MeasureSpec.makeMeasureSpec(
                    0, View.MeasureSpec.UNSPECIFIED
                )
            )
            val target = body.measuredHeight
            if (target <= 0) {
                body.alpha = 1f
                return
            }
            body.layoutParams.height = 0
            body.alpha = 0f
            body.requestLayout()
            ValueAnimator.ofInt(0, target).apply {
                duration = 260
                interpolator = DecelerateInterpolator()
                addUpdateListener { animator ->
                    val value = animator.animatedValue as Int
                    body.layoutParams.height = value
                    body.alpha = value.toFloat() / target
                    body.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        body.layoutParams.height =
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        body.alpha = 1f
                        body.requestLayout()
                    }
                })
                start()
            }
        } else {
            val startHeight = body.height
            if (startHeight <= 0) {
                body.visibility = View.GONE
                return
            }
            ValueAnimator.ofInt(startHeight, 0).apply {
                duration = 220
                interpolator = DecelerateInterpolator()
                addUpdateListener { animator ->
                    val value = animator.animatedValue as Int
                    body.layoutParams.height = value
                    body.alpha = value.toFloat() / startHeight
                    body.requestLayout()
                }
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        body.visibility = View.GONE
                        body.layoutParams.height =
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        body.alpha = 1f
                        body.requestLayout()
                    }
                })
                start()
            }
        }
    }

    private fun universalRow(
        definition: UniversalPatch.Definition,
        enabled: Boolean
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = LainUi.round(this@PatchManagerActivity, LainUi.CARD, 20)
            setPadding(dp(16), dp(12), dp(16), dp(12))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        }
        row.addView(CheckBox(this).apply {
            text = definition.title
            textSize = 16f
            isChecked = enabled
            setOnCheckedChangeListener { button, checked ->
                // One write at a time per toggle; refresh() rebuilds
                // the row with the persisted state either way.
                button.isEnabled = false
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            PatchStore.setUniversalEnabled(
                                userId, packageName, definition.id, checked
                            )
                            if (checked && !VirtualRootManager
                                    .isEnabledSafe(userId, packageName)
                            ) {
                                VirtualRootManager.setEnabled(
                                    userId, packageName, true
                                )
                            }
                        }
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this@PatchManagerActivity,
                                R.string.patch_restart_hint,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        refresh()
                    } catch (t: CancellationException) {
                        throw t
                    } catch (t: Throwable) {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this@PatchManagerActivity,
                                t.message ?: "Failed",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        refresh()
                    }
                }
            }
        })
        row.addView(textView(
            definition.description, 13f, bottomPad = 4, startPad = 36
        ))
        val needs = definition.needsSummary()
        if (needs.isNotEmpty()) {
            row.addView(textView(
                needs, 12f, bottomPad = 4, startPad = 36
            ))
        }
        return row
    }

    private fun patchRow(loaded: LoadedPatch): LinearLayout {
        val info = loaded.info
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = LainUi.round(this@PatchManagerActivity, LainUi.CARD, 20)
            setPadding(dp(16), dp(14), dp(16), dp(14))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        val subtitle = buildString {
            if (info.author.isNotEmpty()) append("by ").append(info.author).append(" · ")
            append(getString(R.string.patch_rule_count, info.ruleCount))
            if (info.unsupportedCount > 0) {
                append(" · ").append(
                    getString(R.string.patch_unsupported_count, info.unsupportedCount)
                )
            }
            if (info.errorCount > 0) {
                append(" · ").append(
                    getString(R.string.patch_error_count, info.errorCount)
                )
            }
        }
        row.addView(textView(info.name, 16f, bold = true))
        row.addView(textView(subtitle, 13f, bottomPad = 4))
        if (info.description.isNotEmpty()) {
            row.addView(textView(info.description, 13f, bottomPad = 4))
        }
        // Preview what will / will not apply, without launching the
        // app. Lines were parsed off the main thread in refresh().
        for (line in loaded.previewLines) {
            row.addView(textView(line, 12f, bottomPad = 2, startPad = 8))
        }
        // Missing source/target files: let the user pick the file
        // instead of the step silently skipping. Source files are
        // stored under the exact name the patch references
        // (frSplash.png); target files get an ADD_FILES step.
        for (option in loaded.addFileOptions) {
            row.addView(textView(
                if (option.kind == "source") {
                    "✗ Missing from patch pack: ${option.packPath}"
                } else {
                    "✗ Target not found in guest: ${option.target}"
                },
                13f, bottomPad = 2, startPad = 8, bold = true
            ))
            row.addView(Button(this).apply {
                text = "➕ Add file: ${option.display}"
                setOnClickListener {
                    pendingAddFile = info.dir to option
                    addMissingFile.launch(arrayOf("*/*"))
                }
            })
            row.addView(textView(
                if (option.kind == "source") {
                    "Pick the file and it will be stored as " +
                        "${option.packPath} in this patch, then " +
                        "the step can apply."
                } else {
                    "Pick the file and it will be added to this " +
                        "patch as ${option.target}."
                },
                12f, bottomPad = 6, startPad = 8
            ))
        }

        // Morphe/ReVanced bundle: compiled-patch selection.
        // Empty selection = bundle defaults (runner decides).
        // Multi-app bundles show only this guest's patches.
        val morpheVisible = loaded.visibleMorphePatches
            ?: info.declaredPatches
        if (info.bundleFile.isNotEmpty() &&
            info.declaredPatches.isNotEmpty()
        ) {
            row.addView(textView(
                "Compiled patches for $appName " +
                    "(${morpheVisible.size} of " +
                    "${info.declaredPatches.size}" +
                    (if (loaded.hiddenMorpheCount > 0) {
                        "; ${loaded.hiddenMorpheCount} for " +
                            "other apps hidden"
                    } else {
                        ""
                    }) +
                    "; none checked = bundle defaults):",
                13f, bottomPad = 2, startPad = 8, bold = true
            ))
            if (morpheVisible.isEmpty()) {
                row.addView(textView(
                    "No patches in this bundle are for " +
                        "$packageName.",
                    12f, bottomPad = 6, startPad = 8
                ))
            }
            row.addView(textView(
                "For the in-app settings page (e.g. Metra " +
                    "settings inside TikTok), the bundle's " +
                    "\"Settings\" patch must run: leave none " +
                    "checked for defaults, or check Settings " +
                    "too. Then Build overlay now and relaunch " +
                    "the clone; the log's \"settings hook\" " +
                    "line proves it landed.",
                12f, bottomPad = 6, startPad = 8
            ))
            val selected = info.selectedPatches.toMutableSet()
            for (patchName in morpheVisible) {
                row.addView(CheckBox(this).apply {
                    text = if (patchName.equals(
                            "Settings", ignoreCase = true
                        )
                    ) {
                        "$patchName (adds in-app settings page)"
                    } else {
                        patchName
                    }
                    isChecked = patchName in selected
                    setOnCheckedChangeListener { _, checked ->
                        if (checked) selected.add(patchName)
                        else selected.remove(patchName)
                        val snapshot = selected.toList()
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                PatchStore.setSelectedPatches(
                                    info.dir, snapshot
                                )
                            }
                            Toast.makeText(
                                this@PatchManagerActivity,
                                "Selection saved — Build overlay now",
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                })
            }
        }

        if (info.needsReimport) {
            row.addView(Button(this).apply {
                text = "↻ Re-import patch file"
                setOnClickListener {
                    importPatch.launch(
                        arrayOf("application/zip", "text/plain", "*/*")
                    )
                }
            })
            row.addView(textView(
                "patch.txt was corrupted and quarantined. " +
                    "Pick the original patch/bundle file to " +
                    "restore this patch; other patches still apply.",
                12f, bottomPad = 6, startPad = 8
            ))
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(CheckBox(this).apply {
            text = getString(R.string.patch_enabled)
            isChecked = info.enabled
            setOnCheckedChangeListener { button, checked ->
                button.isEnabled = false
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            PatchStore.setEnabled(userId, packageName, info.id, checked)
                            if (checked && !VirtualRootManager
                                    .isEnabledSafe(userId, packageName)
                            ) {
                                VirtualRootManager.setEnabled(
                                    userId, packageName, true
                                )
                            }
                        }
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this@PatchManagerActivity,
                                R.string.patch_restart_hint,
                                Toast.LENGTH_SHORT
                            ).show()
                        }
                        // Refresh so the summary / overlay button match.
                        refresh()
                    } catch (t: CancellationException) {
                        throw t
                    } catch (t: Throwable) {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(
                                this@PatchManagerActivity,
                                t.message ?: "Failed",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        refresh()
                    }
                }
            }
        })
        actions.addView(Button(this).apply {
            text = getString(R.string.patch_delete)
            setOnClickListener {
                AlertDialog.Builder(this@PatchManagerActivity)
                    .setTitle(info.name)
                    .setMessage(R.string.patch_delete_confirm)
                    .setPositiveButton(R.string.patch_delete) { _, _ ->
                        lifecycleScope.launch {
                            withContext(Dispatchers.IO) {
                                PatchStore.delete(userId, packageName, info.id)
                            }
                            refresh()
                        }
                    }
                    .setNegativeButton(android.R.string.cancel, null)
                    .show()
            }
        })
        row.addView(actions)
        return row
    }

    private fun textView(
        text: String,
        size: Float,
        topPad: Int = 0,
        bottomPad: Int = 0,
        startPad: Int = 0,
        bold: Boolean = false,
        monospace: Boolean = false
    ): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(if (bold || size >= 16f) LainUi.TEXT else LainUi.MUTED)
            if (bold) setTypeface(typeface, Typeface.BOLD)
            if (monospace) typeface = Typeface.MONOSPACE
            setPadding(dp(startPad), dp(topPad), 0, dp(bottomPad))
            setTextIsSelectable(true)
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) {
                return cursor.getString(index)
            }
        }
        return uri.lastPathSegment
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val EXTRA_USER_ID = "userID"
        private const val EXTRA_PACKAGE = "packageName"
        private const val EXTRA_APP_NAME = "appName"

        /** Engine preview marker prefix for Add file options. */
        private const val ADD_FILE_PREFIX = "➕ Add missing file:"

        /** Display cap for the apply/overlay log (tail kept). */
        private const val MAX_LOG_CHARS = 64 * 1024

        /** Bundle path+size+mtime -> Morphe patches+compat. */
        private val morpheNameCache =
            HashMap<String, List<MorpheBridge.PatchInfo>>()

        // Translucent neutrals that read on light and dark themes.
        private const val DIVIDER_COLOR = 0xFF3A3F47.toInt()
        private const val LOG_BACKGROUND = 0xFF15181E.toInt()

        fun start(context: Context, userId: Int, packageName: String, appName: String?) {
            context.startActivity(Intent(context, PatchManagerActivity::class.java).apply {
                putExtra(EXTRA_USER_ID, userId)
                putExtra(EXTRA_PACKAGE, packageName)
                putExtra(EXTRA_APP_NAME, appName ?: packageName)
            })
        }
    }
}
