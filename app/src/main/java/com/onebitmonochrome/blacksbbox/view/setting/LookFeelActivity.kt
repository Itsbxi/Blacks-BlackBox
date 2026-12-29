package com.onebitmonochrome.blacksbbox.view.setting

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.onebitmonochrome.blacksbbox.view.patch.LainUi
import com.onebitmonochrome.blacksbbox.view.ui.MorphingLoaderView

/**
 * Orion Store style "Look & feel" page, matching the reference:
 * header with blob watermark, Language / Theme phone previews /
 * Palette circles / Color & type / Performance pills / Motion &
 * feel rows / App icon / Dock style + size. Pill switches show
 * X (off) and check (on).
 */
class LookFeelActivity : com.onebitmonochrome.blacksbbox.view.base.BaseActivity() {

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, LookFeelActivity::class.java))
        }
    }

    private fun dp(v: Int) = LainUi.dp(this, v)
    private val sp get() = PreferenceManager.getDefaultSharedPreferences(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LainUi.apply(this)
        val current = sp.getString("ui_theme", "orion_light") ?: "orion_light"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(36))
        }

        fun text(t: String, size: Float, color: Int, bold: Boolean = false) =
            TextView(this).apply {
                text = t; textSize = size; setTextColor(color)
                val f = LainUi.font(this@LookFeelActivity)
                typeface = if (bold && f != null) Typeface.create(f, Typeface.BOLD)
                    else f ?: typeface
                if (android.os.Build.VERSION.SDK_INT >= 26)
                    fontFeatureSettings = "tnum"
            }
        fun section(t: String) = text(t, 15f, LainUi.ACCENT, true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(28); bottomMargin = dp(10)
            }
        }
        fun groupCard(): LinearLayout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = LainUi.round(this@LookFeelActivity, LainUi.PILL_BG, 28)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        fun divider(): View = View(this).apply {
            setBackgroundColor(LainUi.STROKE)
            alpha = 0.45f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                leftMargin = dp(74); rightMargin = dp(14)
            }
        }
        // Reference row: lavender circle icon, title, subtitle, end slot.
        fun row(glyph: String, title: String, sub: String): LinearLayout {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(13), dp(14), dp(13))
            }
            line.addView(TextView(this).apply {
                text = glyph; textSize = 17f; gravity = Gravity.CENTER
                setTextColor(LainUi.ACCENT)
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(if (LainUi.isDark) Color.rgb(62, 52, 110)
                        else Color.rgb(225, 212, 252))
                }
                layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            })
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(text(title, 16.5f, LainUi.TEXT))
            texts.addView(text(sub, 13f, LainUi.MUTED))
            line.addView(texts)
            return line
        }
        fun chevron(endText: String? = null): TextView =
            text(if (endText != null) "$endText  ›" else "›", 17f,
                if (endText != null) LainUi.ACCENT else LainUi.MUTED)
        fun pillSwitch(key: String, def: Boolean,
                       onChange: ((Boolean) -> Unit)? = null): SwitchMaterial =
            SwitchMaterial(this).apply {
                isChecked = sp.getBoolean(key, def)
                LainUi.styleOption(this)
                setOnCheckedChangeListener { _, checked ->
                    sp.edit().putBoolean(key, checked).apply()
                    if (sp.getBoolean("haptic_feedback", true))
                        performHapticFeedback(
                            android.view.HapticFeedbackConstants.KEYBOARD_TAP)
                    animate().scaleX(1.1f).scaleY(1.1f).setDuration(110L)
                        .withEndAction {
                            animate().scaleX(1f).scaleY(1f).setDuration(220L)
                                .setInterpolator(LainUi.spring).start()
                        }.start()
                    onChange?.invoke(checked)
                }
            }

        // ---- Header: back, big title, subtitle, morphing blob ----
        root.addView(TextView(this).apply {
            text = "←"; textSize = 24f; setTextColor(LainUi.TEXT)
            setPadding(0, dp(6), dp(20), dp(2)); isClickable = true
            setOnClickListener { finish() }
        })
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val headerTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        headerTexts.addView(text("Look & feel", 34f, LainUi.TEXT))
        headerTexts.addView(text("Theme, font, motion and density",
            15f, LainUi.MUTED))
        header.addView(headerTexts)
        header.addView(MorphingLoaderView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
        })
        root.addView(header)
        LainUi.enter(header, 30L)

        // ---- Language ----
        root.addView(section("Language"))
        val langCard = groupCard()
        val langNames = linkedMapOf(
            "" to "System default", "en" to "English",
            "ar" to "العربية", "fr" to "Français")
        val curLang = sp.getString("app_language", "") ?: ""
        val langRow = row("文A", "Language", langNames[curLang] ?: "System default")
        langRow.addView(chevron())
        langRow.isClickable = true
        langRow.setOnClickListener {
            val keys = langNames.keys.toList()
            AlertDialog.Builder(this).setTitle("Language")
                .setItems(langNames.values.toTypedArray()) { _, which ->
                    val tag = keys[which]
                    sp.edit().putString("app_language", tag).apply()
                    try {
                        AppCompatDelegate.setApplicationLocales(
                            if (tag.isEmpty())
                                androidx.core.os.LocaleListCompat.getEmptyLocaleList()
                            else androidx.core.os.LocaleListCompat
                                .forLanguageTags(tag))
                    } catch (_: Exception) { recreate() }
                }.show()
        }
        langCard.addView(langRow)
        langCard.addView(divider())
        val fontPct = sp.getInt("font_size_pct", 100)
        val fontRow = row("Tt", "Font size",
            if (fontPct == 100) "Default" else "Scaled")
        fontRow.addView(chevron("$fontPct%"))
        fontRow.isClickable = true
        fontRow.setOnClickListener {
            val options = intArrayOf(85, 100, 115, 130)
            AlertDialog.Builder(this).setTitle("Font size")
                .setItems(options.map { "$it%" }.toTypedArray()) { _, which ->
                    sp.edit().putInt("font_size_pct", options[which]).apply()
                    recreate()
                }.show()
        }
        langCard.addView(fontRow)
        root.addView(langCard)
        LainUi.enter(langCard, 80L)

        // ---- Theme phone previews ----
        root.addView(section("Theme"))
        val themeCard = groupCard().apply {
            setPadding(dp(14), dp(16), dp(14), dp(12))
        }
        val themeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val themes = listOf(
            Triple("material", "System", Color.rgb(24, 22, 44)),
            Triple("orion_light", "Light", Color.rgb(250, 248, 255)),
            Triple("orion_dusk", "Dusk", Color.rgb(52, 40, 92)),
            Triple("orion_dark", "Dark", Color.rgb(24, 22, 48)),
            Triple("orion_oled", "OLED", Color.BLACK))
        themes.forEach { (value, label, phoneBg) ->
            val selected = value == current
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                setOnClickListener { if (!selected) applyTheme(value) }
            }
            val phone = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(16).toFloat()
                    setColor(phoneBg)
                    setStroke(dp(if (selected) 3 else 1),
                        if (selected) LainUi.BLUE else LainUi.STROKE)
                }
                setPadding(dp(7), dp(10), dp(7), dp(10))
                layoutParams = LinearLayout.LayoutParams(dp(54), dp(92))
            }
            val tiles = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            tiles.addView(View(this).apply {
                background = LainUi.round(this@LookFeelActivity, LainUi.BLUE, 6)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            })
            tiles.addView(View(this).apply {
                background = LainUi.round(this@LookFeelActivity,
                    Color.rgb(168, 224, 120), 6)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16)).apply {
                    leftMargin = dp(5)
                }
            })
            phone.addView(tiles)
            repeat(2) {
                phone.addView(View(this).apply {
                    background = LainUi.round(this@LookFeelActivity,
                        Color.argb(140, 150, 148, 175), 4)
                    layoutParams = LinearLayout.LayoutParams(dp(34), dp(5))
                        .apply { topMargin = dp(7) }
                })
            }
            phone.addView(View(this).apply {
                background = LainUi.round(this@LookFeelActivity,
                    Color.rgb(201, 197, 250), 8)
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(13))
                    .apply { topMargin = dp(10) }
            })
            cell.addView(phone)
            cell.addView(text(
                if (selected) "$label  ✓" else label, 13.5f,
                if (selected) LainUi.BLUE else LainUi.MUTED, selected).apply {
                setPadding(0, dp(8), 0, 0)
            })
            LainUi.press(cell)
            themeRow.addView(cell)
        }
        themeCard.addView(themeRow)
        root.addView(themeCard)
        LainUi.enter(themeCard, 140L)

        // ---- Palette ----
        root.addView(section("Palette"))
        val paletteCard = groupCard().apply {
            setPadding(dp(14), dp(16), dp(14), dp(12))
        }
        val paletteRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val palettes = listOf(
            Triple("orion", "Lain",
                intArrayOf(Color.rgb(79, 75, 196), Color.rgb(225, 212, 252),
                    Color.rgb(76, 122, 52), Color.rgb(225, 212, 252))),
            Triple("ocean", "Ocean",
                intArrayOf(Color.rgb(14, 116, 144), Color.rgb(207, 239, 248),
                    Color.rgb(178, 80, 95), Color.rgb(207, 239, 248))),
            Triple("forest", "Forest",
                intArrayOf(Color.rgb(33, 96, 54), Color.rgb(215, 241, 223),
                    Color.rgb(150, 105, 35), Color.rgb(215, 241, 223))),
            Triple("sunset", "Sunset",
                intArrayOf(Color.rgb(190, 90, 30), Color.rgb(251, 228, 205),
                    Color.rgb(120, 80, 190), Color.rgb(251, 228, 205))),
            Triple("rose", "Rose",
                intArrayOf(Color.rgb(178, 60, 120), Color.rgb(245, 216, 246),
                    Color.rgb(90, 130, 200), Color.rgb(245, 216, 246))))
        val curPalette = sp.getString("ui_palette", "orion") ?: "orion"
        palettes.forEach { (value, label, cols) ->
            val selected = value == curPalette
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                isClickable = true
                setOnClickListener {
                    if (!selected) {
                        sp.edit().putString("ui_palette", value).apply()
                        recreate()
                    }
                }
            }
            cell.addView(View(this).apply {
                background = PaletteDrawable(cols, selected)
                layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
            })
            cell.addView(text(label, 13.5f,
                if (selected) LainUi.BLUE else LainUi.MUTED, selected).apply {
                setPadding(0, dp(8), 0, 0)
            })
            LainUi.press(cell)
            paletteRow.addView(cell)
        }
        paletteCard.addView(paletteRow)
        root.addView(paletteCard)
        LainUi.enter(paletteCard, 200L)

        // ---- Color & type ----
        root.addView(section("Color & type"))
        val colorCard = groupCard()
        val materialRow = row("✦", "Material You",
            "Dynamic wallpaper colors (Android 12+)")
        materialRow.addView(SwitchMaterial(this).apply {
            isChecked = current == "material"
            LainUi.styleOption(this)
            setOnCheckedChangeListener { _, checked ->
                applyTheme(if (checked) "material" else "orion_light")
            }
        })
        colorCard.addView(materialRow)
        colorCard.addView(divider())
        val fontRow2 = row("A", "Font", "Space Grotesk")
        fontRow2.addView(text("Aa  ›", 17f, LainUi.MUTED))
        colorCard.addView(fontRow2)
        root.addView(colorCard)
        LainUi.enter(colorCard, 260L)

        // ---- Performance ----
        root.addView(section("Performance"))
        root.addView(text(
            "Auto picks Balanced for this phone. Lite stops decorative " +
                "motion, Boost keeps more images ready.",
            13.5f, LainUi.MUTED).apply {
            setPadding(0, 0, 0, dp(12))
        })
        val perfRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val curPerf = sp.getString("perf_mode", "auto") ?: "auto"
        listOf("auto" to "Auto", "lite" to "Lite",
            "balanced" to "Balanced", "boost" to "Boost").forEachIndexed { i, (v, label) ->
            val selected = v == curPerf
            perfRow.addView(TextView(this).apply {
                text = label; textSize = 15f; gravity = Gravity.CENTER
                setTextColor(if (selected) Color.WHITE else LainUi.TEXT)
                typeface = LainUi.font(this@LookFeelActivity)
                background = LainUi.round(this@LookFeelActivity,
                    if (selected) LainUi.BLUE else LainUi.PILL_BG, 999)
                setPadding(0, dp(13), 0, dp(13))
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) leftMargin = dp(8)
                }
                isClickable = true
                LainUi.press(this)
                setOnClickListener {
                    sp.edit().putString("perf_mode", v)
                        .putBoolean("disable_animations", v == "lite")
                        .putBoolean("smooth_motion", v != "lite")
                        .apply()
                    recreate()
                }
            })
        }
        root.addView(perfRow)
        LainUi.enter(perfRow, 320L)

        // ---- Motion & feel ----
        root.addView(section("Motion & feel"))
        val motionCard = groupCard()
        fun motionRow(glyph: String, title: String, sub: String,
                      key: String, def: Boolean,
                      onChange: ((Boolean) -> Unit)? = null) {
            val r = row(glyph, title, sub)
            r.addView(pillSwitch(key, def, onChange))
            motionCard.addView(r)
            motionCard.addView(divider())
        }
        motionRow("⌁", "Haptic feedback",
            "Tactile taps on buttons and toggles", "haptic_feedback", true)
        // Sound effects with inline volume slider.
        val soundRow = row("♫", "Sound effects",
            "${sp.getInt("sound_volume", 70)}% volume · customize per action")
        soundRow.addView(chevron())
        soundRow.isClickable = true
        soundRow.setOnClickListener {
            com.onebitmonochrome.blacksbbox.util.LainSounds
                .play(this, "navigation")
            SoundEffectsActivity.start(this)
        }
        motionCard.addView(soundRow)
        val soundSlider = Slider(this).apply {
            valueFrom = 0f; valueTo = 100f; stepSize = 5f
            value = sp.getInt("sound_volume", 70).toFloat()
            trackHeight = dp(10); thumbRadius = dp(12)
            trackActiveTintList =
                android.content.res.ColorStateList.valueOf(LainUi.BLUE)
            trackInactiveTintList =
                android.content.res.ColorStateList.valueOf(LainUi.CARD_INNER)
            thumbTintList =
                android.content.res.ColorStateList.valueOf(LainUi.BLUE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(74); rightMargin = dp(20)
            }
            addOnChangeListener { _, v, fromUser ->
                sp.edit().putInt("sound_volume", v.toInt()).apply()
                if (fromUser) com.onebitmonochrome.blacksbbox.util
                    .LainSounds.play(this@LookFeelActivity,
                        "volume_adjust")
            }
        }
        motionCard.addView(soundSlider)
        motionCard.addView(divider())
        motionRow("◠", "Smooth motion",
            "Prefer high refresh rate scrolling", "smooth_motion", true)
        motionRow("⊘", "Disable animations",
            "Every transition snaps instantly", "disable_animations", false)
        motionRow("⠿", "Glass dock",
            "Slightly translucent floating navigation", "glass_dock", true)
        motionRow("⤢", "Full screen",
            "Hide the status bar while LainBox is open. " +
                "Swipe down from the top to peek it",
            "full_screen", false) { recreate() }
        val compactRow = row("⇕", "Compact mode",
            "Smaller rows with denser spacing")
        compactRow.addView(pillSwitch("compact_mode", false))
        motionCard.addView(compactRow)
        root.addView(motionCard)
        LainUi.enter(motionCard, 380L)

        // ---- App icon ----
        root.addView(section("App icon"))
        val iconScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val iconRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val curIcon = when (sp.getString("app_icon", "girl")) {
            "orion", null -> "girl"
            else -> sp.getString("app_icon", "girl")
        }
        // value, label, preview icon resource, launcher alias class
        listOf<Array<Any>>(
            arrayOf<Any>("girl", "Lain Girl",
                com.onebitmonochrome.blacksbbox.R.mipmap.lainbox_ic_launcher,
                "IconGirlAlias"),
            arrayOf<Any>("classic", "Classic Lain",
                com.onebitmonochrome.blacksbbox.R.mipmap.ic_launcher,
                "IconClassicAlias"),
            arrayOf<Any>("midnight", "Midnight",
                com.onebitmonochrome.blacksbbox.R.mipmap.lainbox_ic_midnight,
                "IconMidnightAlias"),
            arrayOf<Any>("sunset", "Sunset",
                com.onebitmonochrome.blacksbbox.R.mipmap.lainbox_ic_sunset,
                "IconSunsetAlias"),
            arrayOf<Any>("mint", "Mint",
                com.onebitmonochrome.blacksbbox.R.mipmap.lainbox_ic_mint,
                "IconMintAlias"),
            arrayOf<Any>("box", "Box Girl",
                com.onebitmonochrome.blacksbbox.R.mipmap.lainbox_ic_box,
                "IconBoxAlias"),
            arrayOf<Any>("purple", "Purple Head",
                com.onebitmonochrome.blacksbbox.R.mipmap.lainbox_ic_purple,
                "IconPurpleAlias")
        ).forEachIndexed { i, spec ->
            val v = spec[0] as String
            val label = spec[1] as String
            val iconRes = spec[2] as Int
            val selected = v == curIcon
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = LainUi.round(this@LookFeelActivity,
                    if (selected) LainUi.CARD_INNER else LainUi.PILL_BG, 28)
                setPadding(dp(22), dp(20), dp(22), dp(18))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) leftMargin = dp(12)
                }
                isClickable = true
                setOnClickListener {
                    if (!selected) {
                        switchAppIcon(v)
                        sp.edit().putString("app_icon", v).apply()
                        com.onebitmonochrome.blacksbbox.util.LainSounds
                            .play(this@LookFeelActivity, "success")
                        recreate()
                    }
                }
            }
            card.addView(android.widget.ImageView(this).apply {
                setImageResource(iconRes)
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            })
            card.addView(text(label, 15.5f, LainUi.TEXT).apply {
                setPadding(0, dp(12), 0, 0)
            })
            card.addView(text(if (selected) "In use" else "Tap to use",
                12.5f, LainUi.MUTED))
            LainUi.press(card)
            iconRow.addView(card)
        }
        iconScroll.addView(iconRow)
        root.addView(iconScroll)
        LainUi.enter(iconScroll, 440L)

        // ---- Dock style + size ----
        root.addView(section("Dock style"))
        val dockScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
        }
        val dockRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        val curDock = sp.getString("dock_style", "pill") ?: "pill"
        listOf("pill" to "Pill", "classic" to "Classic",
            "icons" to "Icons").forEachIndexed { i, (v, label) ->
            val selected = v == curDock
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = LainUi.round(this@LookFeelActivity,
                    if (selected) Color.rgb(225, 222, 252) else LainUi.PILL_BG, 28)
                setPadding(dp(30), dp(20), dp(30), dp(18))
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    if (i > 0) leftMargin = dp(12)
                }
                isClickable = true
                setOnClickListener {
                    sp.edit().putString("dock_style", v).apply()
                    recreate()
                }
            }
            card.addView(text("▦  ▭  ▭  ⟨⟩", 15f, LainUi.MUTED))
            card.addView(text(label, 15.5f, LainUi.TEXT).apply {
                setPadding(0, dp(16), 0, 0)
            })
            card.addView(text(if (selected) "In use" else "Tap to use",
                12.5f, LainUi.MUTED))
            LainUi.press(card)
            dockRow.addView(card)
        }
        dockScroll.addView(dockRow)
        root.addView(dockScroll)

        root.addView(section("Dock size"))
        val dockCard = groupCard().apply {
            setPadding(dp(20), dp(18), dp(20), dp(16))
        }
        val dockPct = text("", 14f, LainUi.TEXT, true).apply {
            gravity = Gravity.CENTER
        }
        val dockSlider = Slider(this).apply {
            valueFrom = 60f; valueTo = 110f; stepSize = 5f
            value = sp.getInt("dock_size_pct", 85).toFloat()
            trackHeight = dp(12); thumbRadius = dp(14)
            trackActiveTintList =
                android.content.res.ColorStateList.valueOf(LainUi.BLUE)
            trackInactiveTintList =
                android.content.res.ColorStateList.valueOf(LainUi.CARD_INNER)
            thumbTintList =
                android.content.res.ColorStateList.valueOf(LainUi.BLUE)
            addOnChangeListener { _, v, _ ->
                dockPct.text = "${v.toInt()}%"
                sp.edit().putInt("dock_size_pct", v.toInt()).apply()
            }
        }
        dockPct.text = "${dockSlider.value.toInt()}%"
        dockCard.addView(dockSlider)
        val dockLabels = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
        }
        dockLabels.addView(text("Compact", 13f, LainUi.MUTED).apply {
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        dockLabels.addView(dockPct)
        dockLabels.addView(text("Large", 13f, LainUi.MUTED).apply {
            gravity = Gravity.END
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        dockCard.addView(dockLabels)
        root.addView(dockCard)
        LainUi.enter(dockCard, 500L)

        setContentView(ScrollView(this).apply {
            background = LainUi.screenBackground(this@LookFeelActivity)
            addView(root)
        })
    }

    /** Enable exactly one launcher alias; launcher icon changes
     *  without killing the app. */
    private fun switchAppIcon(value: String) {
        val aliases = mapOf(
            "girl" to "IconGirlAlias",
            "classic" to "IconClassicAlias",
            "midnight" to "IconMidnightAlias",
            "sunset" to "IconSunsetAlias",
            "mint" to "IconMintAlias",
            "box" to "IconBoxAlias",
            "purple" to "IconPurpleAlias")
        try {
            val pm = packageManager
            fun component(name: String) = android.content.ComponentName(
                packageName,
                "com.onebitmonochrome.blacksbbox.view.main.$name")
            // Enable the new one first so a launcher entry always exists.
            aliases[value]?.let {
                pm.setComponentEnabledSetting(component(it),
                    android.content.pm.PackageManager
                        .COMPONENT_ENABLED_STATE_ENABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP)
            }
            for ((key, name) in aliases) {
                if (key != value) pm.setComponentEnabledSetting(
                    component(name),
                    android.content.pm.PackageManager
                        .COMPONENT_ENABLED_STATE_DISABLED,
                    android.content.pm.PackageManager.DONT_KILL_APP)
            }
        } catch (_: Exception) { }
    }

    private fun applyTheme(value: String) {
        com.onebitmonochrome.blacksbbox.util.LainSounds
            .play(this, "success")
        sp.edit().putString("ui_theme", value).apply()
        val mode = when (value) {
            "orion_light" -> AppCompatDelegate.MODE_NIGHT_NO
            "orion_dusk", "orion_dark", "orion_oled" ->
                AppCompatDelegate.MODE_NIGHT_YES
            else -> when (sp.getString("theme_mode", "auto")) {
                "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                "light" -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        }
        if (isFinishing || isDestroyed) return
        if (AppCompatDelegate.getDefaultNightMode() != mode) {
            AppCompatDelegate.setDefaultNightMode(mode)
        } else {
            recreate()
        }
    }

    /** Quadrant palette circle; scalloped with a check when selected. */
    private class PaletteDrawable(
        private val cols: IntArray, private val selected: Boolean
    ) : android.graphics.drawable.Drawable() {
        private val paint = android.graphics.Paint(
            android.graphics.Paint.ANTI_ALIAS_FLAG)
        override fun draw(canvas: android.graphics.Canvas) {
            val b = bounds
            val cx = b.exactCenterX(); val cy = b.exactCenterY()
            val r = kotlin.math.min(b.width(), b.height()) / 2f
            val rect = android.graphics.RectF(cx - r, cy - r, cx + r, cy + r)
            // top, bottom-left, bottom-right, (top split)
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = cols[0]
            canvas.drawArc(rect, 180f, 180f, true, paint)
            paint.color = cols[1]
            canvas.drawArc(rect, 90f, 90f, true, paint)
            paint.color = cols[2]
            canvas.drawArc(rect, 0f, 90f, true, paint)
            if (selected) {
                // Scalloped ring + white check badge, like the reference.
                paint.color = cols[0]
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = r * 0.14f
                val path = android.graphics.Path()
                for (i in 0..72) {
                    val a = i / 72.0 * Math.PI * 2
                    val rr = r * (0.94f +
                        0.08f * kotlin.math.cos(9 * a).toFloat())
                    val x = cx + rr * kotlin.math.cos(a).toFloat()
                    val y = cy + rr * kotlin.math.sin(a).toFloat()
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                path.close()
                canvas.drawPath(path, paint)
                paint.style = android.graphics.Paint.Style.FILL
                paint.color = Color.WHITE
                canvas.drawCircle(cx, cy, r * 0.34f, paint)
                paint.color = cols[0]
                paint.style = android.graphics.Paint.Style.STROKE
                paint.strokeWidth = r * 0.09f
                paint.strokeCap = android.graphics.Paint.Cap.ROUND
                canvas.drawLine(cx - r * 0.16f, cy, cx - r * 0.04f,
                    cy + r * 0.13f, paint)
                canvas.drawLine(cx - r * 0.04f, cy + r * 0.13f,
                    cx + r * 0.18f, cy - r * 0.14f, paint)
            }
        }
        override fun setAlpha(alpha: Int) { paint.alpha = alpha }
        override fun setColorFilter(cf: android.graphics.ColorFilter?) {
            paint.colorFilter = cf
        }
        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int =
            android.graphics.PixelFormat.TRANSLUCENT
    }
}
