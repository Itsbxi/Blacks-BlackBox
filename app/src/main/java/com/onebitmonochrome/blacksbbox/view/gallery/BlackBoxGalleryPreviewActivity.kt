package com.onebitmonochrome.blacksbbox.view.gallery

import android.content.Context
import android.content.ClipData
import android.content.Intent
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Bundle
import android.widget.MediaController
import android.view.ScaleGestureDetector
import android.view.MotionEvent
import android.content.ContentValues
import android.os.Build
import android.provider.MediaStore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.databinding.ActivityBlackboxGalleryPreviewBinding
import com.onebitmonochrome.blacksbbox.util.inflate
import com.onebitmonochrome.blacksbbox.util.toast
import com.onebitmonochrome.blacksbbox.view.base.LoadingActivity
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.media.BlackBoxMediaEntry
import top.niunaijun.blackbox.media.BlackBoxMediaStore

class BlackBoxGalleryPreviewActivity : LoadingActivity() {

    private val viewBinding: ActivityBlackboxGalleryPreviewBinding by inflate()
    private val userId by lazy { intent.getIntExtra(EXTRA_USER_ID, 0) }
    private val mediaId by lazy { intent.getLongExtra(EXTRA_MEDIA_ID, -1L) }
    private var currentEntry: BlackBoxMediaEntry? = null
    private var ids: LongArray = longArrayOf()
    private var index: Int = 0
    private var zoom = 1f

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(viewBinding.root)
        initToolbar(viewBinding.toolbarLayout.toolbar, R.string.blackbox_gallery_title, true)
        ids = intent.getLongArrayExtra(EXTRA_IDS) ?: longArrayOf(mediaId)
        index = ids.indexOf(mediaId).coerceAtLeast(0)
        initActions()
        initZoom()
        loadEntry()
    }

    private fun initActions() {
        viewBinding.openGuestGalleryButton.setOnClickListener {
            if (!BlackBoxGuestGalleryInstaller.launch(this, userId)) {
                toast(R.string.blackbox_gallery_open_guest_failed)
            }
        }
        viewBinding.prevButton.setOnClickListener { move(-1) }
        viewBinding.nextButton.setOnClickListener { move(1) }
        viewBinding.favoriteButton.setOnClickListener {
            val e = currentEntry ?: return@setOnClickListener
            val fav = GalleryFavorites.toggle(this, userId, e.id)
            viewBinding.favoriteButton.text = if (fav) "★ Favorited" else "☆ Favorite"
        }
        viewBinding.detailsButton.setOnClickListener { showDetails() }
        viewBinding.exportButton.setOnClickListener { exportCurrent() }
        viewBinding.shareOutsideButton.setOnClickListener { shareOutside() }
        viewBinding.shareButton.setOnClickListener {
            shareInsideBlackBox()
        }
        viewBinding.deleteButton.setOnClickListener {
            val entry = currentEntry ?: return@setOnClickListener
            AlertDialog.Builder(this).setTitle("Delete this item?")
                .setPositiveButton("Delete") { _, _ -> deleteEntry(entry) }
                .setNegativeButton("Cancel", null).show()
        }
    }

    private fun loadEntry() {
        showLoading()
        lifecycleScope.launch {
            val entry = withContext(Dispatchers.IO) {
                BlackBoxMediaStore.getEntry(userId, ids.getOrElse(index) { mediaId })
            }
            hideLoading()
            if (entry == null) {
                toast(R.string.blackbox_gallery_item_missing)
                finish()
                return@launch
            }
            currentEntry = entry
            bindEntry(entry)
        }
    }

    private fun bindEntry(entry: BlackBoxMediaEntry) {
        viewBinding.toolbarLayout.toolbar.subtitle = BlackBoxGalleryUserPicker.subtitleForUser(userId) +
            " · ${index + 1}/${ids.size}"
        viewBinding.toolbarLayout.toolbar.title = entry.displayName ?: getString(R.string.blackbox_gallery_title)
        viewBinding.favoriteButton.text =
            if (entry.id in GalleryFavorites.ids(this, userId)) "★ Favorited" else "☆ Favorite"
        zoom = 1f; viewBinding.imageView.scaleX = 1f; viewBinding.imageView.scaleY = 1f
        viewBinding.imageView.translationX = 0f; viewBinding.imageView.translationY = 0f
        if (entry.isVideo) {
            viewBinding.imageView.visibility = android.view.View.GONE
            viewBinding.videoView.visibility = android.view.View.VISIBLE
            viewBinding.videoView.setMediaController(MediaController(this).also { controller ->
                controller.setAnchorView(viewBinding.videoView)
            })
            viewBinding.videoView.setVideoURI(Uri.fromFile(File(entry.filePath)))
            viewBinding.videoView.start()
        } else {
            viewBinding.videoView.stopPlayback()
            viewBinding.videoView.visibility = android.view.View.GONE
            viewBinding.imageView.visibility = android.view.View.VISIBLE
            viewBinding.imageView.setImageURI(Uri.fromFile(File(entry.filePath)))
        }
    }


    private fun move(delta: Int) {
        if (ids.isEmpty()) return
        index = (index + delta + ids.size) % ids.size
        viewBinding.videoView.stopPlayback()
        loadEntry()
    }

    private fun deleteEntry(entry: BlackBoxMediaEntry) {
        showLoading()
        lifecycleScope.launch {
            val deleted = withContext(Dispatchers.IO) {
                BlackBoxMediaStore.delete(userId, entry.privateUri, null, null) > 0
            }
            hideLoading()
            if (deleted) {
                ids = ids.filter { it != entry.id }.toLongArray()
                if (ids.isEmpty()) { setResult(RESULT_OK); finish() }
                else { index = index.coerceAtMost(ids.size - 1); loadEntry() }
            } else toast(R.string.blackbox_gallery_delete_failed)
        }
    }

    private fun showDetails() {
        val e = currentEntry ?: return
        val fmt = SimpleDateFormat("dd MMM yyyy HH:mm", Locale.getDefault())
        val text = listOf(
            "Name: ${e.displayName}",
            "Album: ${e.bucketDisplayName ?: "-"}",
            "Type: ${e.mimeType ?: if (e.isVideo) "video" else "image"}",
            "Size: ${e.size / 1000} KB",
            "Dimensions: ${e.width} x ${e.height}",
            if (e.isVideo) "Duration: ${e.duration / 1000}s" else null,
            "Added: ${fmt.format(Date(e.dateAdded * 1000))}",
            "Path: ${e.relativePath ?: e.filePath}"
        ).filterNotNull().joinToString("\n")
        AlertDialog.Builder(this).setTitle("Details").setMessage(text)
            .setPositiveButton("OK", null).show()
    }

    private fun exportCurrent() {
        val e = currentEntry ?: return
        showLoading()
        lifecycleScope.launch {
            val ok = withContext(Dispatchers.IO) {
                try {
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
                    val uri = contentResolver.insert(collection, values) ?: return@withContext false
                    contentResolver.openOutputStream(uri)?.use { out ->
                        File(e.filePath).inputStream().use { it.copyTo(out) }
                    } ?: return@withContext false
                    if (Build.VERSION.SDK_INT >= 29) {
                        values.clear(); values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                        contentResolver.update(uri, values, null, null)
                    }
                    true
                } catch (_: Throwable) { false }
            }
            hideLoading(); toast(if (ok) "Exported to phone gallery" else "Export failed")
        }
    }

    private fun shareOutside() {
        val e = currentEntry ?: return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = e.mimeType ?: if (e.isVideo) "video/*" else "image/*"
            putExtra(Intent.EXTRA_STREAM, e.publicUri)
            clipData = ClipData.newUri(contentResolver, e.displayName ?: "media", e.publicUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runCatching { startActivity(Intent.createChooser(intent, "Share")) }
            .onFailure { toast(R.string.blackbox_gallery_share_failed) }
    }

    private fun initZoom() {
        val detector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                zoom = (zoom * d.scaleFactor).coerceIn(1f, 5f)
                viewBinding.imageView.scaleX = zoom; viewBinding.imageView.scaleY = zoom
                return true
            }
        })
        var lastX = 0f; var lastY = 0f; var lastTap = 0L
        viewBinding.imageView.setOnTouchListener { v, ev ->
            detector.onTouchEvent(ev)
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    lastX = ev.rawX; lastY = ev.rawY
                    val now = System.currentTimeMillis()
                    if (now - lastTap < 300) {
                        zoom = if (zoom > 1f) 1f else 2.5f
                        v.scaleX = zoom; v.scaleY = zoom
                        v.translationX = 0f; v.translationY = 0f
                    }
                    lastTap = now
                }
                MotionEvent.ACTION_MOVE -> if (zoom > 1f && ev.pointerCount == 1) {
                    v.translationX += ev.rawX - lastX; v.translationY += ev.rawY - lastY
                    lastX = ev.rawX; lastY = ev.rawY
                }
                MotionEvent.ACTION_UP -> if (zoom <= 1f) {
                    val dx = ev.rawX - lastX
                    if (dx > 120) move(-1) else if (dx < -120) move(1)
                }
            }
            true
        }
        viewBinding.videoView.setOnClickListener {
            if (viewBinding.videoView.isPlaying) viewBinding.videoView.pause() else viewBinding.videoView.start()
        }
    }

    private fun shareInsideBlackBox() {
        val entry = currentEntry ?: return
        val mimeType = entry.mimeType ?: if (entry.isVideo) "video/*" else "image/*"
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_STREAM, entry.publicUri)
            clipData = ClipData.newUri(contentResolver, entry.displayName ?: "media", entry.publicUri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }

        val targets = findShareTargets(shareIntent, mimeType)

        if (targets.isEmpty()) {
            toast(R.string.blackbox_gallery_share_no_targets)
            return
        }

        AlertDialog.Builder(this)
            .setTitle(R.string.blackbox_gallery_share_to_app)
            .setItems(targets.map { resolveLabel(it) }.toTypedArray()) { _, which ->
                startShareTarget(shareIntent, targets[which])
            }
            .show()
    }

    private fun findShareTargets(baseIntent: Intent, mimeType: String): List<ResolveInfo> {
        val candidateTypes = linkedSetOf(
            mimeType,
            if (mimeType.startsWith("video/")) "video/*" else "image/*",
            "*/*"
        )
        val byComponent = linkedMapOf<String, ResolveInfo>()
        candidateTypes.forEach { type ->
            val intent = Intent(baseIntent).apply { this.type = type }
            BlackBoxCore.getBPackageManager()
                .queryIntentActivities(intent, 0, type, userId)
                .orEmpty()
                .filter { it.activityInfo != null }
                .forEach { resolveInfo ->
                    val info = resolveInfo.activityInfo
                    byComponent["${info.packageName}/${info.name}"] = resolveInfo
                }
        }
        return byComponent.values.sortedBy { resolveLabel(it).lowercase() }
    }

    private fun startShareTarget(baseIntent: Intent, target: ResolveInfo) {
        val info = target.activityInfo ?: return
        val intent = Intent(baseIntent).apply {
            setClassName(info.packageName, info.name)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        try {
            BlackBoxCore.get().startActivity(intent, userId)
        } catch (e: Exception) {
            toast(R.string.blackbox_gallery_share_failed)
        }
    }

    private fun resolveLabel(resolveInfo: ResolveInfo): String {
        return try {
            resolveInfo.loadLabel(BlackBoxCore.getPackageManager())?.toString()
        } catch (e: Exception) {
            null
        } ?: resolveInfo.activityInfo?.packageName ?: getString(R.string.blackbox_gallery_share_to_app)
    }

    companion object {
        private const val EXTRA_USER_ID = "extra_user_id"
        private const val EXTRA_MEDIA_ID = "extra_media_id"
        private const val EXTRA_IDS = "extra_ids"

        fun intentFor(context: Context, userId: Int, mediaId: Long, ids: LongArray = longArrayOf(mediaId)): Intent {
            return Intent(context, BlackBoxGalleryPreviewActivity::class.java)
                .putExtra(EXTRA_USER_ID, userId)
                .putExtra(EXTRA_MEDIA_ID, mediaId)
                .putExtra(EXTRA_IDS, ids)
        }
    }
}
