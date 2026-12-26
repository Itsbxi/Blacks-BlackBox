package com.onebitmonochrome.blacksbbox.view.toki

import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.view.ContextThemeWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.switchmaterial.SwitchMaterial
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.databinding.ActivityTokiBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.toki.TokiRegion
import top.niunaijun.blackbox.core.toki.TokiSettings
import top.niunaijun.blackbox.core.xposed.ModuleManager
import java.text.DateFormat
import java.util.Date

/**
 * Built-in Toki features screen. Features are reimplemented natively
 * in BlackBox (see TokiHooks); phase 3 toggles are shown disabled
 * and labeled, never faked.
 */
class TokiActivity : BaseActivity() {
    private val binding: ActivityTokiBinding by inflate()
    private var userId = 0
    private var updating = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(binding.root)
        userId = currentUserID()
        initToolbar(binding.toolbarLayout.toolbar, R.string.toki_title, true)

        binding.tokiMasterSwitch.setOnCheckedChangeListener { _, checked ->
            if (updating) return@setOnCheckedChangeListener
            TokiSettings.setMasterEnabled(userId, checked)
            toast(
                if (checked) "Toki on. Restart TikTok inside BlackBox."
                else "Toki off. Restart TikTok to unload hooks."
            )
            if (checked) promptCloneTikTokIfNeeded()
            refreshStatus()
        }
        binding.tokiRestartTikTok.setOnClickListener { restartTikTok() }
        binding.tokiLogs.setOnClickListener { showLogs() }
        binding.tokiExport.setOnClickListener { exportSettings() }
        binding.tokiImport.setOnClickListener { importSettings() }

