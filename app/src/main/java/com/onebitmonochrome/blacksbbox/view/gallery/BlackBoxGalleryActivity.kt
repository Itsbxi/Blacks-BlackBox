package com.onebitmonochrome.blacksbbox.view.gallery

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.databinding.ActivityBlackboxGalleryBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.view.base.LoadingActivity
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.media.BlackBoxMediaEntry
import top.niunaijun.blackbox.media.BlackBoxMediaStore

class BlackBoxGalleryActivity : LoadingActivity() {

    private val viewBinding: ActivityBlackboxGalleryBinding by inflate()
    private val userId by lazy { currentUserID() }
    private var all: List<BlackBoxMediaEntry> = emptyList()
    private var filter = 0 // 0 all 1 photos 2 videos 3 favorites
    private var album: String? = null
    private var sort = 0 // 0 newest 1 oldest 2 name 3 largest
    private val selected = linkedSetOf<Long>()

    private val adapter: BlackBoxGalleryAdapter = BlackBoxGalleryAdapter(
        onClicked = { entry ->
            if (selected.isNotEmpty()) toggleSelect(entry) else
                previewLauncher.launch(BlackBoxGalleryPreviewActivity.intentFor(
                    this, userId, entry.id, adapter.entries().map { it.id }.toLongArray()))
        },
        onLongClicked = { toggleSelect(it) }
    )
    private val previewLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { loadMedia(true) }
    private val importLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isEmpty()) return@registerForActivityResult
            showLoading()
            lifecycleScope.launch {
                val n = withContext(Dispatchers.IO) {
                    var ok = 0
                    uris.forEach { uri -> runCatching {
                        BlackBoxMediaStore.importMedia(this@BlackBoxGalleryActivity, userId, uri, contentResolver.getType(uri)); ok++
                    } }
                    if (ok > 0) BlackBoxMediaStore.rescanUser(userId)
                    ok
                }
                hideLoading(); toast("Imported $n item(s)"); loadMedia(true)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(viewBinding.root)
        initToolbar(viewBinding.toolbarLayout.toolbar, R.string.blackbox_gallery_title, true)
        viewBinding.toolbarLayout.toolbar.subtitle = BlackBoxGalleryUserPicker.subtitleForUser(userId)
        viewBinding.recyclerView.layoutManager = GridLayoutManager(this, 3)
        viewBinding.recyclerView.adapter = adapter
        viewBinding.refreshButton.setOnClickListener { loadMedia(true) }
        refreshGuestButton()
        viewBinding.openGuestGalleryButton.setOnClickListener {
            showLoading()
            lifecycleScope.launch {
                val installed = withContext(Dispatchers.IO) {
                    top.niunaijun.blackbox.BlackBoxCore.get()
                        .isInstalled(BlackBoxGuestGalleryInstaller.PACKAGE_NAME, userId)
                }
                if (!installed) {
                    val ok = withContext(Dispatchers.IO) {
                        BlackBoxGuestGalleryInstaller.ensureInstalled(this@BlackBoxGalleryActivity, userId)
                    }
                    hideLoading(); refreshGuestButton()
                    toast(if (ok) "✓ Gallery added to User $userId" else "Could not add gallery to User $userId (see logs)")
                } else {
                    val ok = withContext(Dispatchers.IO) {
                        BlackBoxGuestGalleryInstaller.launch(this@BlackBoxGalleryActivity, userId)
                    }
                    hideLoading()
                    if (!ok) toast(R.string.blackbox_gallery_open_guest_failed)
                }
            }
        }
        viewBinding.searchView.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = applyFilter()
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        viewBinding.filterButton.setOnClickListener {
            val names = arrayOf("All", "Photos", "Videos", "★ Favorites")
            AlertDialog.Builder(this).setTitle("Show").setItems(names) { _, w ->
                filter = w; viewBinding.filterButton.text = names[w]; applyFilter()
            }.show()
        }
        viewBinding.albumButton.setOnClickListener {
            val albums = listOf<String?>(null) + all.mapNotNull { it.bucketDisplayName?.takeIf { n -> n.isNotBlank() } }.distinct().sorted()
            val labels = albums.map { it ?: "All albums" }.toTypedArray()
            AlertDialog.Builder(this).setTitle("Album").setItems(labels) { _, w ->
                album = albums[w]; viewBinding.albumButton.text = labels[w]; applyFilter()
            }.show()
        }
        viewBinding.sortButton.setOnClickListener {
            val names = arrayOf("Newest", "Oldest", "Name A-Z", "Largest")
            AlertDialog.Builder(this).setTitle("Sort").setItems(names) { _, w ->
                sort = w; viewBinding.sortButton.text = names[w]; applyFilter()
            }.show()
        }
        viewBinding.importButton.setOnClickListener { importLauncher.launch(arrayOf("image/*", "video/*")) }
        viewBinding.shareSelectedButton.setOnClickListener { shareSelected() }
        viewBinding.exportSelectedButton.setOnClickListener { exportSelected() }
        viewBinding.deleteSelectedButton.setOnClickListener { deleteSelected() }
        loadMedia(true)
    }

    override fun onResume() { super.onResume(); refreshGuestButton(); if (all.isNotEmpty()) loadMedia(false) }

    private fun refreshGuestButton() {
        lifecycleScope.launch {
            val installed = withContext(Dispatchers.IO) {
                runCatching { top.niunaijun.blackbox.BlackBoxCore.get()
                    .isInstalled(BlackBoxGuestGalleryInstaller.PACKAGE_NAME, userId) }.getOrDefault(false)
            }
            viewBinding.openGuestGalleryButton.text =
                if (installed) "Open Guest App" else "➕ Add Gallery to User $userId"
        }
    }

    private fun toggleSelect(e: BlackBoxMediaEntry) {
        if (e.id in selected) selected.remove(e.id) else selected.add(e.id)
        adapter.selectedIds = selected.toSet(); adapter.notifyDataSetChanged(); updateSelectionUi()
    }
    private fun updateSelectionUi() {
        viewBinding.selectionRow.visibility = if (selected.isEmpty()) View.GONE else View.VISIBLE
        if (selected.isNotEmpty()) viewBinding.countView.text = "${selected.size} selected (long-press / tap to change)"
        else applyFilterCount()
    }
    private fun selectedEntries() = all.filter { it.id in selected }

    private fun shareSelected() {
        val entries = selectedEntries(); if (entries.isEmpty()) return
        val uris = ArrayList(entries.map { it.publicUri })
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = if (entries.all { it.isVideo }) "video/*" else if (entries.none { it.isVideo }) "image/*" else "*/*"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            clipData = ClipData.newUri(contentResolver, "media", uris[0]).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Share")) }
            .onFailure { toast(R.string.blackbox_gallery_share_failed) }
    }

    private fun exportSelected() {
        val entries = selectedEntries(); if (entries.isEmpty()) return
        showLoading()
        lifecycleScope.launch {
            val n = withContext(Dispatchers.IO) { entries.count { exportOne(it) } }
            hideLoading(); toast("Exported $n to phone gallery"); selected.clear(); updateSelectionUi(); applyFilter()
        }
    }

    private fun exportOne(e: BlackBoxMediaEntry): Boolean = try {
        val collection = if (e.isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, e.displayName ?: "lainbox-media")
            put(MediaStore.MediaColumns.MIME_TYPE, e.mimeType ?: if (e.isVideo) "video/mp4" else "image/jpeg")
            if (Build.VERSION.SDK_INT >= 29) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, if (e.isVideo) "Movies/LainBox" else "Pictures/LainBox")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = contentResolver.insert(collection, values) ?: return false
        contentResolver.openOutputStream(uri)?.use { out -> File(e.filePath).inputStream().use { it.copyTo(out) } }
            ?: return false
        if (Build.VERSION.SDK_INT >= 29) {
            values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        }
        true
    } catch (_: Throwable) { false }

    private fun deleteSelected() {
        val entries = selectedEntries(); if (entries.isEmpty()) return
        AlertDialog.Builder(this).setTitle("Delete ${entries.size} item(s)?")
            .setMessage("This permanently deletes them from the virtual gallery.")
            .setPositiveButton("Delete") { _, _ ->
                showLoading()
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        entries.forEach { BlackBoxMediaStore.delete(userId, it.privateUri, null, null) }
                    }
                    selected.clear(); hideLoading(); loadMedia(true)
                }
            }.setNegativeButton("Cancel", null).show()
    }

    private fun loadMedia(forceRescan: Boolean) {
        if (forceRescan) showLoading()
        lifecycleScope.launch {
            val entries = withContext(Dispatchers.IO) {
                if (forceRescan) BlackBoxMediaStore.rescanUser(userId)
                BlackBoxMediaStore.listMediaEntries(userId)
            }
            if (forceRescan) hideLoading()
            all = entries
            selected.retainAll(entries.map { it.id }.toSet())
            applyFilter()
        }
    }

    private fun applyFilterCount() {
        val shown = adapter.itemCount
        viewBinding.countView.text = "$shown of ${all.size} item(s)" +
            (album?.let { " · $it" } ?: "")
    }

    private fun applyFilter() {
        val q = viewBinding.searchView.text?.toString()?.trim()?.lowercase().orEmpty()
        val favs = GalleryFavorites.ids(this, userId)
        var list = all.filter { e ->
            (when (filter) { 1 -> !e.isVideo; 2 -> e.isVideo; 3 -> e.id in favs; else -> true }) &&
            (album == null || e.bucketDisplayName == album) &&
            (q.isEmpty() || (e.displayName?.lowercase()?.contains(q) == true) ||
                (e.bucketDisplayName?.lowercase()?.contains(q) == true))
        }
        list = when (sort) {
            1 -> list.sortedBy { it.dateAdded }
            2 -> list.sortedBy { it.displayName?.lowercase() ?: "" }
            3 -> list.sortedByDescending { it.size }
            else -> list.sortedByDescending { it.dateAdded }
        }
        adapter.favoriteIds = favs
        adapter.selectedIds = selected.toSet()
        adapter.submit(list)
        viewBinding.emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        if (selected.isEmpty()) applyFilterCount() else updateSelectionUi()
    }

    companion object {
        fun start(context: Context, userId: Int) {
            context.startActivity(Intent(context, BlackBoxGalleryActivity::class.java).putExtra("userID", userId))
        }
    }
}
