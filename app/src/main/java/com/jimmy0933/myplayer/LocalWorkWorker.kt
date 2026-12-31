package com.jimmy0933.myplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.ForegroundInfo
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * Copies and moves files on the phone in the background, with a progress notification.
 * Finished files are noted ([LocalWorkRun]), so a run stopped by Android goes on with the rest.
 */
class LocalWorkWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        private const val WORK_NAME = "local_work"
        private const val CHANNEL = "local_work"
        private const val NOTIFICATION_ID = 4113
        private const val FINISHED_ID = 4114
        /** Left free on the phone. */
        private const val SPARE = 50L * 1024 * 1024
        private val running = Mutex()

        fun resume(context: Context) {
            val request = OneTimeWorkRequestBuilder<LocalWorkWorker>()
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS).build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME,
                if (running.isLocked) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, request)
        }

        /** The user's stop: the file being copied is dropped, finished ones stay. */
        suspend fun stop(context: Context) {
            LocalWorkRun.stopping = true
            withContext(Dispatchers.IO) {
                if (!running.tryLock()) return@withContext
                try {
                    val job = LocalWorkRun.job(context) ?: return@withContext
                    WorkManager.getInstance(context).cancelUniqueWork(WORK_NAME)
                    settle(context, job)
                    MediaOperations.scan(context, LocalWorkRun.changed(context))
                    LocalWorkRun.finish(context, job)
                } finally { running.unlock() }
            }
        }

        /**
         * After the app was closed: goes on with what is left of a job; one cancelled from
         * its notification ends here. Call on IO.
         */
        suspend fun restore(context: Context) {
            if (LocalWorkRun.work != null || running.isLocked) return
            val job = LocalWorkRun.job(context)
            if (job == null) {
                if (LocalWorkRun.result == null) LocalWorkRun.result = LocalWorkRun.savedResult(context)
                return
            }
            val cancelled = runCatching {
                WorkManager.getInstance(context).getWorkInfosForUniqueWork(WORK_NAME).get()
            }.getOrDefault(emptyList()).lastOrNull()?.state == WorkInfo.State.CANCELLED
            if (cancelled) {
                settle(context, job)
                MediaOperations.scan(context, LocalWorkRun.changed(context))
                LocalWorkRun.finish(context, job)
                return
            }
            LocalWorkRun.waiting = "準備繼續…"
            LocalWorkRun.work = LocalWork(job.kind)
            resume(context)
        }

        fun clearFinished(context: Context) =
            context.getSystemService(NotificationManager::class.java).cancel(FINISHED_ID)

        /** Clears up the file that was being written when the app was closed, or counts it if it was complete. */
        private fun settle(context: Context, job: LocalJob) {
            val current = LocalWorkRun.current(context) ?: return
            val item = job.items.getOrNull(current.index)
            if (item != null && current.index !in LocalWorkRun.steps(context)) runCatching {
                if (!job.asFiles) {
                    val uri = Uri.parse(current.goal)
                    val complete = context.contentResolver.query(uri,
                        arrayOf(MediaStore.MediaColumns.IS_PENDING), null, null, null)
                        ?.use { it.moveToFirst() && it.getInt(0) == 0 } ?: false
                    if (complete) LocalWorkRun.add(context, current.index, null)
                    else context.contentResolver.delete(uri, null, null)
                } else FileCopy.settle(current)?.let { copy ->
                    val source = MediaOperations.absolutePath(context, item)
                    if (job.move && source.isFile && source.canonicalPath != copy.canonicalPath &&
                        source.length() == copy.length()) removeOriginal(context, item, source)
                    LocalWorkRun.add(context, current.index, null,
                        if (job.move) listOf(copy.path, source.path) else listOf(copy.path))
                }
            }.onFailure { AppLog.w("LocalWork", "無法整理中斷的檔案", it) }
            LocalWorkRun.forgetCurrent(context)
        }

        /** Removes the media library's entry and the file together. */
        private fun removeOriginal(context: Context, item: LocalMedia, source: File) {
            runCatching { context.contentResolver.delete(item.uri, null, null) }
            if (source.exists() && !source.delete() && source.exists())
                throw IOException("已複製到新位置，但無法刪除原檔")
        }
    }

    private val manager = applicationContext.getSystemService(NotificationManager::class.java)
    private var shownAt = 0L
    private var noticeAt = 0L

    private fun builder(title: String, text: String): NotificationCompat.Builder {
        if (manager.getNotificationChannel(CHANNEL) == null) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "複製與移動檔案", NotificationManager.IMPORTANCE_LOW))
        val open = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
            ?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(title).setContentText(text).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(applicationContext, NOTIFICATION_ID, open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }

    private fun foreground(work: LocalWork): ForegroundInfo = ForegroundInfo(NOTIFICATION_ID,
        builder("${work.kind}檔案中", if (work.total == 0) "準備中…"
            else "${minOf(work.done + 1, work.total)}/${work.total} ${work.name}")
            .setOngoing(true)
            .setProgress(100, (work.fraction * 100).toInt().coerceAtLeast(0), work.fraction < 0f)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "停止",
                WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
            .build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)

    private fun show(work: LocalWork, now: Long = SystemClock.elapsedRealtime()) {
        if (now - shownAt < 250) return
        shownAt = now
        LocalWorkRun.work = work
        if (now - noticeAt < 1_000) return
        noticeAt = now
        if (!isStopped) runCatching { setForegroundAsync(foreground(work)) }
    }

    private fun halted() = isStopped || LocalWorkRun.stopping

    /** 停止 in the notification, as opposed to Android stopping the run. */
    private fun cancelled() = isStopped && runCatching {
        WorkManager.getInstance(applicationContext).getWorkInfoById(id).get()?.state
    }.getOrNull() == WorkInfo.State.CANCELLED

    // One run at a time: a stopped run may still be ending its last file.
    override suspend fun doWork(): Result = running.withLock {
        val context = applicationContext
        AppLog.init(context)
        val job = withContext(Dispatchers.IO) { LocalWorkRun.job(context) } ?: return@withLock Result.success()
        AppLog.i("LocalWork", "開始${job.kind}（第 ${runAttemptCount + 1} 次）：${job.items.size} 個檔案")
        LocalWorkRun.waiting = ""
        if (LocalWorkRun.work == null) LocalWorkRun.work = LocalWork(job.kind)
        runCatching { setForeground(foreground(LocalWork(job.kind))) }
            .onFailure { AppLog.w("LocalWork", "無法以前景服務執行（離開 App 後可能被系統暫停）", it) }
        // Not cut off in the middle: what was done has to be noted.
        withContext(NonCancellable + Dispatchers.IO) {
            settle(context, job)
            val complete = transfer(context, job)
            // Also the files of earlier runs: Android may have closed the app before this point.
            MediaOperations.scan(context, LocalWorkRun.changed(context))
            if (!complete && !LocalWorkRun.stopping && !cancelled()) {
                AppLog.i("LocalWork", "被系統中止，稍後繼續")
                LocalWorkRun.waiting = "被系統暫停，會自動繼續…"
                return@withContext Result.retry()
            }
            val end = LocalWorkRun.finish(context, job)
            // Only needed while the app is not on screen: there it shows the result itself.
            if (!CloudImages.appVisible) runCatching {
                manager.notify(FINISHED_ID, builder("${job.kind}檔案結束", end.message).setAutoCancel(true).build())
            }
            Result.success()
        }
    }

    /** False if it was stopped before the last file. */
    private fun transfer(context: Context, job: LocalJob): Boolean {
        val steps = LocalWorkRun.steps(context)
        val all = job.items.sumOf { it.size }
        var bytes = job.items.withIndex().filter { it.index in steps }.sumOf { it.value.size }
        var done = steps.size
        val target = File(MediaOperations.storageRoot(), FolderNavigation.normalize(job.target))
        for ((index, item) in job.items.withIndex()) {
            if (index in steps) continue
            if (halted()) return false
            var copied = 0L
            val changed = mutableListOf<String>()
            shownAt = 0L
            show(LocalWork(job.kind, done, job.items.size, item.name, bytes, all))
            val onBytes = { count: Int ->
                copied += count
                show(LocalWork(job.kind, done, job.items.size, item.name, bytes + copied, all))
                !halted()
            }
            val error = try {
                if (!(if (job.asFiles) file(context, job, index, item, target, changed, onBytes)
                    else media(context, job, index, item, onBytes))) return false
                null
            } catch (e: Exception) {
                AppLog.e("LocalWork", "${job.kind}失敗：${AppLog.file(item.name)} → ${AppLog.folder(job.target)}", e)
                "${item.name}：${e.message ?: e.javaClass.simpleName}"
            }
            LocalWorkRun.add(context, index, error, changed)
            done++
            bytes += item.size
        }
        return true
    }

    /** Into exactly the chosen folder; [changed] gets the paths Android has to look at again. False if it was stopped. */
    private fun file(context: Context, job: LocalJob, index: Int, item: LocalMedia, target: File,
                     changed: MutableList<String>, onBytes: (Int) -> Boolean): Boolean {
        if (!target.isDirectory && !target.mkdirs() && !target.isDirectory) throw IOException("無法建立資料夾：${target.path}")
        val source = MediaOperations.absolutePath(context, item)
        if (!source.isFile) throw IOException("找不到原始檔")
        if (job.move) {
            if (source.parentFile?.canonicalPath == target.canonicalPath) return true
            val goal = MediaOperations.freeName(target, source.name)
            LocalWorkRun.note(context, FileCopy.Current(index, "", goal.path, source.length()))
            if (source.renameTo(goal)) {
                changed += source.path
                changed += goal.path
                return true
            }
            // Another storage, such as an SD card: copied, then deleted there.
        }
        checkSpace(target, source.length())
        val copy = FileCopy.copy(source, target, source.name, index, { LocalWorkRun.note(context, it) }, onBytes)
            ?: return false
        changed += copy.path
        if (job.move) { removeOriginal(context, item, source); changed += source.path }
        return true
    }

    private fun checkSpace(dir: File, size: Long) {
        if (dir.usableSpace < size + SPARE) throw IOException("手機空間不足，需要 ${readableSize(size)}")
    }

    /** A copy made by the media library. False if it was stopped. */
    private fun media(context: Context, job: LocalJob, index: Int, item: LocalMedia, onBytes: (Int) -> Boolean): Boolean {
        val resolver = context.contentResolver
        checkSpace(MediaOperations.storageRoot(), item.size)
        val base = item.name.substringBeforeLast('.', item.name)
        val ext = item.name.substringAfterLast('.', if (item.isVideo) "mp4" else "jpg")
        val target = resolver.insert(if (item.isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, "${base}_${System.currentTimeMillis()}.$ext")
            put(MediaStore.MediaColumns.MIME_TYPE,
                item.mime.ifBlank { if (item.isVideo) "video/mp4" else "image/jpeg" })
            put(MediaStore.MediaColumns.RELATIVE_PATH, MediaOperations.cleanFolder(job.target, item.isVideo))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: throw IOException("無法建立目的檔案")
        var complete = false
        try {
            LocalWorkRun.note(context, FileCopy.Current(index, "", target.toString(), item.size))
            (resolver.openInputStream(item.uri) ?: throw IOException("來源檔無法開啟")).use { input ->
                (resolver.openOutputStream(target, "w") ?: throw IOException("目的檔無法開啟")).use { output ->
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        if (!onBytes(read)) return false
                    }
                }
            }
            // Hidden from other apps until this point.
            resolver.update(target, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            complete = true
            return true
        } finally {
            if (!complete) runCatching { resolver.delete(target, null, null) }
        }
    }
}
