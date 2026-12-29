package com.onebitmonochrome.blacksbbox.util

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.SoundPool
import android.os.Build
import android.os.SystemClock
import androidx.preference.PreferenceManager
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLongArray
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.tanh

/**
 * LainBox UI sounds: a zero-latency SoundPool engine over small
 * generated mono tones, one per action. Tap/toggle sounds preload at
 * once; the rest load after the cold-start window so decoding never
 * competes with the first frames. Master switch, volume, per-action
 * toggles and silent/DND respect live in Look & feel > Sound effects.
 * Prefs: sound_enabled, sound_volume (0-100), sound_<action>,
 * sound_respect_silent.
 */
object LainSounds {
    val ACTIONS = listOf(
        "tap" to "Tap",
        "toggle_on" to "Toggle on",
        "toggle_off" to "Toggle off",
        "navigation" to "Navigation",
        "success" to "Success",
        "error" to "Error",
        "delete" to "Delete",
        "volume_adjust" to "Volume adjust"
    )

    private const val SFX_PRELOAD_DELAY_MS = 1500L
    private const val SAMPLE_RATE = 22050
    private val IS_ROBOLECTRIC =
        "robolectric".equals(Build.FINGERPRINT, ignoreCase = true)

    private val loader = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lain-sfx-loader").apply { isDaemon = true }
    }
    private val player = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lain-sfx-player").apply {
            isDaemon = true; priority = Thread.MAX_PRIORITY
        }
    }
    private val lastAt = AtomicLongArray(ACTIONS.size)
    private val soundIds = ConcurrentHashMap<String, Int>()
    private val loaded = ConcurrentHashMap.newKeySet<Int>()

    @Volatile private var pool: SoundPool? = null
    @Volatile private var initialized = false
    @Volatile private var clickSuppressUntil = 0L
    @Volatile private var activeClickStream = 0
    @Volatile private var audioManager: AudioManager? = null
    @Volatile private var notificationManager: NotificationManager? = null

    /** True while the phone is silent/vibrate or DND filters sounds. */
    private fun phoneIsQuiet(): Boolean {
        val ringer = audioManager?.ringerMode
            ?: AudioManager.RINGER_MODE_NORMAL
        val filter = notificationManager?.currentInterruptionFilter
            ?: NotificationManager.INTERRUPTION_FILTER_ALL
        return ringer != AudioManager.RINGER_MODE_NORMAL ||
            (filter != NotificationManager.INTERRUPTION_FILTER_ALL &&
                filter != NotificationManager.INTERRUPTION_FILTER_UNKNOWN)
    }

    fun init(context: Context) {
        if (IS_ROBOLECTRIC || initialized) return
        val appCtx = context.applicationContext
        audioManager = appCtx.getSystemService(Context.AUDIO_SERVICE)
            as? AudioManager
        notificationManager = appCtx.getSystemService(
            Context.NOTIFICATION_SERVICE) as? NotificationManager
        synchronized(this) {
            if (initialized) return
            initialized = true
        }
        loader.execute {
            runCatching {
                // Media, not sonification: screen recorders capture the
                // media stream, and UI sounds follow media volume.
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val sp = SoundPool.Builder()
                    .setMaxStreams(4)
                    .setAudioAttributes(attrs)
                    .build()
                sp.setOnLoadCompleteListener { _, sampleId, status ->
                    if (status == 0) loaded += sampleId
                }
                pool = sp
                val dir = File(appCtx.cacheDir, "lain-sfx").apply {
                    mkdirs()
                }
                val first = listOf("tap", "toggle_on", "toggle_off",
                    "volume_adjust")
                first.forEach { action ->
                    soundIds[action] = sp.load(
                        toneFile(dir, action).absolutePath, 1)
                }
                runCatching { Thread.sleep(SFX_PRELOAD_DELAY_MS) }
                ACTIONS.map { it.first }
                    .filter { it !in first }
                    .forEach { action ->
                        soundIds[action] = sp.load(
                            toneFile(dir, action).absolutePath, 1)
                    }
            }
        }
    }

    fun play(context: Context, action: String, preview: Boolean = false) {
        try {
            if (IS_ROBOLECTRIC) return
            init(context)
            val sp = PreferenceManager
                .getDefaultSharedPreferences(context)
            val volume = sp.getInt("sound_volume", 70)
                .coerceIn(0, 100) / 100f
            if (volume <= 0.01f) return
            if (!preview) {
                if (!sp.getBoolean("sound_enabled", true)) return
                if (!sp.getBoolean("sound_$action", true)) return
                if (sp.getBoolean("sound_respect_silent", true) &&
                    phoneIsQuiet()) return
            }
            val soundPool = pool ?: return
            val sid = soundIds[action] ?: return
            if (sid !in loaded) return
            val now = SystemClock.elapsedRealtime()
            if (!preview && action == "tap" &&
                now < clickSuppressUntil) return
            val idx = ACTIONS.indexOfFirst { it.first == action }
            if (idx < 0) return
            val gap = when (action) {
                "tap" -> 95L
                "volume_adjust" -> 65L
                "toggle_on", "toggle_off" -> 90L
                else -> 160L
            }
            val prev = lastAt.get(idx)
            if (!preview && now - prev < gap) return
            if (!lastAt.compareAndSet(idx, prev, now)) return
            // A bigger sound replaces the tap that triggered it.
            if (!preview && action != "tap" &&
                action != "volume_adjust") {
                clickSuppressUntil = now + 150L
            }
            val gain = volume.toDouble().pow(1.4).toFloat()
                .coerceIn(0f, 1f)
            player.execute {
                runCatching {
                    if (action == "tap" || action == "volume_adjust") {
                        if (activeClickStream != 0) {
                            soundPool.stop(activeClickStream)
                        }
                        activeClickStream =
                            soundPool.play(sid, gain, gain, 1, 0, 1f)
                    } else {
                        if (activeClickStream != 0) {
                            soundPool.stop(activeClickStream)
                            activeClickStream = 0
                        }
                        soundPool.play(sid, gain, gain, 2, 0, 1f)
                    }
                }
            }
        } catch (_: Exception) { }
    }

    // ---- generated tones -------------------------------------------------

    private data class Note(
        val fromHz: Double, val toHz: Double,
        val startMs: Int, val durMs: Int, val amp: Double = 0.8
    )

    private fun recipe(action: String): List<Note> = when (action) {
        "toggle_on" -> listOf(
            Note(659.0, 659.0, 0, 70), Note(988.0, 988.0, 55, 110))
        "toggle_off" -> listOf(
            Note(740.0, 740.0, 0, 65), Note(523.0, 523.0, 50, 100))
        "navigation" -> listOf(Note(523.0, 784.0, 0, 130, 0.65))
        "success" -> listOf(
            Note(659.0, 659.0, 0, 90), Note(784.0, 784.0, 75, 90),
            Note(1047.0, 1047.0, 150, 170))
        "error" -> listOf(
            Note(233.0, 233.0, 0, 130, 0.9),
            Note(185.0, 185.0, 115, 190, 0.9))
        "delete" -> listOf(Note(440.0, 196.0, 0, 180, 0.8))
        "volume_adjust" -> listOf(Note(988.0, 988.0, 0, 45, 0.55))
        else -> listOf(Note(880.0, 659.0, 0, 60, 0.7)) // tap
    }

    private fun toneFile(dir: File, action: String): File {
        val file = File(dir, "lain_sfx_v1_$action.wav")
        val bytes = renderWav(recipe(action))
        if (!file.exists() || file.length() != bytes.size.toLong()) {
            file.writeBytes(bytes)
        }
        return file
    }

    /** 16-bit mono PCM WAV: sine + soft harmonic, exp-decay envelope. */
    private fun renderWav(notes: List<Note>): ByteArray {
        val totalMs = notes.maxOf { it.startMs + it.durMs } + 20
        val frames = SAMPLE_RATE * totalMs / 1000
        val pcm = ShortArray(frames)
        for (note in notes) {
            val start = SAMPLE_RATE * note.startMs / 1000
            val count = SAMPLE_RATE * note.durMs / 1000
            var phase = 0.0
            for (i in 0 until count) {
                val t = i.toDouble() / count
                val hz = note.fromHz + (note.toHz - note.fromHz) * t
                phase += 2.0 * PI * hz / SAMPLE_RATE
                val env = exp(-3.2 * t) *
                    (1.0 - exp(-40.0 * i / SAMPLE_RATE))
                val s = sin(phase) + 0.28 * sin(2.0 * phase) +
                    0.08 * sin(3.0 * phase)
                val mixed = pcm[start + i] / 32767.0 +
                    tanh(s * note.amp * env) * 0.72
                pcm[start + i] = (mixed.coerceIn(-1.0, 1.0) * 32767)
                    .toInt().toShort()
            }
        }
        val dataSize = frames * 2
        val out = ByteArray(44 + dataSize)
        fun putInt(off: Int, v: Int) {
            for (b in 0..3) out[off + b] = (v shr (8 * b)).toByte()
        }
        fun putShort(off: Int, v: Int) {
            out[off] = v.toByte(); out[off + 1] = (v shr 8).toByte()
        }
        "RIFF".toByteArray().copyInto(out, 0)
        putInt(4, 36 + dataSize)
        "WAVEfmt ".toByteArray().copyInto(out, 8)
        putInt(16, 16); putShort(20, 1); putShort(22, 1)
        putInt(24, SAMPLE_RATE); putInt(28, SAMPLE_RATE * 2)
        putShort(32, 2); putShort(34, 16)
        "data".toByteArray().copyInto(out, 36)
        putInt(40, dataSize)
        for (i in pcm.indices) putShort(44 + i * 2, pcm[i].toInt())
        return out
    }
}
