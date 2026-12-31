package com.jimmy0933.myplayer

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer

object MediaOperations {
    data class MoveResult(val moved: List<LocalMedia>, val failures: List<String>)

    /**
     * Relocate the existing MediaStore item instead of making a full-sized
     * duplicate first. Call only after createWriteRequest approval for
     * non-owned media. On failure the original stays in place.
     */
    suspend fun move(context: Context, entries: List<LocalMedia>, folder: String): MoveResult =
        withContext(Dispatchers.IO) {
            val moved = mutableListOf<LocalMedia>()
            val failures = mutableListOf<String>()
            val resolver = context.contentResolver
            for (item in entries) {
                try {
                    val destination = cleanFolder(folder, item.isVideo)
                    if (item.relativePath.trimEnd('/') == destination.trimEnd('/')) {
                        moved += item
                        continue
                    }
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.RELATIVE_PATH, destination)
                    }
                    val updated = resolver.update(item.uri, values, null, null)
                    check(updated == 1) { "系統未允許更新檔案位置" }
                    // Verify actual location rather than reporting success on a
                    // provider that silently ignores RELATIVE_PATH.
                    val storedPath = resolver.query(
                        item.uri, arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),
                        null, null, null
                    )?.use { cursor ->
                        if (cursor.moveToFirst()) cursor.getString(0) else null
                    }
                    check(storedPath?.trimEnd('/') == destination.trimEnd('/')) {
                        "檔案位置未更新，請檢查資料夾是否支援此媒體格式"
                    }
                    moved += item
                } catch (e: Exception) {
                    failures += "${item.name}：${e.message ?: e.javaClass.simpleName}"
                }
            }
            MoveResult(moved, failures)
        }

    /** Android's "All files access": lets move/copy target any folder, not just media roots. */
    fun hasAllFilesAccess(): Boolean = android.os.Environment.isExternalStorageManager()

    fun storageRoot(): java.io.File = android.os.Environment.getExternalStorageDirectory()

    /** Makes [folder] on internal storage (needs all-files access); true if it exists afterwards. */
    fun createFolder(folder: String): Boolean {
        val dir = java.io.File(storageRoot(), FolderNavigation.normalize(folder))
        return dir.isDirectory || dir.mkdirs() || dir.isDirectory
    }

    /** Real subfolders on internal storage (needs all-files access), hiding system/dot folders. */
    fun listDirectories(folder: String): List<String> {
        val dir = java.io.File(storageRoot(), FolderNavigation.normalize(folder))
        return dir.listFiles()?.filter { file ->
            file.isDirectory && !file.name.startsWith(".") &&
                !(folder.isBlank() && file.name == "Android")
        }?.map { it.name }?.sortedWith(String.CASE_INSENSITIVE_ORDER).orEmpty()
    }

    /**
     * After a whole-folder delete: removes folders under [folder] that are now
     * completely empty (deepest first). Folders with any remaining file stay.
     */
    fun removeEmptyDirs(folder: String): Int {
        if (!hasAllFilesAccess()) return 0
        val path = FolderNavigation.normalize(folder)
        if (path.isEmpty()) return 0
        val root = java.io.File(storageRoot(), path)
        var removed = 0
        root.walkBottomUp().filter { it.isDirectory }.forEach { dir ->
            if (dir.list()?.isEmpty() == true && dir.delete()) removed++
        }
        return removed
    }

    /** True when MediaStore itself can place this media type in [folder]. */
    fun isNativeFolder(folder: String, isVideo: Boolean): Boolean =
        cleanFolder(folder, isVideo).trimEnd('/') == FolderNavigation.normalize(folder)

    fun absolutePath(context: Context, item: LocalMedia): java.io.File {
        val data = runCatching {
            context.contentResolver.query(item.uri, arrayOf(MediaStore.MediaColumns.DATA),
                null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
        }.getOrNull()
        return if (!data.isNullOrBlank()) java.io.File(data)
            else java.io.File(java.io.File(storageRoot(), item.relativePath), item.name)
    }

    fun freeName(dir: java.io.File, name: String): java.io.File {
        var candidate = java.io.File(dir, name)
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "").let { if (it.isEmpty()) "" else ".$it" }
        var n = 1
        while (candidate.exists()) candidate = java.io.File(dir, "$base ($n)$ext").also { n++ }
        return candidate
    }

    /** Tells the media library about new, moved and deleted files; returns when it knows them. */
    suspend fun scan(context: Context, paths: List<String>) {
        if (paths.isEmpty()) return
        kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            var left = paths.size
            android.media.MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { _, _ ->
                synchronized(this) {
                    left--
                    if (left == 0 && cont.isActive) cont.resume(Unit) {}
                }
            }
        }
    }

    /**
     * Photos and videos in the phone's folders that the media library does not list.
     * Folders apps hide on purpose (".name", .nomedia, Android/) are left out. Blocking.
     */
    fun unlisted(context: Context): List<String> {
        if (!hasAllFilesAccess()) return emptyList()
        val known = HashSet<String>()
        for (collection in listOf(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL),
            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL))) {
            // Without a complete list every file would look new.
            val cursor = context.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns.DATA),
                null, null, null) ?: return emptyList()
            cursor.use { while (it.moveToNext()) it.getString(0)?.let { path -> known += path.lowercase() } }
        }
        return mediaFiles(storageRoot()) { extension ->
            android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                ?.let { it.startsWith("video/") || it.startsWith("image/") } == true
        }.map { it.path }.filter { it.lowercase() !in known }.toList()
    }

    /** Visible files under [root] whose lower-case extension [isMedia] accepts. */
    fun mediaFiles(root: java.io.File, isMedia: (String) -> Boolean): Sequence<java.io.File> =
        root.walkTopDown().onEnter { dir ->
            dir == root || !dir.name.startsWith(".") && !(dir.name == "Android" && dir.parentFile == root) &&
                !java.io.File(dir, ".nomedia").exists()
        }.filter { !it.name.startsWith(".") && isMedia(it.extension.lowercase()) && it.isFile }

    fun cleanFolder(value: String, isVideo: Boolean): String {
        val path = value.replace('\\', '/').trim().trim('/')
        val safe = path.split('/').filter { it.isNotBlank() && it != "." && it != ".." }
            .map { it.replace(Regex("[^\\p{L}\\p{N} _().-]"), "_").take(80) }
            .joinToString("/")
        val fallback = if (isVideo) "Movies/MyPlayer" else "Pictures/MyPlayer"
        if (safe.isBlank()) return "$fallback/"
        val parts = safe.split('/')
        val root = parts.first()
        // MediaStore enforces different root directories per media collection.
        // In particular, Video.Media cannot move a video into Download/.
        // Keep the user's requested folder name as a subfolder under an
        // Android-approved media root and expose that resolved path in the UI.
        val roots = if (isVideo) listOf("DCIM", "Movies", "Pictures")
                    else listOf("DCIM", "Pictures")
        val canonical = roots.firstOrNull { it.equals(root, ignoreCase = true) }
        val target = if (canonical != null)
            listOf(canonical).plus(parts.drop(1)).joinToString("/")
        else (if (isVideo) "Movies" else "Pictures") + "/" + safe
        return "$target/"
    }

    /** Android MediaExtractor/MediaMuxer remux: repairs some non-seekable MP4 indexes without transcoding. */
    suspend fun repairMp4(context: Context, item: LocalMedia): Uri = withContext(Dispatchers.IO) {
        require(item.isVideo) { "僅支援影片" }
        val resolver = context.contentResolver
        val target = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME,
                item.name.substringBeforeLast('.') + "_seekable_" + System.currentTimeMillis() + ".mp4")
            put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Movies/MyPlayer/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: error("無法建立修復副本")
        var completed = false
        try {
            resolver.openFileDescriptor(item.uri, "r").use { input ->
                requireNotNull(input) { "無法讀取來源影片" }
                resolver.openFileDescriptor(target, "rw").use { output ->
                    requireNotNull(output) { "無法建立輸出影片" }
                    val extractor = MediaExtractor()
                    var muxer: MediaMuxer? = null
                    try {
                        extractor.setDataSource(input.fileDescriptor)
                        muxer = MediaMuxer(output.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                        val mapping = mutableMapOf<Int, Int>()
                        for (track in 0 until extractor.trackCount) {
                            val format = extractor.getTrackFormat(track)
                            val mime = format.getString(android.media.MediaFormat.KEY_MIME).orEmpty()
                            if (mime.startsWith("video/") || mime.startsWith("audio/")) {
                                mapping[track] = muxer.addTrack(format)
                                // Kept outside the picture data: without it a portrait video lies on its side.
                                if (mime.startsWith("video/") &&
                                    format.containsKey(android.media.MediaFormat.KEY_ROTATION))
                                    muxer.setOrientationHint(format.getInteger(android.media.MediaFormat.KEY_ROTATION))
                                extractor.selectTrack(track)
                            }
                        }
                        require(mapping.isNotEmpty()) { "沒有可重新封裝的音訊或影片軌" }
                        muxer.start()
                        val buffer = ByteBuffer.allocateDirect(8 * 1024 * 1024)
                        val info = MediaCodec.BufferInfo()
                        while (true) {
                            val sourceTrack = extractor.sampleTrackIndex
                            if (sourceTrack < 0) break
                            buffer.clear()
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) break
                            val outputTrack = mapping[sourceTrack]
                            if (outputTrack != null) {
                                info.set(0, size, extractor.sampleTime.coerceAtLeast(0),
                                    extractor.sampleFlags)
                                muxer.writeSampleData(outputTrack, buffer, info)
                            }
                            extractor.advance()
                        }
                        muxer.stop()
                        completed = true
                    } finally {
                        runCatching { muxer?.release() }
                        runCatching { extractor.release() }
                    }
                }
            }
            resolver.update(target, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            target
        } finally {
            if (!completed) runCatching { resolver.delete(target, null, null) }
        }
    }
}
