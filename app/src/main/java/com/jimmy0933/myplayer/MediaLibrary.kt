package com.jimmy0933.myplayer

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LocalMedia(
    val uri: Uri,
    val id: Long,
    val name: String,
    val mime: String,
    val size: Long,
    val dateAdded: Long,
    val durationMs: Long,
    val relativePath: String,
    val isVideo: Boolean,
    /** Google Drive thumbnail for backed-up items; null for local media. */
    val thumbnailUrl: String? = null,
    /** MediaStore key of the original that a Drive backup came from. */
    val cloudSourceKey: String? = null,
    /** Google account (email) holding this Drive backup; null for local media. */
    val cloudAccount: String? = null,
    /** Google's checksum of a Drive backup's content; null for local media. */
    val md5: String? = null
) {
    val folder: String get() = relativePath.trimEnd('/').substringAfterLast('/').ifBlank { "其他" }
    val key: String get() = uri.toString()
}

object MediaLibrary {
    suspend fun load(context: Context): List<LocalMedia> = withContext(Dispatchers.IO) {
        val all = mutableListOf<LocalMedia>()
        val resolver = context.contentResolver
        for (video in listOf(true, false)) {
            val collection = if (video)
                MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
            val projection = arrayOf(
                MediaStore.MediaColumns._ID,
                MediaStore.MediaColumns.DISPLAY_NAME,
                MediaStore.MediaColumns.MIME_TYPE,
                MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.DATE_ADDED,
                MediaStore.MediaColumns.RELATIVE_PATH,
                if (video) MediaStore.Video.VideoColumns.DURATION else MediaStore.Images.ImageColumns.DATE_TAKEN
            )
            try {
                resolver.query(collection, projection, null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cursor ->
                    val idIndex = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    val mimeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.MIME_TYPE)
                    val sizeIndex = cursor.getColumnIndex(MediaStore.MediaColumns.SIZE)
                    val dateIndex = cursor.getColumnIndex(MediaStore.MediaColumns.DATE_ADDED)
                    val folderIndex = cursor.getColumnIndex(MediaStore.MediaColumns.RELATIVE_PATH)
                    val durationIndex = if (video) cursor.getColumnIndex(MediaStore.Video.VideoColumns.DURATION) else -1
                    while (cursor.moveToNext()) {
                        val id = cursor.getLong(idIndex)
                        val name = if (nameIndex >= 0) cursor.getString(nameIndex).orEmpty() else ""
                        val mime = if (mimeIndex >= 0) cursor.getString(mimeIndex).orEmpty() else ""
                        val path = if (folderIndex >= 0) cursor.getString(folderIndex).orEmpty() else ""
                        val size = if (sizeIndex >= 0) cursor.getLong(sizeIndex) else 0L
                        val date = if (dateIndex >= 0) cursor.getLong(dateIndex) else 0L
                        val duration = if (durationIndex >= 0) cursor.getLong(durationIndex) else 0L
                        all += LocalMedia(ContentUris.withAppendedId(collection, id), id,
                            name.ifBlank { if (video) "影片 $id" else "照片 $id" }, mime,
                            size.coerceAtLeast(0), date, duration.coerceAtLeast(0), path, video)
                    }
                }
            } catch (_: SecurityException) {
                // Android's partial-photo access can be narrower than a full library scan.
            } catch (_: Exception) {
                // Keep the other media category available if a provider fails.
            }
        }
        all.distinctBy { it.key }.sortedWith(compareByDescending<LocalMedia> { it.dateAdded }.thenByDescending { it.id })
    }

    /** True only when MediaStore answered and no longer has the item. Blocking. */
    fun isGone(context: Context, key: String): Boolean = runCatching {
        context.contentResolver.query(Uri.parse(key), arrayOf(MediaStore.MediaColumns._ID), null, null, null)
            ?.use { it.count == 0 } ?: false
    }.getOrDefault(false)

    fun folders(media: List<LocalMedia>): List<String> =
        media.map { it.relativePath.trimEnd('/') }.filter { it.isNotEmpty() }.distinct().sorted()
}

object PlayerMath {
    /**
     * The video ended in the middle of its own data: an incomplete file. A lost connection
     * is reported differently (SocketException, ProtocolException …).
     */
    fun endsTooEarly(error: Throwable): Boolean =
        generateSequence(error) { it.cause }.take(10).any { it.javaClass == java.io.EOFException::class.java &&
            it.message == null }

    /**
     * 1 = next, -1 = previous, 0 = no change. While [zoomed], a drag also moves the picture:
     * only a quick swipe, or one that went [limit] past the picture's edge, changes the media.
     */
    fun verticalSwipe(dx: Float, dy: Float, limit: Float, zoomed: Boolean,
                      durationMs: Long, beyondEdge: Float): Int {
        val vertical = kotlin.math.abs(dy) > limit && kotlin.math.abs(dy) > kotlin.math.abs(dx) * 1.2f
        val meant = !zoomed || kotlin.math.abs(dy) * QUICK_SWIPE_MS >= limit * durationMs ||
            (kotlin.math.abs(beyondEdge) > limit && beyondEdge * dy > 0)
        return if (!vertical || !meant) 0 else if (dy < 0) 1 else -1
    }

    /**
     * Which items to load ahead of [index], most likely first: three in the direction of the
     * last swipe and one back; on mobile data only the next and the previous one.
     */
    fun preloadOrder(index: Int, direction: Int, metered: Boolean): List<Int> {
        val step = if (direction < 0) -1 else 1
        return if (metered) listOf(index + step, index - step)
            else listOf(index + step, index - step, index + 2 * step, index + 3 * step)
    }

