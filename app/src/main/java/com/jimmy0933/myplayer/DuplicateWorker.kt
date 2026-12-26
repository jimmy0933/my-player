package com.jimmy0933.myplayer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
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
import androidx.work.workDataOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/** The current duplicate check: running, or finished and not closed yet. */
internal object DuplicateRun {
    var check by mutableStateOf<DuplicateCheck?>(null)
    /** Whether its window is shown; the check goes on without it. */
    var open by mutableStateOf(false)
    const val SHOW = "show_duplicates"

    private fun file(context: Context) = File(context.filesDir, "duplicates.json")

    fun start(context: Context, cloud: Boolean) {
        file(context).delete()
        context.getSystemService(NotificationManager::class.java).cancel(DuplicateWorker.FINISHED_ID)
        check = DuplicateCheck(cloud)
        open = true
        DuplicateWorker.enqueue(context, cloud)
    }

    /** Stops a running check, or forgets the result. */
    fun close(context: Context) {
        check = null
        open = false
        file(context).delete()
        context.getSystemService(NotificationManager::class.java).cancel(DuplicateWorker.FINISHED_ID)
        WorkManager.getInstance(context).cancelUniqueWork(DuplicateWorker.WORK_NAME)
    }

    /** Keeps the result for when Android has closed the app before it was seen. */
    fun save(context: Context, cloud: Boolean, groups: List<DuplicateGroup>) {
        val json = JSONObject().put("cloud", cloud).put("groups", JSONArray(groups.map { group ->
            JSONArray(group.sets.map { set -> JSONArray(set.map { it.key }) }) }))
        val part = File(context.filesDir, "duplicates.tmp")
        part.writeText(json.toString())
        part.renameTo(file(context))
    }

    /** Blocking part on IO. The saved result with the files that still exist. */
    suspend fun load(context: Context): DuplicateCheck? = withContext(Dispatchers.IO) {
        runCatching {
            val file = file(context)
            if (!file.isFile) return@withContext null
            val json = JSONObject(file.readText())
            val cloud = json.getBoolean("cloud")
            val media = (if (cloud) CloudListCache.load(context)?.first.orEmpty()
                else MediaLibrary.load(context)).associateBy { it.key }
            fun JSONArray.arrays() = (0 until length()).map { getJSONArray(it) }
            val groups = json.getJSONArray("groups").arrays().map { group ->
                DuplicateGroup(group.arrays().map { set ->
                    (0 until set.length()).mapNotNull { media[set.getString(it)] }
                }.filter { it.isNotEmpty() })
            }.filter { it.items.size > 1 }
            DuplicateCheck(cloud).apply { found = groups }
        }.onFailure { AppLog.w("Duplicates", "無法讀取上次的結果", it) }.getOrNull()
    }
}

/**
 * Looks for duplicate videos in the background, with a progress notification. If
 * Android stops it, it starts again later and [VideoPrints] skips what was read already.
 */
class DuplicateWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    companion object {
        const val WORK_NAME = "duplicate_check"
        const val FINISHED_ID = 4110
        private const val NOTIFICATION_ID = 4109
        private const val CHANNEL = "duplicate_check"
        private const val CLOUD = "cloud"

