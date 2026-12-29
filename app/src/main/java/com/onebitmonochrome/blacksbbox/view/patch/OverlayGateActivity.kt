package com.onebitmonochrome.blacksbbox.view.patch

import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import com.onebitmonochrome.blacksbbox.util.LainSounds
import com.onebitmonochrome.blacksbbox.view.base.BaseActivity
import top.niunaijun.blackbox.BlackBoxCore
import top.niunaijun.blackbox.core.patch.PatchEngineUpdater
import kotlin.math.abs

/**
 * Overlay launch-gate popup. A cloned app with overlay patches
 * does not launch until its overlay build is finished: tapping
 * it (any launch path) opens this instead, with live progress.
 * When the build finishes the popup switches to Launch now; if
 * the user closed it, completion reopens it (singleTop) plus a
 * notification. Failure offers Retry, never a silent unpatched
 * launch.
 */
class OverlayGateActivity : BaseActivity() {

    private var pkg: String = ""
    private var userId: Int = 0
    private var dialog: AlertDialog? = null
    private var messageView: TextView? = null
    private var progressBar: ProgressBar? = null
    private var state: String = "building"
    private var cachedLabel: String? = null
    @Volatile private var checking = false
    private var doneSeenAt = 0L
    private val handler = Handler(Looper.getMainLooper())
    private val poll = object : Runnable {
        override fun run() {
            if (isFinishing || isDestroyed) return
            updateProgress()
            // Poll the real gate state every tick (guarded so
            // checks never stack): the old every-~3s check plus
            // ignoring terminal progress left the popup stuck
            // at "100% · Overlay build complete" (build-148).
            if (state == "building") checkState()
            handler.postDelayed(this, 750L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        LainUi.apply(this)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent?) {
        pkg = intent?.getStringExtra("pkg") ?: ""
        userId = intent?.getIntExtra("userId", 0) ?: 0
        val mode = intent?.getStringExtra("mode") ?: "building"
        if (pkg.isEmpty()) {
            finish()
            return
        }
        cancelNotification()
        doneSeenAt = 0L
        state = when (mode) {
            "finished" -> "ready"
            "failed" -> "failed"
            else -> "building"
        }
        showDialog()
        try {
            LainSounds.play(
                this,
                if (state == "ready") "success" else "error"
            )
        } catch (_: Throwable) {
        }
        handler.removeCallbacks(poll)
        if (state == "building") {
            // Bypass path (guest bind) opens us without a build
            // started yet; normal launch path already started it.
            ensureBuild()
            handler.post(poll)
        }
    }

    private fun appLabel(): String {
        cachedLabel?.let { return it }
        val label = try {
        val info = BlackBoxCore.getBPackageManager()
            .getApplicationInfo(pkg, 0, userId)
        if (info != null) {
            packageManager.getApplicationLabel(info).toString()
        } else pkg
        } catch (_: Throwable) {
            pkg
        }
        cachedLabel = label
        return label
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun showDialog() {
        dialog?.dismiss()
        val label = appLabel()
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
        }
        messageView = TextView(this).apply {
            textSize = 15f
        }
        progressBar = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            isIndeterminate = false
        }
        layout.addView(messageView)
        layout.addView(progressBar)
        val builder = AlertDialog.Builder(this)
            .setTitle(
                when (state) {
                    "ready" -> "Overlay finished"
                    "failed" -> "Overlay build failed"
                    else -> "Building overlay…"
                }
            )
            .setView(layout)
            .setCancelable(false)
        when (state) {
            "ready" -> {
                messageView?.text =
                    "$label is patched and ready to launch."
                progressBar?.progress = 100
                builder.setPositiveButton("▶ Launch now") { _, _ ->
                    launchNow()
                }
                builder.setNegativeButton("Close") { _, _ -> finish() }
            }
            "failed" -> {
                messageView?.text =
                    "The overlay for $label didn't finish, so it " +
                        "can't open yet. Check the Patch screen log, " +
                        "then retry."
                progressBar?.visibility = android.view.View.GONE
                builder.setPositiveButton("Retry build") { _, _ ->
                    state = "building"
                    doneSeenAt = 0L
                    showDialog()
                    ensureBuild()
                    handler.removeCallbacks(poll)
                    handler.post(poll)
                }
                builder.setNegativeButton("Close") { _, _ -> finish() }
            }
            else -> {
                messageView?.text =
                    "$label can't open yet — its overlay is still " +
                        "building. It will be ready to launch when " +
                        "this reaches 100%."
                builder.setNegativeButton("Close") { _, _ -> finish() }
                builder.setNeutralButton("Cancel build") { _, _ ->
                    try {
                        PatchEngineUpdater.engine(this)
                            .requestCancelBuild()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
        dialog = builder.create()
        dialog?.show()
        if (state == "building") updateProgress()
    }

    private fun updateProgress() {
        if (state != "building") return
        try {
            val progress = PatchEngineUpdater.engine(this)
                .overlayGateProgress(userId, pkg)
            progressBar?.progress = progress.percent
            val phase = progress.phase.ifEmpty { "Building overlay" }
            messageView?.text =
                "${appLabel()} can't open yet — overlay " +
                    "${progress.percent}% · $phase"
            // Terminal progress is authoritative: never sit on
            // "100% · complete" in the building dialog. Confirm
            // with a state check first; if the gate still says
            // building after a short grace (stale registration),
            // switch to finished anyway — Launch now re-runs
            // the gate, so it can never launch unpatched.
            when (progress.state) {
                "done" -> {
                    if (doneSeenAt == 0L) {
                        doneSeenAt = System.currentTimeMillis()
                        checkState()
                    } else if (System.currentTimeMillis() -
                        doneSeenAt > 2500L
                    ) {
                        transition("ready")
                    }
                }
                "failed", "cancelled" -> checkState()
                else -> if (progress.percent < 100) doneSeenAt = 0L
            }
        } catch (_: Throwable) {
        }
    }

    private fun transition(next: String) {
        if (isFinishing || isDestroyed || state == next) return
        state = next
        handler.removeCallbacks(poll)
        cancelNotification()
        showDialog()
        try {
            LainSounds.play(
                this,
                if (next == "ready") "success" else "error"
            )
        } catch (_: Throwable) {
        }
    }

    private fun ensureBuild() {
        Thread {
            try {
                val info = BlackBoxCore.getBPackageManager()
                    .getApplicationInfo(pkg, 0, userId)
                if (info != null) {
                    PatchEngineUpdater.engine(this)
                        .overlayGateState(
                            info, pkg, userId, this, true
                        )
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true }.start()
    }

    private fun checkState() {
        if (checking || state != "building") return
        checking = true
        Thread {
            val next = try {
                val info = BlackBoxCore.getBPackageManager()
                    .getApplicationInfo(pkg, 0, userId)
                if (info == null) "ready" else {
                    PatchEngineUpdater.engine(this)
                        .overlayGateState(
                            info, pkg, userId, this, false
                        )
                }
            } catch (_: Throwable) {
                "building"
            }
            checking = false
            if (next == "needed") ensureBuild()
            if (next == "ready" || next == "failed") {
                handler.post { transition(next) }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun launchNow() {
        val pending = BlackBoxCore.takePendingGateLaunch(pkg, userId)
        Thread {
            try {
                if (pending != null) {
                    BlackBoxCore.get().startActivity(pending, userId)
                } else {
                    BlackBoxCore.get().launchApk(pkg, userId)
                }
            } catch (_: Throwable) {
            }
        }.apply { isDaemon = true }.start()
        finish()
    }

    private fun cancelNotification() {
        try {
            val nm = getSystemService(
                NotificationManager::class.java
            )
            nm?.cancel(
                4200 + abs(("$userId:$pkg").hashCode() % 1000)
            )
        } catch (_: Throwable) {
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(poll)
        dialog?.dismiss()
        super.onDestroy()
    }
}
