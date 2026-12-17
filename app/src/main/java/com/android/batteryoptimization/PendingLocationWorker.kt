package com.android.batteryoptimization

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequest
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import com.android.batteryoptimization.network.WebSocketManager
import java.util.concurrent.TimeUnit

/**
 * 待传位置补传任务（WorkManager 兜底）。
 *
 * WorkManager 的两类调度：
 *  - [scheduleRetry]    ：位置落盘后单次调度，有网时尽快执行一次
 *  - [schedulePeriodic] ：周期兜底检查，防止进程重建/锁屏期间队列长期积压
 *
 * 补传依赖 WebSocket 长连接：未连接时拉起 [KeepAliveService] 恢复连接，
 * 连接成功后由 [WebSocketManager.onOpen] 统一调用 flushPendingLocations 补传。
 */
class PendingLocationWorker(
    context: Context,
    params: WorkerParameters
) : Worker(context, params) {

    override fun doWork(): Result {
        val context = applicationContext
        if (AMapLocationHelper.getPendingLocations(context).isEmpty()) {
            return Result.success()
        }

        if (!WebSocketManager.isConnected()) {
            // 长连接未恢复：尝试拉起保活服务，连接恢复后会自动补传
            Log.w(TAG, "WebSocket 未连接，尝试拉起保活服务")
            try {
                context.startService(Intent(context, KeepAliveService::class.java))
            } catch (e: Exception) {
                Log.e(TAG, "拉起保活服务失败", e)
            }
            return retryOrGiveUp()
        }

        WebSocketManager.flushPendingLocations(context)
        return if (AMapLocationHelper.getPendingLocations(context).isEmpty()) {
            Result.success()
        } else {
            retryOrGiveUp()
        }
    }

    /** 超过最大重试次数后放弃本轮，等待下一次周期任务兜底 */
    private fun retryOrGiveUp(): Result =
        if (runAttemptCount >= MAX_RETRY) Result.failure() else Result.retry()

    companion object {
        private const val TAG = "PendingLocWorker"
        private const val PERIODIC_WORK_NAME = "pending_location_periodic"
        private const val WORKER_RETRY_NAME = "pending_location_retry"
        private const val MAX_RETRY = 5
        private const val PERIODIC_INTERVAL_MINUTES = 15L

        /** 周期兜底：周期任务最小间隔为 15 分钟，重复调度保持已有任务不重置 */
        fun schedulePeriodic(context: Context) {
            val request = PeriodicWorkRequest.Builder(
                PendingLocationWorker::class.java,
                PERIODIC_INTERVAL_MINUTES,
                TimeUnit.MINUTES
            )
                .setConstraints(networkConstraints())
                .build()
            WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                PERIODIC_WORK_NAME,
                ExistingPeriodicWorkPolicy.KEEP,
                request
            )
        }

        /** 单次补传：位置落盘后调用，有网时尽快执行 */
        fun scheduleRetry(context: Context) {
            val request = OneTimeWorkRequest.Builder(PendingLocationWorker::class.java)
                .setConstraints(networkConstraints())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(
                WORKER_RETRY_NAME,
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        private fun networkConstraints(): Constraints =
            Constraints.Builder()
                .setRequiredNetworkType(NetworkTypEe.CONNCTED)
                .build()
    }
}
