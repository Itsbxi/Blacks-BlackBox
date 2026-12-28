package com.onebitmonochrome.blacksbbox.view.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.view.View
import android.view.animation.LinearInterpolator
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** Pastel card with soft blob shapes bleeding off the corners (Orion style). */
class BlobDrawable(
    private val base: Int, private val blob: Int,
    private val radiusPx: Float, private val stroke: Int = 0,
    private val animated: Boolean = false
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var phase = 0f
    private var animator: ValueAnimator? = null
    private fun ensureAnimator() {
        if (!animated || animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = 7000L; repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (callback == null) { cancel(); return@addUpdateListener }
                phase = it.animatedValue as Float; invalidateSelf()
            }
            start()
        }
    }
    override fun draw(canvas: Canvas) {
        ensureAnimator()
        val b = bounds
        val rect = RectF(b)
        val clip = Path().apply { addRoundRect(rect, radiusPx, radiusPx, Path.Direction.CW) }
        canvas.save()
        canvas.clipPath(clip)
        paint.color = base; paint.style = Paint.Style.FILL
        canvas.drawRect(rect, paint)
        paint.color = blob
        val w = b.width().toFloat(); val h = b.height().toFloat()
        // Scalloped watermark anchored bottom-right, clipped to card.
        val cx = b.right - w * 0.02f + sin(phase) * w * 0.03f
        val cy = b.bottom - h * 0.02f + cos(phase) * h * 0.03f
        val base = min(w, h) * (0.62f + 0.05f * sin(phase))
        val path = Path()
        for (i in 0..96) {
            val a = i / 96.0 * Math.PI * 2
            val r = base * (0.86f + (0.10f + 0.06f * sin(phase)) * cos(7 * a + phase).toFloat())
            val x = cx + r * cos(a).toFloat(); val y = cy + r * sin(a).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close(); canvas.drawPath(path, paint)
        canvas.drawCircle(b.right - w * 0.42f + cos(phase) * w * 0.04f, b.bottom + h * 0.22f + sin(phase) * h * 0.04f, min(w, h) * (0.36f + 0.03f * cos(phase)), paint)
        canvas.restore()
        if (stroke != 0) {
            paint.color = stroke; paint.style = Paint.Style.STROKE
            paint.strokeWidth = 2f
            canvas.drawRoundRect(RectF(b.left + 1f, b.top + 1f, b.right - 1f, b.bottom - 1f),
                radiusPx, radiusPx, paint)
        }
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/** Squircle/blob badge behind an icon glyph. */
class SquircleDrawable(
    private val color: Int, private val lobes: Int = 4,
    private val animated: Boolean = false
) : Drawable() {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private var phase = 0f
    private var animator: ValueAnimator? = null
    private fun ensureAnimator() {
        if (!animated || animator?.isRunning == true) return
        animator = ValueAnimator.ofFloat(0f, (Math.PI * 2).toFloat()).apply {
            duration = 5200L; repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener {
                if (callback == null) { cancel(); return@addUpdateListener }
                phase = it.animatedValue as Float; invalidateSelf()
            }
            start()
        }
    }
    override fun draw(canvas: Canvas) {
        ensureAnimator()
        val b = bounds
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val r = min(b.width(), b.height()) / 2f
        val path = Path()
        for (i in 0..72) {
            val a = i / 72.0 * Math.PI * 2
            val rr = r * (0.86f + (0.10f + 0.06f * sin(phase)) * cos(lobes * a + phase).toFloat())
            val x = cx + rr * cos(a).toFloat(); val y = cy + rr * sin(a).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        canvas.drawPath(path, paint)
    }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * Cute morphing loading shape: circle -> squircle -> flower -> star,
 * rotating and cycling Orion pastel colors.
 */
class MorphingLoaderView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var phase = 0f
    private var animator: ValueAnimator? = null
    private val colors = intArrayOf(
        Color.rgb(79, 75, 196), Color.rgb(14, 91, 113),
        Color.rgb(255, 128, 171), Color.rgb(105, 200, 140),
        Color.rgb(255, 183, 77))

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        animator?.cancel()
        animator = ValueAnimator.ofFloat(0f, 4f).apply {
            duration = 3200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { phase = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel(); animator = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(w: Int, h: Int) {
        val d = (56 * resources.displayMetrics.density).toInt()
        setMeasuredDimension(
            resolveSize(d, w), resolveSize(d, h))
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val base = min(width, height) / 2f * 0.82f
        val seg = phase.toInt() % 4
        var t = phase - phase.toInt()
        t = t * t * (3 - 2 * t) // smoothstep
        // lobe counts / depths per shape: circle, squircle, flower, star
        val lobes = floatArrayOf(0f, 4f, 7f, 5f)
        val depth = floatArrayOf(0f, 0.10f, 0.16f, 0.30f)
        val next = (seg + 1) % 4
        val rot = phase * (Math.PI / 2).toFloat()
        val c1 = colors[seg % colors.size]; val c2 = colors[next % colors.size]
        paint.color = blend(c1, c2, t)
        val path = Path()
        for (i in 0..96) {
            val a = i / 96.0 * Math.PI * 2
            val r1 = 1f - depth[seg] + depth[seg] * cos(lobes[seg] * a).toFloat()
            val r2 = 1f - depth[next] + depth[next] * cos(lobes[next] * a).toFloat()
            val r = base * (r1 + (r2 - r1) * t) * (0.92f + 0.08f * sin(phase * Math.PI).toFloat())
            val x = cx + r * cos(a + rot).toFloat()
            val y = cy + r * sin(a + rot).toFloat()
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        canvas.drawPath(path, paint)
        paint.color = Color.argb(200, 255, 255, 255)
        canvas.drawCircle(cx, cy, base * 0.16f, paint)
    }

    private fun blend(a: Int, b: Int, t: Float): Int = Color.rgb(
        (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(),
        (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
}

/**
 * Three-dot overflow icon that morphs into an X (progress 0..1):
 * dots slide/rotate into crossing strokes.
 */
class AnimatedDotsDrawable(private val color: Int, private val density: Float = 3f) : Drawable() {
    var progress: Float = 0f
        set(v) { field = v.coerceIn(0f, 1f); invalidateSelf() }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = color; strokeCap = Paint.Cap.ROUND
    }
    private var animator: ValueAnimator? = null

    /** Instantly back to three dots (menu closed / screen resumed). */
    fun reset() { animator?.cancel(); progress = 0f }

    fun animateTo(target: Float) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 280L
            interpolator = android.view.animation.OvershootInterpolator(1.4f)
            addUpdateListener { progress = it.animatedValue as Float }
            start()
        }
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        val unit = min(b.width(), b.height()).toFloat()
        val gap = unit * 0.30f
        val dotR = unit * 0.11f * (1f - progress * 0.35f)
        paint.style = Paint.Style.FILL
        // top/bottom dots travel to center while rotating around it
        val ang = progress * (Math.PI / 4).toFloat()
        for (i in -1..1) {
            val dy = i * gap * (1f - progress)
            val x = cx - sin(ang) * dy
            val y = cy + cos(ang) * dy
            canvas.drawCircle(x, y, dotR, paint)
        }
        if (progress > 0.05f) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = unit * 0.11f
            paint.alpha = (255 * progress).toInt()
            val arm = gap * progress
            canvas.drawLine(cx - arm, cy - arm, cx + arm, cy + arm, paint)
            canvas.drawLine(cx - arm, cy + arm, cx + arm, cy - arm, paint)
            paint.alpha = 255
        }
    }
    override fun getIntrinsicWidth(): Int = (24 * density).toInt()
    override fun getIntrinsicHeight(): Int = (24 * density).toInt()
    override fun setTint(tint: Int) { paint.color = tint; invalidateSelf() }
    override fun setAlpha(alpha: Int) { paint.alpha = alpha }
    override fun setColorFilter(cf: ColorFilter?) { paint.colorFilter = cf }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
