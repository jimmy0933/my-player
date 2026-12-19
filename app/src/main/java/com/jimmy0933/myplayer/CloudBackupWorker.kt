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
        // The account pool: every account that is authorized right now, in the
        // user's order, with its usable space (1 GB is always kept free).
        val accounts = CloudDrive.accounts(context)
        if (accounts.isEmpty()) {
            return Result.failure(workDataOf(ERROR to "請先在「雲端」分頁新增 Google 帳號"))
        }
        val slots = mutableListOf<Slot>()
        val cloud = mutableListOf<LocalMedia>()
        var networkTrouble = false
        for (account in accounts) {
            try {
                val token = CloudDrive.tokenBlocking(context, account)
                val quota = CloudDrive.quota(token, account)
                slots += Slot(account, CloudDrive.folderId(token), quota.usable)
                cloud += CloudDrive.list(token, account)
                AppLog.i(javaClass.simpleName, "帳號 #${accounts.indexOf(account) + 1} 可用 " +
                    "${if (quota.limit == null) "無上限" else readableSize(quota.usable)}")
            } catch (e: CloudAuthRequired) {
                AppLog.w(javaClass.simpleName, "帳號 $account 需要重新連結，本次略過")
            } catch (e: Exception) {
                networkTrouble = true
                AppLog.e(javaClass.simpleName, "帳號 $account 無法讀取", e)
            }
        }
        if (slots.isEmpty()) {
            return if (networkTrouble && runAttemptCount < 3) Result.retry()
            else Result.failure(workDataOf(ERROR to "沒有可用的雲端帳號，請到「雲端」分頁重新連結"))
        }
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
                    // First account (in order) with room; on "storage full" from
                    // Google, mark that account full and move on to the next one.
                    var uploaded = false
                    for (slot in slots) {
                        if (slot.usable < item.size) continue
                        try {
                            // Network hiccups (timeouts, dropped sockets) get two more
                            // tries; Google's own errors are handled below.
                            var tries = 0
                            while (true) {
                                try {
                                    val target = CloudDrive.ensurePath(CloudDrive.tokenBlocking(context, slot.email),
                                        slot.root, item.relativePath, slot.folders)
                                    uploadTo(context, item, slot, target, index, items.size)
                                    break
                                } catch (e: java.io.IOException) {
                                    if (e is DriveHttpException || ++tries > 2 || isStopped) throw e
                                    AppLog.w(javaClass.simpleName, "${item.name} 網路中斷，重新上傳（第 $tries 次）")
                                    Thread.sleep(3_000L * tries)
                                }
                            }
                            slot.usable -= item.size
                            uploaded = true
                            break
                        } catch (e: DriveHttpException) {
                            if (!e.quotaExceeded) throw e
                            AppLog.w(javaClass.simpleName, "帳號 ${slot.email} 空間已滿，改用下一個")
                            slot.usable = 0
                        }
                    }
                    if (!uploaded) throw java.io.IOException(
                        "所有雲端帳號空間都不足（每個帳號保留 1 GB），請新增帳號")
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

    private fun accountNumber(slot: Slot): Int =
        CloudDrive.accounts(applicationContext).indexOf(slot.email) + 1

    private class Slot(val email: String, val root: String, var usable: Long) {
        val folders = mutableMapOf<String, String>()
    }

    private fun uploadTo(context: Context, item: LocalMedia, slot: Slot, target: String,
                         index: Int, count: Int) {
                    CloudDrive.upload(context, item, target,
                        tokenProvider = { CloudDrive.tokenBlocking(context, slot.email) }
                    ) { sent, total ->
                        // Cancel (notification or in-app) stops mid-file, not after it.
                        if (isStopped) throw java.io.InterruptedIOException("已取消")
                        val percent = ((sent * 100) / total.coerceAtLeast(1)).toInt()
                        runCatching {
                            setForegroundAsync(notification(
                                "${index + 1}/${count} ${item.name}（$percent%）· 帳號 #${accountNumber(slot)}", percent))
                            setProgressAsync(workDataOf(
                                DONE to index, TOTAL to count,
                                CURRENT to item.name, PERCENT to percent))
                        }
                    }
    }
}
