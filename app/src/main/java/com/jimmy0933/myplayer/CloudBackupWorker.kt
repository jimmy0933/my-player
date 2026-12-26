package com.jimmy0933.myplayer

import android.content.Context
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit

/**
 * Uploads the queued local media to Google Drive in the background, with a
 * progress notification, so a long backup keeps going when the app is closed.
 * The queue is stored in preferences and survives restarts.
 */
class CloudBackupWorker(context: Context, params: WorkerParameters) :
    CloudTransferWorker(context, params, CloudBackupWorker, 4107, android.R.drawable.stat_sys_upload, "備份到 Google 雲端") {

    companion object : TransferQueue("cloud_backup", "cloud_backup_queue", CloudBackupWorker::class.java) {
        const val DONE = "done"
        const val TOTAL = "total"
        const val CURRENT = "current"
        const val PERCENT = "percent"
        const val FAILED = "failed"
        const val SKIPPED = "skipped"
        const val ERROR = "error"
        const val ONLY_MAIN = "主帳號只存設定，請再新增一個放備份的帳號"

        /** Adds items to the queue and starts (or continues) the upload. */
        fun enqueue(context: Context, items: List<LocalMedia>) = add(context, items.map { it.key })
    }

    /** The queue, saved upload sessions and the file list in Drive let any run continue the last. */
    override suspend fun transfer(): Result {
        val context = applicationContext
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
        val keys = read(context) - attempted
        if (keys.isEmpty()) break
        val library = MediaLibrary.load(context)
        val items = library.filter { it.key in keys }
        // Only what Android confirms is gone; a failed or refused read must not empty the queue.
        val missing = if (library.isEmpty()) emptySet()
            else (keys - items.map { it.key }.toSet()).filter { isGone(context, it) }.toSet()
        if (missing.isNotEmpty()) {
            // Deleted or moved locally since queued: drop them.
            AppLog.w(javaClass.simpleName, "佇列中 ${missing.size} 個本機已找不到，移除")
            remove(context, missing)
        }
        attempted += keys
        total += items.size
        AppLog.i(javaClass.simpleName, "本輪 ${items.size} 個：" + items.take(20).joinToString { AppLog.file(it.name) })
        for ((index, item) in items.withIndex()) {
            // Several network failures in a row: stop and let the system retry later.
            if (isStopped || inARow >= 3) break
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
                                    val target = CloudDrive.ensurePath(CloudDrive.tokenBlocking(context, slot.email),
                                        slot.root, item.relativePath, slot.folders)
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
                    return Result.failure(output(done, skipped, failed, total, RECONNECT))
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
            remove(context, listOf(item.key))
        }
        }
        return finish(done, skipped, failed, total, lastError, temporary)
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
            tokenProvider = { CloudDrive.tokenBlocking(context, slot.email) }
        ) { sent, total ->
            // Cancel (notification or in-app) stops mid-file, not after it.
            if (isStopped) throw java.io.InterruptedIOException("已取消")
            val percent = ((sent * 100) / total.coerceAtLeast(1)).toInt()
            showProgress("${item.name}（$percent%）· 帳號 #${accountNumber(slot)}", percent, index, count, item.name)
        }
    }
}
