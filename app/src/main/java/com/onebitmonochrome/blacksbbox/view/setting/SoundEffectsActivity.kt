package com.onebitmonochrome.blacksbbox.view.setting

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.preference.PreferenceManager
import com.google.android.material.slider.Slider
import com.google.android.material.switchmaterial.SwitchMaterial
import com.onebitmonochrome.blacksbbox.util.LainSounds
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import com.onebitmonochrome.blacksbbox.view.patch.LainUi

/** Sound effects: master switch, volume, per-action toggles + test. */
class SoundEffectsActivity : BaseActivity() {
    companion object {
        fun start(context: Context) {
            context.startActivity(
                Intent(context, SoundEffectsActivity::class.java))
        }
    }

    private fun dp(v: Int) = LainUi.dp(this, v)
    private val sp get() = PreferenceManager.getDefaultSharedPreferences(this)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LainUi.apply(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(10), dp(16), dp(36))
        }
        fun text(t: String, size: Float, color: Int,
                 bold: Boolean = false) = TextView(this).apply {
            text = t; textSize = size; setTextColor(color)
            val f = LainUi.font(this@SoundEffectsActivity)
            typeface = if (bold && f != null)
                Typeface.create(f, Typeface.BOLD) else f ?: typeface
        }
        fun card() = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = LainUi.round(this@SoundEffectsActivity,
                LainUi.PILL_BG, 28)
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        fun divider() = View(this).apply {
            setBackgroundColor(LainUi.STROKE); alpha = 0.45f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)).apply {
                leftMargin = dp(74); rightMargin = dp(14)
            }
        }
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
                    setColor(LainUi.CARD_INNER)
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
        fun pill(key: String, def: Boolean): SwitchMaterial =
            SwitchMaterial(this).apply {
                isChecked = sp.getBoolean(key, def)
                LainUi.styleOption(this)
                setOnCheckedChangeListener { _, checked ->
                    sp.edit().putBoolean(key, checked).apply()
                }
            }

        root.addView(TextView(this).apply {
            text = "←"; textSize = 24f; setTextColor(LainUi.TEXT)
            setPadding(0, dp(6), dp(20), dp(2)); isClickable = true
            setOnClickListener { finish() }
        })
        root.addView(text("Sound effects", 34f, LainUi.TEXT))
        root.addView(text("Volume and per-action sounds",
            15f, LainUi.MUTED))

        val mainCard = card().apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(24)
            }
        }
        val master = row("♫", "Sound effects",
            "Play UI sounds in LainBox")
        master.addView(pill("sound_enabled", true))
        mainCard.addView(master)
        mainCard.addView(divider())
        val volLabel = text("", 14f, LainUi.TEXT, true).apply {
            gravity = Gravity.CENTER
        }
        val slider = Slider(this).apply {
            valueFrom = 0f; valueTo = 100f; stepSize = 5f
            value = sp.getInt("sound_volume", 70).toFloat()
            trackHeight = dp(12); thumbRadius = dp(14)
            trackActiveTintList =
                android.content.res.ColorStateList.valueOf(LainUi.BLUE)
            trackInactiveTintList =
                android.content.res.ColorStateList.valueOf(LainUi.CARD_INNER)
            thumbTintList =
                android.content.res.ColorStateList.valueOf(LainUi.BLUE)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                leftMargin = dp(20); rightMargin = dp(20)
                topMargin = dp(10)
            }
            addOnChangeListener { _, v, fromUser ->
                volLabel.text = "${v.toInt()}% volume"
                sp.edit().putInt("sound_volume", v.toInt()).apply()
                if (fromUser) LainSounds.play(
                    this@SoundEffectsActivity, "volume_adjust",
                    preview = true)
            }
        }
        volLabel.text = "${slider.value.toInt()}% volume"
        mainCard.addView(slider)
        mainCard.addView(volLabel)
        mainCard.addView(divider())
        val quiet = row("☾", "Respect silent mode",
            "No sounds on silent, vibrate or Do Not Disturb")
        quiet.addView(pill("sound_respect_silent", true))
        mainCard.addView(quiet)
        root.addView(mainCard)

        root.addView(text("Per action", 15f, LainUi.ACCENT, true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(28); bottomMargin = dp(10)
            }
        })
        val actionsCard = card()
        LainSounds.ACTIONS.forEachIndexed { i, (key, label) ->
            val r = row("♪", label, "Tap row to test")
            r.addView(pill("sound_$key", true))
            r.isClickable = true
            r.setOnClickListener {
                LainSounds.play(this, key, preview = true)
            }
            actionsCard.addView(r)
            if (i < LainSounds.ACTIONS.size - 1)
                actionsCard.addView(divider())
        }
        root.addView(actionsCard)

        setContentView(ScrollView(this).apply {
            background = LainUi.screenBackground(this@SoundEffectsActivity)
            addView(root)
        })
    }
}
