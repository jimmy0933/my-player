package com.jimmy0933.myplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf

/**
 * Uploads the queued local media to Google Drive in the background, with a
 * progress notification, so a long backup keeps going when the app is closed.
 * The queue is stored in preferences and survives restarts.
 */
class CloudBackupWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    companion object {
        const val WORK_NAME = "cloud_backup"
        private const val QUEUE = "cloud_backup_queue"
        private const val CHANNEL = "cloud_backup"
        private const val NOTIFICATION_ID = 4107
        const val DONE = "done"
        const val TOTAL = "total"
        const val CURRENT = "current"
        const val PERCENT = "percent"
        const val FAILED = "failed"
        const val SKIPPED = "skipped"
        const val ERROR = "error"

        private fun prefs(context: Context) =
            context.getSharedPreferences("my_player_preferences", Context.MODE_PRIVATE)

        /** Adds items to the queue and starts (or continues) the upload. */
        fun enqueue(context: Context, items: List<LocalMedia>) {
            val prefs = prefs(context)
            val queue = prefs.getStringSet(QUEUE, emptySet()).orEmpty() + items.map { it.key }
            prefs.edit().putStringSet(QUEUE, queue).apply()
            val request = OneTimeWorkRequestBuilder<CloudBackupWorker>()
                .setConstraints(Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
        }

        fun pending(context: Context): Int = prefs(context).getStringSet(QUEUE, emptySet())!!.size

        fun cancel(context: Context) {
            prefs(context).edit().remove(QUEUE).apply()
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }
    }

    private fun notification(text: String, percent: Int): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, "Google 雲端備份", NotificationManager.IMPORTANCE_LOW))
        }
        val built = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("備份到 Google 雲端")
            .setContentText(text)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setProgress(100, percent.coerceIn(0, 100), percent < 0)
            // Tap opens My Player; 取消 stops this run (the queue is kept for next time).
            .setContentIntent(android.app.PendingIntent.getActivity(applicationContext, 0,
                applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName),
                android.app.PendingIntent.FLAG_IMMUTABLE or android.app.PendingIntent.FLAG_UPDATE_CURRENT))
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消",
                WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build()
        return if (Build.VERSION.SDK_INT >= 29)
            ForegroundInfo(NOTIFICATION_ID, built, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else ForegroundInfo(NOTIFICATION_ID, built)
    }

    override suspend fun doWork(): Result {
        val context = applicationContext
        val prefs = prefs(context)
        AppLog.init(context)
        AppLog.i(javaClass.simpleName, "開始（第 ${runAttemptCount + 1} 次）")
        runCatching { setForeground(notification("準備中…", -1)) }
            .onFailure { AppLog.e(javaClass.simpleName, "無法以前景服務執行（離開 App 後可能被系統暫停）", it) }
        val token = try {
            CloudDrive.token(context)
        } catch (e: CloudAuthRequired) {
            return Result.failure(workDataOf(ERROR to "請先在 My Player 的「雲端」分頁登入 Google"))
        } catch (e: Exception) {
            AppLog.e("CloudBackupWorker", "取得權杖失敗", e)
            return Result.retry()
        }
        val folder: String
        val cloud: List<LocalMedia>
        try {
            folder = CloudDrive.folderId(token)
            cloud = CloudDrive.list(token)
        } catch (e: Exception) {
            AppLog.e("CloudBackupWorker", "無法讀取雲端資料夾", e)
            return if (runAttemptCount < 3) Result.retry()
            else Result.failure(workDataOf(ERROR to (e.message ?: "無法連線 Google 雲端")))
        }
        val folderCache = mutableMapOf<String, String>()
        var done = 0
        var skipped = 0
        var failed = 0
        var lastError = ""
        val attempted = mutableSetOf<String>()
        var total = 0
        // Keep going while items are added during the run (a second backup
        // request while this one is running only adds to the queue).
        while (!isStopped) {
        val keys = prefs.getStringSet(QUEUE, emptySet()).orEmpty() - attempted
        if (keys.isEmpty()) break
        val items = MediaLibrary.load(context).filter { it.key in keys }
        val missing = keys - items.map { it.key }.toSet()
        if (missing.isNotEmpty()) {
            // Deleted or moved locally since queued: drop them.
            AppLog.w(javaClass.simpleName, "佇列中 ${missing.size} 個本機已找不到，移除")
            prefs.edit().putStringSet(QUEUE,
                prefs.getStringSet(QUEUE, emptySet()).orEmpty() - missing).apply()
        }
        attempted += keys
        total += items.size
        AppLog.i(javaClass.simpleName, "本輪 ${items.size} 個：" + items.joinToString { it.name }.take(400))
        for ((index, item) in items.withIndex()) {
            if (isStopped) break
            if (!CloudDrive.alreadyBackedUp(item, cloud)) {
                try {
                    val target = CloudDrive.ensurePath(
                        CloudDrive.tokenBlocking(context), folder, item.relativePath, folderCache)
                    CloudDrive.upload(context, item, target,
                        tokenProvider = { CloudDrive.tokenBlocking(context) }
                    ) { sent, total ->
                        // Cancel (notification or in-app) stops mid-file, not after it.
                        if (isStopped) throw java.io.InterruptedIOException("已取消")
                        val percent = ((sent * 100) / total.coerceAtLeast(1)).toInt()
                        runCatching {
                            setForegroundAsync(notification(
                                "${index + 1}/${items.size} ${item.name}（$percent%）", percent))
                            setProgressAsync(workDataOf(
                                DONE to index, TOTAL to items.size,
                                CURRENT to item.name, PERCENT to percent))
                        }
                    }
                    done++
                } catch (e: Exception) {
                    failed++
                    AppLog.e(javaClass.simpleName, "${item.name} 失敗（${item.size} bytes, ${item.relativePath}）", e)
                    lastError = "${item.name}：${e.message ?: e.javaClass.simpleName}"
                    continue
                }
            } else skipped++
            val remaining = prefs.getStringSet(QUEUE, emptySet()).orEmpty() - item.key
            prefs.edit().putStringSet(QUEUE, remaining).apply()
        }
        }
        val output = workDataOf(DONE to done, SKIPPED to skipped, FAILED to failed,
            TOTAL to total, ERROR to lastError)
        AppLog.i(javaClass.simpleName, "結束：成功 $done，略過 $skipped，失敗 $failed / $total，" +
            "佇列剩 ${pending(context)}")
        return if (failed > 0) Result.failure(output) else Result.success(output)
    }
}
