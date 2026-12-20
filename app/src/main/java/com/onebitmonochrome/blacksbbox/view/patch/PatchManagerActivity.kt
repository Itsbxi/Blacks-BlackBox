package com.onebitmonochrome.blacksbbox.view.patch

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.core.patch.DexOverlayBuilder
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
 */
class PatchManagerActivity : BaseActivity() {

    private var userId: Int = 0
    private var packageName: String = ""
    private var appName: String = ""
    private lateinit var container: LinearLayout

    private val importPatch = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                val info = withContext(Dispatchers.IO) {
                    val name = queryDisplayName(uri) ?: "patch.txt"
                    contentResolver.openInputStream(uri)?.use { input ->
                        PatchStore.importPatch(input, name, userId, packageName)
                    } ?: throw IllegalStateException("Unable to open the selected file")
                }
                // Patches ride on the Virtual Root opt-in.
                if (!VirtualRootManager.isEnabledSafe(userId, packageName)) {
                    VirtualRootManager.setEnabled(userId, packageName, true)
                }
                Toast.makeText(
                    this@PatchManagerActivity,
                    getString(R.string.patch_imported, info.name, info.ruleCount),
                    Toast.LENGTH_LONG
                ).show()
                refresh()
            } catch (t: Exception) {
                Toast.makeText(
                    this@PatchManagerActivity,
                    getString(R.string.patch_import_failed, t.message ?: ""),
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        userId = intent.getIntExtra(EXTRA_USER_ID, 0)
        packageName = intent.getStringExtra(EXTRA_PACKAGE) ?: ""
        appName = intent.getStringExtra(EXTRA_APP_NAME) ?: packageName
        title = getString(R.string.patch_title, appName)

        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(20)
            setPadding(pad, pad, pad, pad)
        }
        setContentView(ScrollView(this).apply { addView(container) })
        refresh()
    }

    private fun refresh() {
        container.removeAllViews()

        container.addView(textView(
            getString(R.string.patch_explanation), 14f, bottomPad = 12
        ))

        val rootEnabled = VirtualRootManager.isEnabledSafe(userId, packageName)
        container.addView(textView(
            getString(
                if (rootEnabled) R.string.patch_virtual_root_on
                else R.string.patch_virtual_root_off
            ), 14f, bottomPad = 12
        ))

        // Universal Patch tool: built-in patches, one tap each.
        container.addView(textView("Universal Patches", 18f, topPad = 8, bottomPad = 4))
        val universalEnabled =
            PatchStore.enabledUniversalPatches(userId, packageName).toSet()
        for (definition in UniversalPatch.CATALOG) {
            container.addView(
                universalRow(definition, definition.id in universalEnabled)
            )
        }

        container.addView(textView("Patch Files", 18f, topPad = 20, bottomPad = 4))
        container.addView(Button(this).apply {
            text = getString(R.string.patch_add)
            setOnClickListener {
                importPatch.launch(arrayOf("application/zip", "text/plain", "*/*"))
            }
        })

        val patches = PatchStore.list(userId, packageName)
        if (patches.isEmpty()) {
            container.addView(textView(
                getString(R.string.patch_none), 14f, topPad = 16
            ))
        }
        for (info in patches) {
            container.addView(patchRow(info))
        }

        if (patches.any { it.enabled }) {
            container.addView(Button(this).apply {
                text = "Build overlay now (test, no launch)"
                setOnClickListener {
                    isEnabled = false
                    text = "Building overlay…"
                    lifecycleScope.launch {
                        withContext(Dispatchers.IO) {
                            try {
                                val info = packageManager
                                    .getApplicationInfo(packageName, 0)
                                DexOverlayBuilder.buildOnly(
                                    info, packageName, userId,
                                    this@PatchManagerActivity
                                )
                            } catch (t: Throwable) {
                                PatchStore.writeOverlayLog(
                                    userId, packageName,
                                    "Build overlay now FAILED: " +
                                        t.javaClass.simpleName + ": " +
                                        t.message
                                )
                            }
                        }
                        refresh()
                    }
                }
            })
        }

        val overlayLog = PatchStore.readOverlayLog(userId, packageName)
        val applyLog = PatchStore.readApplyLog(userId, packageName)
        // Apply log already embeds the overlay log; showing both
        // duplicated everything.
        val log = when {
            applyLog.contains("dex overlay") -> applyLog
            overlayLog.isNotEmpty() && applyLog.isNotEmpty() ->
                overlayLog + "\n\n" + applyLog
            else -> overlayLog + applyLog
        }
        container.addView(textView(
            getString(R.string.patch_last_apply_log), 16f,
            topPad = 24, bottomPad = 8
        ))
        container.addView(textView(
            if (log.isEmpty()) getString(R.string.patch_no_log_yet) else log,
            12f
        ))
    }

    private fun universalRow(
        definition: UniversalPatch.Definition,
        enabled: Boolean
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, dp(2))
        }
        row.addView(CheckBox(this).apply {
            text = definition.title
            textSize = 16f
            isChecked = enabled
            setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            PatchStore.setUniversalEnabled(
                                userId, packageName, definition.id, checked
                            )
                        }
                        if (checked && !VirtualRootManager.isEnabledSafe(userId, packageName)) {
                            VirtualRootManager.setEnabled(userId, packageName, true)
                        }
                        Toast.makeText(
                            this@PatchManagerActivity,
                            R.string.patch_restart_hint,
                            Toast.LENGTH_SHORT
                        ).show()
                        refresh()
                    } catch (t: Exception) {
                        Toast.makeText(
                            this@PatchManagerActivity,
                            t.message ?: "Failed",
                            Toast.LENGTH_LONG
                        ).show()
                        refresh()
                    }
                }
            }
        })
        row.addView(textView(definition.description, 13f, bottomPad = 4))
        return row
    }

    private fun patchRow(info: PatchStore.PatchInfo): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(14), 0, dp(6))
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
        row.addView(textView(info.name, 16f))
        row.addView(textView(subtitle, 13f, bottomPad = 4))
        if (info.description.isNotEmpty()) {
            row.addView(textView(info.description, 13f, bottomPad = 4))
        }
        // Preview what will / will not apply, without launching the app.
        try {
            val parsed = PatchStore.loadPatch(info)
            for (rule in parsed.rules) {
                row.addView(textView("✓ " + rule.describe(), 12f, bottomPad = 2))
            }
            for (unsupported in parsed.unsupported) {
                row.addView(textView("⚠ $unsupported", 12f, bottomPad = 2))
            }
            for (error in parsed.errors) {
                row.addView(textView("✗ $error", 12f, bottomPad = 2))
            }
        } catch (t: Exception) {
            row.addView(textView("✗ ${t.message}", 12f, bottomPad = 2))
        }

        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        actions.addView(CheckBox(this).apply {
            text = getString(R.string.patch_enabled)
            isChecked = info.enabled
            setOnCheckedChangeListener { _, checked ->
                lifecycleScope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            PatchStore.setEnabled(userId, packageName, info.id, checked)
                        }
                        if (checked && !VirtualRootManager.isEnabledSafe(userId, packageName)) {
                            VirtualRootManager.setEnabled(userId, packageName, true)
                        }
                        Toast.makeText(
                            this@PatchManagerActivity,
                            R.string.patch_restart_hint,
                            Toast.LENGTH_SHORT
                        ).show()
                    } catch (t: Exception) {
                        Toast.makeText(
                            this@PatchManagerActivity,
                            t.message ?: "Failed",
                            Toast.LENGTH_LONG
                        ).show()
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
        bottomPad: Int = 0
    ): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = size
            setPadding(0, dp(topPad), 0, dp(bottomPad))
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

        fun start(context: Context, userId: Int, packageName: String, appName: String?) {
            context.startActivity(Intent(context, PatchManagerActivity::class.java).apply {
                putExtra(EXTRA_USER_ID, userId)
                putExtra(EXTRA_PACKAGE, packageName)
                putExtra(EXTRA_APP_NAME, appName ?: packageName)
            })
        }
    }
}
