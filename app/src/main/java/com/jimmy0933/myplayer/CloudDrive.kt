package com.jimmy0933.myplayer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** Thrown when Google needs the user to pick an account or approve Drive access. */
class CloudAuthRequired(val result: AuthorizationResult) : Exception("需要登入 Google 帳號")

/**
 * Google Drive backup using only the drive.file scope: My Player can see
 * and stream the files it uploaded itself, never the rest of the user's Drive.
 * Backups live in one Drive folder named [FOLDER_NAME].
 */
object CloudDrive {
    const val FOLDER_NAME = "MyPlayer 備份"
    const val KEY_PREFIX = "gdrive:"
    private const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    private const val API = "https://www.googleapis.com/drive/v3"
    private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
    private const val FOLDER_MIME = "application/vnd.google-apps.folder"
    /** Multiple of 256 KiB, as Drive's resumable upload requires. */
    private const val CHUNK = 8 * 1024 * 1024

    @Volatile private var token: String? = null
    @Volatile private var tokenTime = 0L
    private const val TOKEN_REUSE_MS = 40 * 60 * 1000L

    private fun request(): AuthorizationRequest =
        AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).build()

    fun isCloud(media: LocalMedia): Boolean = media.uri.host == "www.googleapis.com"

    /** Latest token without blocking; for image headers in Compose. */
    fun cachedToken(): String? = token

    private fun remember(result: AuthorizationResult): String {
        val value = result.accessToken ?: throw IOException("Google 沒有回傳存取權杖")
        token = value
        tokenTime = System.currentTimeMillis()
        return value
    }

    /** Stores a token from the consent screen's result intent. */
    fun completeAuthorization(activity: Activity, data: Intent?): String {
        val result = Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data)
        return remember(result)
    }

    /**
     * Blocking: call from a background thread. Returns a fresh token if Drive
     * access was already granted, else throws [CloudAuthRequired].
     */
    fun tokenBlocking(context: Context, forceRefresh: Boolean = false): String {
        val current = token
        if (!forceRefresh && current != null &&
            System.currentTimeMillis() - tokenTime < TOKEN_REUSE_MS) return current
        val task = Identity.getAuthorizationClient(context).authorize(request())
        val result = try {
            Tasks.await(task, 30, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause as? Exception) ?: e
        }
        if (result.hasResolution()) throw CloudAuthRequired(result)
        return remember(result)
    }

    suspend fun token(context: Context): String =
        withContext(Dispatchers.IO) { tokenBlocking(context) }

    fun streamUrl(fileId: String): Uri = Uri.parse("$API/files/$fileId?alt=media")

    private fun open(url: String, method: String, token: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = 20_000
            readTimeout = 60_000
            setRequestProperty("Authorization", "Bearer $token")
        }

    private fun HttpURLConnection.readBody(): String {
        val ok = responseCode in 200..299
        val stream = if (ok) inputStream else errorStream
        val text = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
        if (!ok) throw IOException(driveError(responseCode, text))
        return text
    }

    private fun driveError(code: Int, body: String): String {
        val message = runCatching {
            JSONObject(body).getJSONObject("error").getString("message")
        }.getOrNull()
        return when (code) {
            401 -> "Google 授權已過期，請再試一次"
            403 -> "Google 雲端拒絕存取（$code）：${message ?: "請確認已啟用 Drive API"}"
            404 -> "雲端找不到檔案（404）"
            else -> "Google 雲端錯誤 $code：${message ?: body.take(120)}"
        }
    }

    private fun q(value: String) = URLEncoder.encode(value, "UTF-8")

    private fun jsonRequest(url: String, method: String, token: String, body: JSONObject?): JSONObject {
        val connection = open(url, method, token)
        try {
            if (body != null) {
                connection.doOutput = true
                connection.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val text = connection.readBody()
            return if (text.isBlank()) JSONObject() else JSONObject(text)
        } finally {
            connection.disconnect()
        }
    }

    /** Finds or creates the backup folder; Drive only shows folders this app made. */
    fun folderId(token: String): String {
        val query = "name = '$FOLDER_NAME' and mimeType = '$FOLDER_MIME' and trashed = false"
        val found = jsonRequest("$API/files?q=${q(query)}&fields=files(id)&spaces=drive",
            "GET", token, null).optJSONArray("files")
        if (found != null && found.length() > 0) return found.getJSONObject(0).getString("id")
        val created = jsonRequest("$API/files?fields=id", "POST", token, JSONObject()
            .put("name", FOLDER_NAME).put("mimeType", FOLDER_MIME))
        return created.getString("id")
    }

    private fun quoteName(name: String) = name.replace("\\", "\\\\").replace("'", "\\'")

    /**
     * Finds or creates the Drive folder mirroring a local RELATIVE_PATH
     * (e.g. "DCIM/Camera/") under the backup folder, so Drive shows the same
     * folder tree as the phone. [cache] maps paths to folder ids for one run.
     */
    fun ensurePath(token: String, rootId: String, relativePath: String,
                   cache: MutableMap<String, String>): String {
        var parent = rootId
        var path = ""
        for (part in FolderNavigation.normalize(relativePath).split('/').filter { it.isNotEmpty() }) {
            path = if (path.isEmpty()) part else "$path/$part"
            val known = cache[path]
            if (known != null) { parent = known; continue }
            val query = "name = '${quoteName(part)}' and mimeType = '$FOLDER_MIME' " +
                "and '$parent' in parents and trashed = false"
            val found = jsonRequest("$API/files?q=${q(query)}&fields=files(id)",
                "GET", token, null).optJSONArray("files")
            parent = if (found != null && found.length() > 0) found.getJSONObject(0).getString("id")
                else jsonRequest("$API/files?fields=id", "POST", token, JSONObject()
                    .put("name", part).put("mimeType", FOLDER_MIME)
                    .put("parents", org.json.JSONArray().put(parent))).getString("id")
            cache[path] = parent
        }
        return parent
    }

    /**
     * Every non-trashed photo and video My Player backed up, in any subfolder.
     * Folder grouping in the app comes from each file's original relative path.
     */
    fun list(token: String): List<LocalMedia> {
        folderId(token)
        val fields = "nextPageToken,files(id,name,mimeType,size,createdTime,thumbnailLink," +
            "appProperties,videoMediaMetadata(durationMillis))"
        val query = "mimeType != '$FOLDER_MIME' and trashed = false"
        val all = mutableListOf<LocalMedia>()
        var page: String? = null
        do {
            val url = "$API/files?q=${q(query)}&fields=${q(fields)}&pageSize=1000" +
                "&orderBy=createdTime%20desc" + (page?.let { "&pageToken=${q(it)}" } ?: "")
            val json = jsonRequest(url, "GET", token, null)
            val files = json.optJSONArray("files")
            for (i in 0 until (files?.length() ?: 0)) {
                val file = files!!.getJSONObject(i)
                val mime = file.optString("mimeType")
                val isVideo = mime.startsWith("video/")
                if (!isVideo && !mime.startsWith("image/")) continue
                val props = file.optJSONObject("appProperties")
                val id = file.getString("id")
                val created = runCatching {
                    java.time.Instant.parse(file.optString("createdTime")).epochSecond
                }.getOrDefault(0L)
                all += LocalMedia(
                    uri = streamUrl(id),
                    id = id.hashCode().toLong(),
                    name = file.optString("name", id),
                    mime = mime,
                    size = file.optString("size", "0").toLongOrNull() ?: 0L,
                    dateAdded = props?.optString("dateAdded")?.toLongOrNull() ?: created,
                    durationMs = file.optJSONObject("videoMediaMetadata")
                        ?.optString("durationMillis")?.toLongOrNull()
                        ?: props?.optString("durationMs")?.toLongOrNull() ?: 0L,
                    relativePath = props?.optString("relativePath").orEmpty(),
                    isVideo = isVideo,
                    thumbnailUrl = file.optString("thumbnailLink").takeIf { it.isNotBlank() },
                    cloudSourceKey = props?.optString("localKey")?.takeIf { it.isNotBlank() }
                )
            }
            page = json.optString("nextPageToken").takeIf { it.isNotBlank() }
        } while (page != null)
        return all
    }

    /** Same name and size, or the same MediaStore item, is treated as already backed up. */
    fun alreadyBackedUp(local: LocalMedia, cloud: List<LocalMedia>): Boolean {
        val folder = FolderNavigation.normalize(local.relativePath)
        // Same file name and size counts only within the same folder: copies of a
        // file in other folders are separate backups.
        return cloud.any {
            it.cloudSourceKey == local.key || (it.name == local.name && it.size == local.size &&
                FolderNavigation.normalize(it.relativePath) == folder)
        }
    }

    /**
     * Where a backup is restored: its original folder exactly when "All files
     * access" is on, else the nearest folder Android's media library allows.
     */
    fun restoreFolder(media: LocalMedia): String {
        val original = FolderNavigation.normalize(media.relativePath)
        return if (original.isNotEmpty() && MediaOperations.hasAllFilesAccess()) original
            else MediaOperations.cleanFolder(media.relativePath, media.isVideo).trimEnd('/')
    }

    /** True if the restore folder already holds this file (same name and size). */
    fun existsLocally(media: LocalMedia, local: List<LocalMedia>): Boolean {
        val folder = restoreFolder(media)
        return media.size > 0 && local.any {
            it.name == media.name && it.size == media.size &&
                FolderNavigation.normalize(it.relativePath) == folder
        }
    }

    /** Trashes the Drive folder mirroring [relativePath], if it exists (never creates). */
    fun trashFolder(token: String, relativePath: String) {
        var parent = folderId(token)
        for (part in FolderNavigation.normalize(relativePath).split('/').filter { it.isNotEmpty() }) {
            val query = "name = '${quoteName(part)}' and mimeType = '$FOLDER_MIME' " +
                "and '$parent' in parents and trashed = false"
            val found = jsonRequest("$API/files?q=${q(query)}&fields=files(id)",
                "GET", token, null).optJSONArray("files")
            if (found == null || found.length() == 0) return
            parent = found.getJSONObject(0).getString("id")
        }
        jsonRequest("$API/files/$parent?fields=id", "PATCH", token, JSONObject().put("trashed", true))
    }

    /** Moves the backup to Drive's trash (recoverable there for 30 days). */
    fun trash(token: String, media: LocalMedia) {
        val id = media.uri.pathSegments.lastOrNull() ?: return
        jsonRequest("$API/files/$id?fields=id", "PATCH", token, JSONObject().put("trashed", true))
    }

    /**
     * Resumable chunked upload, so large videos survive token refreshes.
     * [tokenProvider] is asked again for every chunk.
     */
    fun upload(
        context: Context,
        media: LocalMedia,
        folderId: String,
        tokenProvider: () -> String,
        onProgress: (Long, Long) -> Unit
    ) {
        val total = media.size.takeIf { it > 0 } ?: context.contentResolver
            .openAssetFileDescriptor(media.uri, "r")?.use { it.length }?.takeIf { it > 0 }
            ?: throw IOException("無法讀取檔案大小")
        val metadata = JSONObject()
            .put("name", media.name)
            .put("parents", org.json.JSONArray().put(folderId))
            .put("appProperties", JSONObject()
                .put("localKey", media.key.take(120))
                .put("relativePath", media.relativePath.take(100))
                .put("dateAdded", media.dateAdded.toString())
                .put("durationMs", media.durationMs.toString()))
        val mime = media.mime.ifBlank { if (media.isVideo) "video/mp4" else "image/jpeg" }
        val start = open("$UPLOAD?uploadType=resumable&fields=id", "POST", tokenProvider())
        val session = try {
            start.doOutput = true
            start.setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            start.setRequestProperty("X-Upload-Content-Type", mime)
            start.setRequestProperty("X-Upload-Content-Length", total.toString())
            start.outputStream.use { it.write(metadata.toString().toByteArray()) }
            start.readBody()
            start.getHeaderField("Location") ?: throw IOException("Google 沒有回傳上傳位址")
        } finally {
            start.disconnect()
        }
        val input: InputStream = context.contentResolver.openInputStream(media.uri)
            ?: throw IOException("無法開啟本機檔案")
        input.use { stream ->
            val buffer = ByteArray(CHUNK)
            var sent = 0L
            while (sent < total) {
                var filled = 0
                while (filled < CHUNK && sent + filled < total) {
                    val read = stream.read(buffer, filled, CHUNK - filled)
                    if (read < 0) break
                    filled += read
                }
                if (filled == 0) throw IOException("檔案在上傳中變短了")
                val end = sent + filled - 1
                val put = open(session, "PUT", tokenProvider())
                try {
                    put.doOutput = true
                    put.setFixedLengthStreamingMode(filled)
                    put.setRequestProperty("Content-Range", "bytes $sent-$end/$total")
                    put.outputStream.use { it.write(buffer, 0, filled) }
                    val code = put.responseCode
                    if (code != 308 && code !in 200..299) put.readBody()
                } finally {
                    put.disconnect()
                }
                sent += filled
                onProgress(sent, total)
            }
        }
    }

    /**
     * Downloads a backup into the shared media library, back into the folder it
     * was backed up from (or My Player's own folder). Returns the new item's URI.
     */
    fun download(
        context: Context,
        media: LocalMedia,
        token: String,
        onProgress: (Long, Long) -> Unit
    ): Uri {
        val resolver = context.contentResolver
        val restoreTo = restoreFolder(media)
        if (!MediaOperations.isNativeFolder(restoreTo, media.isVideo)) {
            return downloadToFile(context, media, token, restoreTo, onProgress)
        }
        val folder = "$restoreTo/"
        val collection = if (media.isVideo) android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val values = android.content.ContentValues().apply {
            put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, media.name)
            put(android.provider.MediaStore.MediaColumns.MIME_TYPE,
                media.mime.ifBlank { if (media.isVideo) "video/mp4" else "image/jpeg" })
            put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(android.provider.MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val target = resolver.insert(collection, values) ?: throw IOException("無法建立本機檔案")
        try {
            val connection = open(media.uri.toString(), "GET", token)
            try {
                if (connection.responseCode !in 200..299) connection.readBody()
                val total = media.size.takeIf { it > 0 } ?: connection.contentLengthLong
                connection.inputStream.use { input ->
                    (resolver.openOutputStream(target, "w") ?: throw IOException("無法寫入本機檔案"))
                        .use { output ->
                            val buffer = ByteArray(256 * 1024)
                            var received = 0L
                            while (true) {
                                val read = input.read(buffer)
                                if (read < 0) break
                                output.write(buffer, 0, read)
                                received += read
                                onProgress(received, total)
                            }
                            if (total > 0 && received < total) throw IOException("下載中斷")
                        }
                }
            } finally {
                connection.disconnect()
            }
            resolver.update(target, android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null)
            return target
        } catch (e: Exception) {
            runCatching { resolver.delete(target, null, null) }
            throw e
        }
    }

    /** Outside media folders (needs all-files access): write the file, then index it. */
    private fun downloadToFile(
        context: Context, media: LocalMedia, token: String, folder: String,
        onProgress: (Long, Long) -> Unit
    ): Uri {
        val dir = java.io.File(MediaOperations.storageRoot(), folder)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("無法建立資料夾 $folder")
        val file = MediaOperations.freeName(dir, media.name)
        try {
            val connection = open(media.uri.toString(), "GET", token)
            try {
                if (connection.responseCode !in 200..299) connection.readBody()
                val total = media.size.takeIf { it > 0 } ?: connection.contentLengthLong
                connection.inputStream.use { input ->
                    file.outputStream().use { output ->
                        val buffer = ByteArray(256 * 1024)
                        var received = 0L
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            received += read
                            onProgress(received, total)
                        }
                        if (total > 0 && received < total) throw IOException("下載中斷")
                    }
                }
            } finally {
                connection.disconnect()
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        android.media.MediaScannerConnection.scanFile(context, arrayOf(file.path), null, null)
        return Uri.fromFile(file)
    }

    /** ExoPlayer that sends a fresh Google token with every Drive request. */
    @OptIn(UnstableApi::class)
    fun newPlayer(context: Context, media: LocalMedia): ExoPlayer {
        if (!isCloud(media)) return ExoPlayer.Builder(context).build()
        val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)
        val authorized = ResolvingDataSource.Factory(http) { spec ->
            val value = runCatching { tokenBlocking(context) }.getOrNull() ?: token
            if (value == null) spec
            else spec.withAdditionalHeaders(mapOf("Authorization" to "Bearer $value"))
        }
        val factory = DefaultDataSource.Factory(context, authorized)
        return ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(factory))
            .build()
    }
}
