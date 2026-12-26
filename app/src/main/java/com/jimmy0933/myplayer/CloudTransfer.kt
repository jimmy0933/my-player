package com.jimmy0933.myplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequest
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

/** The saved list of a background transfer and the one job that works through it. */
open class TransferQueue(
    val workName: String, private val key: String, private val worker: Class<out CloudTransferWorker>
) {
    /** True while a run is really working in this process. */
    @Volatile var active = false
    val running = Mutex()

    fun read(context: Context): Set<String> = QueueStore.read(context, key)
    fun remove(context: Context, values: Collection<String>) = QueueStore.remove(context, key, values)
    fun pending(context: Context): Int = read(context).size

    /** Adds entries and starts (or continues) the transfer. */
    protected fun add(context: Context, values: Collection<String>) {
        QueueStore.add(context, key, values)
        resume(context)
    }

    /**
     * Continues the queue now, also when a retry is still waiting for its delay.
     * [restart] stops a running run first, so that it follows a changed network choice.
     */
    fun resume(context: Context, restart: Boolean = false) {
        val request = OneTimeWorkRequest.Builder(worker)
            .setConstraints(TransferNetwork.constraints(context))
            .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(context).enqueueUniqueWork(workName,
            if (active && !restart) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, request)
    }

    /**
     * Files are still queued but the last run gave up or waits for its next
     * try. A run the user cancelled does not count. Blocking: call on IO.
     */
    fun stalled(context: Context): Boolean = pending(context) > 0 && runCatching {
        WorkManager.getInstance(context).getWorkInfosForUniqueWork(workName).get()
    }.getOrDefault(emptyList()).none {
        it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.CANCELLED
    }

    open fun cancel(context: Context) {
        QueueStore.clear(context, key)
        WorkManager.getInstance(context).cancelUniqueWork(workName)
    }
}

/** What backup and download have in common: one run at a time, the notification and the result. */
abstract class CloudTransferWorker(
    context: Context, params: WorkerParameters, private val queue: TransferQueue,
    private val notificationId: Int, private val icon: Int, private val title: String
) : CoroutineWorker(context, params) {

    protected abstract suspend fun transfer(): Result

    // One run at a time: a stopped run may still be finishing its last request
    // when the system already starts the next one.
    final override suspend fun doWork(): Result = queue.running.withLock {
        queue.active = true
        try {
            AppLog.init(applicationContext)
            AppLog.i(javaClass.simpleName, "開始（第 ${runAttemptCount + 1} 次）")
            runCatching { setForeground(notification("準備中…", -1)) }
                .onFailure { AppLog.e(javaClass.simpleName, "無法以前景服務執行（離開 App 後可能被系統暫停）", it) }
            transfer()
        } finally { queue.active = false }
    }

    private fun notification(text: String, percent: Int): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, "Google 雲端備份", NotificationManager.IMPORTANCE_LOW))
        }
        val built = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(icon)
            .setContentTitle(title)
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent.coerceIn(0, 100), percent < 0)
            // Tap opens My Player; 取消 stops this run (the queue is kept for next time).
            .setContentIntent(PendingIntent.getActivity(applicationContext, 0,
                applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消",
                WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build()
        return ForegroundInfo(notificationId, built, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    /** Shows [percent] (-1 = unknown) of file [index] of [count] in the notification and in the app. */
    protected fun showProgress(text: String, percent: Int, index: Int, count: Int, name: String) {
        runCatching {
            setForegroundAsync(notification("${index + 1}/$count $text", percent))
            setProgressAsync(workDataOf(CloudBackupWorker.DONE to index, CloudBackupWorker.TOTAL to count,
                CloudBackupWorker.CURRENT to name, CloudBackupWorker.PERCENT to percent.coerceAtLeast(0)))
        }
    }

    protected fun output(done: Int, skipped: Int, failed: Int, total: Int, error: String) = workDataOf(
        CloudBackupWorker.DONE to done, CloudBackupWorker.SKIPPED to skipped,
        CloudBackupWorker.FAILED to failed, CloudBackupWorker.TOTAL to total, CloudBackupWorker.ERROR to error)

    /** [temporary]: how many of the failures are worth another automatic try. */
    protected fun finish(done: Int, skipped: Int, failed: Int, total: Int, error: String, temporary: Int): Result {
        AppLog.i(javaClass.simpleName, "結束：成功 $done，略過 $skipped，失敗 $failed / $total，" +
            "佇列剩 ${queue.pending(applicationContext)}")
        if (isStopped) {
            AppLog.w(javaClass.simpleName, "被中止" +
                (if (Build.VERSION.SDK_INT >= 31) "（原因代碼 $stopReason）" else "") + "，未完成的保留在佇列")
            return Result.retry()
        }
        val output = output(done, skipped, failed, total, error)
        return when {
            failed == 0 -> Result.success(output)
            // WorkManager runs it again after a delay, once there is a network.
            temporary > 0 && (done > 0 || runAttemptCount < MAX_ATTEMPTS) -> Result.retry()
            else -> Result.failure(output)
        }
    }

    companion object {
        private const val CHANNEL = "cloud_backup"
        const val MAX_ATTEMPTS = 8
        const val RECONNECT = "需要重新連結 Google 帳號，連結後會自動從中斷處繼續"
    }
}
