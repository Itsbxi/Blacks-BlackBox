package com.onebitmonochrome.blacksbbox.view.patch

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.core.patch.PatchStore

/**
 * Patches Manager: central library for every downloaded/imported
 * patch and Morphe bundle. One download is stored here and reused
 * for any app from its Patch screen, no redownload. Discovery UI.
 */
class PatchesManagerActivity : BaseActivity() {

    private lateinit var container: LinearLayout
    private var patches: List<PatchStore.PatchInfo> = emptyList()
    private var usage: Map<String, List<String>> = emptyMap()
    private var query: String = ""
    private var filter: String = "All"
    private var loading: Boolean = true

    private val importPatch = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        lifecycleScope.launch {
            try {
                val info = withContext(Dispatchers.IO) {
                    val name = queryDisplayName(uri) ?: "patch.txt"
                    contentResolver.openInputStream(uri)?.use { input ->
                        PatchStore.importToLibrary(input, name)
                    } ?: throw IllegalStateException("Unable to open file")
                }
                toast("✓ Added to library: ${info.name}")
                load()
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                toast("Import failed: ${t.message ?: ""}")
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LainUi.apply(this)
        window.statusBarColor = LainUi.BG
        window.navigationBarColor = LainUi.BG
        container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = LainUi.screenBackground(this@PatchesManagerActivity)
            setPadding(dp(16), dp(8), dp(16), dp(24))
        }
        setContentView(ScrollView(this).apply {
            background = LainUi.screenBackground(this@PatchesManagerActivity)
            addView(container)
        })
        render()
        load()
    }

    override fun onResume() {
        super.onResume()
        if (!loading) load()
    }

    private fun load() {
        loading = true
        lifecycleScope.launch {
            try {
                val (list, use) = withContext(Dispatchers.IO) {
                    val migrated = PatchStore.migrateExistingToLibrary()
                    if (migrated > 0) {
                        android.util.Log.i(
                            "LainPatch",
                            "Patches Manager migrated $migrated patch(es)"
                        )
                    }
                    val lib = PatchStore.listLibrary()
                    lib to lib.associate { it.id to PatchStore.libraryUsage(it.id) }
                }
                patches = list
                usage = use
            } catch (t: CancellationException) {
                throw t
            } catch (t: Throwable) {
                toast("Load failed: ${t.message ?: ""}")
            }
            loading = false
            if (!isFinishing && !isDestroyed) render()
        }
    }

    private fun kind(info: PatchStore.PatchInfo): String = when {
        info.bundleFile.isNotEmpty() -> "Morphe bundle"
        info.compatiblePackages.isEmpty() -> "Universal"
        else -> "Patch file"
    }

    private fun visible(): List<PatchStore.PatchInfo> = patches.filter { info ->
        val filterOk = when (filter) {
            "All" -> true
            "Universal" -> info.compatiblePackages.isEmpty()
            "Morphe" -> info.bundleFile.isNotEmpty()
            else -> info.bundleFile.isEmpty()
        }
        val q = query.trim().lowercase(Locale.ROOT)
        filterOk && (q.isEmpty() || listOf(
            info.name, info.author, info.description, info.sourceName,
            info.compatiblePackages.joinToString(" ")
        ).any { it.lowercase(Locale.ROOT).contains(q) })
    }