        fun enqueue(context: Context, cloud: Boolean) {
            val request = OneTimeWorkRequestBuilder<DuplicateWorker>()
                .setInputData(workDataOf(CLOUD to cloud))
                .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(
                    if (cloud) NetworkType.CONNECTED else NetworkType.NOT_REQUIRED).build())
                .build()
            WorkManager.getInstance(context).enqueueUniqueWork(WORK_NAME, ExistingWorkPolicy.REPLACE, request)
        }
    }

    private val manager = applicationContext.getSystemService(NotificationManager::class.java)

    private fun builder(title: String, text: String): NotificationCompat.Builder {
        if (manager.getNotificationChannel(CHANNEL) == null) manager.createNotificationChannel(
            NotificationChannel(CHANNEL, "檢查重複影片", NotificationManager.IMPORTANCE_LOW))
        val open = applicationContext.packageManager.getLaunchIntentForPackage(applicationContext.packageName)
            ?.putExtra(DuplicateRun.SHOW, true)?.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return NotificationCompat.Builder(applicationContext, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle(title).setContentText(text).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(applicationContext, NOTIFICATION_ID, open,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
    }

    private fun foreground(check: DuplicateCheck): ForegroundInfo {
        val percent = (check.progress * 100).toInt()
        return ForegroundInfo(NOTIFICATION_ID,
            builder(if (check.cloud) "檢查雲端重複影片" else "檢查本機重複影片",
                check.step + if (percent >= 0) " $percent%" else "")
                .setOngoing(true).setProgress(100, percent.coerceIn(0, 100), percent < 0)
                .addAction(android.R.drawable.ic_menu_close_clear_cancel, "取消",
                    WorkManager.getInstance(applicationContext).createCancelPendingIntent(id))
                .build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
    }

    override suspend fun doWork(): Result {
        val context = applicationContext
        AppLog.init(context)
        val cloud = inputData.getBoolean(CLOUD, false)
        val check = withContext(Dispatchers.Main) {
            DuplicateRun.check?.takeIf { it.cloud == cloud && it.found == null && it.error == null }
                ?: DuplicateCheck(cloud).also { DuplicateRun.check = it }
        }
        AppLog.i("Duplicates", "開始檢查${if (cloud) "雲端" else "本機"}重複影片（第 ${runAttemptCount + 1} 次）")
        runCatching { setForeground(foreground(check)) }
            .onFailure { AppLog.w("Duplicates", "無法以前景服務執行（離開 App 後可能被系統暫停）", it) }
        var shownAt = 0L
        fun progress(value: Float) {
            if (!check.report(value)) return
            val now = SystemClock.elapsedRealtime()
            if (now - shownAt < 1_000) return
            shownAt = now
            runCatching { setForegroundAsync(foreground(check)) }
        }
        fun step(text: String) { check.step = text; check.progress = -1f; shownAt = 0L }
        try {
            val items: List<LocalMedia>
            val exact: List<List<LocalMedia>>
            if (cloud) {
                step("讀取雲端清單")
                val listing = withContext(Dispatchers.IO) { CloudDrive.listAll(context) }
                listing.needAuth.firstOrNull()?.let { throw it }
                if (listing.errors.isNotEmpty())
                    throw java.io.IOException("有帳號讀取失敗：${listing.errors.first()}")
                CloudListCache.save(context, listing.items, listing.folders)
                check.listing = listing
                items = listing.items
                exact = Duplicates.inCloud(items)
            } else {
                step("比對影片內容")
                items = MediaLibrary.load(context)
                withContext(Dispatchers.IO) { VideoPrints.open(context, items.map { it.key }.toSet()) }
                exact = Duplicates.onPhone(context, items, ::progress)
            }
            step("比對影片畫面")
            val groups = Duplicates.withLookalikes(context, items, exact, ::progress)
            if (isStopped || DuplicateRun.check !== check) return Result.success()
            withContext(Dispatchers.IO) { DuplicateRun.save(context, cloud, groups) }
            check.found = groups
            AppLog.i("Duplicates", "檢查完成：${items.count { it.isVideo }} 個影片，${groups.size} 組重複")
            finished("重複影片檢查完成", if (groups.isEmpty()) "沒有重複的影片" else "找到 ${groups.size} 組，點這裡查看")
            return Result.success()
        } catch (e: CancellationException) {
            // 取消 in the notification ends the check; stopped by Android it runs again later.
            withContext(NonCancellable + Dispatchers.IO) {
                val cancelled = runCatching { WorkManager.getInstance(context).getWorkInfoById(id).get()?.state }
                    .getOrNull() == WorkInfo.State.CANCELLED
                AppLog.i("Duplicates", if (cancelled) "檢查已取消" else "檢查被系統中止，稍後會繼續")
                withContext(Dispatchers.Main) {
                    if (DuplicateRun.check === check) {
                        if (cancelled) { DuplicateRun.check = null; DuplicateRun.open = false }
                        else { check.step = "等待系統繼續"; check.progress = -1f }
                    }
                }
            }
            throw e
        } catch (e: Exception) {
            AppLog.e("Duplicates", "重複檢查失敗", e)
            check.error = if (e is CloudAuthRequired) "需要重新連結 Google 帳號，請再檢查一次"
                else e.message ?: "請稍後再試"
            finished("重複影片檢查失敗", check.error!!)
            return Result.failure()
        }
    }

    /** Only needed while the app is not on screen: there it shows the result itself. */
    private fun finished(title: String, text: String) {
        if (!CloudImages.appVisible) runCatching {
            manager.notify(FINISHED_ID, builder(title, text).setAutoCancel(true).build())
        }
    }
}

/**
 * Checksums and pictures of phone videos already read, so a check that was interrupted
 * or is repeated does not read them again. One line per entry, added as they are made.
 */
internal object VideoPrints {
    private var file: File? = null
    private val known = HashMap<String, String>()

    /** Loads the entries; those of files no longer in [keys] are dropped. */
    @Synchronized
    fun open(context: Context, keys: Set<String>) {
        val source = File(context.filesDir, "video-prints.txt")
        known.clear()
        var lines = 0
        if (source.isFile) source.forEachLine { line ->
            lines++
            val at = line.indexOf('\t')
            // A line cut off by a sudden stop has no end mark.
            if (at > 0 && line.endsWith(";") && line.substring(0, at).split(' ').getOrNull(1) in keys)
                known[line.substring(0, at)] = line.substring(at + 1).dropLast(1)
        }
        if (lines != known.size) {
            val part = File(context.filesDir, "video-prints.tmp")
            part.bufferedWriter().use { out -> known.forEach { (k, v) -> out.write("$k\t$v;\n") } }
            part.renameTo(source)
        }
        file = source
    }

    @Synchronized fun get(kind: String, media: LocalMedia, stamp: Long): String? = known[id(kind, media, stamp)]

    @Synchronized
    fun put(kind: String, media: LocalMedia, stamp: Long, value: String) {
        val id = id(kind, media, stamp)
        known[id] = value
        runCatching { file?.appendText("$id\t$value;\n") }
    }

    private fun id(kind: String, media: LocalMedia, stamp: Long) = "$kind ${media.key} ${media.size} $stamp"
}
