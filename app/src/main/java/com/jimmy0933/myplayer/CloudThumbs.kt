package com.jimmy0933.myplayer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaDataSource
import android.media.MediaMetadataRetriever
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Thumbnails for Drive backups, cached as small JPEGs in the app cache.
 * Order: Google's own thumbnail → (photo) downscaled original →
 * (video) one frame read with HTTP range requests, without downloading
 * the whole video. Every failure is written to the debug log.
 */
object CloudThumbs {
    private const val SIZE = 360
    private val limit = Semaphore(3)
    private val failedOnce = mutableSetOf<String>()

    private fun fileId(media: LocalMedia) = media.uri.pathSegments.lastOrNull().orEmpty()

    private fun cacheFile(context: Context, media: LocalMedia): File =
        File(File(context.cacheDir, "cloud_thumbs").apply { mkdirs() }, "${fileId(media)}.v2.jpg")

    /** Not checked for a black picture yet: from older versions, or the check was cut off. */
    private fun uncheckedFile(context: Context, media: LocalMedia): File =
        File(File(context.cacheDir, "cloud_thumbs").apply { mkdirs() }, "${fileId(media)}.jpg")

    /** Videos whose black thumbnail could not be replaced; tried again next app start. */
    private val postponed = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** The file itself gave no picture: it is not read again until the next app start. */
    private val unreadable = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun cached(context: Context, media: LocalMedia): File? =
        cacheFile(context, media).takeIf { it.length() > 0 }

