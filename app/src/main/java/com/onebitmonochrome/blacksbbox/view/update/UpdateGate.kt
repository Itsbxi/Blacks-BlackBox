package com.onebitmonochrome.blacksbbox.view.update

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.content.FileProvider
import androidx.preference.PreferenceManager
import com.onebitmonochrome.blacksbbox.BuildConfig
import com.onebitmonochrome.blacksbbox.view.patch.LainUi
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import kotlin.concurrent.thread

/**
 * Forced update gate, Orion-Store style: when a newer build-N release
 * exists on GitHub, a fullscreen splash blocks the app until the user
 * downloads and installs it. Offline / check failure / no newer build
 * lets the app run. A known-newer build is cached, so going offline
 * after seeing it does not bypass the gate. Network checks are
 * throttled; the cached verdict applies instantly on launch.
 */
object UpdateGate {
    @Volatile var blocking: Boolean = false
        private set

    private const val API =
        "https://api.github.com/repos/Itsbxi/Blacks-BlackBox/releases/latest"
    private const val CHECK_INTERVAL_MS = 30L * 60L * 1000L

    fun check(activity: Activity) {
        val current = BuildConfig.LAINBOX_BUILD
        if (current <= 0) return // dev build: never force
        val sp = PreferenceManager.getDefaultSharedPreferences(activity)
        val cachedBuild = sp.getInt("update_latest_build", 0)
        if (cachedBuild > current) {
            show(activity, cachedBuild,
                sp.getString("update_apk_url", "") ?: "",
                sp.getString("update_notes", "") ?: "")
        }
        val last = sp.getLong("update_last_check", 0L)
        if (System.currentTimeMillis() - last < CHECK_INTERVAL_MS &&
            cachedBuild > current) return
        thread(name = "lainbox-update-check") {
            try {
                val conn = URL(API).openConnection() as HttpURLConnection
                conn.connectTimeout = 8000; conn.readTimeout = 8000
                conn.setRequestProperty("Accept", "application/vnd.github+json")
                conn.setRequestProperty("User-Agent", "LainBoxVirtual")
                if (conn.responseCode != 200) return@thread
                val json = JSONObject(conn.inputStream.bufferedReader().readText())
                val tag = json.optString("tag_name")
                val latest = tag.removePrefix("build-").toIntOrNull()
                    ?: return@thread
                val assets = json.optJSONArray("assets")
                var apkUrl = ""; var universalUrl = ""
                val abi = Build.SUPPORTED_ABIS.firstOrNull() ?: ""
                if (assets != null) for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name")
                    if (!name.endsWith(".apk")) continue
                    if (abi.isNotEmpty() && name.contains(abi))
                        apkUrl = a.optString("browser_download_url")
                    if (name.contains("universal"))
                        universalUrl = a.optString("browser_download_url")
                }
                if (apkUrl.isEmpty()) apkUrl = universalUrl
                val notes = json.optString("body")
                sp.edit().putInt("update_latest_build", latest)
                    .putString("update_apk_url", apkUrl)
                    .putString("update_notes", notes)
                    .putLong("update_last_check", System.currentTimeMillis())
                    .apply()
                if (latest > current && apkUrl.isNotEmpty()) {
                    Handler(Looper.getMainLooper()).post {
                        if (!activity.isFinishing && !blocking)
                            show(activity, latest, apkUrl, notes)
                    }
                }
            } catch (_: Exception) {
                // Offline / GitHub unreachable: allow the app unless a
                // newer build was already cached (handled above).
            }
        }
    }

    private fun dp(a: Activity, v: Int) = LainUi.dp(a, v)

    private fun show(activity: Activity, latest: Int, apkUrl: String, notes: String) {
        if (blocking) return
        blocking = true
        LainUi.apply(activity)
        val root = FrameLayout(activity).apply {
            background = if (LainUi.orion) LainUi.screenBackground(activity)
                else GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(Color.rgb(24, 20, 58), Color.rgb(10, 12, 28)))
            isClickable = true; isFocusable = true
        }
        val col = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(activity, 28), dp(activity, 64),
                dp(activity, 28), dp(activity, 40))
        }
        fun text(t: String, size: Float, color: Int, bold: Boolean = false) =
            TextView(activity).apply {
                text = t; textSize = size; setTextColor(color)
                gravity = Gravity.CENTER
                if (bold) setTypeface(typeface, Typeface.BOLD)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT)
                    .apply { topMargin = dp(activity, 10) }
            }
        col.addView(com.onebitmonochrome.blacksbbox.view.ui.MorphingLoaderView(activity).apply {
            layoutParams = LinearLayout.LayoutParams(dp(activity, 84), dp(activity, 84))
                .apply { gravity = Gravity.CENTER_HORIZONTAL }
        })
        col.addView(text("Update required", 30f, Color.WHITE, true))
        col.addView(text(
            "LainBox Virtual build-$latest is available.\n" +
            "You are on build-${BuildConfig.LAINBOX_BUILD}. " +
            "Update to use the latest features — the app stays " +
            "locked until you do. Your clones and data stay.",
            16f, Color.rgb(205, 210, 235)))
        if (notes.isNotBlank()) {
            val scroll = ScrollView(activity).apply {
                background = LainUi.glass(activity, 24)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 180))
                    .apply { topMargin = dp(activity, 20) }
            }
            scroll.addView(TextView(activity).apply {
                text = notes.take(3000); textSize = 13f
                setTextColor(Color.rgb(225, 228, 245))
                setPadding(dp(activity, 18), dp(activity, 14),
                    dp(activity, 18), dp(activity, 14))
            })
            col.addView(scroll)
        }
        val progress = ProgressBar(activity, null,
            android.R.attr.progressBarStyleHorizontal).apply {
            max = 100; visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 10))
                .apply { topMargin = dp(activity, 24) }
        }
        val status = text("", 14f, Color.rgb(205, 210, 235))
        val button = Button(activity).apply {
            text = "Download & install build-$latest"
            isAllCaps = false; textSize = 17f; setTextColor(Color.WHITE)
            background = GradientDrawable(
                GradientDrawable.Orientation.LEFT_RIGHT,
                intArrayOf(Color.rgb(108, 92, 231), Color.rgb(0, 184, 216)))
                .apply { cornerRadius = dp(activity, 18).toFloat() }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(activity, 58))
                .apply { topMargin = dp(activity, 24) }
            setOnTouchListener { v, e ->
                when (e.actionMasked) {
                    android.view.MotionEvent.ACTION_DOWN ->
                        v.animate().scaleX(0.97f).scaleY(0.97f)
                            .setDuration(110L).start()
                    android.view.MotionEvent.ACTION_UP,
                    android.view.MotionEvent.ACTION_CANCEL ->
                        v.animate().scaleX(1f).scaleY(1f)
                            .setDuration(200L).start()
                }
                false
            }
        }
        button.setOnClickListener {
            if (apkUrl.isEmpty()) {
                Toast.makeText(activity, "No APK in release; check again online",
                    Toast.LENGTH_LONG).show(); return@setOnClickListener
            }
            button.isEnabled = false
            progress.visibility = View.VISIBLE
            download(activity, apkUrl, latest, progress, status, button)
        }
        col.addView(progress); col.addView(status); col.addView(button)
        root.addView(col, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        val decor = activity.window.decorView as ViewGroup
        decor.addView(root, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT))
        // Stagger reveal.
        for (i in 0 until col.childCount) LainUi.enter(col.getChildAt(i), i * 70L)
    }

    private fun download(activity: Activity, url: String, latest: Int,
                         progress: ProgressBar, status: TextView, button: Button) {
        val main = Handler(Looper.getMainLooper())
        thread(name = "lainbox-update-download") {
            try {
                val dir = File(activity.cacheDir, "updates").apply { mkdirs() }
                val out = File(dir, "LainBoxVirtual-build-$latest.apk")
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 15000; conn.readTimeout = 30000
                conn.setRequestProperty("User-Agent", "LainBoxVirtual")
                conn.instanceFollowRedirects = true
                val total = conn.contentLengthLong
                conn.inputStream.use { input ->
                    out.outputStream().use { output ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L; var lastPct = -1
                        while (true) {
                            val n = input.read(buf); if (n < 0) break
                            output.write(buf, 0, n); done += n
                            val pct = if (total > 0)
                                (done * 100 / total).toInt() else -1
                            if (pct != lastPct) {
                                lastPct = pct
                                main.post {
                                    if (pct >= 0) progress.progress = pct
                                    status.text = if (pct >= 0)
                                        "Downloading… $pct% " +
                                        "(${done / 1048576} / ${total / 1048576} MB)"
                                    else "Downloading… ${done / 1048576} MB"
                                }
                            }
                        }
                    }
                }
                main.post {
                    progress.progress = 100
                    status.text = "Downloaded. Installing…"
                    install(activity, out, status, button)
                }
            } catch (e: Exception) {
                main.post {
                    button.isEnabled = true
                    status.text = "Download failed (${e.message}). " +
                        "Check connection and tap again."
                }
            }
        }
    }

    private fun install(activity: Activity, apk: File,
                        status: TextView, button: Button) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                !activity.packageManager.canRequestPackageInstalls()) {
                status.text = "Allow LainBox to install updates, then tap again."
                button.isEnabled = true
                button.text = "Allow install permission"
                button.setOnClickListener {
                    try {
                        activity.startActivity(Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + activity.packageName)))
                    } catch (_: Exception) { }
                    button.text = "Install downloaded update"
                    button.setOnClickListener { install(activity, apk, status, button) }
                }
                return
            }
            val uri = FileProvider.getUriForFile(activity,
                activity.packageName + ".fileprovider", apk)
            activity.startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            status.text = "Follow the system installer to finish updating."
            button.isEnabled = true
            button.text = "Install again"
            button.setOnClickListener { install(activity, apk, status, button) }
        } catch (e: Exception) {
            button.isEnabled = true
            status.text = "Install failed (${e.message}). Tap to retry."
        }
    }
}
