package com.onebitmonochrome.blacksbbox.view.patch

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.core.patch.PatchRegistry
import top.niunaijun.blackbox.core.xposed.VirtualRootManager

/**
 * Discovery, matching the Patch Bundle Registry manager UI:
 * dark rounded cards, segmented Bundles/Apps pill, outlined
 * filter chips and search boxes, channel chips, bundle cards,
 * with live registry-loading and per-bundle download progress
 * (bar + percent + MB + cancel).
 */
class DiscoveryActivity : BaseActivity() {

    private var userId: Int = 0
    private var packageName: String = ""
    private lateinit var container: LinearLayout

    private var bundles: List<PatchRegistry.Bundle> = emptyList()
    private var status: String = "Loading registry…"
    private var busy: Boolean = false
    private var filtersOpen: Boolean = true

    private var appsTab: Boolean = false
    private var sourceFilter: String = ""
    private var typeFilter: String = ""
    private var versionFilter: String = ""
    private var channel: String = "Latest"
    private var packageQuery: String = ""
    private var bundleQuery: String = ""

    // Live progress state (registry load or one bundle download).
    private var progressKey: String = "" // "" none, "registry", else bundle key
    private var progressDone: Long = 0
    private var progressTotal: Long = -1
    private var progressBarRef: ProgressBar? = null
    private var progressTextRef: TextView? = null
    private var lastProgressUi: Long = 0
    private val cancelDownload = AtomicBoolean(false)
    private val importedKeys = mutableSetOf<String>()
    private val importedNames = mutableMapOf<String, String>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LainUi.apply(this)
        userId = intent.getIntExtra(EXTRA_USER_ID, 0)
        packageName = intent.getStringExtra(EXTRA_PACKAGE) ?: ""
        window.statusBarColor = BG
        window.navigationBarColor = BG
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = LainUi.screenBackground(this@DiscoveryActivity)
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        setContentView(ScrollView(this).apply {
            background = LainUi.screenBackground(this@DiscoveryActivity)
            addView(container)
        })
        render()
        load()
    }

    private fun bundleKey(b: PatchRegistry.Bundle): String =
        b.downloadUrl.ifEmpty { b.title() }

    private fun onProgress(key: String, done: Long, total: Long) {
        progressKey = key
        progressDone = done
        progressTotal = total
        val now = System.currentTimeMillis()
        if (now - lastProgressUi < 120 && total <= 0 || done < total &&
            now - lastProgressUi < 120
        ) return
        lastProgressUi = now
        runOnUiThread {
            val bar = progressBarRef ?: return@runOnUiThread
            val label = progressTextRef ?: return@runOnUiThread
            applyProgress(bar, label)
        }
    }

    private fun applyProgress(bar: ProgressBar, label: TextView) {
        if (progressTotal > 0) {
            bar.isIndeterminate = false
            bar.max = 100
            val pct = (progressDone * 100 / progressTotal)
                .toInt().coerceIn(0, 100)
            bar.progress = pct
            label.text = "$pct% · ${mb(progressDone)} / " +
                "${mb(progressTotal)} MB"
        } else {
            bar.isIndeterminate = true
            label.text = "${mb(progressDone)} MB downloaded…"
        }
    }

    private fun mb(bytes: Long): String =
        String.format(Locale.US, "%.1f", bytes / 1048576.0)

    private fun load() {
        if (busy) return
        busy = true
        cancelDownload.set(false)
        progressKey = "registry"
        progressDone = 0
        progressTotal = -1
        status = "Loading registry…"
        render()
        lifecycleScope.launch {
            try {
                val fetched = withContext(Dispatchers.IO) {
                    PatchRegistry.fetchDiscovery(
                        bundleQuery,
                        { done, total ->
                            onProgress("registry", done, total)
                        },
                        cancelDownload
                    )
                }
                bundles = fetched
                status = "${fetched.size} bundle release(s) in registry"
            } catch (t: CancellationException) {
                throw t
            } catch (t: Exception) {
                status = "Registry failed: ${t.message ?: ""}"
            } finally {
                busy = false
                progressKey = ""
            }
            if (!isFinishing && !isDestroyed) render()
        }
    }

    private fun filtered(): List<PatchRegistry.Bundle> {
        var out = bundles.filter { b ->
            (sourceFilter.isEmpty() || b.sourceName == sourceFilter) &&
                (typeFilter.isEmpty() ||
                    b.ecosystem.equals(typeFilter, true) ||
                    b.bundleType.equals(typeFilter, true) ||
                    b.fileName().endsWith(typeFilter, true)) &&
                (versionFilter.isEmpty() || b.version == versionFilter) &&
                (packageQuery.isEmpty() || b.packages.any {
                    it.contains(packageQuery, true)
                }) &&
                (bundleQuery.isEmpty() ||
                    b.title().contains(bundleQuery, true) ||
                    b.sourceDescription.contains(bundleQuery, true))
        }
        out = when (channel) {
            "Release" -> out.filter { !it.prerelease }
            "Pre-release" -> out.filter { it.prerelease }
            "Latest" -> {
                val seen = HashSet<String>()
                out.filter { seen.add(it.sourceUrl.ifEmpty { it.sourceName }) }
            }
            else -> out
        }
        return out
    }

    // ---- UI construction -------------------------------------------

    private fun render() {
        if (!::container.isInitialized) return
        // Preserve typed search text across re-renders.
        container.removeAllViews()
        progressBarRef = null
        progressTextRef = null
        container.addView(topBar())
        container.addView(headerCard())
        container.addView(filterCard())
        if (progressKey == "registry") {
            container.addView(progressBlock("Loading registry…"))
        }
        container.addView(text(status, 13f, MUTED, top = 14, bottom = 4))
        if (appsTab) renderApps() else renderBundles()
    }

    private fun topBar(): LinearLayout {
        val bar = row()
        bar.gravity = Gravity.CENTER_VERTICAL
        bar.addView(icon("←") { finish() })
        bar.addView(TextView(this).apply {
            text = "Discovery"
            textSize = 22f
            setTextColor(TEXT)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        bar.addView(icon("↻") { load() })
        bar.addView(icon("⧩") {
            filtersOpen = !filtersOpen; render()
        })
        bar.addView(icon("🔗") { openUrl(PatchRegistry.CATALOG_URL) })
        bar.addView(icon("◎") { openUrl(PatchRegistry.REGISTRY_URL) })
        return bar
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (t: Exception) {
            Toast.makeText(this, url, Toast.LENGTH_LONG).show()
        }
    }

    private fun headerCard(): LinearLayout {
        val card = card()
        val inner = row()
        inner.gravity = Gravity.CENTER_VERTICAL
        inner.addView(GlobeView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
            background = round(CARD_INNER, 28)
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        texts.addView(text("Discovery", 20f, TEXT, bold = true))
        texts.addView(text(
            "Browse patch bundles and supported apps from the " +
                "Patch Bundle Registry.", 14f, MUTED, top = 4
        ))
        inner.addView(texts)
        card.addView(inner)
        return card
    }

    private fun filterCard(): LinearLayout {
        val card = card()
        // Segmented Bundles / Apps pill + filter / collapse icons.
        val segRow = row()
        segRow.gravity = Gravity.CENTER_VERTICAL
        val pill = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            background = round(PILL_BG, 16)
            setPadding(dp(5), dp(5), dp(5), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        pill.addView(segment("Bundles", !appsTab) {
            appsTab = false; render()
        })
        pill.addView(segment("Apps", appsTab) {
            appsTab = true; render()
        })
        segRow.addView(pill)
        segRow.addView(icon("⧩") {
            sourceFilter = ""; typeFilter = ""; versionFilter = ""
            channel = "Latest"; render()
        })
        segRow.addView(icon(if (filtersOpen) "⌃" else "⌄") {
            filtersOpen = !filtersOpen; render()
        })
        card.addView(segRow)
        if (packageName.isNotEmpty()) {
            val active = packageQuery == packageName && !appsTab
            card.addView(TextView(this).apply {
                text = if (active)
                    "✓ Showing patches for $packageName — tap to show all"
                else "🔍 Patches for $packageName"
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                background = round(BLUE, 12)
                setPadding(dp(16), dp(13), dp(16), dp(13))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(14) }
                setOnClickListener {
                    if (active) {
                        packageQuery = ""
                    } else {
                        packageQuery = packageName
                        appsTab = false
                        channel = "All"
                    }
                    render()
                }
            })
        }
        if (!filtersOpen) return card

        val filters = row()
        filters.setPadding(0, dp(16), 0, 0)
        filters.addView(chip(filterLabel("Source", sourceFilter), false) {
            pick("Source", listOf("") + bundles.map { it.sourceName }
                .filter { it.isNotEmpty() }.distinct().sorted()) {
                sourceFilter = it; render()
            }
        })
        filters.addView(chip(
            filterLabel("Bundle type", typeFilter), false
        ) {
            pick("Bundle type",
                listOf("", "morphe", "revanced", ".mpp", ".rvp")) {
                typeFilter = it; render()
            }
        })
        card.addView(filters)
        val filters2 = row()
        filters2.setPadding(0, dp(10), 0, 0)
        filters2.addView(chip(
            filterLabel("Bundle version", versionFilter), false
        ) {
            pick("Bundle version", listOf("") + bundles.map { it.version }
                .filter { it.isNotEmpty() }.distinct()) {
                versionFilter = it; render()
            }
        })
        card.addView(filters2)

        card.addView(searchBox("Search packages", packageQuery) {
            packageQuery = it; render()
        })
        card.addView(searchBox("Search bundles", bundleQuery) {
            bundleQuery = it; load()
        })

        val channels = row()
        channels.setPadding(0, dp(16), 0, 0)
        for (name in listOf("All", "Latest", "Release")) {
            channels.addView(channelChip(name))
        }
        card.addView(channels)
        val channels2 = row()
        channels2.setPadding(0, dp(10), 0, 0)
        channels2.addView(channelChip("Pre-release"))
        card.addView(channels2)
        return card
    }

    private fun segment(
        label: String, selected: Boolean, onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        textSize = 16f
        gravity = Gravity.CENTER
        setTextColor(if (selected) Color.WHITE else MUTED)
        background = round(if (selected) PILL_SEL else PILL_BG, 999)
        setPadding(dp(8), dp(13), dp(8), dp(13))
        layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        )
        setOnClickListener { onClick() }
    }

    private fun channelChip(name: String): TextView =
        chip(if (channel == name) "✓ $name" else name,
            channel == name) { channel = name; render() }

    private fun chip(
        label: String, selected: Boolean, onClick: () -> Unit
    ): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        setTextColor(if (selected) Color.WHITE else MUTED)
        background = round(if (selected) BLUE else PILL_BG, 999)
        setPadding(dp(18), dp(11), dp(18), dp(11))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { marginEnd = dp(10) }
        setOnClickListener { onClick() }
    }

    private fun searchBox(
        hintText: String, value: String, onSearch: (String) -> Unit
    ): LinearLayout {
        val box = row()
        box.gravity = Gravity.CENTER_VERTICAL
        box.background = round(PILL_BG, 999)
        box.setPadding(dp(16), dp(4), dp(12), dp(4))
        box.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(62)
        ).apply { topMargin = dp(16) }
        box.addView(TextView(this).apply {
            text = "⌕"
            textSize = 22f
            setTextColor(MUTED)
            setPadding(0, 0, dp(12), 0)
        })
        val input = EditText(this).apply {
            hint = hintText
            setText(value)
            setSingleLine(true)
            setTextColor(TEXT)
            setHintTextColor(MUTED)
            textSize = 16f
            background = null
            inputType = InputType.TYPE_CLASS_TEXT
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            setOnEditorActionListener { _, action, _ ->
                if (action == EditorInfo.IME_ACTION_SEARCH) {
                    onSearch(text.toString().trim()); true
                } else false
            }
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus) {
                    val typed = text.toString().trim()
                    if (hintText.contains("packages")) {
                        packageQuery = typed
                    } else {
                        bundleQuery = typed
                    }
                }
            }
        }
        box.addView(input)
        return box
    }

    private fun progressBlock(title: String): LinearLayout {
        val block = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, 0)
        }
        block.addView(
            com.onebitmonochrome.blacksbbox.view.ui.MorphingLoaderView(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
                    .apply { gravity = Gravity.CENTER_HORIZONTAL }
            })
        block.addView(text(title, 14f, TEXT, bold = true, bottom = 6))
        val bar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(8)
            )
        }
        val label = text("", 13f, MUTED, top = 6)
        progressBarRef = bar
        progressTextRef = label
        applyProgress(bar, label)
        block.addView(bar)
        val bottom = row()
        bottom.gravity = Gravity.CENTER_VERTICAL
        label.layoutParams = LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
        )
        bottom.addView(label)
        bottom.addView(chip("Cancel", false) {
            cancelDownload.set(true)
            status = "Cancelling…"
        })
        block.addView(bottom)
        return block
    }

    private fun renderApps() {
        val apps = filtered().flatMap { it.packages }
            .groupingBy { it }.eachCount().entries
            .sortedByDescending { it.value }
        if (apps.isEmpty() && !busy) {
            container.addView(text("No supported apps match.", 14f, MUTED))
        }
        for ((pkg, count) in apps) {
            val card = card()
            card.addView(text(pkg, 16f, TEXT, bold = true))
            card.addView(text(
                "$count bundle release(s)", 13f, MUTED, top = 4
            ))
            card.setOnClickListener {
                packageQuery = pkg
                appsTab = false
                render()
            }
            container.addView(card)
        }
    }

    private fun renderBundles() {
        val results = filtered()
        container.addView(text(
            "${results.size} bundle(s) shown", 13f, MUTED,
            bottom = 4, bold = true
        ))
        if (results.isEmpty() && !busy) {
            container.addView(text(
                "No bundles match. Clear Search packages to browse all.",
                14f, MUTED
            ))
        }
        for (bundle in results) {
            val card = card()
            val head = row()
            head.gravity = Gravity.CENTER_VERTICAL
            head.addView(TextView(this).apply {
                text = bundle.sourceName.firstOrNull()
                    ?.uppercase() ?: "B"
                textSize = 18f
                gravity = Gravity.CENTER
                setTextColor(TEXT)
                background = round(CARD_INNER, 26)
                layoutParams = LinearLayout.LayoutParams(dp(52), dp(52))
            })
            val titles = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), 0, 0, 0)
            }
            titles.addView(text(bundle.title(), 17f, TEXT, bold = true))
            titles.addView(text(
                bundle.subtitle(), 12f, MUTED, top = 4
            ))
            head.addView(titles)
            card.addView(head)
            val downloading = progressKey == bundleKey(bundle)
            if (downloading) {
                card.addView(progressBlock(
                    "Downloading ${bundle.fileName()}…"
                ))
            } else {
                val alreadyAdded = bundleKey(bundle) in importedKeys
                val button = TextView(this).apply {
                    text = if (alreadyAdded)
                        if (packageName.isEmpty())
                            "✓ Added to library"
                        else "✓ Added to patch list"
                    else if (packageName.isEmpty())
                        "Download to library"
                    else "Download + import"
                    textSize = 15f
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    background = round(BLUE, 12)
                    setPadding(dp(16), dp(13), dp(16), dp(13))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(14) }
                    isEnabled = !busy && !alreadyAdded
                    alpha = if (busy || alreadyAdded) 0.6f else 1f
                    setOnClickListener { confirmImport(bundle) }
                }
                card.addView(button)
            }
            container.addView(card)
        }
    }

    private fun confirmImport(bundle: PatchRegistry.Bundle) {
        val compatible = packageName.isEmpty() ||
            bundle.packages.isEmpty() ||
            bundle.packages.contains(packageName)
        if (compatible) {
            importBundle(bundle)
            return
        }
        AlertDialog.Builder(this)
            .setTitle(bundle.title())
            .setMessage(
                "Registry lists this bundle for " +
                    bundle.packages.joinToString(", ") +
                    ", not $packageName. Import anyway?"
            )
            .setPositiveButton("Import anyway") { _, _ ->
                importBundle(bundle)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun importBundle(bundle: PatchRegistry.Bundle) {
        busy = true
        cancelDownload.set(false)
        progressKey = bundleKey(bundle)
        progressDone = 0
        progressTotal = -1
        status = "Downloading ${bundle.fileName()}…"
        render()
        lifecycleScope.launch {
            try {
                val info = withContext(Dispatchers.IO) {
                    val imported = if (packageName.isEmpty()) {
                        // From Patches Manager: library only, reused
                        // for any app later without redownloading.
                        PatchRegistry.downloadToLibrary(
                            bundle,
                            { done, total ->
                                onProgress(bundleKey(bundle), done, total)
                            },
                            cancelDownload
                        )
                    } else {
                        val info = PatchRegistry.downloadAndImport(
                            bundle, userId, packageName,
                            { done, total ->
                                onProgress(bundleKey(bundle), done, total)
                            },
                            cancelDownload
                        )
                        if (!VirtualRootManager.isEnabledSafe(
                                userId, packageName
                            )
                        ) {
                            VirtualRootManager.setEnabled(
                                userId, packageName, true
                            )
                        }
                        info
                    }
                    imported
                }
                importedKeys.add(bundleKey(bundle))
                importedNames[bundleKey(bundle)] = info.name
                status = if (packageName.isEmpty())
                    "✓ Added to library: ${info.name}"
                else "✓ Added to patch list: ${info.name} " +
                    "(${info.ruleCount} rule(s), enabled)"
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this@DiscoveryActivity, status, Toast.LENGTH_LONG
                    ).show()
                    AlertDialog.Builder(this@DiscoveryActivity)
                        .setTitle("✓ Patch added")
                        .setMessage(
                            if (packageName.isEmpty())
                                "${info.name} was downloaded into " +
                                    "the Patches Manager library. " +
                                    "Add it from any app's Patch " +
                                    "screen without downloading again."
                            else "${info.name} was downloaded and added " +
                                "to the patch list for $packageName " +
                                "(enabled). Build the overlay from " +
                                "the Patch screen to apply it."
                        )
                        .setPositiveButton(if (packageName.isEmpty()) "View library" else "View patches") { _, _ ->
                            finish()
                        }
                        .setNegativeButton("Stay in Discovery", null)
                        .show()
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                status = "Import failed: " +
                    (t.message ?: t.javaClass.simpleName)
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this@DiscoveryActivity, status, Toast.LENGTH_LONG
                    ).show()
                }
            } finally {
                busy = false
                progressKey = ""
            }
            if (!isFinishing && !isDestroyed) render()
        }
    }

    private fun pick(
        title: String,
        options: List<String>,
        onPick: (String) -> Unit
    ) {
        val labels = options.map { if (it.isEmpty()) "All" else it }
            .toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(title)
            .setItems(labels) { _, which -> onPick(options[which]) }
            .show()
    }

    private fun filterLabel(name: String, value: String): String =
        if (value.isEmpty()) name else "$name: $value"

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = LainUi.blobCard(this@DiscoveryActivity, 2)
        setPadding(dp(20), dp(20), dp(20), dp(20))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) }
    }

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun icon(glyph: String, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = glyph
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(TEXT)
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(52))
            setOnClickListener { onClick() }
        }

    private fun text(
        value: String,
        size: Float,
        color: Int,
        top: Int = 0,
        bottom: Int = 0,
        bold: Boolean = false
    ): TextView = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(top), 0, dp(bottom))
    }

    private fun round(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun outline(radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), STROKE)
        }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    /** Globe glyph drawn, not emoji: circle + meridians. */
    private class GlobeView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = LainUi.MUTED
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f - 14f
            canvas.drawCircle(cx, cy, r, paint)
            canvas.drawLine(cx - r, cy, cx + r, cy, paint)
            canvas.drawOval(
                cx - r * 0.45f, cy - r, cx + r * 0.45f, cy + r, paint
            )
            canvas.drawLine(cx, cy - r, cx, cy + r, paint)
        }
    }

    companion object {
        private const val EXTRA_USER_ID = "userID"
        private const val EXTRA_PACKAGE = "packageName"
        private val BG: Int get() = LainUi.BG
        private val CARD: Int get() = LainUi.CARD
        private val CARD_INNER: Int get() = LainUi.CARD_INNER
        private val PILL_BG: Int get() = LainUi.PILL_BG
        private val PILL_SEL: Int get() = LainUi.PILL_SEL
        private val STROKE: Int get() = LainUi.STROKE
        private val TEXT: Int get() = LainUi.TEXT
        private val MUTED: Int get() = LainUi.MUTED
        private val BLUE: Int get() = LainUi.BLUE

        fun start(context: Context, userId: Int, packageName: String) {
            context.startActivity(
                Intent(context, DiscoveryActivity::class.java).apply {
                    putExtra(EXTRA_USER_ID, userId)
                    putExtra(EXTRA_PACKAGE, packageName)
                }
            )
        }
    }
}
