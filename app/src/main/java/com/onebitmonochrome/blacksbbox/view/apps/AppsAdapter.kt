package com.onebitmonochrome.blacksbbox.view.apps

import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import cbfg.rvadapter.RVHolder
import cbfg.rvadapter.RVHolderFactory
import com.onebitmonochrome.blacksbbox.R
import com.onebitmonochrome.blacksbbox.bean.AppInfo
import com.onebitmonochrome.blacksbbox.databinding.ItemAppBinding
import com.onebitmonochrome.blacksbbox.util.Motion.installPressScale
import android.util.Log
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.Color
import android.util.LruCache
import androidx.recyclerview.widget.RecyclerView



class AppsAdapter : RVHolderFactory() {
    
    companion object {
        private const val TAG = "AppsAdapter"
        private const val MAX_ICON_SIZE = 96 
        private val DEFAULT_ICON_COLOR = Color.parseColor("#CCCCCC")
        // Scaled icons cached per package: scaling a bitmap on every
        // RecyclerView bind (main thread) was a scroll-jank hotspot.
        val iconCache = LruCache<String, Drawable>(128)
    }

    override fun createViewHolder(parent: ViewGroup?, viewType: Int, item: Any): RVHolder<out Any> {
        return try {
            AppsVH(inflate(R.layout.item_app, parent))
        } catch (e: Exception) {
            Log.e(TAG, "Error creating ViewHolder: ${e.message}")
            
            FallbackAppsVH(inflate(R.layout.item_app, parent))
        }
    }

    class AppsVH(itemView: View) : RVHolder<AppInfo>(itemView) {
        val binding = ItemAppBinding.bind(itemView)
        // One placeholder per holder instead of a fresh ColorDrawable
        // on every bind of an icon-less app.
        private val defaultIcon: Drawable = ColorDrawable(DEFAULT_ICON_COLOR)

        init {
            try {
                itemView.installPressScale()
                binding.icon.scaleType = ImageView.ScaleType.CENTER_CROP
                
            } catch (e: Exception) {
                Log.e(TAG, "Error initializing ViewHolder: ${e.message}")
            }
        }

        override fun setContent(item: AppInfo, isSelected: Boolean, payload: Any?) {
            try {
                
                setIconSafely(item.icon, item.packageName)

                // Assigning text/visibility unconditionally forces a
                // relayout pass even when a recycled holder already
                // shows the same values.
                val name = item.name ?: "Unknown App"
                if (binding.name.text?.equals(name) != true) {
                    binding.name.text = name
                }
                val cornerVisibility =
                    if (item.isXpModule) View.VISIBLE else View.INVISIBLE
                if (binding.cornerLabel.visibility != cornerVisibility) {
                    binding.cornerLabel.visibility = cornerVisibility
                }

                // Recycled holders must not keep a press/entrance
                // transform. itemView.animate() allocates a
                // ViewPropertyAnimator, so only touch it when a
                // transform is actually in flight.
                if (itemView.scaleX != 1f || itemView.scaleY != 1f ||
                    itemView.alpha != 1f || itemView.translationY != 0f
                ) {
                    itemView.animate().cancel()
                    itemView.scaleX = 1f
                    itemView.scaleY = 1f
                    itemView.alpha = 1f
                    itemView.translationY = 0f
                }
                
            } catch (e: Exception) {
                Log.e(TAG, "Error setting content for ${item.packageName}: ${e.message}")
                setSafeDefaults()
            }
        }

        private fun setIconSafely(icon: Drawable?, packageName: String) {
            try {
                if (icon != null) {
                    val optimizedIcon = iconCache.get(packageName)
                        ?: optimizeIcon(icon).also {
                            iconCache.put(packageName, it)
                        }
                    if (binding.icon.drawable !== optimizedIcon) {
                        binding.icon.setImageDrawable(optimizedIcon)
                    }
                } else if (binding.icon.drawable !== defaultIcon) {
                    binding.icon.setImageDrawable(defaultIcon)
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to set icon for $packageName: ${e.message}")
                binding.icon.setImageDrawable(defaultIcon)
            }
        }

        private fun optimizeIcon(icon: Drawable): Drawable {
            return try {
                
                if (icon is BitmapDrawable) {
                    val bitmap = icon.bitmap
                    if (bitmap.width > MAX_ICON_SIZE || bitmap.height > MAX_ICON_SIZE) {
                        
                        val scaledBitmap = Bitmap.createScaledBitmap(
                            bitmap, MAX_ICON_SIZE, MAX_ICON_SIZE, true
                        )
                        BitmapDrawable(itemView.resources, scaledBitmap)
                    } else {
                        icon
                    }
                } else {
                    icon
                }
            } catch (e: Exception) {
                Log.w(TAG, "Error optimizing icon: ${e.message}")
                icon
            }
        }

        private fun setSafeDefaults() {
            try {
                binding.icon.setImageDrawable(defaultIcon)
                binding.name.text = "Unknown App"
                binding.cornerLabel.visibility = View.INVISIBLE
            } catch (e: Exception) {
                Log.e(TAG, "Error setting safe defaults: ${e.message}")
            }
        }
    }

    
    class FallbackAppsVH(itemView: View) : RVHolder<AppInfo>(itemView) {
        val binding = ItemAppBinding.bind(itemView)
        private val defaultIcon: Drawable = ColorDrawable(DEFAULT_ICON_COLOR)

        override fun setContent(item: AppInfo, isSelected: Boolean, payload: Any?) {
            try {
                
                binding.icon.setImageDrawable(defaultIcon)
                binding.name.text = item.name ?: "Unknown App"
                binding.cornerLabel.visibility = View.INVISIBLE
            } catch (e: Exception) {
                Log.e(TAG, "Error in fallback ViewHolder: ${e.message}")
            }
        }
    }
}