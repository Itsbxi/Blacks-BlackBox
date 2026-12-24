package com.onebitmonochrome.blacksbbox.view.files

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.MimeTypeMap
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import com.onebitmonochrome.blacksbbox.view.base.LoadingActivity
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.env.BEnvironment
import java.io.*
import java.text.SimpleDateFormat
import java.util.*
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/** Built-in LainBox File Manager: virtual user storage + real phone storage. */
class FileManagerActivity : LoadingActivity() {
    private var userId = 0
    private lateinit var current: File
    private lateinit var root: File
    private lateinit var pathView: TextView
    private lateinit var statusView: TextView
    private lateinit var list: ListView
    private var items: List<File> = emptyList()
    private var clipboard: File? = null
    private var clipboardCut = false
    private var showHidden = false
    private var sortBy = 0 // name,size,date

    private val importLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        bg("Importing…") {
            var ok = 0
            for (uri in uris) runCatching {
                runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                val name = queryName(uri) ?: "imported_${System.currentTimeMillis()}"
                val dest = unique(File(current, name))
                contentResolver.openInputStream(uri)?.use { input -> dest.outputStream().use { input.copyTo(it) } } ?: error("no stream")
                ok++
            }
            "Imported $ok/${uris.size} file(s)"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        userId = intent.getIntExtra("userID", 0)
        root = virtualRoot(); current = root
        val bg = Color.parseColor("#0B0D10"); val card = Color.parseColor("#15181E")
        val text = Color.WHITE; val muted = Color.parseColor("#9AA4B2"); val accent = Color.parseColor("#2E7CD6")
        fun tv(s: String, size: Float = 15f, bold: Boolean = false) = TextView(this).apply {
            this.text = s; textSize = size; setTextColor(text); if (bold) typeface = Typeface.DEFAULT_BOLD
        }
        fun btn(s: String, click: () -> Unit) = Button(this).apply {
            this.text = s; isAllCaps = false; setTextColor(text); setBackgroundColor(card)
            setPadding(18, 8, 18, 8); setOnClickListener { click() }
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(bg); setPadding(28, 36, 28, 20) }
        col.addView(tv("📁 File Manager", 24f, true))
        col.addView(tv("LainBox built-in · User $userId", 13f).apply { setTextColor(muted) })
        val roots = HorizontalScrollView(this); val rootRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(
            "Virtual storage" to { virtualRoot() },
            "Virtual app data" to { BEnvironment.getUserDir(userId) },
            "Virtual APKs" to { BEnvironment.getAppRootDir() },
            "Real storage" to { Environment.getExternalStorageDirectory() },
            "Downloads" to { File(Environment.getExternalStorageDirectory(), "Download") },
            "LainBox files" to { filesDir }
        ).forEach { (label, f) -> rootRow.addView(btn(label) { root = f(); current = root; refresh() }) }
        roots.addView(rootRow); col.addView(roots)
        pathView = tv("", 13f).apply { setTextColor(accent); setPadding(0, 14, 0, 6) }; col.addView(pathView)
        val actions = HorizontalScrollView(this); val aRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        aRow.addView(btn("⬆ Up") { current.parentFile?.let { if (it.absolutePath.startsWith(root.parentFile?.absolutePath ?: "/")) { current = it; refresh() } } })
        aRow.addView(btn("＋ Folder") { prompt("New folder", "") { if (File(current, it).mkdirs()) refresh() else toast("Could not create") } })
        aRow.addView(btn("＋ File") { prompt("New file", "note.txt") { val f = File(current, it); if (!f.exists()) f.createNewFile(); refresh() } })
        aRow.addView(btn("📥 Import (SAF)") { importLauncher.launch(arrayOf("*/*")) })
        aRow.addView(btn("📋 Paste") { paste() })
        aRow.addView(btn("🔍 Search") { prompt("Search in this folder", "") { search(it) } })
        aRow.addView(btn("↕ Sort") { sortBy = (sortBy + 1) % 3; toast(listOf("Sort: name", "Sort: size", "Sort: date")[sortBy]); refresh() })
        aRow.addView(btn("👁 Hidden") { showHidden = !showHidden; refresh() })
        aRow.addView(btn("🔓 All-files access") { requestAllFiles() })
        actions.addView(aRow); col.addView(actions)
        statusView = tv("", 12f).apply { setTextColor(muted); setPadding(0, 8, 0, 8) }; col.addView(statusView)
        list = ListView(this).apply { divider = null; setBackgroundColor(bg) }
        col.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        setContentView(col)
        list.setOnItemClickListener { _, _, pos, _ -> val f = items[pos]; if (f.isDirectory) { current = f; refresh() } else openFile(f) }
        list.setOnItemLongClickListener { _, _, pos, _ -> fileMenu(items[pos]); true }
        refresh()
    }

