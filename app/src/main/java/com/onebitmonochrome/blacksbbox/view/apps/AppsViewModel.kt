package com.onebitmonochrome.blacksbbox.view.apps

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.lifecycle.MutableLiveData
import com.onebitmonochrome.blacksbbox.bean.AppInfo
import com.onebitmonochrome.blacksbbox.data.AppsRepository
import com.onebitmonochrome.blacksbbox.view.base.BaseViewModel


class AppsViewModel(private val repo: AppsRepository) : BaseViewModel() {

    val appsLiveData = MutableLiveData<List<AppInfo>>()

    val resultLiveData = MutableLiveData<String>()

    val launchLiveData = MutableLiveData<Boolean>()


    val updateSortLiveData = MutableLiveData<Boolean>()

    // Main-thread only (fragment calls + handler callbacks).
    private val handler = Handler(Looper.getMainLooper())
    private var retryRunnable: Runnable? = null
    private var loadGeneration = 0
    private var pendingOrder: Pair<Int, List<AppInfo>>? = null
    private var orderRunnable: Runnable? = null

    fun getInstalledApps(userId: Int) {
        // An explicit load supersedes any pending retry chain.
        loadGeneration++
        cancelRetry()
        launchOnUI {
            repo.getVmInstallList(userId, appsLiveData)
        }
    }


    fun getInstalledAppsWithRetry(userId: Int, maxRetries: Int = 3) {
        // One chain at a time: onStart + the service-available
        // callback used to stack parallel chains, each reloading the
        // whole list (icons included) every second.
        val generation = ++loadGeneration
        cancelRetry()
        attemptLoad(userId, generation, retryCount = 0, maxRetries = maxRetries)
    }

    private fun attemptLoad(
        userId: Int,
        generation: Int,
        retryCount: Int,
        maxRetries: Int
    ) {
        if (generation != loadGeneration) return
        launchOnUI {
            repo.getVmInstallList(userId, appsLiveData)
        }
        if (retryCount >= maxRetries) return
        // Check after the load has had a chance to land, not
        // immediately: the old code read the stale LiveData value
        // right after launching the async load, so it scheduled
        // retries even when apps were about to arrive.
        val runnable = Runnable {
            if (generation != loadGeneration) return@Runnable
            val currentApps = appsLiveData.value
            if (currentApps == null || currentApps.isEmpty()) {
                Log.d(
                    "AppsViewModel",
                    "No apps loaded, retrying... (${retryCount + 1}/$maxRetries)"
                )
                attemptLoad(userId, generation, retryCount + 1, maxRetries)
            }
        }
        retryRunnable = runnable
        handler.postDelayed(runnable, RETRY_DELAY_MS)
    }

    private fun cancelRetry() {
        retryRunnable?.let { handler.removeCallbacks(it) }
        retryRunnable = null
    }

    fun install(source: String, userID: Int) {
        launchOnUI {
            repo.installApk(source, userID, resultLiveData)
        }
    }

    fun unInstall(packageName: String, userID: Int) {
        launchOnUI {
            repo.unInstall(packageName, userID, resultLiveData)
        }
    }

    fun clearApkData(packageName: String,userID: Int){
        launchOnUI {
            repo.clearApkData(packageName,userID,resultLiveData)
        }
    }

    fun launchApk(packageName: String, userID: Int) {
        launchOnUI {
            repo.launchApk(packageName, userID, launchLiveData)
        }
    }

    fun updateApkOrder(userID: Int,dataList:List<AppInfo>){
        // Called on every drag-move step. Debounce so a drag writes
        // SharedPreferences once when it settles instead of on every
        // swap. Snapshot the list: the adapter mutates it in place
        // while dragging.
        pendingOrder = userID to ArrayList(dataList)
        orderRunnable?.let { handler.removeCallbacks(it) }
        val runnable = Runnable {
            val pending = pendingOrder ?: return@Runnable
            pendingOrder = null
            orderRunnable = null
            launchOnUI {
                repo.updateApkOrder(pending.first, pending.second)
            }
        }
        orderRunnable = runnable
        handler.postDelayed(runnable, ORDER_WRITE_DELAY_MS)
    }

    override fun onCleared() {
        loadGeneration++
        cancelRetry()
        orderRunnable?.let { handler.removeCallbacks(it) }
        orderRunnable = null
        // Flush a debounced order write instead of losing the drag.
        // Preference apply() is safe here (memory commit + async disk).
        pendingOrder?.let { repo.updateApkOrder(it.first, it.second) }
        pendingOrder = null
        super.onCleared()
    }

    private companion object {
        const val RETRY_DELAY_MS = 1000L
        const val ORDER_WRITE_DELAY_MS = 300L
    }
}