    suspend fun load(context: Context, media: LocalMedia): File? = withContext(Dispatchers.IO) {
        cached(context, media)?.let { return@withContext it }
        // Without a network every thumbnail would fail and fill the debug log.
        if (!isOnline(context)) return@withContext uncheckedFile(context, media).takeIf { it.length() > 0 }
        limit.withPermit {
            cached(context, media)?.let { return@withPermit it }
            val old = uncheckedFile(context, media)
            if (old.length() > 0 && fileId(media) in postponed) return@withPermit old
            val kept = old.takeIf { it.length() > 0 }?.let { BitmapFactory.decodeFile(it.path) }
            var bitmap = kept ?: runCatching { fromDriveThumbnail(context, media) }
                .onFailure { log(media, "Google 縮圖", it) }.getOrNull()
                ?: if (fileId(media) in unreadable) null else runCatching {
                    if (media.isVideo) videoFrame(context, media) else scaledImage(context, media)
                }.onFailure { log(media, if (media.isVideo) "影片取幀" else "照片縮小", it) }.getOrNull()
            if (bitmap == null) return@withPermit null
            var complete = true
            if (media.isVideo && VideoFrames.isBlack(bitmap)) {
                val source = RangeSource(context, media)
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(source)
                    bitmap = VideoFrames.pick(retriever, media.durationMs, bitmap) ?: bitmap
                } catch (e: Exception) {
                    log(media, "黑色縮圖改取其他畫面", e)
                } finally {
                    runCatching { retriever.release() }
                }
                complete = !source.networkFailed || !VideoFrames.isBlack(bitmap)
                if (!complete) postponed += fileId(media)
            }
            runCatching {
                VideoFrames.save(bitmap, if (complete) cacheFile(context, media) else old)
                    ?.also { if (complete) old.delete() }
            }.getOrNull()
        }
    }

    @Volatile private var lookupLoggedAt = 0L

    private fun log(media: LocalMedia, step: String, error: Throwable) {
        if (error is java.net.UnknownHostException) {
            // The same for every file: one line a minute is enough.
            val now = System.currentTimeMillis()
            if (now - lookupLoggedAt < 60_000) return
            lookupLoggedAt = now
        }
        // Once per file per app run, to keep the log readable.
        if (synchronized(failedOnce) { failedOnce.add("${fileId(media)}|$step") }) {
            AppLog.w("Thumb", "$step 失敗：${AppLog.file(media.name)}（${media.mime}）：${error.message}")
        }
    }

    private fun get(url: String, token: String?, range: String? = null): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15_000
            readTimeout = 30_000
            if (token != null) setRequestProperty("Authorization", "Bearer $token")
            if (range != null) setRequestProperty("Range", range)
        }

    private fun fromDriveThumbnail(context: Context, media: LocalMedia): Bitmap? {
        val link = media.thumbnailUrl ?: throw IOException("Drive 尚未產生縮圖")
        return try {
            fromLink(context, media, link)
        } catch (e: IOException) {
            val fresh = CloudDrive.newThumbnailLink(context, media)
            if (fresh == null || fresh == link) throw e
            fromLink(context, media, fresh)
        }
    }

    private fun fromLink(context: Context, media: LocalMedia, link: String): Bitmap? {
        // Ask for a sharper size than Drive's default 220 px.
        val url = link.replace(Regex("=s\\d+$"), "=s$SIZE")
        for (token in listOf(CloudDrive.tokenFor(context, media), null)) {
            val connection = get(url, token)
            try {
                val code = connection.responseCode
                if (code == 200) {
                    return connection.inputStream.use { BitmapFactory.decodeStream(it) }
                        ?: throw IOException("縮圖無法解碼")
                }
                if (token == null) throw IOException("HTTP $code")
            } finally {
                connection.disconnect()
            }
        }
        return null
    }

    private fun scaledImage(context: Context, media: LocalMedia): Bitmap {
        val token = CloudDrive.tokenFor(context, media)
        val bytes = get(media.uri.toString(), token).let { connection ->
            try {
                if (connection.responseCode !in 200..299) throw IOException("HTTP ${connection.responseCode}")
                connection.inputStream.use { it.readBytes() }
            } finally {
                connection.disconnect()
            }
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= SIZE && bounds.outHeight / (sample * 2) >= SIZE) sample *= 2
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample })
            ?: run { unreadable += fileId(media); throw IOException("照片無法解碼") }
    }

    private fun videoFrame(context: Context, media: LocalMedia): Bitmap {
        val retriever = MediaMetadataRetriever()
        val source = RangeSource(context, media)
        try {
            retriever.setDataSource(source)
            val at = if (media.durationMs > 2_000) 1_000_000L else 0L
            return retriever.getScaledFrameAtTime(at, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, SIZE, SIZE)
                ?: retriever.frameAtTime
                ?: throw IOException("影片沒有可用畫面")
        } catch (e: Exception) {
            if (!source.networkFailed) unreadable += fileId(media)
            throw e
        } finally {
            runCatching { retriever.release() }
        }
    }

    /** Reads the Drive file in 512 KB blocks with Range requests; keeps a few blocks. */
    private class RangeSource(private val context: Context, private val media: LocalMedia) : MediaDataSource() {
        private val block = 512 * 1024
        private val blocks = LinkedHashMap<Long, ByteArray>(8, .75f, true)
        private var fetched = 0L
        /** A block could not be read, other than by reaching the safety cap. */
        @Volatile var networkFailed = false
            private set

        override fun getSize(): Long = media.size.takeIf { it > 0 } ?: -1L

        private fun blockAt(index: Long): ByteArray {
            blocks[index]?.let { return it }
            // Safety cap: never pull more than ~24 MB for one thumbnail.
            if (fetched > 24L * 1024 * 1024) throw IOException("讀取過多，放棄取幀")
            CloudImages.yieldToPlayer(15_000)
            val start = index * block
            val end = start + block - 1
            val data = try {
                read(start, end)
            } catch (e: Exception) {
                networkFailed = true
                throw e
            }
            fetched += data.size
            blocks[index] = data
            if (blocks.size > 6) blocks.remove(blocks.keys.first())
            return data
        }

        private fun read(start: Long, end: Long): ByteArray {
            val connection = get(media.uri.toString(), CloudDrive.tokenFor(context, media), "bytes=$start-$end")
            return try {
                val code = connection.responseCode
                if (code != 206 && code != 200) throw IOException("HTTP $code")
                connection.inputStream.use { stream ->
                    if (code == 200) {
                        // Server ignored Range: read only what we need.
                        stream.skip(start)
                    }
                    val buffer = ByteArray(block)
                    var filled = 0
                    while (filled < block) {
                        val read = stream.read(buffer, filled, block - filled)
                        if (read < 0) break
                        filled += read
                    }
                    buffer.copyOf(filled)
                }
            } finally {
                connection.disconnect()
            }
        }

        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            val total = getSize()
            if (total in 0..position) return -1
            var copied = 0
            var pos = position
            while (copied < size) {
                if (total in 0..pos) break
                val data = blockAt(pos / block)
                val inner = (pos % block).toInt()
                if (inner >= data.size) break
                val count = minOf(size - copied, data.size - inner)
                System.arraycopy(data, inner, buffer, offset + copied, count)
                copied += count
                pos += count
            }
            return if (copied == 0) -1 else copied
        }

        override fun close() {
            blocks.clear()
        }
    }
}
