package com.jimmy0933.myplayer

import android.content.Context
import android.net.Uri
import androidx.work.WorkerParameters
import org.json.JSONObject

/**
 * Downloads chosen Google Drive backups back to the device in the background,
 * into the folder each file was backed up from. Files that already exist
 * locally (same name and size) are skipped instead of duplicated.
 */
class CloudRestoreWorker(context: Context, params: WorkerParameters) :
    CloudTransferWorker(context, params, CloudRestoreWorker, 4108, android.R.drawable.stat_sys_download, "從 Google 雲端下載") {

    companion object : TransferQueue("cloud_restore", "cloud_restore_queue", CloudRestoreWorker::class.java) {
        /** Minimum time between progress updates (notification + WorkManager). */
        const val PROGRESS_INTERVAL_MS = 500L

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

        override fun cancel(context: Context) {
            super.cancel(context)
            CloudDrive.discardPartialDownloads(context)
        }

        fun enqueue(context: Context, items: List<LocalMedia>) = add(context, items.map(::encode))
    }

    override suspend fun transfer(): Result {
        val context = applicationContext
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
        val queued = read(context) - attempted
        if (queued.isEmpty()) break
        attempted += queued
        val bad = queued.filter { decode(it) == null }
        if (bad.isNotEmpty()) remove(context, bad)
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
                        showProgress(item.name + if (percent >= 0) "（$percent%）" else "", percent,
                            index, items.size, item.name)
                    }
                    done++
                    inARow = 0
                } catch (e: CloudAuthRequired) {
                    AppLog.w(javaClass.simpleName, "帳號 ${e.account} 需要重新連結，暫停下載（佇列保留）")
                    return Result.failure(output(done, skipped, failed, total, RECONNECT))
                } catch (e: Exception) {
                    if (isStopped) break // interrupted, not failed: the next run continues it
                    failed++
                    if (e is java.io.IOException &&
                        (e !is DriveHttpException || e.temporary || e.code == 401)) { temporary++; inARow++ }
                    // Deleted in the cloud meanwhile: trying again cannot help.
                    if (e is DriveHttpException && e.code == 404) remove(context, listOf(raw))
                    AppLog.e(javaClass.simpleName, "${AppLog.file(item.name)} 失敗（${item.size} bytes, ${AppLog.folder(item.relativePath)}）", e)
                    lastError = "${item.name}：${e.message ?: e.javaClass.simpleName}"
                    continue
                }
            }
            remove(context, listOf(raw))
        }
        }
        return finish(done, skipped, failed, total, lastError, temporary)
    }
}
