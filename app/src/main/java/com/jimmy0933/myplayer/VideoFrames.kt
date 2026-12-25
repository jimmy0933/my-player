package com.jimmy0933.myplayer

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File

/** Picks a thumbnail that shows something: many videos start with a black screen. */
object VideoFrames {
    private const val SIZE = 360

    /** Where to look, in ms: the start, then further and further into the video. */
    fun times(durationMs: Long): List<Long> =
        if (durationMs <= 0) listOf(1_000L, 5_000L, 15_000L)
        else (listOf(minOf(1_000L, durationMs / 2)) +
            listOf(10, 25, 50, 75).map { durationMs * it / 100 }).distinct()

    /** Share (0..1) of nearly black pixels in [pixels] (ARGB). */
    fun darkShare(pixels: IntArray): Float = if (pixels.isEmpty()) 1f else pixels.count {
        ((it shr 16 and 255) * 3 + (it shr 8 and 255) * 6 + (it and 255)) / 10 < 28
    }.toFloat() / pixels.size

    private const val BLACK = .92f

    private fun darkShare(bitmap: Bitmap): Float {
        val small = Bitmap.createScaledBitmap(bitmap, 32, 32, true)
            .copy(Bitmap.Config.ARGB_8888, false)
        val pixels = IntArray(32 * 32)
        small.getPixels(pixels, 0, 32, 0, 0, 32, 32)
        return darkShare(pixels)
    }

    fun isBlack(bitmap: Bitmap): Boolean = darkShare(bitmap) > BLACK

    /**
     * First frame that is not black, else the least dark one. [first] is a picture
     * already at hand for the start of the video.
     */
    fun pick(retriever: MediaMetadataRetriever, durationMs: Long, first: Bitmap? = null): Bitmap? {
        var best = first
        var bestShare = first?.let(::darkShare) ?: 2f
        for (at in if (first == null) times(durationMs) else times(durationMs).drop(1)) {
            if (bestShare <= BLACK) break
            val frame = runCatching {
                retriever.getScaledFrameAtTime(at * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SIZE, SIZE)
            }.getOrNull() ?: continue
            val share = darkShare(frame)
            if (share < bestShare) { best = frame; bestShare = share }
        }
        return best ?: runCatching { retriever.frameAtTime }.getOrNull()
    }

    // ---- Videos on the phone ----
    private val limit = Semaphore(3)

    private fun file(context: Context, media: LocalMedia) = File(
        File(context.cacheDir, "local_thumbs").apply { mkdirs() },
        "${media.id}_${media.size}_${media.dateAdded}.jpg")

    fun cached(context: Context, media: LocalMedia): File? =
        file(context, media).takeIf { it.length() > 0 }

    /** Thumbnail of a video on the phone; null if no frame can be read. */
    suspend fun load(context: Context, media: LocalMedia): File? = withContext(Dispatchers.IO) {
        limit.withPermit {
            cached(context, media)?.let { return@withPermit it }
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(context, media.uri)
                val frame = pick(retriever, media.durationMs) ?: return@withPermit null
                save(frame, file(context, media))
            } catch (e: Exception) {
                null // The gallery then decodes the video itself, as before.
            } finally {
                runCatching { retriever.release() }
            }
        }
    }

    /** Written beside the target first: a half-written picture is never shown. */
    fun save(bitmap: Bitmap, target: File): File? {
        val part = File(target.path + ".tmp")
        part.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 82, it) }
        return target.takeIf { part.renameTo(it) }
    }
}
