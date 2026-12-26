package com.onebitmonochrome.blacksbbox.view.patch

import android.content.Context
import android.content.res.Configuration
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import com.google.android.material.switchmaterial.SwitchMaterial

/**
 * Shared Discovery style, adapted to the phone theme: dark cards
 * (#0B0D10 / #15181E) in dark mode, light Google-style cards in light
 * mode. Call [apply] with the activity context before reading colors;
 * every builder below calls it too.
 */
object LainUi {
    private var dark: Boolean = true

    fun apply(context: Context) {
        dark = (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    val BG: Int get() = if (dark) Color.rgb(11, 13, 16) else Color.rgb(248, 250, 253)
    val CARD: Int get() = if (dark) Color.rgb(21, 24, 30) else Color.rgb(255, 255, 255)
    val CARD_INNER: Int get() = if (dark) Color.rgb(38, 42, 50) else Color.rgb(240, 244, 249)
    val PILL_BG: Int get() = if (dark) Color.rgb(28, 32, 39) else Color.rgb(233, 238, 246)
    val PILL_SEL: Int get() = if (dark) Color.rgb(47, 54, 70) else Color.rgb(211, 227, 253)
    val STROKE: Int get() = if (dark) Color.rgb(58, 63, 71) else Color.rgb(196, 199, 197)
    val TEXT: Int get() = if (dark) Color.rgb(232, 235, 240) else Color.rgb(31, 31, 31)
    val MUTED: Int get() = if (dark) Color.rgb(154, 160, 170) else Color.rgb(68, 71, 70)
    val BLUE: Int get() = if (dark) Color.rgb(10, 77, 140) else Color.rgb(11, 87, 208)
    val ACCENT: Int get() = if (dark) Color.rgb(77, 157, 224) else Color.rgb(11, 87, 208)
    val SWITCH_ON: Int get() = if (dark) Color.rgb(27, 111, 184) else Color.rgb(11, 87, 208)

    /** Smooth entrance: fade + slight rise, respecting animator scale. */
    fun enter(view: View, delayMs: Long = 0L) {
        val scale = try {
            android.provider.Settings.Global.getFloat(
                view.context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        } catch (_: Exception) { 1f }
        if (scale <= 0f) return
        view.alpha = 0f
        view.translationY = dp(view.context, 14).toFloat()
        view.animate().alpha(1f).translationY(0f)
            .setStartDelay(delayMs).setDuration(320L)
            .setInterpolator(android.view.animation.PathInterpolator(0.05f, 0.7f, 0.1f, 1f))
            .start()
    }

    private fun stateList(checked: Int, unchecked: Int): ColorStateList =
        ColorStateList(
            arrayOf(
                intArrayOf(-android.R.attr.state_enabled),
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            ),
            intArrayOf(STROKE, checked, unchecked)
        )

    /** Enabled = blue/white, disabled = muted, for any option control. */
    fun styleOption(view: CompoundButton) {
        view.setTextColor(stateList(TEXT, MUTED))
        when (view) {
            is SwitchMaterial -> {
                view.thumbTintList = stateList(Color.WHITE, MUTED)
                view.trackTintList = stateList(SWITCH_ON, CARD_INNER)
                // Material 1.12 SwitchMaterial has no thumbIconTintList
                // setter; thumb icon tint comes from the theme style.
            }
            is SwitchCompat -> {
                view.thumbTintList = stateList(Color.WHITE, MUTED)
                view.trackTintList = stateList(SWITCH_ON, CARD_INNER)
            }
            is Switch -> {
                view.thumbTintList = stateList(Color.WHITE, MUTED)
                view.trackTintList = stateList(SWITCH_ON, CARD_INNER)
            }
            else -> view.buttonTintList = stateList(ACCENT, MUTED)
        }
    }

    fun dp(context: Context, value: Int): Int =
        (value * context.resources.displayMetrics.density).toInt()

    fun round(context: Context, color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(color)
        }

    fun outline(context: Context, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setColor(Color.TRANSPARENT)
            setStroke(dp(context, 1), STROKE)
        }

    fun card(context: Context): LinearLayout { apply(context); return LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = round(context, CARD, 24)
        setPadding(dp(context, 20), dp(context, 20), dp(context, 20), dp(context, 20))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 16) }
        layoutTransition = android.animation.LayoutTransition().apply {
            enableTransitionType(android.animation.LayoutTransition.CHANGING)
            setDuration(220L)
        }
        enter(this)
    } }

