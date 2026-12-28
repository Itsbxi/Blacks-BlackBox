package com.onebitmonochrome.blacksbbox.util

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import androidx.preference.PreferenceManager

/**
 * LainBox UI sounds. Master switch + volume + per-action toggles in
 * Look & feel > Sound effects. Prefs: sound_enabled, sound_volume
 * (0-100), sound_<action> per action below.
 */
object LainSounds {
    val ACTIONS = listOf(
        "tap" to "Tap",
        "toggle_on" to "Toggle on",
        "toggle_off" to "Toggle off",
        "navigation" to "Navigation",
        "success" to "Success",
        "error" to "Error",
        "delete" to "Delete"
    )

    fun play(context: Context, action: String) {
        try {
            val sp = PreferenceManager.getDefaultSharedPreferences(context)
            if (!sp.getBoolean("sound_enabled", true)) return
            if (!sp.getBoolean("sound_$action", true)) return
            val volume = sp.getInt("sound_volume", 70).coerceIn(0, 100)
            if (volume <= 0) return
            val (tone, ms) = when (action) {
                "toggle_on" -> ToneGenerator.TONE_PROP_ACK to 120
                "toggle_off" -> ToneGenerator.TONE_PROP_BEEP to 90
                "success" -> ToneGenerator.TONE_PROP_ACK to 220
                "error" -> ToneGenerator.TONE_PROP_NACK to 260
                "delete" -> ToneGenerator.TONE_PROP_NACK to 150
                "navigation" -> ToneGenerator.TONE_PROP_BEEP2 to 90
                else -> ToneGenerator.TONE_PROP_BEEP to 60
            }
            val gen = ToneGenerator(AudioManager.STREAM_MUSIC, volume)
            gen.startTone(tone, ms)
            Handler(Looper.getMainLooper()).postDelayed(
                { try { gen.release() } catch (_: Exception) { } },
                (ms + 120).toLong())
        } catch (_: Exception) { }
    }
}
