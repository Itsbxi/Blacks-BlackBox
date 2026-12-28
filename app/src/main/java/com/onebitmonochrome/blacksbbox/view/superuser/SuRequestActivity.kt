package com.onebitmonochrome.blacksbbox.view.superuser

import android.os.Bundle
import android.os.CountDownTimer
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import top.niunaijun.blackbox.core.xposed.SuGrantPolicy
import top.niunaijun.blackbox.core.xposed.VirtualRootManager

class SuRequestActivity : com.onebitmonochrome.blacksbbox.view.base.BaseActivity() {
    private var requestId: String? = null
    private var timer: CountDownTimer? = null
    private var answered = false
    private var dialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = intent.getStringExtra(EXTRA_REQUEST_ID)
        val packageName = intent.getStringExtra(EXTRA_PACKAGE_NAME).orEmpty()
        val command = intent.getStringExtra(EXTRA_COMMAND).orEmpty().take(MAX_COMMAND_LENGTH)
        if (requestId.isNullOrEmpty() || packageName.isEmpty()) {
            finish()
            return
        }

        dialog = AlertDialog.Builder(this)
            .setTitle("Virtual su request (30s)")
            .setMessage("$packageName requests:\n$command")
            .setItems(CHOICES) { _, choice ->
                when (choice) {
                    0 -> respond(SuGrantPolicy.DENY, 0)
                    1 -> respond(SuGrantPolicy.ONCE, 0)
                    2 -> respond(SuGrantPolicy.MINUTES, 5)
                    3 -> respond(SuGrantPolicy.MINUTES, 15)
                    4 -> respond(SuGrantPolicy.MINUTES, 60)
                    5 -> respond(SuGrantPolicy.ALWAYS, 0)
                }
            }
            .setOnCancelListener { respond(SuGrantPolicy.DENY, 0) }
            .setCancelable(true)
            .create()
        dialog?.show()
        timer = object : CountDownTimer(VirtualRootManager.SU_PROMPT_TIMEOUT_MILLIS, 1_000L) {
            override fun onTick(millisUntilFinished: Long) {
                dialog?.setTitle("Virtual su request (${(millisUntilFinished / 1_000L)}s)")
            }

            override fun onFinish() {
                respond(SuGrantPolicy.DENY, 0)
            }
        }.start()
    }

    override fun onDestroy() {
        timer?.cancel()
        super.onDestroy()
    }

    private fun respond(policy: SuGrantPolicy, durationMinutes: Int) {
        if (answered) return
        answered = true
        timer?.cancel()
        try {
            VirtualRootManager.resolveSuRequest(
                requestId ?: return,
                policy,
                durationMinutes
            )
        } catch (e: RuntimeException) {
            Toast.makeText(this, "Could not save su decision: ${e.message}", Toast.LENGTH_LONG).show()
        }
        dialog?.dismiss()
        finish()
    }

    companion object {
        const val EXTRA_REQUEST_ID = "requestId"
        const val EXTRA_PACKAGE_NAME = "packageName"
        const val EXTRA_COMMAND = "command"
        private const val MAX_COMMAND_LENGTH = 180
        private val CHOICES = arrayOf(
            "Deny",
            "Allow once",
            "Allow 5 minutes",
            "Allow 15 minutes",
            "Allow 60 minutes",
            "Always allow"
        )
    }
}