    fun topBar(
        context: Context, title: String, onBack: () -> Unit,
        vararg actions: Pair<String, () -> Unit>
    ): LinearLayout {
        apply(context)
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        bar.addView(icon(context, "←", onBack))
        bar.addView(TextView(context).apply {
            text = title
            textSize = 22f
            setTextColor(TEXT)
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        for ((glyph, action) in actions) bar.addView(icon(context, glyph, action))
        return bar
    }

    fun icon(context: Context, glyph: String, onClick: () -> Unit): TextView =
        TextView(context).apply {
            text = glyph
            textSize = 20f
            gravity = Gravity.CENTER
            setTextColor(TEXT)
            layoutParams = LinearLayout.LayoutParams(dp(context, 46), dp(context, 52))
            isClickable = true
            setOnClickListener { onClick() }
        }

    fun headerCard(context: Context, title: String, subtitle: String): LinearLayout {
        val card = card(context)
        val inner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        inner.addView(TextView(context).apply {
            text = "◎"
            textSize = 26f
            gravity = Gravity.CENTER
            setTextColor(MUTED)
            background = round(context, CARD_INNER, 28)
            layoutParams = LinearLayout.LayoutParams(dp(context, 56), dp(context, 56))
        })
        val texts = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(context, 16), 0, 0, 0)
        }
        texts.addView(TextView(context).apply {
            text = title; textSize = 20f; setTextColor(TEXT)
            setTypeface(typeface, Typeface.BOLD)
        })
        texts.addView(TextView(context).apply {
            text = subtitle; textSize = 14f; setTextColor(MUTED)
            setPadding(0, dp(context, 4), 0, 0)
        })
        inner.addView(texts)
        card.addView(inner)
        return card
    }

    /** Recursively restyle an existing programmatic view tree in place. */
    fun styleTree(context: Context, view: View) {
        apply(context)
        when (view) {
            is Button -> {
                view.background = round(context, BLUE, 12)
                view.setTextColor(Color.WHITE)
                view.isAllCaps = false
                view.stateListAnimator = null
                view.setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN ->
                            v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(110L).start()
                        android.view.MotionEvent.ACTION_UP,
                        android.view.MotionEvent.ACTION_CANCEL ->
                            v.animate().scaleX(1f).scaleY(1f).setDuration(200L).start()
                    }
                    false
                }
                view.setPadding(dp(context, 16), dp(context, 10),
                    dp(context, 16), dp(context, 10))
                (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                    if (it.topMargin == 0) it.topMargin = dp(context, 8)
                }
            }
            is CompoundButton -> styleOption(view)
            is EditText -> {
                view.background = outline(context, 12)
                view.setTextColor(TEXT)
                view.setHintTextColor(MUTED)
                view.setPadding(dp(context, 16), dp(context, 14),
                    dp(context, 16), dp(context, 14))
            }
            is Spinner -> {
                view.background = outline(context, 12)
                view.setPadding(dp(context, 12), dp(context, 10),
                    dp(context, 12), dp(context, 10))
            }
            is ProgressBar -> {
                view.progressTintList = ColorStateList.valueOf(BLUE)
                view.progressBackgroundTintList =
                    ColorStateList.valueOf(CARD_INNER)
                view.indeterminateTintList = ColorStateList.valueOf(BLUE)
            }
            is TextView -> {
                // Keep explicit accent/error colors; default text -> palette.
                val c = view.currentTextColor
                if (c == Color.BLACK || c == -16777216) view.setTextColor(TEXT)
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) styleTree(context, view.getChildAt(i))
        }
    }
}