    private fun virtualRoot(): File = BEnvironment.getExternalUserDir(userId).apply { mkdirs() }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    private fun refresh() {
        if (!current.exists()) current.mkdirs()
        pathView.text = current.absolutePath
        val all = runCatching { current.listFiles()?.toList() ?: emptyList() }.getOrDefault(emptyList())
            .filter { showHidden || !it.name.startsWith(".") }
        items = when (sortBy) {
            1 -> all.sortedWith(compareByDescending<File> { it.isDirectory }.thenByDescending { if (it.isDirectory) 0 else it.length() })
            2 -> all.sortedWith(compareByDescending<File> { it.isDirectory }.thenByDescending { it.lastModified() })
            else -> all.sortedWith(compareByDescending<File> { it.isDirectory }.thenBy { it.name.lowercase() })
        }
        val clip = clipboard?.let { " · clipboard: ${it.name}${if (clipboardCut) " (cut)" else ""}" } ?: ""
        val allFiles = if (Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()) "all-files ✓" else "all-files ✗"
        statusView.text = "${items.size} item(s) · $allFiles$clip · long-press a file for actions"
        list.adapter = object : BaseAdapter() {
            override fun getCount() = items.size; override fun getItem(p: Int) = items[p]; override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, v: View?, parent: ViewGroup): View {
                val f = items[p]
                val row = LinearLayout(this@FileManagerActivity).apply {
                    orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#15181E"))
                    setPadding(24, 18, 24, 18); layoutParams = AbsListView.LayoutParams(-1, -2)
                }
                row.addView(TextView(this@FileManagerActivity).apply {
                    text = "${icon(f)}  ${f.name}"; textSize = 16f; setTextColor(Color.WHITE)
                })
                row.addView(TextView(this@FileManagerActivity).apply {
                    text = if (f.isDirectory) "Folder · ${date(f.lastModified())}" else "${size(f.length())} · ${date(f.lastModified())}"
                    textSize = 12f; setTextColor(Color.parseColor("#9AA4B2"))
                })
                val wrap = LinearLayout(this@FileManagerActivity).apply { setPadding(0, 6, 0, 6); addView(row, LinearLayout.LayoutParams(-1, -2)) }
                return wrap
            }
        }
    }

    private fun icon(f: File): String = when {
        f.isDirectory -> "📁"; f.extension.lowercase() in listOf("apk", "apks", "xapk") -> "📦"
        f.extension.lowercase() in listOf("zip", "jar", "mpp", "rvp") -> "🗜"
        f.extension.lowercase() in listOf("jpg", "jpeg", "png", "gif", "webp") -> "🖼"
        f.extension.lowercase() in listOf("mp4", "mkv", "mov") -> "🎬"
        f.extension.lowercase() in listOf("mp3", "ogg", "wav") -> "🎵"
        f.extension.lowercase() in listOf("txt", "md", "log", "json", "xml", "smali") -> "📄"
        else -> "📄"
    }
    private fun size(n: Long): String = when { n < 1024 -> "$n B"; n < 1024 * 1024 -> "%.1f KB".format(n / 1024.0); n < 1024L * 1024 * 1024 -> "%.1f MB".format(n / 1048576.0); else -> "%.2f GB".format(n / 1073741824.0) }
    private fun date(t: Long) = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(t))

    private fun fileMenu(f: File) {
        val opts = mutableListOf("Open", "Copy", "Cut / Move", "Rename", "Delete", "Zip", "Share", "Properties")
        if (f.extension.equals("zip", true) || f.extension.equals("jar", true)) opts.add(6, "Unzip here")
        if (f.extension.equals("apk", true)) { opts.add(1, "Install in LainBox (User $userId)"); opts.add(2, "Install on real phone") }
        AlertDialog.Builder(this).setTitle(f.name).setItems(opts.toTypedArray()) { _, i ->
            when (opts[i]) {
                "Open" -> if (f.isDirectory) { current = f; refresh() } else openFile(f)
                "Copy" -> { clipboard = f; clipboardCut = false; refresh() }
                "Cut / Move" -> { clipboard = f; clipboardCut = true; refresh() }
                "Rename" -> prompt("Rename", f.name) { if (f.renameTo(File(f.parentFile, it))) refresh() else toast("Rename failed") }
                "Delete" -> AlertDialog.Builder(this).setTitle("Delete ${f.name}?").setMessage("This cannot be undone.")
                    .setPositiveButton("Delete") { _, _ -> bg("Deleting…") { if (f.deleteRecursively()) "Deleted" else "Delete failed" } }
                    .setNegativeButton("Cancel", null).show()
                "Zip" -> bg("Zipping…") { val out = unique(File(current, f.name + ".zip")); zip(f, out); "Created ${out.name}" }
                "Unzip here" -> bg("Unzipping…") { val dir = unique(File(current, f.nameWithoutExtension)); dir.mkdirs(); unzip(f, dir); "Extracted to ${dir.name}" }
                "Share" -> share(f)
                "Properties" -> AlertDialog.Builder(this).setTitle(f.name)
                    .setMessage("Path: ${f.absolutePath}\nSize: ${if (f.isDirectory) size(dirSize(f)) else size(f.length())}\nModified: ${date(f.lastModified())}\nReadable: ${f.canRead()}  Writable: ${f.canWrite()}  Executable: ${f.canExecute()}")
                    .setPositiveButton("OK", null).show()
                else -> if (opts[i].startsWith("Install in LainBox")) bg("Installing in LainBox…") {
                    val r = BlackBoxCore.get().installPackageAsUser(f, userId); if (r.success) "✓ Installed in User $userId" else "Install failed: ${r.msg}"
                } else installReal(f)
            }
        }.show()
    }

    private fun paste() {
        val src = clipboard ?: run { toast("Clipboard empty — long-press a file → Copy/Cut"); return }
        bg(if (clipboardCut) "Moving…" else "Copying…") {
            val dest = unique(File(current, src.name)); copyRec(src, dest)
            if (clipboardCut) { src.deleteRecursively(); clipboard = null }
            "Pasted ${dest.name}"
        }
    }
    private fun copyRec(src: File, dest: File) {
        if (src.isDirectory) { dest.mkdirs(); src.listFiles()?.forEach { copyRec(it, File(dest, it.name)) } }
        else src.inputStream().use { i -> dest.outputStream().use { i.copyTo(it) } }
    }
    private fun dirSize(f: File): Long = if (f.isDirectory) f.listFiles()?.sumOf { dirSize(it) } ?: 0 else f.length()
    private fun unique(f: File): File { if (!f.exists()) return f; var i = 1; while (true) { val c = File(f.parentFile, "${f.nameWithoutExtension} ($i)${if (f.extension.isEmpty()) "" else "." + f.extension}"); if (!c.exists()) return c; i++ } }
    private fun zip(src: File, out: File) {
        ZipOutputStream(BufferedOutputStream(out.outputStream())).use { z ->
            fun add(f: File, name: String) {
                if (f.isDirectory) f.listFiles()?.forEach { add(it, "$name/${it.name}") }
                else { z.putNextEntry(ZipEntry(name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() }
            }; add(src, src.name)
        }
    }
    private fun unzip(src: File, dir: File) {
        ZipInputStream(BufferedInputStream(src.inputStream())).use { z ->
            var e = z.nextEntry
            while (e != null) {
                val out = File(dir, e.name)
                if (!out.canonicalPath.startsWith(dir.canonicalPath)) throw IOException("Unsafe zip entry ${e.name}")
                if (e.isDirectory) out.mkdirs() else { out.parentFile?.mkdirs(); out.outputStream().use { z.copyTo(it) } }
                z.closeEntry(); e = z.nextEntry
            }
        }
    }
    private fun search(q: String) {
        if (q.isBlank()) return
        bg("Searching…") {
            val found = mutableListOf<File>(); fun walk(f: File, depth: Int) {
                if (depth > 6 || found.size >= 200) return
                f.listFiles()?.forEach { if (it.name.contains(q, true)) found.add(it); if (it.isDirectory) walk(it, depth + 1) }
            }; walk(current, 0)
            runOnUiThread {
                if (found.isEmpty()) toast("No matches") else AlertDialog.Builder(this)
                    .setTitle("${found.size} match(es)").setItems(found.map { it.absolutePath.removePrefix(current.absolutePath) }.toTypedArray()) { _, i ->
                        val f = found[i]; if (f.isDirectory) { current = f; refresh() } else { current = f.parentFile ?: current; refresh() }
                    }.show()
            }; "Search done"
        }
    }
    private fun uriFor(f: File): Uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
    private fun mime(f: File): String = MimeTypeMap.getSingleton().getMimeTypeFromExtension(f.extension.lowercase()) ?: "*/*"
    private fun openFile(f: File) = runCatching {
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uriFor(f), mime(f)); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        })
    }.onFailure { toast("No app can open this file") }
    private fun share(f: File) = runCatching {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = mime(f); putExtra(Intent.EXTRA_STREAM, uriFor(f)); addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Share ${f.name}"))
    }.onFailure { toast("Share failed: ${it.message}") }
    private fun installReal(f: File) = runCatching {
        startActivity(Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uriFor(f), "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        })
    }.onFailure { toast("Real install failed: ${it.message}") }
    private fun requestAllFiles() {
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager()) runCatching {
            startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$packageName")))
        }.onFailure { runCatching { startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) } }
        else toast("All-files access already granted ✓")
    }
    private fun queryName(uri: Uri): String? = contentResolver.query(uri, null, null, null, null)?.use { c ->
        val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME); if (i >= 0 && c.moveToFirst()) c.getString(i) else null
    }
    private fun prompt(title: String, initial: String, ok: (String) -> Unit) {
        val input = EditText(this).apply { setText(initial); setSelection(text.length) }
        AlertDialog.Builder(this).setTitle(title).setView(input)
            .setPositiveButton("OK") { _, _ -> val v = input.text.toString().trim(); if (v.isNotEmpty() && !v.contains("/")) ok(v) else toast("Invalid name") }
            .setNegativeButton("Cancel", null).show()
    }
    private fun bg(label: String, work: () -> String) {
        statusView.text = label
        thread { val msg = runCatching(work).getOrElse { "Failed: ${it.message}" }; runOnUiThread { toast(msg); refresh() } }
    }
    @Deprecated("Deprecated in Java") override fun onBackPressed() {
        val parent = current.parentFile
        if (parent != null && current.absolutePath != root.absolutePath && current.absolutePath.startsWith(root.absolutePath)) { current = parent; refresh() }
        else super.onBackPressed()
    }
    companion object { fun start(c: Context, userId: Int) = c.startActivity(Intent(c, FileManagerActivity::class.java).putExtra("userID", userId)) }
}
