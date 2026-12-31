package com.jimmy0933.myplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.ServiceInfo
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import java.util.concurrent.TimeUnit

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
        private const val RECONNECT = "需要重新連結 Google 帳號，連結後會自動從中斷處繼續"

        /** Adds items to the queue and starts (or continues) the upload. */
        fun enqueue(context: Context, items: List<LocalMedia>) {
            QueueStore.add(context, QUEUE, items.map { it.key })
            resume(context)
        }

        /** True while a run is really working in this process. */
        @Volatile private var active = false
        private val running = Mutex()
        private const val MAX_ATTEMPTS = 8
        const val ONLY_MAIN = "主帳號只存設定，請再新增一個放備份的帳號"

        /**
         * Continues the queue now, also when a retry is still waiting for its delay.
         * [restart] stops a running run first, so that it follows a changed network choice.
         */
        fun resume(context: Context, restart: Boolean = false) {
            val request = OneTimeWorkRequestBuilder<CloudBackupWorker>()
                .setConstraints(TransferNetwork.constraints(context))
                .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
                .build()
            WorkManager.getInstance(context)
                .enqueueUniqueWork(WORK_NAME, if (active && !restart) ExistingWorkPolicy.APPEND_OR_REPLACE
                    else ExistingWorkPolicy.REPLACE, request)
        }

        /**
         * Files are still queued but the last run gave up or waits for its next
         * try. A run the user cancelled does not count. Blocking: call on IO.
         */
        fun stalled(context: Context): Boolean = pending(context) > 0 && runCatching {
            WorkManager.getInstance(context).getWorkInfosForUniqueWork(WORK_NAME).get()
        }.getOrDefault(emptyList()).none {
            it.state == WorkInfo.State.RUNNING || it.state == WorkInfo.State.CANCELLED
        }

        fun pending(context: Context): Int = QueueStore.read(context, QUEUE).size

        fun cancel(context: Context) {
            QueueStore.clear(context, QUEUE)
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

    // One run at a time: a stopped run may still be finishing its last request
    // when the system already starts the next one.
    override suspend fun doWork(): Result = running.withLock {
        active = true
        try {
            if (CloudTree.lock.isLocked) {
                AppLog.init(applicationContext)
                AppLog.i(javaClass.simpleName, "雲端資料夾正在整理，完成後開始備份")
                runCatching { setForeground(notification("等雲端資料夾整理完成…", -1)) }
            }
            CloudTree.lock.lock()
            treeHeld = true
            coroutineScope {
                // Stopped (user or Android): a chunk being sent ends now, not when it is through.
                val watcher = launch(Dispatchers.IO) {
                    try { awaitCancellation() } finally { if (isStopped) CloudDrive.cancelUpload() }
                }
                try { backUp() } finally { watcher.cancel() }
            }
        } finally {
            releaseTree()
            active = false
        }
    }

    /** This run holds [CloudTree.lock]. */
    private var treeHeld = false
    private fun releaseTree() {
        if (treeHeld) { treeHeld = false; CloudTree.lock.unlock() }
    }

    /** Between two files: a folder job that waits goes first, instead of after the whole backup. */
    private suspend fun letFolderJobGoFirst(slots: List<Slot>) {
        if (!CloudTree.folderWaiting) return
        AppLog.i(javaClass.simpleName, "先讓雲端資料夾整理，完成後繼續備份")
        runCatching { setForeground(notification("等雲端資料夾整理完成…", -1)) }
        releaseTree()
        while (CloudTree.folderWaiting) delay(100)
        CloudTree.lock.lock()
        treeHeld = true
        // Folders may have moved or be gone: look them up again.
        slots.forEach { it.folders.clear() }
        AppLog.i(javaClass.simpleName, "雲端資料夾整理完成，繼續備份")
    }

    /** The queue, saved upload sessions and the file list in Drive let any run continue the last. */
    private suspend fun backUp(): Result {
        val context = applicationContext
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
        val main = MainAccount.email(context)
        if (accounts.all { it == main }) return Result.failure(workDataOf(ERROR to ONLY_MAIN))
        val slots = mutableListOf<Slot>()
        val cloud = mutableListOf<LocalMedia>()
        var networkTrouble = false
        // Read several accounts at a time; the results are used in the user's order.
        val turns = Semaphore(5)
        val states = coroutineScope {
            accounts.map { account ->
                async(Dispatchers.IO) {
                    turns.withPermit {
                        fun read() = CloudDrive.authed(context, account) { token ->
                            Triple(CloudDrive.quota(token, account), CloudDrive.folderId(token),
                                CloudDrive.list(token, account))
                        }
                        runCatching {
                            try {
                                read()
                            } catch (e: java.io.IOException) {
                                // One hiccup among many accounts must not delay the whole backup.
                                if (e is DriveHttpException && !e.temporary) throw e
                                delay(3_000)
                                read()
                            }
                        }
                    }
                }
            }.awaitAll()
        }
        for ((account, state) in accounts.zip(states)) {
            try {
                val (quota, root, listed) = state.getOrThrow()
                slots += Slot(account, root, quota.usable)
                cloud += listed
                AppLog.i(javaClass.simpleName, "帳號 #${accounts.indexOf(account) + 1} 可用 " +
                    "${if (quota.limit == null) "無上限" else readableSize(quota.usable)}")
            } catch (e: CloudAuthRequired) {
                // Going on without this account would upload its files again elsewhere.
                AppLog.w(javaClass.simpleName, "帳號 $account 需要重新連結，暫停備份（佇列保留 ${pending(context)} 個）")
                return Result.failure(workDataOf(ERROR to RECONNECT))
            } catch (e: Exception) {
                networkTrouble = true
                AppLog.e(javaClass.simpleName, "帳號 $account 無法讀取", e)
            }
        }
        if (networkTrouble) {
            return if (runAttemptCount < MAX_ATTEMPTS) Result.retry()
            else Result.failure(workDataOf(ERROR to "無法讀取雲端帳號，未完成的 ${pending(context)} 個會在下次開啟 App 時繼續"))
        }
        val backedUp = BackupIndex.ofCloud(cloud)
        var done = 0
        var skipped = 0
        var failed = 0
        var lastError = ""
        var temporary = 0 // failures worth another automatic try
        var inARow = 0
        val attempted = mutableSetOf<String>()
        var total = 0
        // Keep going while items are added during the run (a second backup
        // request while this one is running only adds to the queue).
        while (!isStopped && inARow < 3) {
        val keys = QueueStore.read(context, QUEUE) - attempted
        if (keys.isEmpty()) break
        val library = MediaLibrary.load(context)
        val items = library.filter { it.key in keys }
        // Only what Android confirms is gone; a failed or refused read must not empty the queue.
        val missing = if (library.isEmpty()) emptySet()
            else (keys - items.map { it.key }.toSet()).filter { isGone(context, it) }.toSet()
        if (missing.isNotEmpty()) {
            // Deleted or moved locally since queued: drop them.
            AppLog.w(javaClass.simpleName, "佇列中 ${missing.size} 個本機已找不到，移除")
            QueueStore.remove(context, QUEUE, missing)
        }
        attempted += keys
        total += items.size
        AppLog.i(javaClass.simpleName, "本輪 ${items.size} 個：" + items.take(20).joinToString { AppLog.file(it.name) })
        for ((index, item) in items.withIndex()) {
            // Several network failures in a row: stop and let the system retry later.
            if (isStopped || inARow >= 3) break
            letFolderJobGoFirst(slots)
            if (BackupIndex.local(item) !in backedUp) {
                try {
                    // First account (in order) with room; on "storage full" from
                    // Google, mark that account full and move on to the next one.
                    var uploaded = false
                    // A half-uploaded file continues in the account it was started in.
                    val started = UploadSessions.get(context, item.key)?.account
                    for (slot in slots.sortedBy { it.email != started }) {
                        if (slot.usable < item.size) continue
                        // The main account holds settings only.
                        if (slot.email == main && slot.email != started) continue
                        try {
                            // Network hiccups (timeouts, dropped sockets) get two more
                            // tries; Google's own errors are handled below.
                            var tries = 0
                            while (true) {
                                try {
                                    val target = CloudDrive.authed(context, slot.email) { token ->
                                        CloudDrive.ensurePath(token, slot.root, item.relativePath, slot.folders)
                                    }
                                    uploadTo(context, item, slot, target, index, items.size)
                                    break
                                } catch (e: java.io.IOException) {
                                    if ((e is DriveHttpException && !e.temporary) || ++tries > 2 || isStopped) throw e
                                    AppLog.w(javaClass.simpleName, "${AppLog.file(item.name)} 網路中斷，重新上傳（第 $tries 次）")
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
                    if (!uploaded) throw IllegalStateException(
                        "所有雲端帳號空間都不足（每個帳號保留 1 GB），請新增帳號")
                    done++
                    inARow = 0
                } catch (e: CloudAuthRequired) {
                    // Google wants a tap to renew access. Stop here instead of failing
                    // every remaining file; the queue is kept and resumes after reconnecting.
                    AppLog.w(javaClass.simpleName, "帳號 ${e.account} 需要重新連結，暫停備份（佇列保留 ${pending(context)} 個）")
                    return Result.failure(workDataOf(DONE to done, SKIPPED to skipped,
                        FAILED to failed, TOTAL to total,
                        ERROR to RECONNECT))
                } catch (e: Exception) {
                    if (isStopped) break // interrupted, not failed: the next run continues it
                    failed++
                    if (e is java.io.IOException &&
                        (e !is DriveHttpException || e.temporary || e.code == 401)) { temporary++; inARow++ }
                    AppLog.e(javaClass.simpleName, "${AppLog.file(item.name)} 失敗（${item.size} bytes, ${AppLog.folder(item.relativePath)}）", e)
                    lastError = "${item.name}：${e.message ?: e.javaClass.simpleName}"
                    continue
                }
            } else skipped++
            QueueStore.remove(context, QUEUE, listOf(item.key))
        }
        }
        val output = workDataOf(DONE to done, SKIPPED to skipped, FAILED to failed,
            TOTAL to total, ERROR to lastError)
        AppLog.i(javaClass.simpleName, "結束：成功 $done，略過 $skipped，失敗 $failed / $total，" +
            "佇列剩 ${pending(context)}")
        if (isStopped) {
            AppLog.w(javaClass.simpleName, "備份被中止" +
                (if (Build.VERSION.SDK_INT >= 31) "（原因代碼 $stopReason）" else "") + "，未完成的保留在佇列")
            return Result.retry()
        }
        return when {
            failed == 0 -> Result.success(output)
            // WorkManager runs it again after a delay, once there is a network.
            temporary > 0 && (done > 0 || runAttemptCount < MAX_ATTEMPTS) -> Result.retry()
            else -> Result.failure(output)
        }
    }

    /** True only when MediaStore answered and no longer has the item. */
    private fun isGone(context: Context, key: String): Boolean = runCatching {
        context.contentResolver.query(android.net.Uri.parse(key),
            arrayOf(android.provider.MediaStore.MediaColumns._ID), null, null, null)
            ?.use { it.count == 0 } ?: false
    }.getOrDefault(false)

    private fun accountNumber(slot: Slot): Int =
        CloudDrive.accounts(applicationContext).indexOf(slot.email) + 1

    private class Slot(val email: String, val root: String, var usable: Long) {
        val folders = mutableMapOf<String, String>()
    }

    private fun uploadTo(context: Context, item: LocalMedia, slot: Slot, target: String,
                         index: Int, count: Int) {
                    CloudDrive.upload(context, item, slot.email, target,
                        tokenProvider = {
                            if (isStopped) throw java.io.InterruptedIOException("已取消")
                            CloudDrive.tokenBlocking(context, slot.email)
                        },
                        stopped = { isStopped }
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