        buildSections()
        refreshStatus()
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
    }

    // ---- UI construction ------------------------------------------------

    private fun buildSections() {
        val container = binding.tokiSections
        container.removeAllViews()
        for (section in TokiSettings.sections()) {
            container.addView(sectionCard(section) { card ->
                if (section == TokiSettings.SECTION_REGION) {
                    // Self-contained Toki-style region hiding: preset
                    // picker + independent SIM/language/timezone/GPS
                    // toggles. Does not use the Device Spoofing menu.
                    card.addView(regionHeader())
                }
                for (feature in TokiSettings.FEATURES.filter { it.section == section }) {
                    card.addView(featureRow(feature))
                    if (feature.id == "playback_speed") card.addView(speedRow())
                    if (feature.id == "feed_filter_ranges") {
                        card.addView(navButton("Views / likes / duration ranges…") {
                            showFeedRangesDialog()
                        })
                    }
                    if (feature.id == "feed_filter_keywords") {
                        card.addView(navButton("Keyword / author filters…") {
                            showFeedKeywordsDialog()
                        })
                    }
                    if (feature.id == "layout_opacity") card.addView(opacityRow())
                    when (feature.id) {
                        "region_language" -> card.addView(
                            followRow("language_follow_region", "Language follows region"))
                        "region_timezone" -> card.addView(
                            followRow("timezone_follow_region", "Timezone follows region"))
                        "region_gps" -> card.addView(
                            followRow("gps_follow_region", "GPS follows region"))
                    }
                }
                if (section == TokiSettings.SECTION_REGION) {
                    card.addView(navButton("Custom region values…") {
                        showCustomRegionDialog()
                    })
                }
            })
        }
    }

    private fun sectionCard(title: String, fill: (LinearLayout) -> Unit): View {
        val card = MaterialCardView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
            radius = dp(20).toFloat()
            cardElevation = 0f
            setCardBackgroundColor(
                com.google.android.material.color.MaterialColors.getColor(
                    this, com.google.android.material.R.attr.colorSurfaceContainerLow
                )
            )
        }
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        inner.addView(TextView(this).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
        })
        fill(inner)
        card.addView(inner)
        return card
    }

    private fun featureRow(feature: TokiSettings.Feature): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply {
            text = if (feature.phase > 2) {
                "${feature.label} (phase ${feature.phase})"
            } else {
                feature.label
            }
            textSize = 15f
        })
        texts.addView(TextView(this).apply {
            text = feature.description
            textSize = 13f
            alpha = 0.75f
        })
        row.addView(texts)
        val switch = SwitchMaterial(this).apply {
            isChecked = TokiSettings.isFeatureEnabled(userId, feature)
            isEnabled = feature.phase <= 2
            setOnCheckedChangeListener { _, checked ->
                TokiSettings.setFeatureEnabled(userId, feature.id, checked)
                toast("Restart TikTok inside BlackBox to apply")
            }
        }
        row.addView(switch)
        return row
    }

    private fun speedRow(): View {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
        val button = MaterialButton(
            ContextThemeWrapper(
                this, com.google.android.material.R.style.Widget_Material3_Button_TonalButton
            )
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            fun label() {
                text = "Speed: ${TokiSettings.getPlaybackSpeed(userId)}x (tap to change)"
            }
            label()
            setOnClickListener {
                val current = TokiSettings.getPlaybackSpeed(userId)
                val next = speeds.firstOrNull { it > current + 0.01f } ?: speeds.first()
                TokiSettings.setPlaybackSpeed(userId, next)
                label()
                toast("Restart TikTok inside BlackBox to apply")
            }
        }
        return button
    }


    private fun opacityRow(): View {
        val values = listOf(0.2f, 0.35f, 0.5f, 0.65f, 0.8f, 1.0f)
        val button = MaterialButton(
            ContextThemeWrapper(
                this, com.google.android.material.R.style.Widget_Material3_Button_TonalButton
            )
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            fun label() {
                text = "Opacity: ${TokiSettings.getLayoutOpacity(userId)} (tap to change)"
            }
            label()
            setOnClickListener {
                val current = TokiSettings.getLayoutOpacity(userId)
                val next = values.firstOrNull { it > current + 0.01f } ?: values.first()
                TokiSettings.setLayoutOpacity(userId, next)
                label()
                toast("Restart TikTok inside BlackBox to apply")
            }
        }
        return button
    }

    private fun showFeedRangesDialog() {
        val fields = linkedMapOf<String, EditText>()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        column.addView(TextView(this).apply {
            text = "For You only. 0 = no bound. Counts accept 20K / 1.5M."
            textSize = 13f
            alpha = 0.75f
        })
        fun field(key: String, label: String) {
            column.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setPadding(0, dp(12), 0, 0)
            })
            val input = EditText(this).apply {
                setText(TokiSettings.getFeedRange(userId, key).toString())
                setSingleLine(true)
            }
            fields[key] = input
            column.addView(input)
        }
        field("feed_views_min", "Views min")
        field("feed_views_max", "Views max")
        field("feed_likes_min", "Likes min")
        field("feed_likes_max", "Likes max")
        field("feed_duration_min_sec", "Duration min (seconds)")
        field("feed_duration_max_sec", "Duration max (seconds)")
        AlertDialog.Builder(this)
            .setTitle("Feed ranges")
            .setView(ScrollView(this).apply { addView(column) })
            .setPositiveButton(R.string.done) { _, _ ->
                for ((key, input) in fields) {
                    TokiSettings.setFeedRange(userId, key, parseCount(input.text.toString()))
                }
                toast("Saved. Restart TikTok inside BlackBox to apply.")
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun parseCount(raw: String): Long {
        val text = raw.trim().uppercase()
        if (text.isEmpty()) return 0L
        val multiplier = when {
            text.endsWith("K") -> 1_000.0
            text.endsWith("M") -> 1_000_000.0
            else -> 1.0
        }
        val number = text.removeSuffix("K").removeSuffix("M").toDoubleOrNull() ?: 0.0
        return (number * multiplier).toLong().coerceAtLeast(0L)
    }

    private fun showFeedKeywordsDialog() {
        val fields = linkedMapOf<String, EditText>()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        column.addView(TextView(this).apply {
            text = "For You only. Comma-separated, case-insensitive."
            textSize = 13f
            alpha = 0.75f
        })
        fun field(key: String, label: String) {
            column.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setPadding(0, dp(12), 0, 0)
            })
            val input = EditText(this).apply {
                setText(TokiSettings.getFeedKeywords(userId, key))
                hint = "word1, word2"
            }
            fields[key] = input
            column.addView(input)
        }
        field("feed_keywords_desc", "Description keywords")
        field("feed_keywords_tag", "Hashtag keywords (without #)")
        field("feed_keywords_author", "Author keywords (without @)")
        AlertDialog.Builder(this)
            .setTitle("Keyword filters")
            .setView(ScrollView(this).apply { addView(column) })
            .setPositiveButton(R.string.done) { _, _ ->
                for ((key, input) in fields) {
                    TokiSettings.setFeedKeywords(userId, key, input.text.toString())
                }
                toast("Saved. Restart TikTok inside BlackBox to apply.")
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun regionHeader(): View {
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val config = TokiRegion.resolve(userId)
        column.addView(TextView(this).apply {
            text = "TikTok sees this region instead of yours. Built into " +
                "Toki features (like the Toki module); independent from " +
                "Device Spoofing, and takes precedence inside TikTok."
            textSize = 13f
            alpha = 0.75f
            setPadding(0, dp(8), 0, 0)
        })
        column.addView(navButton(
            "Region: ${TokiRegion.flagEmoji(config.isoCode)} ${config.countryName} " +
                "(${config.isoCode}) — tap to change"
        ) { showRegionPresetDialog() })
        column.addView(TextView(this).apply {
            text = "SIM ${config.operatorCode} ${config.operatorName} · " +
                "${config.languageTag} · ${config.timeZoneId} · " +
                "GPS ${config.latitude}, ${config.longitude}"
            textSize = 13f
            alpha = 0.75f
            setPadding(0, dp(8), 0, 0)
        })
        return column
    }

    private fun followRow(key: String, label: String): View =
        toggleRow(label, "On: use the preset value. Off: use your custom value below.",
            TokiSettings.isRegionFollow(userId, key)) { checked ->
            TokiSettings.setRegionFollow(userId, key, checked)
            toast("Restart TikTok inside BlackBox to apply")
        }

    private fun showRegionPresetDialog() {
        val presets = TokiRegion.PRESETS
        val items = presets.map {
            "${it.flagEmoji()} ${it.englishName} (${it.isoCode}) · ${it.operatorName}"
        }.toTypedArray()
        val current = presets.indexOfFirst {
            it.isoCode == TokiSettings.getRegionIso(userId)
        }
        AlertDialog.Builder(this)
            .setTitle("Target region")
            .setSingleChoiceItems(items, current) { dialog, which ->
                val preset = presets[which]
                TokiSettings.setRegionIso(userId, preset.isoCode)
                dialog.dismiss()
                buildSections()
                refreshStatus()
                toast("Region: ${preset.englishName}. Restart TikTok inside BlackBox.")
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCustomRegionDialog() {
        val config = TokiRegion.resolve(userId)
        val fields = linkedMapOf<String, EditText>()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(8))
        }
        fun field(key: String, label: String, value: String) {
            column.addView(TextView(this).apply {
                text = label
                textSize = 13f
                setPadding(0, dp(12), 0, 0)
            })
            val input = EditText(this).apply {
                setText(value)
                setSingleLine(true)
            }
            fields[key] = input
            column.addView(input)
        }
        field("sim_operator_code", "Operator code MCC+MNC (blank = preset)",
            TokiSettings.getRegionCustom(userId, "sim_operator_code", ""))
        field("sim_operator_name", "Operator name (blank = preset)",
            TokiSettings.getRegionCustom(userId, "sim_operator_name", ""))
        field("custom_language", "Custom language (e.g. en-US)",
            TokiSettings.getRegionCustom(userId, "custom_language", config.languageTag))
        field("custom_timezone", "Custom timezone (e.g. America/New_York)",
            TokiSettings.getRegionCustom(userId, "custom_timezone", config.timeZoneId))
        field("custom_latitude", "Custom latitude",
            TokiSettings.getRegionCustom(userId, "custom_latitude", config.latitude.toString()))
        field("custom_longitude", "Custom longitude",
            TokiSettings.getRegionCustom(userId, "custom_longitude", config.longitude.toString()))
        val scroll = ScrollView(this).apply { addView(column) }
        AlertDialog.Builder(this)
            .setTitle("Custom region values")
            .setView(scroll)
            .setPositiveButton(R.string.done) { _, _ ->
                val code = fields.getValue("sim_operator_code").text.toString().trim()
                val lat = fields.getValue("custom_latitude").text.toString().trim()
                val lng = fields.getValue("custom_longitude").text.toString().trim()
                val tz = fields.getValue("custom_timezone").text.toString().trim()
                when {
                    code.isNotEmpty() && !code.matches(Regex("[0-9]{5,6}")) ->
                        toast("Operator code must be 5-6 digits")
                    lat.isNotEmpty() && (lat.toDoubleOrNull() == null ||
                        lat.toDouble() !in -90.0..90.0) ->
                        toast("Latitude must be between -90 and 90")
                    lng.isNotEmpty() && (lng.toDoubleOrNull() == null ||
                        lng.toDouble() !in -180.0..180.0) ->
                        toast("Longitude must be between -180 and 180")
                    tz.isNotEmpty() && tz !in java.util.TimeZone.getAvailableIDs() ->
                        toast("Unknown timezone ID")
                    else -> {
                        for ((key, input) in fields) {
                            TokiSettings.setRegionCustom(
                                userId, key, input.text.toString())
                        }
                        buildSections()
                        refreshStatus()
                        toast("Saved. Restart TikTok inside BlackBox to apply.")
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toggleRow(
        title: String,
        description: String,
        checked: Boolean,
        onChange: (Boolean) -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(TextView(this).apply { text = title; textSize = 15f })
        texts.addView(TextView(this).apply {
            text = description; textSize = 13f; alpha = 0.75f
        })
        row.addView(texts)
        row.addView(SwitchMaterial(this).apply {
            isChecked = checked
            setOnCheckedChangeListener { _, value -> onChange(value) }
        })
        return row
    }

    private fun navButton(label: String, onClick: () -> Unit): View =
        MaterialButton(
            ContextThemeWrapper(
                this, com.google.android.material.R.style.Widget_Material3_Button_TonalButton
            )
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
            text = label
            setOnClickListener { onClick() }
        }

    // ---- Status -----------------------------------------------------------

    private fun refreshStatus() {
        lifecycleScope.launch {
            val text = withContext(Dispatchers.IO) { statusText() }
            updating = true
            binding.tokiMasterSwitch.isChecked = TokiSettings.isMasterEnabled(userId)
            updating = false
            binding.tokiStatus.text = text.first
            binding.tokiWarning.text = text.second
            binding.tokiWarning.visibility =
                if (text.second.isEmpty()) View.GONE else View.VISIBLE
        }
    }

    private fun statusText(): Pair<String, String> {
        var guestPkg: String? = null
        var guestVersion: String? = null
        try {
            for (pi in BlackBoxCore.get().getInstalledPackages(0, userId)) {
                if (TokiSettings.isTikTokPackage(pi.packageName)) {
                    guestPkg = pi.packageName
                    guestVersion = pi.versionName
                    break
                }
            }
        } catch (t: Throwable) {
        }
        var hostVersion: String? = null
        for (pkg in TokiSettings.TIKTOK_PACKAGES) {
            try {
                hostVersion = packageManager.getPackageInfo(pkg, 0).versionName
                break
            } catch (e: PackageManager.NameNotFoundException) {
            }
        }
        val lines = mutableListOf<String>()
        lines += when {
            guestPkg != null ->
                "TikTok inside BlackBox: ${guestVersion ?: "?"} ($guestPkg)"
            hostVersion != null ->
                "TikTok inside BlackBox: not cloned yet (host has $hostVersion)"
            else -> "TikTok: not found on this phone or in BlackBox"
        }
        lines += "Known-good TikTok versions: " +
            TokiSettings.SUPPORTED_TIKTOK_VERSIONS.joinToString(" / ") +
            " — newer versions are auto-discovered: Toki scans the TikTok " +
            "build itself (strict + relaxed fingerprints) and caches the " +
            "result per build"
        val region = TokiRegion.resolve(userId)
        val regionToggles = TokiSettings.FEATURES
            .filter { it.id.startsWith("region_") }
            .joinToString(", ") {
                "${it.id.removePrefix("region_")}=" +
                    if (TokiSettings.isFeatureEnabled(userId, it)) "on" else "off"
            }
        lines += "Toki region: ${TokiRegion.flagEmoji(region.isoCode)} " +
            "${region.countryName} (${region.isoCode}), SIM " +
            "${region.operatorCode} ${region.operatorName}, " +
            "${region.languageTag}, ${region.timeZoneId} [$regionToggles]"
        val report = TokiSettings.getReport(userId)
        val reportTime = TokiSettings.getReportTime(userId)
        if (report.isEmpty()) {
            lines += "Last guest run: no report yet. Enable Toki, restart TikTok, " +
                "then come back here."
        } else {
            val installedCount = report.lines().count { it.contains(": installed") }
            val failedCount = report.lines().count { it.contains(": failed") }
            val lsPlantLine = report.lines().firstOrNull { it.startsWith("LSPlant init:") }
            lines += "Last guest run: " +
                DateFormat.getDateTimeInstance().format(Date(reportTime))
            if (lsPlantLine != null) lines += lsPlantLine
            lines += "Hooks/features installed: $installedCount, failed: $failedCount"
            lines += report
        }
        val version = guestVersion ?: hostVersion
        val warning = if (version != null &&
            version !in TokiSettings.SUPPORTED_TIKTOK_VERSIONS
        ) {
            "TikTok $version is newer than the known-good versions. " +
                "Toki will discover patch points in this build itself on " +
                "first launch (background scan, cached after). Features " +
                "that cannot be identified safely stay off and say why in " +
                "the report below — send it if one you need is missing."
        } else {
            ""
        }
        return lines.joinToString("\n") to warning
    }

    // ---- Actions ------------------------------------------------------------

    private fun promptCloneTikTokIfNeeded() {
        lifecycleScope.launch {
            val hostPackage = withContext(Dispatchers.IO) {
                val guestInstalled = TokiSettings.TIKTOK_PACKAGES.any { pkg ->
                    try {
                        BlackBoxCore.get().isInstalled(pkg, userId)
                    } catch (t: Throwable) {
                        false
                    }
                }
                if (guestInstalled) null else TokiSettings.TIKTOK_PACKAGES.firstOrNull { pkg ->
                    try {
                        packageManager.getPackageInfo(pkg, 0); true
                    } catch (e: PackageManager.NameNotFoundException) {
                        false
                    }
                }
            } ?: return@launch
            AlertDialog.Builder(this@TokiActivity)
                .setTitle(R.string.toki_title)
                .setMessage(
                    "TikTok is not inside BlackBox yet. Clone it from your " +
                        "installed apps now so Toki features can run in it?"
                )
                .setPositiveButton(R.string.toki_clone_tiktok) { _, _ ->
                    lifecycleScope.launch {
                        val message = withContext(Dispatchers.IO) {
                            val result = BlackBoxCore.get()
                                .installPackageAsUser(hostPackage, userId)
                            if (result != null && result.success) {
                                "TikTok cloned. Open it inside BlackBox."
                            } else {
                                "Clone failed: ${result?.msg ?: "no result"}"
                            }
                        }
                        toast(message)
                        refreshStatus()
                    }
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
        }
    }

    private fun restartTikTok() {
        lifecycleScope.launch {
            val launched = withContext(Dispatchers.IO) {
                val pkg = TokiSettings.TIKTOK_PACKAGES.firstOrNull { candidate ->
                    try {
                        BlackBoxCore.get().isInstalled(candidate, userId)
                    } catch (t: Throwable) {
                        false
                    }
                } ?: return@withContext false
                BlackBoxCore.get().stopPackage(pkg, userId)
                Thread.sleep(600)
                BlackBoxCore.get().launchApk(pkg, userId)
            }
            toast(
                if (launched) "TikTok restarted inside BlackBox"
                else "TikTok is not cloned into BlackBox yet"
            )
        }
    }

    private fun showLogs() {
        lifecycleScope.launch {
            val logs = withContext(Dispatchers.IO) {
                try {
                    ModuleManager.getLogs().filter { line ->
                        line.contains("toki", ignoreCase = true) ||
                            line.contains("LSPlant", ignoreCase = true)
                    }
                } catch (t: Throwable) {
                    emptyList()
                }
            }
            val text = logs.joinToString("\n")
                .ifEmpty { getString(R.string.module_no_logs) }
            showTextDialog(getString(R.string.module_logs), text)
        }
    }

    private fun exportSettings() {
        lifecycleScope.launch {
            val json = withContext(Dispatchers.IO) {
                try {
                    TokiSettings.exportJson(userId)
                } catch (t: Throwable) {
                    "Export failed: ${t.message}"
                }
            }
            showTextDialog(getString(R.string.toki_export), json)
        }
    }

    private fun importSettings() {
        val input = EditText(this).apply {
            hint = "Paste Toki settings JSON"
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.toki_import)
            .setView(input)
            .setPositiveButton(R.string.done) { _, _ ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            TokiSettings.importJson(userId, input.text.toString())
                        }
                        toast("Toki settings imported. Restart TikTok to apply.")
                        buildSections()
                        refreshStatus()
                    } catch (t: Throwable) {
                        toast("Import failed: ${t.message}")
                    }
                }
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showTextDialog(title: String, text: String) {
        val textView = TextView(this).apply {
            setTextIsSelectable(true)
            setPadding(dp(24), dp(16), dp(24), dp(16))
            this.text = text
        }
        val scroll = ScrollView(this).apply { addView(textView) }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(scroll)
            .setNegativeButton(R.string.done, null)
            .setNeutralButton(R.string.module_copy_logs) { _, _ ->
                val clipboard =
                    getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                clipboard.setPrimaryClip(ClipData.newPlainText(title, text))
                toast(getString(R.string.module_logs_copied))
            }
            .show()
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    companion object {
        fun start(context: Context, userId: Int) {
            val intent = Intent(context, TokiActivity::class.java)
            intent.putExtra("userID", userId)
            context.startActivity(intent)
        }
    }
}
