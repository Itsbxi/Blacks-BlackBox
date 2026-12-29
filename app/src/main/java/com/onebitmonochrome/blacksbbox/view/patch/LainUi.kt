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
    var theme: String = "orion_light"
        private set
    /** orion | ocean | forest | sunset | rose */
    var palette: String = "orion"
        private set
    val isDark: Boolean get() = dark
    val orion: Boolean get() = theme.startsWith("orion")
    private var stagger = 0

    fun apply(context: Context) {
        dark = (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        theme = try {
            val sp = androidx.preference.PreferenceManager
                .getDefaultSharedPreferences(context)
            palette = sp.getString("ui_palette", "orion") ?: "orion"
            sp.getString("ui_theme", "orion_light") ?: "orion_light"
        } catch (_: Exception) { "orion_light" }
        if (theme == "orion_light") dark = false
        if (theme.startsWith("orion") && theme != "orion_light") dark = true
    }

    /** Runtime theme overlay for XML/preference/dialog screens, so the
     *  chosen Lain variant + palette recolor the whole app, not only
     *  programmatic LainUi screens. Internal ids keep old names. */
    fun overlayRes(context: Context): IntArray {
        apply(context)
        val r = com.onebitmonochrome.blacksbbox.R.style::class.java
        fun id(name: String): Int = try { r.getField(name).getInt(null) }
            catch (_: Exception) { 0 }
        val base = when (theme) {
            "orion_light" -> id("ThemeOverlay_Lain_Light")
            "orion_dusk" -> id("ThemeOverlay_Lain_Dusk")
            "orion_dark" -> id("ThemeOverlay_Lain_Dark")
            "orion_oled" -> id("ThemeOverlay_Lain_OLED")
            else -> 0
        }
        val pal = when (palette) {
            "ocean" -> id("ThemeOverlay_Lain_PaletteOcean")
            "forest" -> id("ThemeOverlay_Lain_PaletteForest")
            "sunset" -> id("ThemeOverlay_Lain_PaletteSunset")
            "rose" -> id("ThemeOverlay_Lain_PaletteRose")
            else -> 0
        }
        return intArrayOf(base, pal).filter { it != 0 }.toIntArray()
    }

    /** Opposite/contrast color for icons on a background: dark glyphs
     *  on light themes, light glyphs on black/dark themes. */
    fun contrastOn(bg: Int): Int {
        val lum = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) +
            0.114 * Color.blue(bg)) / 255.0
        return if (lum > 0.55) Color.rgb(33, 29, 58) else Color.WHITE
    }
    val onBg: Int get() = contrastOn(BG)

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
            "orion_light" -> intArrayOf(rgb(250,248,255), rgb(253,251,255), rgb(250,248,255))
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

    val BG: Int get() = pal(rgb(250,248,255), rgb(18,16,38), rgb(28,24,58), rgb(0,0,0))
    val CARD: Int get() = pal(rgb(255,255,255), rgb(34,31,64), rgb(52,44,92), rgb(12,12,18))
    val CARD_INNER: Int get() = pal(rgb(239,237,244), rgb(48,44,84), rgb(70,60,116), rgb(24,24,32))
    val PILL_BG: Int get() = pal(rgb(239,237,244), rgb(42,38,76), rgb(62,52,104), rgb(20,20,28))
    val PILL_SEL: Int get() = BLUE
    val STROKE: Int get() = pal(rgb(225,220,240), rgb(82,90,140), rgb(128,112,184), rgb(52,52,68))
    val TEXT: Int get() = pal(rgb(33,29,58), rgb(238,240,255), rgb(244,240,255), rgb(245,245,250))
    val MUTED: Int get() = pal(rgb(107,103,133), rgb(168,174,208), rgb(196,186,228), rgb(160,160,176))
    val BLUE: Int get() = when (palette) {
        "ocean" -> rgb(14,116,144); "forest" -> rgb(33,96,54)
        "sunset" -> rgb(190,90,30); "rose" -> rgb(178,60,120)
        else -> rgb(79,75,196) }
    val ACCENT: Int get() = if (dark) rgb(178,168,255) else BLUE
    val SWITCH_ON: Int get() = BLUE
    /** Exact Orion pastel container/foreground pairs. */
    val PASTEL_BG = intArrayOf(0xFFD3E4FA.toInt(),0xFFE1D4FC.toInt(),0xFFCFEFF8.toInt(),0xFFFBE4CD.toInt(),0xFFCCF0F4.toInt(),0xFFD7F1DF.toInt(),0xFFF5D8F6.toInt())
    val PASTEL_FG = intArrayOf(0xFF174578.toInt(),0xFF4D2B7A.toInt(),0xFF0E5B71.toInt(),0xFF784819.toInt(),0xFF0D5B66.toInt(),0xFF216036.toInt(),0xFF7A247D.toInt())
    fun pastelFg(seed:Int):Int = if(dark) TEXT else PASTEL_FG[((seed%7)+7)%7]
    fun font(context:Context):Typeface? = try{ androidx.core.content.res.ResourcesCompat.getFont(context, com.onebitmonochrome.blacksbbox.R.font.space_grotesk) }catch(_:Throwable){null}
    /** Spring interpolator, damping ~0.72. */
    val spring = android.view.animation.Interpolator { x ->
        val d=0.72; val w=2*Math.PI*1.4
        (1-Math.exp(-d*w*x)*(Math.cos(w*Math.sqrt(1-d*d)*x)+d/Math.sqrt(1-d*d)*Math.sin(w*Math.sqrt(1-d*d)*x))).toFloat().coerceIn(0f,1.08f) }
    fun press(view:View){
        view.setOnTouchListener { v,e -> when(e.actionMasked){
            android.view.MotionEvent.ACTION_DOWN -> {
                if (prefBool(v.context, "haptic_feedback", true))
                    v.performHapticFeedback(
                        android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                v.animate().scaleX(0.97f).scaleY(0.97f).setDuration(120L).setInterpolator(spring).start() }
            android.view.MotionEvent.ACTION_UP -> {
                com.onebitmonochrome.blacksbbox.util.LainSounds
                    .play(v.context, "tap")
                v.animate().scaleX(1f).scaleY(1f).setDuration(320L).setInterpolator(spring).start() }
            android.view.MotionEvent.ACTION_CANCEL ->
                v.animate().scaleX(1f).scaleY(1f).setDuration(320L).setInterpolator(spring).start() }; false }
    }

    /** Smooth entrance: fade + slight rise, respecting animator scale. */
    fun prefBool(context: Context, key: String, def: Boolean): Boolean = try {
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(key, def)
    } catch (_: Exception) { def }

    /** Pastel blob card background, Orion Look & feel style. */
    fun blobCard(context: Context, seed: Int, animated: Boolean = false): android.graphics.drawable.Drawable {
        apply(context)
        val i = ((seed % 7) + 7) % 7
        val base = if (dark) intArrayOf(Color.rgb(52,64,112),Color.rgb(78,58,124),Color.rgb(36,84,98),Color.rgb(102,74,52),Color.rgb(42,92,86),Color.rgb(52,96,70),Color.rgb(106,56,96))[i] else PASTEL_BG[i]
        val blob = if (dark) Color.argb(52,255,255,255) else Color.argb(64,255,255,255)
        return com.onebitmonochrome.blacksbbox.view.ui.BlobDrawable(base, blob, dp(context, 32).toFloat(), 0, animated && prefBool(context, "smooth_motion", true) && !prefBool(context, "disable_animations", false))
    }

    fun badge(context: Context, seed: Int, animated: Boolean = false): android.graphics.drawable.Drawable {
        apply(context)
        // Soft tint of the card hue, never near-black on dark cards.
        val light = intArrayOf(
            Color.argb(120,120,150,230), Color.argb(120,150,120,235),
            Color.argb(120,90,190,215), Color.argb(130,240,180,110),
            Color.argb(120,100,205,195), Color.argb(120,120,205,145),
            Color.argb(120,235,150,235))
        val darkC = intArrayOf(
            Color.argb(150,110,140,220), Color.argb(150,150,125,230),
            Color.argb(150,90,185,210), Color.argb(150,230,170,105),
            Color.argb(150,95,200,190), Color.argb(150,115,200,140),
            Color.argb(150,225,140,225))
        val cols = if (dark) darkC else light
        val i = ((seed % cols.size) + cols.size) % cols.size
        return com.onebitmonochrome.blacksbbox.view.ui.SquircleDrawable(
            cols[i], intArrayOf(7,4,9,5,7,4,8)[i % 7],
            animated && prefBool(context, "smooth_motion", true) &&
                !prefBool(context, "disable_animations", false))
    }

    fun enter(view: View, delayMs: Long = 0L) {
        if (!prefBool(view.context, "smooth_motion", true)) return
        val scale = try {
            android.provider.Settings.Global.getFloat(
                view.context.contentResolver,
                android.provider.Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
        } catch (_: Exception) { 1f }
        if (scale <= 0f) return
        view.alpha = 0f
        view.translationY = dp(view.context, 14).toFloat()
        view.animate().alpha(1f).translationY(0f)
            .setStartDelay(delayMs).setDuration(420L)
            .setInterpolator(spring)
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
        apply(view.context)
        view.setTextColor(stateList(TEXT, MUTED))
        if (view is SwitchMaterial || view is SwitchCompat || view is Switch) {
            // Orion pill switch: gradient track, white thumb with check.
            val ctx = view.context
            fun pill(colors: IntArray) = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT, colors).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(ctx, 20).toFloat()
                setSize(dp(ctx, 52), dp(ctx, 32))
                setStroke(dp(ctx, 2), if (dark) Color.rgb(190,182,230) else STROKE)
            }
            fun thumb(checked: Boolean) = object : android.graphics.drawable.Drawable() {
                private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
                override fun draw(c: android.graphics.Canvas) {
                    val b = bounds
                    p.color = Color.WHITE
                    p.style = android.graphics.Paint.Style.FILL
                    c.drawCircle(b.exactCenterX(), b.exactCenterY(),
                        kotlin.math.min(b.width(), b.height()) / 2f - 2f, p)
                    if (checked) {
                        p.color = BLUE
                        p.style = android.graphics.Paint.Style.STROKE
                        p.strokeWidth = 3f; p.strokeCap = android.graphics.Paint.Cap.ROUND
                        val cx = b.exactCenterX(); val cy = b.exactCenterY()
                        val r = kotlin.math.min(b.width(), b.height()) / 2f
                        c.drawLine(cx - r * 0.38f, cy, cx - r * 0.08f, cy + r * 0.34f, p)
                        c.drawLine(cx - r * 0.08f, cy + r * 0.34f, cx + r * 0.42f, cy - r * 0.36f, p)
                    } else {
                        // Off thumb: dark X on white, visible on OLED too.
                        p.color = Color.rgb(90,85,112)
                        p.style = android.graphics.Paint.Style.STROKE
                        p.strokeWidth = 3f; p.strokeCap = android.graphics.Paint.Cap.ROUND
                        val cx = b.exactCenterX(); val cy = b.exactCenterY()
                        val r = kotlin.math.min(b.width(), b.height()) / 2f * 0.34f
                        c.drawLine(cx - r, cy - r, cx + r, cy + r, p)
                        c.drawLine(cx - r, cy + r, cx + r, cy - r, p)
                    }
                }
                override fun setAlpha(a: Int) { p.alpha = a }
                override fun setColorFilter(cf: android.graphics.ColorFilter?) { p.colorFilter = cf }
                @Deprecated("Deprecated in Java")
                override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
                override fun getIntrinsicWidth(): Int = dp(ctx, 28)
                override fun getIntrinsicHeight(): Int = dp(ctx, 28)
            }
            val trackD = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked),
                    pill(intArrayOf(BLUE, BLUE)))
                addState(intArrayOf(), pill(intArrayOf(if (dark) Color.rgb(90,85,112) else CARD_INNER, if (dark) Color.rgb(90,85,112) else CARD_INNER)))
            }
            val thumbD = android.graphics.drawable.StateListDrawable().apply {
                addState(intArrayOf(android.R.attr.state_checked), thumb(true))
                addState(intArrayOf(), thumb(false))
            }
            when (view) {
                is SwitchMaterial -> { view.trackDrawable = trackD; view.thumbDrawable = thumbD }
                is SwitchCompat -> { view.trackDrawable = trackD; view.thumbDrawable = thumbD }
                is Switch -> { view.trackDrawable = trackD; view.thumbDrawable = thumbD }
            }
            when (view) {
                is SwitchMaterial -> { view.thumbTintList = null; view.trackTintList = null }
                is SwitchCompat -> { view.thumbTintList = null; view.trackTintList = null }
                is Switch -> { view.thumbTintList = null; view.trackTintList = null }
            }
            view.visibility = View.VISIBLE
            view.alpha = 1f
            view.minimumWidth = dp(ctx, 64)
            view.minimumHeight = dp(ctx, 40)
            view.setPadding(dp(ctx, 6), dp(ctx, 4), dp(ctx, 6), dp(ctx, 4))
            view.requestLayout()
            view.setOnTouchListener { v, e ->
                if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN)
                    v.animate().scaleX(1.08f).scaleY(1.08f)
                        .setDuration(110L).start()
                if (e.actionMasked == android.view.MotionEvent.ACTION_UP ||
                    e.actionMasked == android.view.MotionEvent.ACTION_CANCEL)
                    v.animate().scaleX(1f).scaleY(1f).setDuration(260L)
                        .setInterpolator(spring).start()
                if (e.actionMasked == android.view.MotionEvent.ACTION_UP)
                    com.onebitmonochrome.blacksbbox.util.LainSounds.play(
                        v.context,
                        if ((v as CompoundButton).isChecked)
                            "toggle_off" else "toggle_on")
                false
            }
            return
        }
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
        tag = stagger; background = blobCard(context, stagger)
        val pad = if (prefBool(context, "compact_mode", false)) 14 else 20
        setPadding(dp(context, pad), dp(context, pad), dp(context, pad), dp(context, pad))
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(context, 14) }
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
            textSize = 24f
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
                view.background = round(context, BLUE, 999)
                view.setTextColor(Color.WHITE)
                view.isAllCaps = false
                view.stateListAnimator = null
                press(view)
                view.setPadding(dp(context, 16), dp(context, 10),
                    dp(context, 16), dp(context, 10))
                (view.layoutParams as? ViewGroup.MarginLayoutParams)?.let {
                    if (it.topMargin == 0) it.topMargin = dp(context, 8)
                }
            }
            is CompoundButton -> styleOption(view)
            is EditText -> {
                view.background = round(context, PILL_BG, 20)
                view.setTextColor(TEXT)
                view.setHintTextColor(MUTED)
                view.setPadding(dp(context, 16), dp(context, 14),
                    dp(context, 16), dp(context, 14))
            }
            is Spinner -> {
                view.background = round(context, PILL_BG, 20)
                view.setPadding(dp(context, 12), dp(context, 10),
                    dp(context, 12), dp(context, 10))
            }
            is ProgressBar -> {
                view.progressTintList = ColorStateList.valueOf(BLUE)
                view.progressBackgroundTintList =
                    ColorStateList.valueOf(CARD_INNER)
                view.indeterminateTintList = ColorStateList.valueOf(BLUE)
            }
            is com.google.android.material.chip.Chip -> {
                view.chipCornerRadius = dp(context, 999).toFloat()
                view.chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(BLUE, PILL_BG))
                view.setTextColor(ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                    intArrayOf(Color.WHITE, TEXT)))
                press(view)
            }
            is com.google.android.material.slider.Slider -> {
                view.trackHeight = dp(context, 12); view.thumbRadius = dp(context, 14)
                view.trackActiveTintList = ColorStateList.valueOf(BLUE)
                view.trackInactiveTintList = ColorStateList.valueOf(PILL_BG)
                view.thumbTintList = ColorStateList.valueOf(BLUE)
            }
            is android.widget.SeekBar -> {
                view.progressTintList = ColorStateList.valueOf(BLUE)
                view.progressBackgroundTintList = ColorStateList.valueOf(PILL_BG)
                view.thumbTintList = ColorStateList.valueOf(BLUE)
            }
            is com.google.android.material.tabs.TabLayout -> {
                view.setBackgroundColor(Color.TRANSPARENT)
                view.setSelectedTabIndicatorColor(BLUE)
                view.tabRippleColor = ColorStateList.valueOf(PILL_BG)
            }
            is TextView -> {
                font(context)?.let { f ->
                    val bold = view.typeface?.isBold == true
                    view.typeface = if (bold) Typeface.create(f, Typeface.BOLD) else f }
                if (android.os.Build.VERSION.SDK_INT >= 26 &&
                    view.text?.any { it.isDigit() } == true)
                    view.fontFeatureSettings = "tnum"
                val c = view.currentTextColor
                if (c == Color.BLACK || c == -16777216) view.setTextColor(TEXT)
            }
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) styleTree(context, view.getChildAt(i))
        }
    }

    private val styledViews = java.util.Collections.newSetFromMap(java.util.WeakHashMap<View, Boolean>())

    /**
     * Restyle an XML-inflated tree in place: every switch/checkbox gets
     * the pill X/check style, toolbars get contrast three-dots, sliders/
     * chips/tabs follow the palette, black/white text flips to theme
     * text. RecyclerView children are styled as they attach, so list
     * rows (preference, superuser, modules, apps) are covered too.
     */
    fun styleXmlTree(context: Context, view: View) {
        try { styleXmlTreeInner(context, view) } catch (_: Throwable) {}
    }
    private fun styleXmlTreeInner(context: Context, view: View) {
        apply(context)
        when (view) {
            is CompoundButton -> styleOption(view)
            is androidx.appcompat.widget.Toolbar -> {
                view.setTitleTextColor(TEXT)
                view.setSubtitleTextColor(MUTED)
                val existing = view.tag as? com.onebitmonochrome
                    .blacksbbox.view.ui.AnimatedDotsDrawable
                if (existing != null) {
                    existing.setTint(onBg)
                    view.overflowIcon = existing
                } else {
                    val dots = com.onebitmonochrome.blacksbbox.view.ui
                        .AnimatedDotsDrawable(onBg,
                            context.resources.displayMetrics.density)
                    view.overflowIcon = dots
                    view.tag = dots
                }
                view.navigationIcon?.setTint(onBg)
            }
            is com.google.android.material.chip.Chip -> {
                view.chipCornerRadius = dp(context, 999).toFloat()
                view.chipBackgroundColor = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked),
                        intArrayOf()),
                    intArrayOf(BLUE, PILL_BG))
                view.setTextColor(ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked),
                        intArrayOf()),
                    intArrayOf(Color.WHITE, TEXT)))
            }
            is com.google.android.material.slider.Slider -> {
                view.trackHeight = dp(context, 12)
                view.thumbRadius = dp(context, 14)
                view.trackActiveTintList = ColorStateList.valueOf(BLUE)
                view.trackInactiveTintList =
                    ColorStateList.valueOf(PILL_BG)
                view.thumbTintList = ColorStateList.valueOf(BLUE)
            }
            is android.widget.SeekBar -> {
                view.progressTintList = ColorStateList.valueOf(BLUE)
                view.progressBackgroundTintList =
                    ColorStateList.valueOf(PILL_BG)
                view.thumbTintList = ColorStateList.valueOf(BLUE)
            }
            is ProgressBar -> {
                view.progressTintList = ColorStateList.valueOf(BLUE)
                view.progressBackgroundTintList =
                    ColorStateList.valueOf(CARD_INNER)
                view.indeterminateTintList =
                    ColorStateList.valueOf(BLUE)
            }
            is EditText -> {
                view.setTextColor(TEXT)
                view.setHintTextColor(MUTED)
            }
            is TextView -> {
                val c = view.currentTextColor
                if (c == Color.BLACK)
                    view.setTextColor(TEXT)
            }
        }
        if (view is androidx.recyclerview.widget.RecyclerView &&
            styledViews.add(view)) {
            view.addOnChildAttachStateChangeListener(object :
                androidx.recyclerview.widget.RecyclerView
                    .OnChildAttachStateChangeListener {
                override fun onChildViewAttachedToWindow(child: View) {
                    styleXmlTree(context, child)
                }
                override fun onChildViewDetachedFromWindow(child: View) { }
            })
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount)
                styleXmlTree(context, view.getChildAt(i))
        }
    }
}
