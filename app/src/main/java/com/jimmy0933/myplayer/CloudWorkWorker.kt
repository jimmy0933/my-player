package com.jimmy0933.myplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Moves, copies, renames and deletes in Google Drive in the background, with a progress
 * notification. Finished files are noted ([CloudWorkRun]), so a run stopped by Android
 * or a lost network continues with the rest.
 */
class CloudWorkWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        private const val WORK_NAME = "cloud_work"
        private const val CHANNEL = "cloud_work"
        private const val NOTIFICATION_ID = 4111
        private const val FINISHED_ID = 4112
        /** Runs in a row without a finished file before trouble counts as an error. */
        private const val MAX_FRUITLESS = 5
        private val running = Mutex()

        /** Runs the saved job now, also when it is still waiting for its next try. */
        fun resume(context: Context) {
            val request = OneTimeWorkRequestBuilder<CloudWorkWorker>()
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME,
                if (running.isLocked) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, request)
        }

        /** The user's stop: a running job ends after the current file, a waiting one at once. */
        suspend fun stop(context: Context) {
            CloudWorkRun.stopping = true
            withContext(Dispatchers.IO) {
                if (!running.tryLock()) return@withContext
                try {
                    val job = CloudWorkRun.job(context) ?: return@withContext
                    WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
                    CloudWorkRun.finish(context, stopped(context, job))
                } finally { running.unlock() }
            }
        }

        /**
         * After the app was closed: shows what is left of a job. True if it has to be
         * started again; one cancelled from its notification ends here. Blocking.
         */
        fun restore(context: Context): Boolean {
            if (CloudWorkRun.work != null || running.isLocked) return false
            val job = CloudWorkRun.job(context)
            if (job == null) {
                if (CloudWorkRun.result == null) CloudWorkRun.result = CloudWorkRun.savedResult(context)
                return false
            }
            val cancelled = runCatching {
                WorkManager.getInstance(context).getWorkInfosForUniqueWork(WORK_NAME).get()
            }.getOrDefault(emptyList()).lastOrNull()?.state == WorkInfo.State.CANCELLED
            if (cancelled) { CloudWorkRun.finish(context, stopped(context, job)); return false }
            CloudWorkRun.waiting = "準備繼續…"
            CloudWorkRun.work = CloudWork(job.kind, CloudWorkRun.steps(context).size, job.items.size)
            return true
        }

        fun clearFinished(context: Context) =
            context.getSystemService(NotificationManager::class.java).cancel(FINISHED_ID)

        private fun stopped(context: Context, job: CloudJob): CloudWorkResult {
            if (job.wholeFolder) return CloudWorkResult(when {
                job.kind != "複製" -> "已停止${job.kind}資料夾，再${job.kind}一次會接著處理剩下的"
                FolderNavigation.parent(job.source) == FolderNavigation.parent(job.target) ->
                    "已停止複製資料夾，已複製的留在：${job.target}"
                else -> "已停止複製資料夾，再複製一次會略過已完成的"
            })
            val steps = CloudWorkRun.steps(context)
            val errors = steps.values.mapNotNull { it.error }
            return CloudWorkResult(CloudWork.summary(job.kind, job.items.size, steps.size, errors.size), errors)
        }

        private fun temporary(e: Exception) = CloudDrive.temporary(e)

        private fun reason(e: Exception) = e.message ?: e.javaClass.simpleName
    }

    private val manager = applicationContext.getSystemService(NotificationManager::class.java)
    private var shownAt = 0L

    private fun builder(title: String, text: String): NotificationCompat.Builder {
        if (manager.getNotificationChannel(CHANNEL) == null) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "整理雲端檔案", NotificationManager.IMPORTANCE_LOW))
        val open = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title).setContentText(text).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(applicationContext, NOTIFICATION_ID, open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }

    private fun foreground(work: CloudWork): ForegroundInfo = ForegroundInfo(NOTIFICATION_ID,
        builder("雲端${work.kind}中", if (work.total == 0) "準備中…"
            else "${minOf(work.done + 1, work.total)}/${work.total} ${work.name}")
            .setOngoing(true)
            .setProgress(100, (work.fraction * 100).toInt().coerceAtLeast(0), work.fraction < 0f)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止",
                WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun show(work: CloudWork) {
        CloudWorkRun.work = work
        val now = SystemClock.elapsedRealtime()
        if (now - shownAt < 1_000) return
        shownAt = now
        if (!isStopped) runCatching { setForegroundAsync(foreground(work)) }
    }

    /** Only needed while the app is not on screen: there it shows the result itself. */
    private fun notifyEnd(title: String, text: String) {
        if (!CloudImages.appVisible) runCatching {
            manager.notify(FINISHED_ID, builder(title, text).setAutoCancel(true).build())
        }
    }

    private fun halted() = isStopped || CloudWorkRun.stopping

    /** 停止 in the notification, as opposed to Android stopping the run. */
    private fun cancelled() = isStopped && runCatching {
        WorkManager.getInstance(applicationContext).getWorkInfoById(id).get()?.state
    }.getOrNull() == WorkInfo.State.CANCELLED

    // One run at a time: a stopped run may still be finishing its last file.
    override suspend fun doWork(): Result = running.withLock {
        val context = applicationContext
        AppLog.init(context)
        val job = withContext(Dispatchers.IO) { CloudWorkRun.job(context) } ?: return@withLock Result.success()
        AppLog.i("CloudWork", "開始雲端${job.kind}（第 ${runAttemptCount + 1} 次）：" +
            if (job.wholeFolder) "整個資料夾" else "${job.items.size} 個檔案")
        CloudWorkRun.waiting = ""
        CloudWorkRun.needsAuth = false
        if (CloudWorkRun.work == null) CloudWorkRun.work = CloudWork(job.kind)
        runCatching { setForeground(foreground(CloudWork(job.kind))) }
            .onFailure { AppLog.w("CloudWork", "無法以前景服務執行（離開 App 後可能被系統暫停）", it) }
        if (job.changesFolder && !waitForBackup(context, job)) return@withLock Result.success()
        try {
            // Not cut off in the middle: what was done has to be noted.
            withContext(NonCancellable + Dispatchers.IO) { work(context, job) }
        } finally {
            if (job.changesFolder) CloudTree.lock.unlock()
        }
    }

    /** Takes [CloudTree.lock]. False if the user stopped the job meanwhile. */
    private suspend fun waitForBackup(context: Context, job: CloudJob): Boolean {
        if (CloudTree.lock.tryLock()) return true
        AppLog.i("CloudWork", "正在備份，目前的檔案傳完後開始")
        CloudWorkRun.waiting = "等目前的檔案備份完後開始…"
        CloudTree.folderWaiting = true
        try {
            do {
                if (CloudWorkRun.stopping) {
                    withContext(NonCancellable + Dispatchers.IO) { CloudWorkRun.finish(context, stopped(context, job)) }
                    return false
                }
                delay(500)
            } while (!CloudTree.lock.tryLock())
        } catch (e: CancellationException) {
            withContext(NonCancellable + Dispatchers.IO) {
                if (cancelled()) CloudWorkRun.finish(context, stopped(context, job))
                else CloudWorkRun.waiting = "等待網路或系統，會自動繼續…"
            }
            throw e
        } finally {
            CloudTree.folderWaiting = false
        }
        CloudWorkRun.waiting = ""
        return true
    }

    private fun work(context: Context, job: CloudJob): Result {
        tries = CloudWorkRun.tries(context)
        val end = try {
            when {
                job.wholeFolder && job.kind == "複製" -> copyFolder(context, job)
                job.wholeFolder -> moveFolder(context, job)
                else -> files(context, job)
            }
        } catch (e: CloudAuthRequired) {
            AppLog.w("CloudWork", "帳號 ${e.account} 需要重新連結，暫停（進度保留）")
            CloudWorkRun.waiting = "需要重新連結 Google 帳號，點這裡繼續"
            CloudWorkRun.needsAuth = true
            notifyEnd("雲端${job.kind}暫停", "需要重新連結 Google 帳號，打開 App 後繼續")
            return Result.failure()
        } catch (e: Exception) {
            AppLog.e("CloudWork", "雲端${job.kind}失敗", e)
            if (halted() || temporary(e) && mayRetry) null
                else CloudWorkResult("雲端${job.kind}失敗：${reason(e)}")
        } ?: if (CloudWorkRun.stopping || cancelled()) stopped(context, job) else null
        if (end == null) {
            CloudWorkRun.setTries(context, CloudWork.fruitless(tries, progress, isStopped))
            AppLog.i("CloudWork", if (isStopped) "被系統中止，稍後繼續" else "連線不穩，稍後繼續")
            CloudWorkRun.waiting = "等待網路或系統，會自動繼續…"
            return Result.retry()
        }
        CloudWorkRun.finish(context, end)
        notifyEnd("雲端${job.kind}結束", end.message)
        return Result.success()
    }

    private var tries = 0
    private var progress = false
    private val mayRetry: Boolean get() = progress || tries < MAX_FRUITLESS

    /** Adds what went wrong for good to [errors]; true if the rest is worth another run. */
    private fun note(part: FolderOutcome, errors: MutableList<String>): Boolean {
        if (part.done > 0) progress = true
        errors += part.errors
        if (part.later.isEmpty()) return false
        if (mayRetry) return true
        errors += part.later
        return false
    }

    /** Null from these three: not finished, stopped or to be continued later. */
    private fun files(context: Context, job: CloudJob): CloudWorkResult? {
        val kind = job.kind
        val again = CloudWorkRun.begun(context)
        val steps = CloudWorkRun.steps(context).toMutableMap()
        val taken = (job.taken + steps.values.filter { it.error == null }.map { it.name }).toMutableSet()
        val total = job.items.size
        fun step(index: Int, name: String, error: String?) {
            CloudWorkRun.add(context, index, CloudStep(name, error))
            steps[index] = CloudStep(name, error)
            progress = true
        }
        // "Empty" may be out of date (another phone, an account that could not be
        // read): look again before removing the folder.
        if (kind == "刪除" && job.items.isEmpty()) {
            val now = CloudDrive.listAll(context)
            now.needAuth.firstOrNull()?.let { throw it }
            if (now.errors.isNotEmpty() || now.items.any { FolderNavigation.isInside(it.relativePath, job.source) })
                return CloudWorkResult("無法確認資料夾是空的，未刪除，請重新整理後再試")
        }
        var later = false
        var inARow = 0
        val left = job.items.withIndex().filter { it.index !in steps }
            .groupBy { it.value.cloudAccount ?: CloudDrive.accounts(context).first() }
        for ((account, files) in left) {
            if (halted()) return null
            show(CloudWork(kind, steps.size, total, files.first().value.name))
            var folder = ""
            var usable = Long.MAX_VALUE
            try {
                if (kind != "刪除") folder = CloudDrive.authed(context, account) { token ->
                    CloudDrive.ensurePath(token, CloudDrive.folderId(token), job.target, mutableMapOf())
                }
                if (kind == "複製") usable = CloudDrive.authed(context, account) { CloudDrive.quota(it, account) }.usable
            } catch (e: CloudAuthRequired) {
                throw e
            } catch (e: Exception) {
                AppLog.e("CloudWork", "雲端$kind：帳號 $account 無法使用 ${AppLog.folder(job.target)}", e)
                if (halted()) return null
                if (temporary(e) && mayRetry) later = true
                else files.forEach { step(it.index, it.value.name, "${it.value.name}：${reason(e)}") }
                continue
            }
            for ((index, item) in files) {
                if (halted()) return null
                show(CloudWork(kind, steps.size, total, item.name))
                try {
                    val name = if (kind == "刪除") item.name else FolderNavigation.freeName(item.name, taken)
                    CloudDrive.authed(context, account) { token ->
                        when (kind) {
                            "刪除" -> CloudDrive.trash(token, item)
                            "移動" -> CloudDrive.move(token, item, folder, job.target, name)
                            // An interrupted run may have copied it without noting it.
                            else -> if (!again || !CloudDrive.holds(token, folder, name, item.size)) {
                                if (item.size > usable)
                                    throw IllegalStateException("帳號 $account 空間不足（保留 1 GB）")
                                CloudDrive.copy(token, item, folder, job.target, name)
                                usable -= item.size
                            }
                        }
                    }
                    taken += name
                    step(index, name, null)
                    inARow = 0
                } catch (e: CloudAuthRequired) {
                    throw e
                } catch (e: Exception) {
                    AppLog.e("CloudWork", "雲端${kind}失敗：${AppLog.file(item.name)}", e)
                    if (isStopped) return null
                    if (temporary(e) && mayRetry) {
                        later = true
                        if (++inARow >= 3) return null
                    } else step(index, item.name, "${item.name}：${reason(e)}")
                }
            }
        }
        if (later) return null
        val errors = steps.values.mapNotNull { it.error }
        if (kind != "刪除") return CloudWorkResult(CloudWork.summary(kind, total, steps.size, errors.size), errors)
        val kept = job.source.isNotEmpty() && errors.isEmpty() && !removeFolder(context, job)
        return CloudWorkResult((if (total == 0 && !kept) "已刪除空的雲端資料夾"
            else "已從雲端刪除 ${total - errors.size} 個") +
            (if (errors.isNotEmpty()) "，失敗 ${errors.size} 個" else "") +
            if (kept) "；資料夾裡還有其他檔案或無法確認，已保留" else "", errors)
    }

    /**
     * The shown list may be old (another phone, a backup since then): the folder goes
     * only when nothing else is in it. False if it was kept.
     */
    private fun removeFolder(context: Context, job: CloudJob): Boolean = try {
        val gone = job.items.map { it.key }.toSet()
        val now = CloudDrive.listAll(context)
        if (now.unread.isNotEmpty() || now.items.any {
                it.key !in gone && FolderNavigation.isInside(it.relativePath, job.source) }) false
        else {
            CloudDrive.accounts(context).forEach { account ->
                CloudDrive.authed(context, account) { CloudDrive.trashFolder(it, job.source) }
            }
            true
        }
    } catch (e: CloudAuthRequired) {
        throw e
    } catch (e: Exception) {
        AppLog.w("CloudWork", "雲端資料夾 ${AppLog.folder(job.source)} 移到垃圾桶失敗", e)
        false
    }

    private fun moveFolder(context: Context, job: CloudJob): CloudWorkResult? {
        val verb = job.kind
        val errors = mutableListOf<String>()
        var later = false
        val accounts = CloudDrive.accounts(context)
        for ((index, account) in accounts.withIndex()) {
            if (halted()) return null
            // Drive moves a folder in one step, so the accounts are what is counted.
            show(CloudWork(verb, index, accounts.size, "${job.source.substringAfterLast('/')}（逐一處理帳號）"))
            try {
                if (note(CloudDrive.authed(context, account) {
                    CloudDrive.moveFolder(it, account, job.source, job.target) { done, total, name ->
                        show(CloudWork(verb, done, total, name))
                        !halted()
                    }
                }, errors)) later = true
            } catch (e: CloudAuthRequired) {
                throw e
            } catch (e: Exception) {
                AppLog.e("CloudWork", "${verb}雲端資料夾 ${AppLog.folder(job.source)} → ${AppLog.folder(job.target)} 失敗（$account）", e)
                if (temporary(e) && mayRetry) later = true else errors += "$account：${reason(e)}"
            }
        }
        if (halted() || later) return null
        return if (errors.isNotEmpty())
                CloudWorkResult("資料夾沒有全部${verb}完成，再${verb}一次會接著處理剩下的", errors)
            else CloudWorkResult(if (verb == "改名") "已將雲端資料夾改名為：${job.target.substringAfterLast('/')}"
                else "已移動雲端資料夾到：${job.target}", movedFrom = job.source, movedTo = job.target)
    }

    private fun copyFolder(context: Context, job: CloudJob): CloudWorkResult? {
        val accounts = CloudDrive.accounts(context)
        val listing = CloudDrive.listAll(context)
        listing.needAuth.firstOrNull()?.let { throw it }
        listing.errors.firstOrNull()?.let { throw IOException("有帳號讀取失敗：$it") }
        val inside = listing.items.filter { FolderNavigation.isInside(it.relativePath, job.source) }
        val present = listing.items.filter { FolderNavigation.isInside(it.relativePath, job.target) }
            .map { Triple(FolderNavigation.normalize(it.relativePath), it.name, it.size) }.toSet()
        // Copies stay in their account, so each one needs room before anything starts.
        inside.filter {
            Triple(FolderNavigation.rebase(it.relativePath, job.source, job.target), it.name, it.size) !in present
        }.groupBy { it.cloudAccount ?: accounts.first() }.forEach { (account, files) ->
            if (halted()) return null
            val need = files.sumOf { it.size }
            if (need > CloudDrive.authed(context, account) { CloudDrive.quota(it, account) }.usable)
                return CloudWorkResult("空間不足，未複製：$account 需要 ${readableSize(need)}（另保留 1 GB）")
        }
        val errors = mutableListOf<String>()
        var later = false
        var started = 0
        for (account in accounts) {
            if (halted()) return null
            try {
                if (note(CloudDrive.copyFolder(context, account, job.source, job.target) { name ->
                    show(CloudWork("複製", started, maxOf(started + 1, inside.size), name))
                    started++
                    !halted()
                }, errors)) later = true
            } catch (e: CloudAuthRequired) {
                throw e
            } catch (e: Exception) {
                AppLog.e("CloudWork", "複製雲端資料夾 ${AppLog.folder(job.source)} → ${AppLog.folder(job.target)} 失敗（$account）", e)
                if (temporary(e) && mayRetry) later = true else errors += "$account：${reason(e)}"
            }
        }
        if (halted() || later) return null
        return if (errors.isEmpty()) CloudWorkResult("已複製雲端資料夾到：${job.target}")
            else CloudWorkResult(if (FolderNavigation.parent(job.source) == FolderNavigation.parent(job.target))
                "資料夾沒有全部複製完成：${job.target}"
                else "資料夾沒有全部複製完成，再複製一次會略過已完成的", errors)
    }
}
