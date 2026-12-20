package com.onebitmonochrome.blacksbbox.util

import android.content.Context
import android.provider.Settings
import android.view.View
import android.view.animation.PathInterpolator

/**
 * Material 3 motion helpers.
 *
 * All helpers respect the system animator duration scale: when the user has
 * animations turned off (duration scale 0) views are placed in their final
 * state immediately instead of being animated.
 */
object Motion {

    /** M3 emphasized easing: cubic-bezier(0.2, 0, 0, 1). */
    val emphasized = PathInterpolator(0.2f, 0f, 0f, 1f)

    /** M3 emphasized decelerate: cubic-bezier(0.05, 0.7, 0.1, 1). */
    val emphasizedDecelerate = PathInterpolator(0.05f, 0.7f, 0.1f, 1f)

    /** M3 emphasized accelerate: cubic-bezier(0.3, 0, 0.8, 0.15). */
    val emphasizedAccelerate = PathInterpolator(0.3f, 0f, 0.8f, 0.15f)

    const val DURATION_SHORT = 200L
    const val DURATION_MEDIUM = 320L
    const val DURATION_LONG = 450L

    // Cached: this is called on every touch event / bind, and a
    // Settings.Global read is a ContentResolver IPC each time.
    @Volatile private var cachedEnabled: Boolean = true
    @Volatile private var cachedAtMs: Long = 0L

    fun animationsEnabled(context: Context): Boolean {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - cachedAtMs < 5000L) return cachedEnabled
        val enabled = try {
            Settings.Global.getFloat(
                context.contentResolver,
                Settings.Global.ANIMATOR_DURATION_SCALE,
                1f
            ) > 0f
        } catch (_: Exception) {
            true
        }
        cachedEnabled = enabled
        cachedAtMs = now
        return enabled
    }

    /** Fade + rise + settle-in scale, M3 "fade through"-style entrance. */
    fun View.fadeSlideIn(delayMs: Long = 0L, durationMs: Long = DURATION_MEDIUM) {
        animate().cancel()
        if (!animationsEnabled(context)) {
            alpha = 1f
            translationY = 0f
            scaleX = 1f
            scaleY = 1f
            return
        }
        alpha = 0f
        translationY = 28f
        scaleX = 0.97f
        scaleY = 0.97f
        animate()
            .alpha(1f)
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .setStartDelay(delayMs)
            .setDuration(durationMs)
            .setInterpolator(emphasizedDecelerate)
            .start()
    }

    /** Playful pop used for FABs and long-pressed app cards. */
    fun View.popIn(delayMs: Long = 0L) {
        animate().cancel()
        if (!animationsEnabled(context)) {
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
            return
        }
        alpha = 0f
        scaleX = 0.6f
        scaleY = 0.6f
        animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setStartDelay(delayMs)
            .setDuration(DURATION_LONG)
            .setInterpolator(emphasized)
            .start()
    }

    /** Subtle press feedback; returns false so clicks/long-clicks still fire. */
    fun View.installPressScale() {
        setOnTouchListener { v, event ->
            if (animationsEnabled(v.context)) {
                when (event.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN ->
                        v.animate().scaleX(0.94f).scaleY(0.94f)
                            .setDuration(120L)
                            .setInterpolator(emphasizedAccelerate)
                            .start()
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(DURATION_SHORT)
                            .setInterpolator(emphasizedDecelerate)
                            .start()
                }
            }
            false
        }
    }

    fun View.cancelMotion() {
        animate().cancel()
    }
}
