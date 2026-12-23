package com.onebitmonochrome.blacksbbox.view.gallery

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.media.ThumbnailUtils
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.onebitmonochrome.blacksbbox.databinding.ItemBlackboxGalleryMediaBinding
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import top.niunaijun.blackbox.media.BlackBoxMediaEntry

class BlackBoxGalleryAdapter(
    private val onClicked: (BlackBoxMediaEntry) -> Unit,
    private val onLongClicked: (BlackBoxMediaEntry) -> Unit = {}
) : RecyclerView.Adapter<BlackBoxGalleryAdapter.MediaViewHolder>() {

    private val items = mutableListOf<BlackBoxMediaEntry>()
    var selectedIds: Set<Long> = emptySet()
    var favoriteIds: Set<Long> = emptySet()

    fun submit(entries: List<BlackBoxMediaEntry>) {
        items.clear(); items.addAll(entries); notifyDataSetChanged()
    }
    fun entries(): List<BlackBoxMediaEntry> = items.toList()

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): MediaViewHolder =
        MediaViewHolder(ItemBlackboxGalleryMediaBinding.inflate(LayoutInflater.from(parent.context), parent, false))

    override fun onBindViewHolder(holder: MediaViewHolder, position: Int) {
        val e = items[position]
        holder.bind(e, e.id in selectedIds, e.id in favoriteIds, onClicked, onLongClicked)
    }

    override fun getItemCount(): Int = items.size

    class MediaViewHolder(private val binding: ItemBlackboxGalleryMediaBinding) :
        RecyclerView.ViewHolder(binding.root) {

        fun bind(entry: BlackBoxMediaEntry, selected: Boolean, favorite: Boolean,
                 onClicked: (BlackBoxMediaEntry) -> Unit,
                 onLongClicked: (BlackBoxMediaEntry) -> Unit) {
            binding.fileNameView.text = (if (favorite) "★ " else "") + (entry.displayName ?: "media")
            binding.metaView.text = meta(entry)
            binding.videoBadge.visibility = if (entry.isVideo) View.VISIBLE else View.GONE
            binding.videoBadge.text = if (entry.isVideo) "▶ " + duration(entry.duration) else ""
            binding.selectedBadge.visibility = if (selected) View.VISIBLE else View.GONE
            binding.root.alpha = if (selected) 0.75f else 1f
            binding.root.setOnClickListener { onClicked(entry) }
            binding.root.setOnLongClickListener { onLongClicked(entry); true }
            loadThumbnailAsync(entry)
        }

        private fun loadThumbnailAsync(entry: BlackBoxMediaEntry) {
            val key = entry.filePath + ":" + entry.dateModified
            binding.thumbnailView.tag = key
            cache.get(key)?.let { binding.thumbnailView.setImageBitmap(it); return }
            binding.thumbnailView.setImageBitmap(null)
            executor.execute {
                val bmp = loadThumbnail(entry) ?: return@execute
                cache.put(key, bmp)
                binding.thumbnailView.post {
                    if (binding.thumbnailView.tag == key) binding.thumbnailView.setImageBitmap(bmp)
                }
            }
        }

        private fun loadThumbnail(entry: BlackBoxMediaEntry): Bitmap? {
            val file = File(entry.filePath)
            if (!file.exists()) return null
            return try {
                if (entry.isVideo) {
                    @Suppress("DEPRECATION")
                    ThumbnailUtils.createVideoThumbnail(file.absolutePath, MediaStore.Images.Thumbnails.MINI_KIND)
                } else {
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, bounds)
                    var sample = 1
                    while (bounds.outWidth / (sample * 2) >= 320 && bounds.outHeight / (sample * 2) >= 320) sample *= 2
                    val bmp = BitmapFactory.decodeFile(file.absolutePath,
                        BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
                    rotateByExif(file, bmp)
                }
            } catch (_: Throwable) { null }
        }

        private fun rotateByExif(file: File, bmp: Bitmap): Bitmap {
            if (Build.VERSION.SDK_INT < 24) return bmp
            return try {
                val deg = when (ExifInterface(file.absolutePath)
                    .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                    else -> 0f
                }
                if (deg == 0f) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height,
                    Matrix().apply { postRotate(deg) }, true)
            } catch (_: Throwable) { bmp }
        }

        private fun meta(e: BlackBoxMediaEntry): String {
            val date = SimpleDateFormat("dd MMM yyyy", Locale.getDefault())
                .format(Date(if (e.dateTaken > 0) e.dateTaken else e.dateAdded * 1000))
            val size = when {
                e.size >= 1_000_000 -> String.format(Locale.US, "%.1f MB", e.size / 1_000_000.0)
                e.size >= 1000 -> "${e.size / 1000} KB"
                else -> "${e.size} B"
            }
            val album = e.bucketDisplayName?.takeIf { it.isNotBlank() }
            return listOfNotNull(date, size, album).joinToString(" · ")
        }

        private fun duration(ms: Long): String {
            val s = ms / 1000
            return String.format(Locale.US, "%d:%02d", s / 60, s % 60)
        }
    }

    companion object {
        private val executor = Executors.newFixedThreadPool(3)
        private val cache = LruCache<String, Bitmap>(64)
    }
}
