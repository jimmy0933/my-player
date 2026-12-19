package com.jimmy0933.myplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
import android.net.Uri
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
import org.json.JSONObject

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

        private fun prefs(context: Context) =
            context.getSharedPreferences("my_player_preferences", Context.MODE_PRIVATE)

        private fun encode(media: LocalMedia): String = JSONObject()
            .put("uri", media.uri.toString()).put("name", media.name).put("mime", media.mime)
            .put("size", media.size).put("path", media.relativePath)
            .put("video", media.isVideo).put("date", media.dateAdded)
            .put("duration", media.durationMs)
            .put("account", media.cloudAccount ?: "").toString()

        private fun decode(raw: String): LocalMedia? = runCatching {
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
            prefs(context).edit().remove(QUEUE).apply()
            WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
        }

        fun enqueue(context: Context, items: List<LocalMedia>) {
            val prefs = prefs(context)
            val queue = prefs.getStringSet(QUEUE, emptySet()).orEmpty() + items.map(::encode)
            prefs.edit().putStringSet(QUEUE, queue).apply()
            val request = OneTimeWorkRequestBuilder<CloudRestoreWorker>()
                .setConstraints(Constraints.Builder()
                    .setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.KEEP, request)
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

    override suspend fun doWork(): Result {
        val context = applicationContext
        val prefs = prefs(context)
        AppLog.init(context)
        AppLog.i(javaClass.simpleName, "開始（第 ${runAttemptCount + 1} 次）")
        runCatching { setForeground(notification("準備中…", -1)) }
            .onFailure { AppLog.e(javaClass.simpleName, "無法以前景服務執行（離開 App 後可能被系統暫停）", it) }
        var done = 0
        var skipped = 0
        var failed = 0
        var lastError = ""
        val attempted = mutableSetOf<String>()
        var total = 0
        // Also picks up downloads requested while this run was in progress.
        while (!isStopped) {
        val queued = prefs.getStringSet(QUEUE, emptySet()).orEmpty() - attempted
        if (queued.isEmpty()) break
        attempted += queued
        val bad = queued.filter { decode(it) == null }
        if (bad.isNotEmpty()) prefs.edit().putStringSet(QUEUE,
            prefs.getStringSet(QUEUE, emptySet()).orEmpty() - bad.toSet()).apply()
        val items = queued.mapNotNull { raw -> decode(raw)?.let { raw to it } }
        total += items.size
        val local = MediaLibrary.load(context)
        for ((index, pair) in items.withIndex()) {
            if (isStopped) break
            val (raw, item) = pair
            val exists = CloudDrive.existsLocally(item, local)
            if (exists) AppLog.i(javaClass.simpleName,
                "略過（${CloudDrive.restoreFolder(item)} 已有同名同大小）：${item.name}")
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
                } catch (e: CloudAuthRequired) {
                    return Result.failure(workDataOf(CloudBackupWorker.ERROR to
                        "請先在 My Player 的「雲端」分頁登入 Google"))
                } catch (e: Exception) {
                    failed++
                    AppLog.e(javaClass.simpleName, "${item.name} 失敗（${item.size} bytes, ${item.relativePath}）", e)
                    lastError = "${item.name}：${e.message ?: e.javaClass.simpleName}"
                    continue
                }
            }
            val remaining = prefs.getStringSet(QUEUE, emptySet()).orEmpty() - raw
            prefs.edit().putStringSet(QUEUE, remaining).apply()
        }
        }
        val output = workDataOf(
            CloudBackupWorker.DONE to done, CloudBackupWorker.SKIPPED to skipped,
            CloudBackupWorker.FAILED to failed, CloudBackupWorker.TOTAL to total,
            CloudBackupWorker.ERROR to lastError)
        AppLog.i(javaClass.simpleName, "結束：成功 $done，略過 $skipped，失敗 $failed / $total")
        return if (failed > 0) Result.failure(output) else Result.success(output)
    }
}
