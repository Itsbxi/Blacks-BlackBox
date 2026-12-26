package com.onebitmonochrome.blacksbbox.view.patch

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.os.Build
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Message
import android.os.Messenger
import android.os.Process
import android.content.pm.ServiceInfo
import android.util.Log
import androidx.core.app.NotificationCompat
import com.onebitmonochrome.blacksbbox.R
import top.niunaijun.blackbox.core.patch.MorpheBridge
import java.io.File

/**
 * Dedicated `:patch` process host for Morphe overlay builds.
 *
 * Morphe decodes every guest dex (TikTok: 50 dex files in a
 * 462MB merged APK) and retains the class graph while patches
 * run; in the UI/guest process that exhausted the 384MB heap
 * (build-101 log: OOM during SIM spoof, 136-patch bundle) and
 * the crash then made later launches skip the overlay. Here the
 * run gets a fresh largeHeap process of its own, an OOM kills
 * only this process (the caller logs it and falls back), and
 * the process is killed after each run so retained dex classes
 * are freed instead of lingering in a cached process.
 *
 * IPC is Messenger + file paths: inputs and outputs already live
 * on disk (bundle, guest APK/modules dir, output dir), so only
 * log/progress lines and the result summary cross the binder.
 */
class PatchProcessService : Service() {

    private val thread = HandlerThread("lainpatch-patch-process")
    private lateinit var messenger: Messenger

    @Volatile
    private var cancelled = false

    override fun onCreate() {
        super.onCreate()
        // Foreground: a bound-only background process is an
        // LMK target during a multi-minute Morphe run on a
        // 462MB guest while the guest app is foreground; being
        // killed mid-run left building.marker behind and every
        // later launch skipped the overlay (HushFeed v39).
        //
        // Preflight is load-bearing: startForeground with a
        // notification whose channel the real system does not
        // know does NOT throw here -- Android kills the process
        // asynchronously with RemoteServiceException
        // CannotPostForegroundServiceNotificationException
        // ("Bad notification for startForeground"), which the
        // caller then misreported as OOM (2026-12-26 log: heap
        // ~504MB free, died <1s after bind). That happened
        // because BlackBox's virtual notification proxy dropped
        // createNotificationChannel for this host-own :patch
        // process (no guest ProcessRecord); the proxy now
        // delegates host-own calls to the real system, and here
        // we additionally verify the channel + small icon
        // actually exist before going foreground. If anything
        // is missing, run bound-only instead of dying.
        try {
            val channelId = "lainpatch-patch"
            val nm = getSystemService(
                NotificationManager::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                nm?.createNotificationChannel(
                    NotificationChannel(
                        channelId, "LainPatch builds",
                        NotificationManager.IMPORTANCE_LOW).apply {
                        description =
                            "Morphe overlay builds for cloned apps"
                        setShowBadge(false)
                    })
            }
            val channelOk = Build.VERSION.SDK_INT < 26 ||
                nm?.getNotificationChannel(channelId) != null
            val icon = R.drawable.ic_lainpatch_notification
            if (!channelOk || icon == 0) {
                Log.w("PatchProcessService",
                    "foreground notification preflight failed " +
                        "(channelOk=" + channelOk + ", icon=" +
                        icon + "); running bound-only")
            } else {
                val notification =
                    NotificationCompat.Builder(this, channelId)
                        .setContentTitle("LainPatch")
                        .setContentText(
                            "Building Morphe overlay...")
                        .setSmallIcon(icon)
                        .setOngoing(true)
                        .setCategory(
                            NotificationCompat.CATEGORY_SERVICE)
                        .setPriority(
                            NotificationCompat.PRIORITY_LOW)
                        .build()
                if (Build.VERSION.SDK_INT >= 29) {
                    startForeground(41, notification,
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
                } else {
                    startForeground(41, notification)
                }
            }
        } catch (t: Throwable) {
            // FGS start refused (background restrictions):
            // run bound-only as before rather than not at all.
            Log.w("PatchProcessService",
                "startForeground refused; bound-only", t)
        }
        thread.start()
        messenger = Messenger(Handler(thread.looper) { msg ->
            when (msg.what) {
                MorphePatcherRunner.MSG_RUN -> {
                    // Run off the handler thread so MSG_CANCEL is
                    // processed while patching, not queued behind it.
                    val data = Bundle(msg.data)
                    val replyTo = msg.replyTo
                    Thread({ runPatch(data, replyTo) },
                        "lainpatch-morphe").start()
                    true
                }
                MorphePatcherRunner.MSG_CANCEL -> {
                    cancelled = true
                    true
                }
                else -> false
            }
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        thread.quitSafely()
        super.onDestroy()
    }

    private fun runPatch(data: Bundle, replyTo: Messenger?) {
        cancelled = false
        fun send(what: Int, payload: Bundle) {
            try {
                replyTo?.send(Message.obtain(null, what).apply {
                    this.data = payload
                })
            } catch (t: Throwable) {
                // Caller gone; the run's outputs stay on disk.
            }
        }
        // Ack first: the caller distinguishes "died during
        // startup" (notification/crash, heap untouched) from
        // "died mid-run" (possible OOM/LMK) by whether this
        // arrived, instead of labelling every binder death OOM.
        send(MorphePatcherRunner.MSG_STARTED, Bundle().apply {
            putInt("pid", Process.myPid())
            putLong("heapMaxMb",
                Runtime.getRuntime().maxMemory() / (1024 * 1024))
        })
        try {
            val bundle = File(data.getString("bundle") ?: "")
            val guest = File(data.getString("guest") ?: "")
            val outputDir = File(data.getString("outputDir") ?: "")
            val selected = data.getStringArrayList("selected")
                ?.toSet()
            val result = MorphePatcherRunner.runLocal(
                bundle, guest, outputDir, selected,
                object : MorpheBridge.Listener {
                    override fun log(line: String) {
                        send(MorphePatcherRunner.MSG_LOG,
                            Bundle().apply { putString("line", line) })
                    }

                    override fun progress(
                        task: String, done: Long, total: Long
                    ) {
                        send(MorphePatcherRunner.MSG_PROGRESS,
                            Bundle().apply {
                                putString("task", task)
                                putLong("done", done)
                                putLong("total", total)
                            })
                    }

                    override fun cancelled(): Boolean = cancelled
                }
            )
            send(MorphePatcherRunner.MSG_DONE, Bundle().apply {
                putInt("succeeded", result.patchesSucceeded)
                putInt("failed", result.patchesFailed)
                putStringArrayList("failures",
                    ArrayList(result.failures))
                putStringArrayList("dexFiles", ArrayList(
                    result.dexFiles.map { it.absolutePath }))
                putString("entriesDir",
                    result.entriesDir?.absolutePath)
                putString("manifestFile",
                    result.manifestFile?.absolutePath)
                putStringArrayList("deletedEntries",
                    ArrayList(result.deletedEntries))
            })
        } catch (t: Throwable) {
            send(MorphePatcherRunner.MSG_ERROR, Bundle().apply {
                putString("errorClass", t.javaClass.name)
                putString("errorMessage", t.message ?: t.toString())
                putBoolean("oom", t is OutOfMemoryError)
            })
        } finally {
            // Free the retained dex class graph: this process
            // exists for one run. Delay briefly so the reply
            // above is delivered before the binder dies.
            Thread {
                try {
                    Thread.sleep(400)
                } catch (ignored: InterruptedException) {
                }
                Process.killProcess(Process.myPid())
            }.start()
        }
    }
}