    /** Quick: covers the shortest distance that counts as a swipe in this time or less. */
    private const val QUICK_SWIPE_MS = 120L

    /** Memory for streamed video: a quarter of the app's heap, 48–160 MB. */
    fun streamBufferBytes(maxHeap: Long): Int =
        (maxHeap / 4).coerceIn(48L * 1024 * 1024, 160L * 1024 * 1024).toInt()

    /** Bytes to preload for [seconds] of video plus an index at the start of the file. */
    fun prefetchBytes(size: Long, durationMs: Long, seconds: Int, limit: Long): Long {
        if (durationMs <= 0L) return minOf(size, limit)
        val index = 256L * 1024 + durationMs / 1000 * 700
        val video = (size.toDouble() / durationMs * 1000 * seconds).toLong()
        return (index + video).coerceIn(1536L * 1024, limit).coerceAtMost(size)
    }

    /**
     * Where an MP4 keeps its index, read from the file's first bytes: 0 = before
     * the video data, else the offset right behind it. Null = not recognised.
     */
    fun mp4IndexAt(start: ByteArray): Long? {
        fun number(at: Int, count: Int): Long {
            var value = 0L
            for (i in at until at + count) value = (value shl 8) or (start[i].toLong() and 0xff)
            return value
        }
        var at = 0L
        while (at + 16 <= start.size) {
            val pos = at.toInt()
            val type = String(start, pos + 4, 4, Charsets.ISO_8859_1)
            if (type == "moov") return 0L
            val short = number(pos, 4)
            val length = if (short == 1L) number(pos + 8, 8) else short
            if (length < 8) return null
            if (type == "mdat") return at + length
            if (pos == 0 && type != "ftyp") return null
            at += length
        }
        return null
    }

    fun durationLabel(milliseconds: Long): String {
        val seconds = milliseconds.coerceAtLeast(0) / 1000
        return if (seconds >= 3600)
            "%d:%02d:%02d".format(seconds / 3600, seconds / 60 % 60, seconds % 60)
        else "%02d:%02d".format(seconds / 60, seconds % 60)
    }
    fun seek(base: Long, deltaPx: Float, duration: Long): Long {
        if (duration <= 0) return base.coerceAtLeast(0)
        return (base + (deltaPx * 65f).toLong()).coerceIn(0, duration)
    }
    fun centerTap(x: Float, y: Float, width: Float, height: Float): Boolean =
        width > 0 && height > 0 && x in (width * .25f)..(width * .75f) &&
            y in (height * .28f)..(height * .64f)

    /** -1 = rewind (left 30%), +1 = forward (right 30%), 0 = center/outside. */
    fun doubleTapSeekSide(x: Float, width: Float): Int = when {
        !x.isFinite() || !width.isFinite() || width <= 0f || x < 0f || x > width -> 0
        x < width * .30f -> -1
        x >= width * .70f -> 1
        else -> 0
    }

    /** Clamps double-tap seek at the beginning and, if known, at the end. */
    fun doubleTapSeekPosition(currentMs: Long, side: Int, durationMs: Long): Long {
        val delta = side.coerceIn(-1, 1) * 10_000L
        val target = (currentMs.coerceAtLeast(0L) + delta).coerceAtLeast(0L)
        return if (durationMs > 0L) target.coerceAtMost(durationMs) else target
    }
    fun videoNeighbor(videoIndices: List<Boolean>, index: Int, step: Int): Int? {
        if (index !in videoIndices.indices || step == 0) return null
        var p = index + if (step > 0) 1 else -1
        while (p in videoIndices.indices) {
            if (videoIndices[p]) return p
            p += if (step > 0) 1 else -1
        }
        return null
    }
    /** Zero keeps the controls visible; supported nonzero delays are in seconds. */
    val progressHideDelayOptions = listOf(1, 2, 3, 5, 10, 15, 30, 0)
    fun progressHideDelaySeconds(value: Int): Int =
        value.takeIf { it in progressHideDelayOptions } ?: 5

    /** Extra distance (dp) between the progress bar and the bottom edge. */
    const val PROGRESS_MAX_BOTTOM_OFFSET_DP = 200f
    fun progressBottomOffsetDp(value: Float): Float =
        if (value.isNaN()) 0f else value.coerceIn(0f, PROGRESS_MAX_BOTTOM_OFFSET_DP)

    /** Only the latest actually-played video may receive the gallery hover focus. */
    fun isLastPlayedVideo(mediaKey: String, isVideo: Boolean, lastPlayedKey: String?): Boolean =
        isVideo && lastPlayedKey != null && mediaKey == lastPlayedKey

    /** Resume near the last position, but restart videos already at their ending. */
    fun resumePosition(positionMs: Long, durationMs: Long): Long {
        val position = positionMs.coerceAtLeast(0L)
        if (durationMs <= 0L) return position
        val endMargin = minOf(3_000L, (durationMs / 20L).coerceAtLeast(500L))
        return if (position >= durationMs - endMargin) 0L else position
    }

    fun progressScale(value: Float): Float = if (value.isFinite()) value.coerceIn(.8f, 2.5f) else 1f
    fun progressOpacity(value: Float): Float = if (value.isFinite()) value.coerceIn(.15f, 1f) else .72f
    // Explicitly control the *drawn track height*, not just the Slider touch target.
    // Existing persisted progress_size values are kept compatible.
    fun progressThicknessDp(value: Float): Float =
        2f + (progressScale(value) - .8f) / (2.5f - .8f) * 12f
}
