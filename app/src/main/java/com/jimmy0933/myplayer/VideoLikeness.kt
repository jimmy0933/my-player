package com.jimmy0933.myplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever

/** Recognizes the same video in another quality or container by length and pictures. */
object VideoLikeness {
    /** Re-encoding shifts the length a little. */
    const val LENGTH_TOLERANCE_MS = 500L
    private const val COLUMNS = 9
    private const val ROWS = 8

    /**
     * 64-bit fingerprint of a 9 x 8 grid of brightness values: is each cell brighter
     * than its right neighbour? Survives scaling and compression. null for a nearly
     * plain picture (black, fade), which would look like any other plain one.
     */
    fun fingerprint(brightness: IntArray): Long? {
        require(brightness.size == COLUMNS * ROWS)
        if (brightness.max() - brightness.min() < 16) return null
        var bits = 0L
        for (y in 0 until ROWS) for (x in 0 until COLUMNS - 1) {
            val at = y * COLUMNS + x
            bits = (bits shl 1) or (if (brightness[at] > brightness[at + 1]) 1L else 0L)
        }
        return bits
    }

    /** Pictures taken at the same places of two videos; unusable ones are null. */
    fun samePictures(a: List<Long?>, b: List<Long?>): Boolean {
        val distances = a.zip(b).mapNotNull { (x, y) ->
            if (x == null || y == null) null else java.lang.Long.bitCount(x xor y)
        }
        // Most of the pictures must be usable, and none may be clearly different.
        return distances.isNotEmpty() && distances.size * 2 > a.size &&
            distances.average() <= 9.0 && distances.max() <= 16
    }

    /** "clip (1).mp4" and "clip.mov" -> "clip". */
    fun baseName(name: String): String = name.substringBeforeLast('.')
        .replace(Regex("""[ _-]*\(\d+\)$"""), "").trim().lowercase()

    /**
     * Groups of indexes whose lengths are within the tolerance and for which
     * [same] says yes. Lengths of 0 are unknown and left out.
     */
    suspend fun cluster(lengths: List<Long>, onProgress: (Float) -> Unit = {},
                        same: suspend (Int, Int) -> Boolean): List<List<Int>> {
        val order = lengths.indices.filter { lengths[it] > 0 }.sortedBy { lengths[it] }
        val leader = IntArray(lengths.size) { it }
        fun top(i: Int): Int { var x = i; while (leader[x] != x) x = leader[x]; return x }
        for ((at, i) in order.withIndex()) {
            onProgress(at.toFloat() / order.size)
            for (next in at + 1 until order.size) {
                val j = order[next]
                if (lengths[j] - lengths[i] > LENGTH_TOLERANCE_MS) break
                if (top(i) != top(j) && same(i, j)) leader[top(j)] = top(i)
            }
        }
        return order.groupBy { top(it) }.values.filter { it.size > 1 }
    }

    private fun fingerprint(bitmap: Bitmap): Long? {
        val cell = 8
        val small = Bitmap.createScaledBitmap(bitmap, COLUMNS * cell, ROWS * cell, true)
        val pixels = IntArray(small.width * small.height)
        small.copy(Bitmap.Config.ARGB_8888, false)
            .getPixels(pixels, 0, small.width, 0, 0, small.width, small.height)
        val grid = IntArray(COLUMNS * ROWS)
        pixels.forEachIndexed { i, p ->
            val y = i / small.width
            val x = i % small.width
            grid[y / cell * COLUMNS + x / cell] +=
                ((p shr 16 and 255) * 3 + (p shr 8 and 255) * 6 + (p and 255)) / 10
        }
        for (i in grid.indices) grid[i] /= cell * cell
        return fingerprint(grid)
    }

    /**
     * Phone videos: three frames inside the video. Cloud videos: the thumbnail,
     * because frames would have to be downloaded.
     */
    suspend fun pictures(context: Context, media: LocalMedia): List<Long?> {
        if (CloudDrive.isCloud(media)) {
            val file = CloudThumbs.load(context, media) ?: return listOf(null)
            return listOf(BitmapFactory.decodeFile(file.path)?.let(::fingerprint))
        }
        VideoPrints.get("pictures", media, media.dateAdded)?.let { saved ->
            return saved.split(',').map { it.toLongOrNull() }
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(context, media.uri)
            listOf(25, 50, 75).map { percent ->
                retriever.getScaledFrameAtTime(media.durationMs * 10 * percent,
                    MediaMetadataRetriever.OPTION_CLOSEST, 160, 160)?.let(::fingerprint)
            }.also { VideoPrints.put("pictures", media, media.dateAdded, it.joinToString(",") { p -> p?.toString() ?: "-" }) }
        } catch (e: Exception) {
            AppLog.w("Duplicates", "無法取得畫面 ${AppLog.file(media.name)}：${e.message}")
            listOf(null)
        } finally {
            runCatching { retriever.release() }
        }
    }
}
