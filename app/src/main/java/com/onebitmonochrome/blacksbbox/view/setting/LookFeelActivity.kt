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
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.preference.PreferenceManager
import com.google.android.material.switchmaterial.SwitchMaterial
import com.onebitmonochrome.blacksbbox.view.patch.LainUi
import com.onebitmonochrome.blacksbbox.view.ui.MorphingLoaderView

/**
 * Orion Store style "Look & feel" page: pastel blob cards, palette
 * circles, theme cards, motion toggles with pill switches.
 */
class LookFeelActivity : com.onebitmonochrome.blacksbbox.view.base.BaseActivity() {

    companion object {
        fun start(context: Context) {
            context.startActivity(Intent(context, LookFeelActivity::class.java))
        }
    }

    private fun dp(v: Int) = LainUi.dp(this, v)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LainUi.apply(this)
        val sp = PreferenceManager.getDefaultSharedPreferences(this)
        val current = sp.getString("ui_theme", "orion_light") ?: "orion_light"

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = LainUi.screenBackground(this@LookFeelActivity)
            setPadding(dp(20), dp(20), dp(20), dp(32))
        }
        root.addView(LainUi.topBar(this, "Look & feel", { finish() }))

        fun text(t: String, size: Float, color: Int, bold: Boolean = false) =
            TextView(this).apply {
                text = t; textSize = size; setTextColor(color)
                val f = LainUi.font(this@LookFeelActivity)
                typeface = if (bold && f != null) Typeface.create(f, Typeface.BOLD) else f ?: typeface
                if (android.os.Build.VERSION.SDK_INT >= 26) fontFeatureSettings = "tnum"
            }
        fun section(t: String) = text(t, 15f, LainUi.ACCENT, true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(26) }
        }

        // Preview blob card with morphing shape + palette circles.
        val preview = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = LainUi.blobCard(this@LookFeelActivity, 1)
            setPadding(dp(20), dp(18), dp(20), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) }
        }
        preview.addView(MorphingLoaderView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        })
        val previewTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, 0, 0)
        }
        previewTexts.addView(text("Theme, shapes, motion", 19f, LainUi.TEXT, true))
        previewTexts.addView(text(
            "Cute blob cards, morphing loading shapes and pill switches.",
            13f, LainUi.MUTED))
        val circles = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(10), 0, 0)
        }
        intArrayOf(
            Color.rgb(108, 92, 231), Color.rgb(0, 184, 216),
            Color.rgb(255, 128, 171), Color.rgb(105, 200, 140),
            Color.rgb(255, 183, 77)).forEachIndexed { i, c ->
            circles.addView(View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(c)
                    setStroke(dp(2), Color.WHITE)
                }
                layoutParams = LinearLayout.LayoutParams(dp(26), dp(26)).apply {
                    if (i > 0) leftMargin = -dp(7)
                }
            })
        }
        previewTexts.addView(circles)
        preview.addView(previewTexts)
        root.addView(preview)
        LainUi.enter(preview, 40L)

        // Theme cards, two per row.
        root.addView(section("Theme"))
        val themes = listOf(
            Triple("material", "Material You", "Auto light/dark, wallpaper colors"),
            Triple("orion_light", "Orion Light", "Pastel blobs, light"),
            Triple("orion_dusk", "Orion Dusk", "Purple dusk gradient"),
            Triple("orion_dark", "Orion Dark", "Deep violet glass"),
            Triple("orion_oled", "Orion OLED", "Pure black, violet accents"))
        var row: LinearLayout? = null
        themes.forEachIndexed { i, (value, title, sub) ->
            if (i % 2 == 0) {
                row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
                }
                root.addView(row)
            }
            val selected = value == current
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                background = LainUi.blobCard(this@LookFeelActivity, i)
                setPadding(dp(16), dp(16), dp(16), dp(16))
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i % 2 == 1) leftMargin = dp(12)
                }
                isClickable = true
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        android.view.MotionEvent.ACTION_DOWN ->
                            v.animate().scaleX(0.96f).scaleY(0.96f).setDuration(110L).start()
                        android.view.MotionEvent.ACTION_UP,
                        android.view.MotionEvent.ACTION_CANCEL ->
                            v.animate().scaleX(1f).scaleY(1f).setDuration(220L)
                                .setInterpolator(
                                    android.view.animation.OvershootInterpolator(1.6f)).start()
                    }
                    false
                }
                setOnClickListener { if (!selected) applyTheme(value) }
            }
            card.addView(TextView(this).apply {
                text = if (selected) "✓" else "◎"
                textSize = 18f; gravity = Gravity.CENTER
                setTextColor(LainUi.TEXT)
                background = LainUi.badge(this@LookFeelActivity, i)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            })
            card.addView(text(title, 16f, LainUi.TEXT, true).apply {
                setPadding(0, dp(12), 0, 0)
            })
            card.addView(text(
                if (selected) "In use" else sub, 12f, LainUi.MUTED))
            row?.addView(card)
            LainUi.enter(card, 80L + i * 55L)
        }

        // Motion / density toggles.
        root.addView(section("Motion & density"))
        val motionCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = LainUi.blobCard(this@LookFeelActivity, 4)
            setPadding(dp(18), dp(8), dp(18), dp(8))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        fun toggle(title: String, sub: String, key: String, def: Boolean): View {
            val line = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(10), 0, dp(10))
            }
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            texts.addView(text(title, 16f, LainUi.TEXT, true))
            texts.addView(text(sub, 12f, LainUi.MUTED))
            line.addView(texts)
            line.addView(SwitchMaterial(this).apply {
                isChecked = sp.getBoolean(key, def)
                LainUi.styleOption(this)
                setOnCheckedChangeListener { _, checked ->
                    sp.edit().putBoolean(key, checked).apply()
                    animate().scaleX(1.12f).scaleY(1.12f).setDuration(120L)
                        .withEndAction {
                            animate().scaleX(1f).scaleY(1f).setDuration(200L)
                                .setInterpolator(
                                    android.view.animation.OvershootInterpolator(2f))
                                .start()
                        }.start()
                }
            })
            return line
        }
        motionCard.addView(toggle(
            "Smooth motion", "Card stagger, press bounce, theme reveal",
            "smooth_motion", true))
        motionCard.addView(toggle(
            "Compact", "Tighter card padding everywhere",
            "compact_mode", false))
        root.addView(motionCard)
        LainUi.enter(motionCard, 380L)
        // Motion intensity slider, thick pill track with % readout.
        val sliderCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = LainUi.blobCard(this@LookFeelActivity, 5)
            setPadding(dp(20), dp(18), dp(20), dp(18))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(12) }
        }
        val pct = text("", 14f, LainUi.pastelFg(5))
        sliderCard.addView(text("Motion", 22f, LainUi.pastelFg(5)))
        sliderCard.addView(text("Spring animation intensity", 13f, LainUi.pastelFg(5)))
        val slider = com.google.android.material.slider.Slider(this).apply {
            valueFrom = 0f; valueTo = 100f; stepSize = 5f
            value = sp.getInt("motion_intensity", 70).toFloat()
            trackHeight = dp(12); thumbRadius = dp(14)
            trackActiveTintList = android.content.res.ColorStateList.valueOf(LainUi.BLUE)
            trackInactiveTintList = android.content.res.ColorStateList.valueOf(LainUi.PILL_BG)
            thumbTintList = android.content.res.ColorStateList.valueOf(LainUi.BLUE)
            addOnChangeListener { _, v, _ ->
                pct.text = "${v.toInt()}% motion"
                sp.edit().putInt("motion_intensity", v.toInt()).apply()
            }
        }
        pct.text = "${slider.value.toInt()}% motion"
        sliderCard.addView(slider)
        sliderCard.addView(pct)
        root.addView(sliderCard)
        LainUi.enter(sliderCard, 440L)

        setContentView(ScrollView(this).apply {
            background = LainUi.screenBackground(this@LookFeelActivity)
            addView(root)
        })
    }

    private fun applyTheme(value: String) {
        val sp = PreferenceManager.getDefaultSharedPreferences(this)
        sp.edit().putString("ui_theme", value).apply()
        val mode = when (value) {
            "orion_light" -> AppCompatDelegate.MODE_NIGHT_NO
            "orion_dusk", "orion_dark", "orion_oled" -> AppCompatDelegate.MODE_NIGHT_YES
            else -> when (sp.getString("theme_mode", "auto")) {
                "dark" -> AppCompatDelegate.MODE_NIGHT_YES
                "light" -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        }
        // Do NOT fade decorView to alpha 0 (black screen) and do NOT
        // double-recreate: setDefaultNightMode recreates when the mode
        // actually changes; otherwise recreate once ourselves.
        if (isFinishing || isDestroyed) return
        if (AppCompatDelegate.getDefaultNightMode() != mode) {
            AppCompatDelegate.setDefaultNightMode(mode)
        } else {
            recreate()
        }
    }
}
