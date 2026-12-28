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
    /** material | orion_light | orion_dusk | orion_dark | orion_oled */
    var theme: String = "material"
        private set
    val orion: Boolean get() = theme.startsWith("orion")
    private var stagger = 0

    fun apply(context: Context) {
        dark = (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        theme = try {
            androidx.preference.PreferenceManager
                .getDefaultSharedPreferences(context)
                .getString("ui_theme", "material") ?: "material"
        } catch (_: Exception) { "material" }
        if (theme == "orion_light") dark = false
        if (theme.startsWith("orion") && theme != "orion_light") dark = true
    }

    private fun pal(light: Int, darkC: Int, dusk: Int, oled: Int): Int = when (theme) {
        "orion_light" -> light; "orion_dusk" -> dusk
        "orion_oled" -> oled; "orion_dark" -> darkC
        else -> if (dark) darkC else light
    }
    private fun rgb(r: Int, g: Int, b: Int) = Color.rgb(r, g, b)

    /** Orion-style vertical gradient background for a whole screen. */
    fun screenBackground(context: Context): GradientDrawable {
        apply(context)
        val colors = when (theme) {
            "orion_light" -> intArrayOf(rgb(238,242,255), rgb(248,250,255), rgb(255,243,248))
            "orion_dusk" -> intArrayOf(rgb(43,32,74), rgb(28,24,58), rgb(16,18,38))
            "orion_oled" -> intArrayOf(rgb(0,0,0), rgb(4,4,10), rgb(0,0,0))
            "orion_dark" -> intArrayOf(rgb(18,20,38), rgb(11,13,26), rgb(8,10,20))
            else -> intArrayOf(BG, BG)
        }
        return GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, colors)
    }

    /** Glass card: translucent gradient + hairline stroke. */
    fun glass(context: Context, radiusDp: Int = 28): GradientDrawable {
        apply(context)
        val colors = when (theme) {
            "orion_light" -> intArrayOf(Color.argb(235,255,255,255), Color.argb(215,240,244,255))
            "orion_dusk" -> intArrayOf(Color.argb(225,72,58,118), Color.argb(215,44,38,82))
            "orion_oled" -> intArrayOf(Color.argb(255,14,14,20), Color.argb(255,8,8,14))
            "orion_dark" -> intArrayOf(Color.argb(232,34,38,64), Color.argb(225,22,25,46))
            else -> intArrayOf(CARD, CARD)
        }
        return GradientDrawable(GradientDrawable.Orientation.TL_BR, colors).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(context, radiusDp).toFloat()
            setStroke(dp(context, 1), STROKE)
        }
    }

    val BG: Int get() = pal(rgb(248,250,253), rgb(13,15,30), rgb(28,24,58), rgb(0,0,0))
    val CARD: Int get() = pal(rgb(255,255,255), rgb(28,31,54), rgb(52,44,92), rgb(12,12,18))
    val CARD_INNER: Int get() = pal(rgb(238,242,255), rgb(42,46,76), rgb(70,60,116), rgb(24,24,32))
    val PILL_BG: Int get() = pal(rgb(233,238,255), rgb(36,40,68), rgb(62,52,104), rgb(20,20,28))
    val PILL_SEL: Int get() = pal(rgb(211,224,255), rgb(64,72,128), rgb(104,86,168), rgb(44,44,64))
    val STROKE: Int get() = pal(rgb(205,213,240), rgb(82,90,140), rgb(128,112,184), rgb(52,52,68))
    val TEXT: Int get() = pal(rgb(24,26,48), rgb(238,240,255), rgb(244,240,255), rgb(245,245,250))
    val MUTED: Int get() = pal(rgb(92,98,132), rgb(168,174,208), rgb(196,186,228), rgb(160,160,176))
    val BLUE: Int get() = if (orion) rgb(108,92,231) else if (dark) rgb(10,77,140) else rgb(11,87,208)
    val ACCENT: Int get() = if (orion) rgb(162,140,255) else if (dark) rgb(77,157,224) else rgb(11,87,208)
    val SWITCH_ON: Int get() = if (orion) rgb(108,92,231) else if (dark) rgb(27,111,184) else rgb(11,87,208)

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
        background = if (orion) glass(context, 28) else round(context, CARD, 24)
        setPadding(dp(context, 20), dp(context, 20), dp(context, 20), dp(context, 20))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 16) }
        layoutTransition = android.animation.LayoutTransition().apply {
            enableTransitionType(android.animation.LayoutTransition.CHANGING)
            setDuration(220L)
        }
        enter(this, (stagger++ % 8) * 45L)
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
                view.background = if (orion) GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(rgb(108,92,231), rgb(0,184,216))).apply { cornerRadius = dp(context, 16).toFloat() } else round(context, BLUE, 12)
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
