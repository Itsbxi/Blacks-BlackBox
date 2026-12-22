package com.onebitmonochrome.blacksbbox.view.patch

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.core.patch.PatchRegistry
import top.niunaijun.blackbox.core.xposed.VirtualRootManager

/**
 * Discovery: browse patch bundles and supported apps from the
 * Patch Bundle Registry (Morphe / ReVanced), filter by source,
 * bundle type, version and channel, search packages/bundles,
 * then download + import a bundle for the current clone.
 */
class DiscoveryActivity : BaseActivity() {

    private var userId: Int = 0
    private var packageName: String = ""
    private lateinit var container: LinearLayout

    private var bundles: List<PatchRegistry.Bundle> = emptyList()
    private var status: String = "Loading registry…"
    private var busy: Boolean = false

    private var appsTab: Boolean = false
    private var sourceFilter: String = ""
    private var typeFilter: String = ""
    private var versionFilter: String = ""
    private var channel: String = "Latest"
    private var packageQuery: String = ""
    private var bundleQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        userId = intent.getIntExtra(EXTRA_USER_ID, 0)
        packageName = intent.getStringExtra(EXTRA_PACKAGE) ?: ""
        title = "Discovery"
        packageQuery = packageName
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
        }
        setContentView(ScrollView(this).apply { addView(container) })
        render()
        load()
    }

    private fun load() {
        if (busy) return
        busy = true
        status = "Loading registry…"
        render()
        lifecycleScope.launch {
            try {
                val fetched = withContext(Dispatchers.IO) {
                    PatchRegistry.fetchDiscovery(bundleQuery)
                }
                bundles = fetched
                status = "${fetched.size} bundle release(s) in registry"
            } catch (t: CancellationException) {
                throw t
            } catch (t: Exception) {
                status = "Registry failed: ${t.message ?: ""}"
            } finally {
                busy = false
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

    private fun render() {
        if (!::container.isInitialized) return
        container.removeAllViews()
        container.addView(text("Discovery", 24f, bold = true, bottom = 4))
        container.addView(text(
            "Browse patch bundles and supported apps from the " +
                "Patch Bundle Registry.", 14f, bottom = 12
        ))

        // Bundles / Apps tabs
        val tabs = row()
        tabs.addView(chip(if (!appsTab) "✓ Bundles" else "Bundles") {
            appsTab = false; render()
        })
        tabs.addView(chip(if (appsTab) "✓ Apps" else "Apps") {
            appsTab = true; render()
        })
        tabs.addView(chip("↻ Refresh") { load() })
        container.addView(tabs)

        // Filters
        val filters = row()
        filters.addView(chip(filterLabel("Source", sourceFilter)) {
            pick("Source", listOf("") + bundles.map { it.sourceName }
                .filter { it.isNotEmpty() }.distinct().sorted()) {
                sourceFilter = it; render()
            }
        })
        filters.addView(chip(filterLabel("Bundle type", typeFilter)) {
            pick("Bundle type",
                listOf("", "morphe", "revanced", ".mpp", ".rvp")) {
                typeFilter = it; render()
            }
        })
        container.addView(filters)
        val filters2 = row()
        filters2.addView(chip(filterLabel("Bundle version", versionFilter)) {
            pick("Bundle version", listOf("") + bundles.map { it.version }
                .filter { it.isNotEmpty() }.distinct()) {
                versionFilter = it; render()
            }
        })
        container.addView(filters2)

        val pkgSearch = EditText(this).apply {
            hint = "Search packages"
            setText(packageQuery)
            setSingleLine(true)
        }
        container.addView(pkgSearch)
        val bundleSearch = EditText(this).apply {
            hint = "Search bundles"
            setText(bundleQuery)
            setSingleLine(true)
        }
        container.addView(bundleSearch)
        container.addView(Button(this).apply {
            text = "Search"
            isEnabled = !busy
            setOnClickListener {
                packageQuery = pkgSearch.text.toString().trim()
                bundleQuery = bundleSearch.text.toString().trim()
                load()
            }
        })

        // Channel chips
        val channels = row()
        for (name in listOf("All", "Latest", "Release", "Pre-release")) {
            channels.addView(chip(
                if (channel == name) "✓ $name" else name
            ) { channel = name; render() })
        }
        container.addView(channels)

        container.addView(text(status, 13f, top = 10, bottom = 4))

        if (appsTab) {
            val apps = filtered().flatMap { it.packages }
                .groupingBy { it }.eachCount().entries
                .sortedByDescending { it.value }
            if (apps.isEmpty() && !busy) {
                container.addView(text("No supported apps match.", 14f))
            }
            for ((pkg, count) in apps) {
                container.addView(text(pkg, 16f, bold = true, top = 12))
                container.addView(text(
                    "$count bundle release(s)", 13f, bottom = 2
                ))
                container.addView(Button(this).apply {
                    text = "Show bundles for $pkg"
                    setOnClickListener {
                        packageQuery = pkg
                        appsTab = false
                        render()
                    }
                })
            }
            return
        }

        val results = filtered()
        container.addView(text(
            "${results.size} bundle(s) shown", 13f, bottom = 4, bold = true
        ))
        if (results.isEmpty() && !busy) {
            container.addView(text(
                "No bundles match. Clear Search packages to browse all.",
                14f
            ))
        }
        for (bundle in results) {
            container.addView(text(bundle.title(), 16f, bold = true, top = 14))
            container.addView(text(bundle.subtitle(), 12f, bottom = 4))
            container.addView(Button(this).apply {
                text = "Download + import ${bundle.fileName()}"
                isEnabled = !busy
                setOnClickListener { confirmImport(bundle) }
            })
        }
    }

    private fun confirmImport(bundle: PatchRegistry.Bundle) {
        val compatible = bundle.packages.isEmpty() ||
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
        status = "Downloading ${bundle.fileName()}…"
        render()
        lifecycleScope.launch {
            try {
                val info = withContext(Dispatchers.IO) {
                    val imported = PatchRegistry.downloadAndImport(
                        bundle, userId, packageName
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
                status = "Imported ${info.name} (${info.ruleCount} rule(s))"
                if (!isFinishing && !isDestroyed) {
                    Toast.makeText(
                        this@DiscoveryActivity, status, Toast.LENGTH_LONG
                    ).show()
                }
            } catch (t: CancellationException) {
                throw t
            } catch (t: Exception) {
                status = "Import failed: ${t.message ?: ""}"
            } finally {
                busy = false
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

    private fun row(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun chip(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            setOnClickListener { onClick() }
        }

    private fun text(
        value: String,
        size: Float,
        top: Int = 0,
        bottom: Int = 0,
        bold: Boolean = false
    ): TextView = TextView(this).apply {
        text = value
        textSize = size
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(top), 0, dp(bottom))
        setTextIsSelectable(true)
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    companion object {
        private const val EXTRA_USER_ID = "userID"
        private const val EXTRA_PACKAGE = "packageName"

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
