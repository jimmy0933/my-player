package com.jimmy0933.myplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Downloads chosen Google Drive backups back to the device in the background,
 * into the folder each file was backed up from. Files that already exist
 * locally (same name and size) are skipped instead of duplicated.
 */
class CloudRestoreWorker(context: Context, params: WorkerParameters) :
    CoroutineWorker(context, params) {

    companion object {
        const val WORK_NAME = "cloud_restore"
        private const val QUEUE = "cloud_restore_queue"
        private const val CHANNEL = "cloud_backup"
        private const val NOTIFICATION_ID = 4108
        /** Minimum time between progress updates (notification + WorkManager). */
        const val PROGRESS_INTERVAL_MS = 500L

        internal fun encode(media: LocalMedia): String = JSONObject()
            .put("uri", media.uri.toString()).put("name", media.name).put("mime", media.mime)
            .put("size", media.size).put("path", media.relativePath)
            .put("video", media.isVideo).put("date", media.dateAdded)
            .put("duration", media.durationMs)
            .put("account", media.cloudAccount ?: "").toString()

        internal fun decode(raw: String): LocalMedia? = runCatching {
            val json = JSONObject(raw)
            val uri = Uri.parse(json.getString("uri"))
            LocalMedia(
                uri = uri, id = uri.toString().hashCode().toLong(),
                name = json.getString("name"), mime = json.optString("mime"),
                size = json.optLong("size"), dateAdded = json.optLong("date"),
                durationMs = json.optLong("duration"), relativePath = json.optString("path"),
                isVideo = json.optBoolean("video"),
                cloudAccount = json.optString("account").takeIf { it.isNotBlank() }
            )
        }.getOrNull()

        fun cancel(context: Context) {
            QueueStore.clear(context, QUEUE)
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
            CloudDrive.discardPartialDownloads(context)
        }

        fun enqueue(context: Context, items: List<LocalMedia>) {
            QueueStore.add(context, QUEUE, items.map(::encode))
            resume(context)
        }

        /** True while a run is really working in this process. */
        @Volatile private var active = false
        private val running = Mutex()
        private const val MAX_ATTEMPTS = 8

        /** Unfinished downloads that no run is handling; blocking, call on IO. */
        fun stalled(context: Context): Boolean = QueueStore.read(context, QUEUE).isNotEmpty() && runCatching {
            WorkManager.getInstance(context).getWorkInfosForUniqueWork(WORK_NAME).get()
        }.getOrDefault(emptyList()).none {
            it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.CANCELLED
        }

        /**
         * Continues the queue now, also when a retry is still waiting for its delay.
         * [restart] stops a running run first, so that it follows a changed network choice.
         */
        fun resume(context: Context, restart: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<CloudRestoreWorker>()
                .setConstraints(TransferNetwork.constraints(context))
                .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, if (active && !restart) ExistingWorkPolicy.APPEND_OR_REPLACE
                    else ExistingWorkPolicy.REPLACE, request)
        }
    }

    private fun notification(text: String, percent: Int): ForegroundInfo {
        val manager = applicationContext.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(
                CHANNEL, "Google 雲端備份", NotificationManager.IMPORTANCE_LOW))
        }
        val built = NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("從 Google 雲端下載")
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

    // One run at a time: a stopped run may still be finishing its last read.
    override suspend fun doWork(): Result = running.withLock {
        active = true
        try { download() } finally { active = false }
    }

    private suspend fun download(): Result {
        val context = applicationContext
        AppLog.init(context)
        AppLog.i(javaClass.simpleName, "開始（第 ${runAttemptCount + 1} 次）")
        runCatching { setForeground(notification("準備中…", -1)) }
            .onFailure { AppLog.e(javaClass.simpleName, "無法以前景服務執行（離開 App 後可能被系統暫停）", it) }
        var done = 0
        var skipped = 0
        var failed = 0
        var lastError = ""
        var temporary = 0 // failures worth another automatic try
        var inARow = 0
        val attempted = mutableSetOf<String>()
        var total = 0
        // Also picks up downloads requested while this run was in progress.
        while (!isStopped && inARow < 3) {
        val queued = QueueStore.read(context, QUEUE) - attempted
        if (queued.isEmpty()) break
        attempted += queued
        val bad = queued.filter { decode(it) == null }
        if (bad.isNotEmpty()) QueueStore.remove(context, QUEUE, bad)
        val items = queued.mapNotNull { raw -> decode(raw)?.let { raw to it } }
        total += items.size
        val local = MediaLibrary.load(context)
        for ((index, pair) in items.withIndex()) {
            if (isStopped || inARow >= 3) break
            val (raw, item) = pair
            val exists = CloudDrive.existsLocally(item, local)
            if (exists) AppLog.i(javaClass.simpleName,
                "略過（${AppLog.folder(CloudDrive.restoreFolder(item))} 已有同名同大小）：${AppLog.file(item.name)}")
            if (exists) skipped++ else {
                try {
                    val token = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        CloudDrive.tokenFor(context, item)
                    }
                    var lastPercent = -2
                    var lastAt = 0L
                    CloudDrive.download(context, item, token) { received, total ->
                        // Cancel (notification or in-app) stops mid-file, not after it.
                        if (isStopped) throw java.io.InterruptedIOException("已取消")
                        val percent = if (total > 0) ((received * 100) / total).toInt() else -1
                        // Network reads arrive every few KB; updating the notification
                        // and WorkManager that often floods the system and freezes the UI.
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (percent == lastPercent || now - lastAt < PROGRESS_INTERVAL_MS) return@download
                        lastPercent = percent
                        lastAt = now
                        runCatching {
                            setForegroundAsync(notification(
                                "${index + 1}/${items.size} ${item.name}" +
                                    if (percent >= 0) "（$percent%）" else "", percent))
                            setProgressAsync(workDataOf(
                                CloudBackupWorker.DONE to index,
                                CloudBackupWorker.TOTAL to items.size,
                                CloudBackupWorker.CURRENT to item.name,
                                CloudBackupWorker.PERCENT to percent.coerceAtLeast(0)))
                        }
                    }
                    done++
                    inARow = 0
                } catch (e: CloudAuthRequired) {
                    AppLog.w(javaClass.simpleName, "帳號 ${e.account} 需要重新連結，暫停下載（佇列保留）")
                    return Result.failure(workDataOf(
                        CloudBackupWorker.DONE to done, CloudBackupWorker.SKIPPED to skipped,
                        CloudBackupWorker.FAILED to failed, CloudBackupWorker.TOTAL to total,
                        CloudBackupWorker.ERROR to
                            "需要重新連結 Google 帳號，連結後會自動從中斷處繼續"))
                } catch (e: Exception) {
                    if (isStopped) break // interrupted, not failed: the next run continues it
                    failed++
                    if (e is java.io.IOException &&
                        (e !is DriveHttpException || e.temporary || e.code == 401)) { temporary++; inARow++ }
                    // Deleted in the cloud meanwhile: trying again cannot help.
                    if (e is DriveHttpException && e.code == 404) QueueStore.remove(context, QUEUE, listOf(raw))
                    AppLog.e(javaClass.simpleName, "${AppLog.file(item.name)} 失敗（${item.size} bytes, ${AppLog.folder(item.relativePath)}）", e)
                    lastError = "${item.name}：${e.message ?: e.javaClass.simpleName}"
                    continue
                }
            }
            QueueStore.remove(context, QUEUE, listOf(raw))
        }
        }
        val output = workDataOf(
            CloudBackupWorker.DONE to done, CloudBackupWorker.SKIPPED to skipped,
            CloudBackupWorker.FAILED to failed, CloudBackupWorker.TOTAL to total,
            CloudBackupWorker.ERROR to lastError)
        AppLog.i(javaClass.simpleName, "結束：成功 $done，略過 $skipped，失敗 $failed / $total")
        if (isStopped) {
            AppLog.w(javaClass.simpleName, "下載被中止" +
                (if (Build.VERSION.SDK_INT >= 31) "（原因代碼 $stopReason）" else "") + "，未完成的保留在佇列")
            return Result.retry()
        }
        return when {
            failed == 0 -> Result.success(output)
            temporary > 0 && (done > 0 || runAttemptCount < MAX_ATTEMPTS) -> Result.retry()
            else -> Result.failure(output)
        }
    }
}