    private fun render() {
        container.removeAllViews()
        container.addView(LainUi.topBar(this, "Patches Manager", { finish() }))
        val totalMb = patches.sumOf { it.sizeBytes } / 1024.0 / 1024.0
        container.addView(
            LainUi.headerCard(
                this, "Patch Library",
                "${patches.size} patch(es) · ${"%.1f".format(totalMb)} MB · " +
                    "downloaded once, reused for every app"
            )
        )
        container.addView(Button(this).apply {
            text = "➕ Import patch / bundle to library"
            setOnClickListener {
                importPatch.launch(arrayOf("application/zip", "text/plain", "*/*"))
            }
        })
        container.addView(Button(this).apply {
            text = "◎ Discovery — download patches to library"
            setOnClickListener {
                DiscoveryActivity.start(
                    this@PatchesManagerActivity, 0, ""
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        container.addView(EditText(this).apply {
            hint = "Search patches, apps, authors…"
            setText(query)
            setSelection(query.length)
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    val next = s?.toString() ?: ""
                    if (next != query) {
                        query = next
                        renderCardsOnly()
                    }
                }
                override fun beforeTextChanged(
                    s: CharSequence?, a: Int, b: Int, c: Int
                ) = Unit
                override fun onTextChanged(
                    s: CharSequence?, a: Int, b: Int, c: Int
                ) = Unit
            })
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        })
        val chips = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(12), 0, 0)
        }
        for (name in listOf("All", "Universal", "Morphe", "Patch files")) {
            chips.addView(TextView(this).apply {
                text = name
                textSize = 14f
                gravity = Gravity.CENTER
                setTextColor(if (filter == name) Color.WHITE else LainUi.MUTED)
                background = LainUi.round(
                    this@PatchesManagerActivity,
                    if (filter == name) LainUi.BLUE else LainUi.PILL_BG, 20
                )
                setPadding(dp(16), dp(9), dp(16), dp(9))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { rightMargin = dp(8) }
                isClickable = true
                setOnClickListener { filter = name; render() }
            })
        }
        container.addView(chips)
        cardsHolder = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        container.addView(cardsHolder)
        renderCardsOnly()
        LainUi.styleTree(this, container)
    }

    private lateinit var cardsHolder: LinearLayout

    private fun renderCardsOnly() {
        if (!::cardsHolder.isInitialized) return
        cardsHolder.removeAllViews()
        if (loading && patches.isEmpty()) {
            cardsHolder.addView(text("Loading library…", 14f, LainUi.MUTED, 16))
            cardsHolder.addView(
                com.onebitmonochrome.blacksbbox.view.ui.MorphingLoaderView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LainUi.dp(this@PatchesManagerActivity, 64),
                        LainUi.dp(this@PatchesManagerActivity, 64))
                        .apply { gravity = android.view.Gravity.CENTER_HORIZONTAL }
                })
            LainUi.styleTree(this, cardsHolder)
            return
        }
        val list = visible()
        if (list.isEmpty()) {
            val card = LainUi.card(this)
            card.addView(text(
                if (patches.isEmpty())
                    "No patches yet.\nDownload from Discovery above, or " +
                        "import one here — it will be " +
                        "saved in this library for every app."
                else "No patches match your search/filter.",
                15f, LainUi.MUTED, 0
            ))
            cardsHolder.addView(card)
        }
        for (info in list) cardsHolder.addView(patchCard(info))
        LainUi.styleTree(this, cardsHolder)
    }

    private fun patchCard(info: PatchStore.PatchInfo): LinearLayout {
        val card = LainUi.card(this)
        val top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        top.addView(TextView(this).apply {
            text = if (info.bundleFile.isNotEmpty()) "◎" else "✦"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(LainUi.MUTED)
            background = LainUi.round(this@PatchesManagerActivity, LainUi.CARD_INNER, 24)
            layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        })
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        texts.addView(text(info.name, 17f, LainUi.TEXT, 0, bold = true))
        val used = usage[info.id].orEmpty()
        texts.addView(text(
            "${kind(info)} · ${sizeText(info.sizeBytes)}" +
                if (used.isEmpty()) " · not added to any app"
                else " · used by ${used.size} app(s)",
            13f, LainUi.MUTED, 3
        ))
        top.addView(texts)
        card.addView(top)
        val targets = if (info.compatiblePackages.isEmpty()) {
            "Universal — shows for every app"
        } else {
            "For: " + info.compatiblePackages.take(4).joinToString(", ") +
                if (info.compatiblePackages.size > 4)
                    " +${info.compatiblePackages.size - 4} more" else ""
        }
        card.addView(text(targets, 13f, LainUi.MUTED, 10))
        if (info.declaredPatches.isNotEmpty()) {
            card.addView(text(
                "${info.declaredPatches.size} compiled patch(es) inside",
                13f, LainUi.MUTED, 3
            ))
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        row.addView(Button(this).apply {
            text = "Details"
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { rightMargin = dp(8) }
            setOnClickListener { showDetails(info) }
        })
        row.addView(Button(this).apply {
            text = "Update"
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { rightMargin = dp(8) }
            setOnClickListener {
                toast("Pick the newer file — same name replaces this " +
                    "library copy and refreshes apps using it")
                importPatch.launch(arrayOf("application/zip", "text/plain", "*/*"))
            }
        })
        row.addView(Button(this).apply {
            text = "Delete"
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
            setOnClickListener { confirmDelete(info) }
        })
        card.addView(row)
        return card
    }

    private fun showDetails(info: PatchStore.PatchInfo) {
        val date = if (info.importedAt > 0) {
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT)
                .format(Date(info.importedAt))
        } else "unknown"
        val source = try {
            val note = File(info.dir, "registry-source.txt")
            if (note.isFile()) "\n\n" + note.readText().take(1200) else ""
        } catch (t: Throwable) { "" }
        val used = usage[info.id].orEmpty()
        AlertDialog.Builder(this)
            .setTitle(info.name)
            .setMessage(
                "${kind(info)} · ${sizeText(info.sizeBytes)}\n" +
                    "Author: ${info.author.ifEmpty { "unknown" }}\n" +
                    "Source file: ${info.sourceName.ifEmpty { "unknown" }}\n" +
                    "Imported: $date\n" +
                    "Rules: ${info.ruleCount} · unsupported: " +
                    "${info.unsupportedCount} · errors: ${info.errorCount}\n\n" +
                    (if (info.compatiblePackages.isEmpty())
                        "Universal — available for every app."
                    else "Compatible apps:\n" +
                        info.compatiblePackages.joinToString("\n")) +
                    "\n\nAdded to: " +
                    (if (used.isEmpty()) "no app yet — open an app's " +
                        "Patch screen, Available in Library section"
                    else used.joinToString("\n")) +
                    (if (info.description.isEmpty()) ""
                    else "\n\n${info.description}") + source
            )
            .setPositiveButton("Close", null)
            .show()
    }

    private fun confirmDelete(info: PatchStore.PatchInfo) {
        val used = usage[info.id].orEmpty()
        AlertDialog.Builder(this)
            .setTitle("Delete '${info.name}'?")
            .setMessage(
                "Removes it from the library" +
                    if (used.isEmpty()) "."
                    else " and from ${used.size} app(s) using it:\n" +
                        used.joinToString("\n")
            )
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Delete") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        PatchStore.deleteLibrary(info.id)
                    }
                    toast("Deleted ${info.name}")
                    load()
                }
            }
            .show()
    }

    private fun text(
        value: String, size: Float, color: Int, topPad: Int,
        bold: Boolean = false
    ): TextView = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(topPad), 0, 0)
    }

    private fun sizeText(bytes: Long): String = when {
        bytes >= 1024 * 1024 -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
        bytes >= 1024 -> "%.0f KB".format(bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun queryDisplayName(uri: Uri): String? = try {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (index >= 0 && cursor.moveToFirst()) cursor.getString(index)
            else null
        }
    } catch (t: Throwable) { null }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private fun dp(value: Int): Int = LainUi.dp(this, value)

    companion object {
        fun start(context: Context) {
            context.startActivity(
                Intent(context, PatchesManagerActivity::class.java)
            )
        }
    }
}
