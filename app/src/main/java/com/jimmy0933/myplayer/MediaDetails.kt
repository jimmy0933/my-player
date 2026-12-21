package com.jimmy0933.myplayer

import android.content.Context
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** File details shown from the viewer's ⋮ menu (詳細資料). */
object MediaDetails {
    private val format = DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss")

    fun time(epochMillis: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        format.format(Instant.ofEpochMilli(epochMillis).atZone(zone))

    /** Label/value rows; anything Android does not know is left out. */
    suspend fun load(context: Context, media: LocalMedia): List<Pair<String, String>> =
        withContext(Dispatchers.IO) {
            val rows = mutableListOf<Pair<String, String>>()
            rows += "名稱" to media.name
            rows += "類型" to (media.mime.ifBlank { if (media.isVideo) "影片" else "照片" })
            if (media.size > 0) rows += "大小" to "${readableSize(media.size)}（${"%,d".format(media.size)} bytes）"
            if (media.isVideo && media.durationMs > 0) rows += "長度" to PlayerMath.durationLabel(media.durationMs)

            if (CloudDrive.isCloud(media)) {
                rows += "位置" to "Google 雲端備份"
                media.cloudAccount?.let { rows += "雲端帳號" to it }
                if (media.relativePath.isNotBlank()) rows += "雲端資料夾" to media.relativePath.trimEnd('/')
                if (media.dateAdded > 0) rows += "加入手機" to time(media.dateAdded * 1000)
                return@withContext rows
            }

            val columns = buildList {
                add(MediaStore.MediaColumns.DATE_TAKEN)
                add(MediaStore.MediaColumns.DATE_ADDED)
                add(MediaStore.MediaColumns.DATE_MODIFIED)
                add(MediaStore.MediaColumns.WIDTH)
                add(MediaStore.MediaColumns.HEIGHT)
                add(MediaStore.MediaColumns.DATA)
            }.toTypedArray()
            var path: String? = null
            runCatching {
                context.contentResolver.query(media.uri, columns, null, null, null)?.use { c ->
                    if (!c.moveToFirst()) return@use
                    fun long(name: String): Long? = c.getColumnIndex(name).takeIf { it >= 0 && !c.isNull(it) }
                        ?.let { c.getLong(it) }?.takeIf { it > 0 }
                    val width = long(MediaStore.MediaColumns.WIDTH)
                    val height = long(MediaStore.MediaColumns.HEIGHT)
                    if (width != null && height != null) rows += "解析度" to "$width × $height"
                    long(MediaStore.MediaColumns.DATE_TAKEN)?.let { rows += "拍攝時間" to time(it) }
                    long(MediaStore.MediaColumns.DATE_ADDED)?.let { rows += "加入手機" to time(it * 1000) }
                    long(MediaStore.MediaColumns.DATE_MODIFIED)?.let { rows += "修改時間" to time(it * 1000) }
                    path = c.getColumnIndex(MediaStore.MediaColumns.DATA).takeIf { it >= 0 }
                        ?.let { c.getString(it) }
                }
            }
            when {
                !path.isNullOrBlank() -> rows += "路徑" to path!!
                media.relativePath.isNotBlank() -> rows += "資料夾" to media.relativePath.trimEnd('/')
            }
            rows
        }
}
