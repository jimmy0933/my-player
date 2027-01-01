package com.jimmy0933.myplayer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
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

/** Thrown when Google needs the user to approve Drive access for [account]. */
class CloudAuthRequired(val result: AuthorizationResult, val account: String? = null) :
    Exception("需要登入 Google 帳號${account?.let { "（$it）" } ?: ""}")

/** A video cannot be read because Google wants the user to approve access for [account] again. */
class CloudAuthMissing(val account: String) : IOException("需要重新連結 Google 帳號")

/** Drive HTTP error with Google's machine-readable reason, e.g. storageQuotaExceeded. */
class DriveHttpException(val code: Int, val reason: String?, message: String) : IOException(message) {
    /** Google is busy or limiting requests: the same request can work later. */
    val temporary: Boolean get() = code == 408 || code == 429 || code >= 500 ||
        reason == "rateLimitExceeded" || reason == "userRateLimitExceeded"
    val quotaExceeded: Boolean get() = reason == "storageQuotaExceeded" ||
        reason == "quotaExceeded" && message?.contains("storage", ignoreCase = true) == true
}

/**
 * Google Drive backup using only the drive.file scope: My Player can see
 * and stream the files it uploaded itself, never the rest of the user's Drive.
 * Backups live in one Drive folder named [FOLDER_NAME] in each account.
 *
 * Several Google accounts form one pool managed by the app: uploads fill the
 * accounts in the user's order, keeping [RESERVE_BYTES] free in each, and the
 * cloud tab shows every account's backups merged. Each backup remembers its
 * account ([LocalMedia.cloudAccount]) for playback, download and delete.
 */
object CloudDrive {
    const val FOLDER_NAME = "MyPlayer 備份"
    const val KEY_PREFIX = "gdrive:"
    /** Left free in every account (Gmail and Photos share the same storage). */
    const val RESERVE_BYTES = 1L shl 30
    private const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    private const val API = "https://www.googleapis.com/drive/v3"
    private const val UPLOAD = "https://www.googleapis.com/upload/drive/v3/files"
    private const val FOLDER_MIME = "application/vnd.google-apps.folder"
    /** Multiple of 256 KiB, as Drive's resumable upload requires. */
    private const val CHUNK = 8 * 1024 * 1024
    private const val ACCOUNTS = "cloud_accounts"

    /** account email -> (token, time obtained) */
    private val tokens = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Long>>()
    private const val TOKEN_REUSE_MS = 40 * 60 * 1000L

    data class Quota(val email: String, val limit: Long?, val usage: Long) {
        /** Bytes still usable for backups after keeping [RESERVE_BYTES] free. */
        val usable: Long get() = if (limit == null) Long.MAX_VALUE
            else (limit - usage - RESERVE_BYTES).coerceAtLeast(0L)
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences("my_player_preferences", Context.MODE_PRIVATE)

    /** Account emails in upload order. */
    fun accounts(context: Context): List<String> = runCatching {
        val array = org.json.JSONArray(prefs(context).getString(ACCOUNTS, "[]"))
        (0 until array.length()).map { array.getString(it) }
    }.getOrDefault(emptyList())

    fun setAccounts(context: Context, list: List<String>) {
        prefs(context).edit().putString(ACCOUNTS,
            org.json.JSONArray(list.distinct()).toString()).apply()
    }

    fun addAccount(context: Context, email: String) {
        if (email !in accounts(context)) setAccounts(context, accounts(context) + email)
        AppLog.i("Cloud", "新增雲端帳號（共 ${accounts(context).size} 個）")
    }

    /** Only forgets the account in My Player; its Drive files stay. */
    fun removeAccount(context: Context, email: String) {
        setAccounts(context, accounts(context) - email)
        tokens.remove(email)
    }

    private fun request(account: String?): AuthorizationRequest =
        AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE))).apply {
            if (account != null) setAccount(android.accounts.Account(account, "com.google"))
        }.build()

    fun isCloud(media: LocalMedia): Boolean = media.uri.host == "www.googleapis.com"

    /** Latest token for [account] (or any account) without blocking; for image headers. */
    fun cachedToken(account: String? = null): String? =
        (if (account != null) tokens[account] else tokens.values.firstOrNull())?.first

    /** Drops a token Drive rejected, so the next request asks Google for a new one. */
    fun forgetToken(value: String) {
        if (value.isNotEmpty()) tokens.entries.removeIf { it.value.first == value }
    }

    private fun remember(account: String, result: AuthorizationResult): String {
        val value = result.accessToken ?: throw IOException("Google 沒有回傳存取權杖")
        tokens[account] = value to System.currentTimeMillis()
        return value
    }

    /** Stores a token from the consent screen's result intent for [account]. */
    fun completeAuthorization(activity: Activity, data: Intent?, account: String): String {
        val result = Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data)
        return remember(account, result)
    }

    /** Reads Google's status code from a cancelled/failed consent result, if any. */
    fun authorizationError(activity: Activity, data: Intent?): Throwable? = runCatching {
        Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(data)
    }.exceptionOrNull()

    /**
     * Blocking: call from a background thread. Returns a fresh token for
     * [account] if Drive access was already granted, else throws [CloudAuthRequired].
     */
    fun tokenBlocking(context: Context, account: String, forceRefresh: Boolean = false): String {
        val current = tokens[account]
        if (!forceRefresh && current != null &&
            System.currentTimeMillis() - current.second < TOKEN_REUSE_MS) return current.first
        val task = Identity.getAuthorizationClient(context).authorize(request(account))
        val result = try {
            Tasks.await(task, 30, TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.ExecutionException) {
            throw (e.cause as? Exception) ?: e
        }
        if (result.hasResolution()) throw CloudAuthRequired(result, account)
        return remember(account, result)
    }

    /**
     * Runs [block] with a token for [account]. Drive answers 401 when the token
     * we still consider fresh was revoked or expired early; drop it, ask Google
     * for a new one and try once more before giving up.
     */
    fun <T> authed(context: Context, account: String, block: (String) -> T): T = try {
        block(tokenBlocking(context, account))
    } catch (e: DriveHttpException) {
        if (e.code != 401) throw e
        AppLog.w("Cloud", "權杖被 Drive 拒絕（401），重新取得後再試一次")
        tokens.remove(account)
        block(tokenBlocking(context, account, forceRefresh = true))
    }

    private fun replaceRejected(token: String) {
        AppLog.w("CloudDrive", "上傳時權杖被拒絕（401），重新取得後再試一次")
        forgetToken(token)
    }

    /** [authed] for callers that only have a way to get tokens: a rejected one is replaced once. */
    internal fun <T> renewing(token: () -> String, forget: (String) -> Unit, block: (String) -> T): T {
        val first = token()
        return try {
            block(first)
        } catch (e: DriveHttpException) {
            if (e.code != 401) throw e
            forget(first)
            block(token())
        }
    }

    /**
     * After a chunk failed with [error]: waits, then [ask]s Google how much it has, again
     * and again while the network is still gone. Gives up after [UPLOAD_RETRIES] failures
     * in a row, [failures] of them before this one. Returns Google's offset and the count.
     */
    internal fun recoverUpload(error: IOException, failures: Int, renew: () -> Unit,
                               wait: (IOException, Int) -> Unit, ask: () -> Long): Pair<Long, Int> {
        var cause = error
        var count = failures
        while (true) {
            val expired = cause is DriveHttpException && cause.code == 401
            if (cause is DriveHttpException && !expired && !cause.temporary) throw cause
            if (cause is java.io.InterruptedIOException && cause.message == "已取消") throw cause
            if (++count > UPLOAD_RETRIES) throw cause
            // Long videos outlive tokens: the next request then asks for a new one.
            if (expired) renew()
            wait(cause, count)
            try {
                return ask() to count
            } catch (e: IOException) {
                cause = e
            }
        }
    }

    /** Token for the account a backup lives in (old backups: the first account). */
    fun tokenFor(context: Context, media: LocalMedia): String =
        tokenBlocking(context, media.cloudAccount ?: accounts(context).firstOrNull()
            ?: throw IOException("尚未新增雲端帳號"))

    suspend fun token(context: Context, account: String): String =
        withContext(Dispatchers.IO) { tokenBlocking(context, account) }

    /** Storage used/limit for the token's account. limit null = unlimited. */
    fun quota(token: String, email: String): Quota {
        val json = jsonRequest("$API/about?fields=storageQuota(limit,usage)", "GET", token, null)
        val q = json.optJSONObject("storageQuota")
        return Quota(email,
            q?.optString("limit")?.toLongOrNull(),
            q?.optString("usage")?.toLongOrNull() ?: 0L)
    }

    data class Listing(val items: List<LocalMedia>, val needAuth: List<CloudAuthRequired>,
                       val errors: List<String>,
                       /** Every Drive folder under the backup folder, empty ones included. */
                       val folders: Set<String> = emptySet(),
                       /** Accounts that could not be read this time. */
                       val unread: Set<String> = emptySet(),
                       /** What was read, for [CloudListCache]. */
                       val read: Map<String, CloudListCache.Account> = emptyMap())

    /**
     * One account. With [known] only asks Google whether anything changed since then,
     * which is one small request instead of the whole list.
     */
    private fun readAccount(context: Context, account: String, known: CloudListCache.Account?,
                            quick: Boolean): CloudListCache.Account {
        if (quick && known?.mark != null && known.usable(System.currentTimeMillis()))
            authed(context, account) { unchangedSince(it, known.mark) }?.let { return known.copy(mark = it) }
        return authed(context, account) { token ->
            // Taken before reading: a change made meanwhile is then found the next time. Right after
            // an own change the list may still miss it, so there the earlier mark stays.
            val mark = known?.mark?.takeIf { !quick } ?: try {
                jsonRequest("$API/changes/startPageToken?fields=startPageToken", "GET", token, null)
                    .optString("startPageToken").takeIf { it.isNotBlank() }
            } catch (e: DriveHttpException) {
                if (e.code == 401 || e.temporary) throw e
                null
            }
            val files = listFiles(token, account)
            CloudListCache.Account(files.items, files.folders, mark, System.currentTimeMillis())
        }
    }

    /** The mark for next time if nothing changed since [mark]; null if something did or Google cannot tell. */
    private fun unchangedSince(token: String, mark: String): String? {
        var page = mark
        repeat(5) {
            val json = try {
                jsonRequest("$API/changes?pageToken=${q(page)}&pageSize=1000&includeRemoved=true&spaces=drive" +
                    "&fields=${q("nextPageToken,newStartPageToken,changes(fileId)")}", "GET", token, null)
            } catch (e: DriveHttpException) {
                if (e.code == 401 || e.temporary) throw e
                return null
            }
            if ((json.optJSONArray("changes")?.length() ?: 0) > 0) return null
            json.optString("newStartPageToken").takeIf { it.isNotBlank() }?.let { return it }
            page = json.optString("nextPageToken").ifBlank { return null }
        }
        return null
    }

    /**
     * All backups of every account, merged. Accounts needing consent are reported.
     * [quick]: accounts without changes since the saved list are taken from there. Not for
     * right after an own change: Google may report that a moment later.
     */
    fun listAll(context: Context, quick: Boolean = false): Listing {
        val started = android.os.SystemClock.elapsedRealtime()
        val known = CloudListCache.read(context)
        val read = mutableMapOf<String, CloudListCache.Account>()
        val items = mutableListOf<LocalMedia>()
        val folders = mutableSetOf<String>()
        val needAuth = mutableListOf<CloudAuthRequired>()
        val errors = mutableListOf<String>()
        val unread = mutableSetOf<String>()
        val accounts = accounts(context)
        if (accounts.isEmpty()) return Listing(emptyList(), emptyList(), emptyList())
        // Accounts are read at the same time: the cloud tab waits for the
        // slowest account instead of all of them one after another.
        val pool = java.util.concurrent.Executors.newFixedThreadPool(accounts.size.coerceAtMost(if (quick && known.isNotEmpty()) 9 else 5))
        try {
            val jobs = accounts.map { account ->
                account to pool.submit<CloudListCache.Account> { readAccount(context, account, known[account], quick) }
            }
            for ((account, job) in jobs) {
                try {
                    val files = job.get()
                    items += files.items
                    folders += files.folders
                    read[account] = files
                } catch (wrapped: java.util.concurrent.ExecutionException) {
                    unread += account
                    when (val e = wrapped.cause ?: wrapped) {
                        is CloudAuthRequired -> needAuth += e
                        else -> {
                            AppLog.e("Cloud", "讀取帳號 $account 失敗", e)
                            errors += "$account：${e.message}"
                        }
                    }
                }
            }
        } finally {
            pool.shutdown()
        }
        val same = read.count { (account, files) -> files.items === known[account]?.items }
        AppLog.i("Cloud", "雲端清單：${accounts.size} 個帳號，$same 個沒有變動，${unread.size} 個未讀到，" +
            "${items.size} 個檔案，${android.os.SystemClock.elapsedRealtime() - started} ms")
        return Listing(items.sortedByDescending { it.dateAdded }, needAuth, errors, folders, unread, read)
    }

    /** Links to thumbnails are valid for some hours only: a new one. Blocking. */
    fun newThumbnailLink(context: Context, media: LocalMedia): String? = jsonRequest(
        "$API/files/${fileId(media)}?fields=thumbnailLink", "GET", tokenFor(context, media), null)
        .optString("thumbnailLink").takeIf { it.isNotBlank() }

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
        if (!ok) throw refusal(responseCode, text)
        return text
    }

    private fun refusal(code: Int, body: String) = DriveHttpException(code, runCatching {
        JSONObject(body).getJSONObject("error").getJSONArray("errors").getJSONObject(0).getString("reason")
    }.getOrNull(), driveError(code, body))

    private fun driveError(code: Int, body: String): String {
        val message = runCatching {
            JSONObject(body).getJSONObject("error").getString("message")
        }.getOrNull()
        return when (code) {
            401 -> "Google 授權已過期，請再試一次"
            403 -> if (body.contains("storageQuotaExceeded")) "Google 雲端空間已滿"
                else "Google 雲端拒絕存取（$code）：${message ?: "請確認已啟用 Drive API"}"
            404 -> "雲端找不到檔案（404）"
            else -> "Google 雲端錯誤 $code：${message ?: body.take(120)}"
        }
    }

    /** Worth another try later: the network or Google, not the file. */
    internal fun temporary(e: Exception): Boolean = e is java.util.concurrent.TimeoutException ||
        e is com.google.android.gms.common.api.ApiException ||
        e is IOException && (e !is DriveHttpException || e.temporary)

    /** Failures in a row after which a folder is left for a later run. */
    private const val PAUSE_AFTER = 3

    private fun q(value: String) = URLEncoder.encode(value, "UTF-8")

    /**
     * A small Drive request. Short network drops and "busy" answers are tried
     * again, so one hiccup does not hide a whole account. POST creates something
     * new, so it is repeated only when Google refused it for being too many.
     */
    private fun jsonRequest(url: String, method: String, token: String, body: JSONObject?): JSONObject {
        var tries = 0
        while (true) {
            try {
                return jsonRequestOnce(url, method, token, body)
            } catch (e: IOException) {
                val again = when {
                    e is DriveHttpException -> e.temporary && (method != "POST" || e.code in 400..499)
                    else -> method != "POST"
                }
                if (!again || ++tries > 2) throw e
                Thread.sleep(1_000L * tries)
            }
        }
    }

    private fun jsonRequestOnce(url: String, method: String, token: String, body: JSONObject?): JSONObject {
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
    fun folderId(token: String): String = findOrCreate(token,
        "name = '$FOLDER_NAME' and mimeType = '$FOLDER_MIME' and trashed = false",
        JSONObject().put("name", FOLDER_NAME).put("mimeType", FOLDER_MIME))

    private val createLock = Any()

    /**
     * Id of the folder matching [query], made from [folder] if there is none. A backup
     * and the cloud tab can both need a missing folder at once: only one of them may
     * create it, and with several of the same name everyone uses the oldest.
     */
    private fun findOrCreate(token: String, query: String, folder: JSONObject): String {
        fun find(): String? = jsonRequest(
            "$API/files?q=${q(query)}&fields=files(id)&spaces=drive&orderBy=createdTime",
            "GET", token, null).optJSONArray("files")?.optJSONObject(0)?.getString("id")
        return find() ?: synchronized(createLock) {
            find() ?: jsonRequest("$API/files?fields=id", "POST", token, folder).getString("id")
        }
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
            parent = findOrCreate(token, "name = '${quoteName(part)}' and mimeType = '$FOLDER_MIME' " +
                "and '$parent' in parents and trashed = false",
                JSONObject().put("name", part).put("mimeType", FOLDER_MIME)
                    .put("parents", org.json.JSONArray().put(parent)))
            cache[path] = parent
        }
        return parent
    }

    /** appProperties allow 124 UTF-8 bytes for key + value; longer paths are left out. */
    private fun pathProperty(relativePath: String): String? =
        relativePath.takeIf { "relativePath".length + it.toByteArray().size <= 124 }

    private fun fileId(media: LocalMedia): String =
        media.uri.pathSegments.lastOrNull() ?: throw IOException("雲端檔案識別碼不正確")

    /**
     * Moves a backup to Drive folder [folderId] (= [path] under the backup folder)
     * and records the new path on it, so the app and Drive show the same place.
     */
    fun move(token: String, media: LocalMedia, folderId: String, path: String, name: String) =
        reparent(token, fileId(media), folderId, JSONObject().put("name", name)
            .put("appProperties", JSONObject()
                .put("relativePath", pathProperty("$path/") ?: JSONObject.NULL)))

    /** Puts file or folder [id] into [folderId] only, applying [changes] with it. */
    private fun reparent(token: String, id: String, folderId: String, changes: JSONObject) {
        val parents = jsonRequest("$API/files/$id?fields=parents", "GET", token, null)
            .optJSONArray("parents")
        val old = (0 until (parents?.length() ?: 0)).map { parents!!.getString(it) } - folderId
        val remove = if (old.isEmpty()) "" else "&removeParents=${q(old.joinToString(","))}"
        jsonRequest("$API/files/$id?fields=id&addParents=${q(folderId)}$remove", "PATCH", token, changes)
    }

    /**
     * Moves folder [source] (path) with everything in it so that it becomes
     * [destination], in one account. Normally Drive moves the folder itself; if
     * [destination] already exists the contents are merged into it file by file.
     * Safe to run again after a failure, which then handles what is left.
     * [onFile] (done, total, name) is called before each file moved one by one;
     * false stops there.
     */
    internal fun moveFolder(token: String, account: String, source: String, destination: String,
                            onFile: (Int, Int, String) -> Boolean): FolderOutcome {
        val root = folderId(token)
        val before = listFiles(token, account)
        val sourceIds = before.folderIds.filterValues { it == source }.keys
        val merge = destination in before.folders
        val cache = mutableMapOf<String, String>()
        if (!merge && sourceIds.isNotEmpty()) {
            val parent = ensurePath(token, root, FolderNavigation.parent(destination), cache)
            // The last part of the path can differ too: that renames the folder.
            val name = JSONObject().put("name", destination.substringAfterLast('/'))
            sourceIds.forEach { reparent(token, it, parent, name) }
        }
        // Left to move one by one: everything when merging, else only old backups
        // that sit directly in the backup folder and just carry the path.
        val rest = before.items.filter {
            FolderNavigation.isInside(it.relativePath, source) && (merge || it.key in before.unfiled)
        }
        val taken = before.items.groupBy({ FolderNavigation.normalize(it.relativePath) }, { it.name })
            .mapValues { it.value.toMutableSet() }.toMutableMap()
        val errors = mutableListOf<String>()
        val later = mutableListOf<String>()
        var done = 0
        var inARow = 0
        for ((index, item) in rest.withIndex()) {
            if (!onFile(index, rest.size, item.name)) return FolderOutcome(done, errors, later)
            if (inARow >= PAUSE_AFTER) { later += "其餘 ${rest.size - index} 個還沒處理"; break }
            try {
                val path = FolderNavigation.rebase(item.relativePath, source, destination)
                val names = taken.getOrPut(path) { mutableSetOf() }
                val name = FolderNavigation.freeName(item.name, names)
                move(token, item, ensurePath(token, root, path, cache), path, name)
                names += name
                done++
                inARow = 0
            } catch (e: IOException) {
                if (e is DriveHttpException && e.code == 401) throw e // new token, then the whole move runs again
                AppLog.w("Cloud", "移動雲端檔案失敗：${AppLog.file(item.name)}", e)
                (if (temporary(e)) later.also { inARow++ } else errors) += "${item.name}：${e.message ?: e.javaClass.simpleName}"
            }
        }
        if (merge && errors.isEmpty() && later.isEmpty()) {
            before.folders.filter { FolderNavigation.isInside(it, source) }.forEach {
                ensurePath(token, root, FolderNavigation.rebase(it, source, destination), cache)
            }
            // Remove the old folder only when Drive confirms nothing is left in it.
            if (listFiles(token, account).items.none { FolderNavigation.isInside(it.relativePath, source) })
                sourceIds.forEach {
                    jsonRequest("$API/files/$it?fields=id", "PATCH", token, JSONObject().put("trashed", true))
                }
        }
        return FolderOutcome(done, errors, later)
    }

    /**
     * Copies folder [source] (path) with its files and subfolders to [destination]
     * in one account. Files the destination already has (same name and size) are
     * skipped, so running it again only copies what is missing.
     * [onFile] is called before each file, false stops there.
     */
    internal fun copyFolder(context: Context, account: String, source: String, destination: String,
                            onFile: (String) -> Boolean): FolderOutcome {
        val before = authed(context, account) { listFiles(it, account) }
        val root = authed(context, account) { folderId(it) }
        val cache = mutableMapOf<String, String>()
        fun folder(path: String) = authed(context, account) { ensurePath(it, root, path, cache) }
        before.folders.filter { FolderNavigation.isInside(it, source) }
            .forEach { folder(FolderNavigation.rebase(it, source, destination)) }
        val present = before.items.groupBy { FolderNavigation.normalize(it.relativePath) }
            .mapValues { (_, files) -> files.map { it.name to it.size }.toMutableSet() }.toMutableMap()
        val errors = mutableListOf<String>()
        val later = mutableListOf<String>()
        var done = 0
        var inARow = 0
        val inside = before.items.filter { FolderNavigation.isInside(it.relativePath, source) }
        for ((index, item) in inside.withIndex()) {
            if (!onFile(item.name)) return FolderOutcome(done, errors, later)
            if (inARow >= PAUSE_AFTER) { later += "其餘 ${inside.size - index} 個還沒處理"; break }
            try {
                val path = FolderNavigation.rebase(item.relativePath, source, destination)
                val there = present.getOrPut(path) { mutableSetOf() }
                if (!FolderNavigation.hasCopy(item.name, item.size, there)) {
                    val name = FolderNavigation.freeName(item.name, there.map { it.first }.toSet())
                    val target = folder(path)
                    authed(context, account) { copy(it, item, target, path, name) }
                    there += name to item.size
                    done++
                    inARow = 0
                }
            } catch (e: CloudAuthRequired) {
                throw e
            } catch (e: Exception) {
                AppLog.e("Cloud", "複製雲端檔案失敗：${AppLog.file(item.name)}", e)
                (if (temporary(e)) later.also { inARow++ } else errors) += "${item.name}：${e.message ?: e.javaClass.simpleName}"
            }
        }
        return FolderOutcome(done, errors, later)
    }

    /** True if folder [folderId] holds a file with this name and size. */
    fun holds(token: String, folderId: String, name: String, size: Long): Boolean {
        val query = "name = '${quoteName(name)}' and '$folderId' in parents and trashed = false"
        val files = jsonRequest("$API/files?q=${q(query)}&fields=files(size)", "GET", token, null)
            .optJSONArray("files") ?: return false
        return (0 until files.length()).any { files.getJSONObject(it).optString("size").toLongOrNull() == size }
    }

    /** Copies a backup inside its own account; Google copies it, nothing is downloaded. */
    fun copy(token: String, media: LocalMedia, folderId: String, path: String, name: String) {
        jsonRequest("$API/files/${fileId(media)}/copy?fields=id", "POST", token, JSONObject()
            .put("name", name)
            .put("parents", org.json.JSONArray().put(folderId))
            .put("appProperties", JSONObject()
                .put("relativePath", pathProperty("$path/") ?: JSONObject.NULL)
                .put("dateAdded", media.dateAdded.toString())
                .put("durationMs", media.durationMs.toString())))
    }

    /** All folders this app made, as id -> path under the backup folder [rootId]. */
    private fun folderPaths(token: String, rootId: String): Map<String, String> {
        val folders = mutableMapOf<String, Pair<String, String?>>()
        val query = "mimeType = '$FOLDER_MIME' and trashed = false"
        var page: String? = null
        do {
            val json = jsonRequest("$API/files?q=${q(query)}&pageSize=1000" +
                "&fields=${q("nextPageToken,files(id,name,parents)")}" +
                (page?.let { "&pageToken=${q(it)}" } ?: ""), "GET", token, null)
            val files = json.optJSONArray("files")
            for (i in 0 until (files?.length() ?: 0)) {
                val file = files!!.getJSONObject(i)
                folders[file.getString("id")] = file.optString("name") to
                    file.optJSONArray("parents")?.optString(0)?.takeIf { it.isNotBlank() }
            }
            page = json.optString("nextPageToken").takeIf { it.isNotBlank() }
        } while (page != null)
        return FolderNavigation.treePaths(folders, rootId)
    }

    /**
     * [folderIds]: Drive folder id -> path. [unfiled]: keys of backups that are not
     * in a Drive subfolder, whose path is only recorded on the file.
     */
    class AccountFiles(val items: List<LocalMedia>, val folderIds: Map<String, String>,
                       val unfiled: Set<String>) {
        val folders: Set<String> = folderIds.values.filter { it.isNotEmpty() }.toSet()
    }

    /** Every non-trashed photo and video My Player backed up, in any subfolder. */
    fun list(token: String, account: String? = null): List<LocalMedia> =
        listFiles(token, account).items

    /**
     * Backups plus folders of one account. A file's folder is where it is in Drive;
     * files directly in the backup folder (old backups) use their recorded path.
     */
    fun listFiles(token: String, account: String? = null): AccountFiles {
        val paths = folderPaths(token, folderId(token))
        val unfiled = mutableSetOf<String>()
        val fields = "nextPageToken,files(id,name,mimeType,size,createdTime,thumbnailLink,md5Checksum,parents," +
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
                val treePath = paths[file.optJSONArray("parents")?.optString(0).orEmpty()]
                    ?.takeIf { it.isNotEmpty() }
                if (treePath == null) unfiled += streamUrl(id).toString()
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
                    relativePath = treePath?.let { "$it/" }
                        ?: props?.optString("relativePath").orEmpty(),
                    isVideo = isVideo,
                    thumbnailUrl = file.optString("thumbnailLink").takeIf { it.isNotBlank() },
                    cloudSourceKey = props?.optString("localKey")?.takeIf { it.isNotBlank() },
                    cloudAccount = account,
                    md5 = file.optString("md5Checksum").takeIf { it.isNotBlank() }
                )
            }
            page = json.optString("nextPageToken").takeIf { it.isNotBlank() }
        } while (page != null)
        return AccountFiles(all, paths, unfiled)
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
        if (media.size <= 0) return false
        // The file itself too: Android's media list leaves out folders with .nomedia
        // and files it has not indexed yet, which would then be downloaded again.
        if (MediaOperations.hasAllFilesAccess() && java.io.File(java.io.File(
                MediaOperations.storageRoot(), folder), media.name).length() == media.size) return true
        return local.any {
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
            val found = jsonRequest("$API/files?q=${q(query)}&fields=files(id)&orderBy=createdTime",
                "GET", token, null).optJSONArray("files")
            if (found == null || found.length() == 0) return
            parent = found.getJSONObject(0).getString("id")
        }
        jsonRequest("$API/files/$parent?fields=id", "PATCH", token, JSONObject().put("trashed", true))
    }

    // ---- The app's settings in the main account, see MainAccount. ----

    /** Id and MD5 of the settings file, the newest if there are several. */
    internal fun findSettings(token: String, name: String = SettingsFile.NAME): Pair<String, String>? {
        val query = "name = '${quoteName(name)}' and mimeType = 'application/json' and trashed = false"
        return jsonRequest("$API/files?q=${q(query)}&fields=files(id,md5Checksum)&spaces=drive" +
            "&orderBy=modifiedTime%20desc", "GET", token, null)
            .optJSONArray("files")?.optJSONObject(0)
            ?.let { it.getString("id") to it.optString("md5Checksum") }
    }

    internal fun readSettings(token: String, id: String): String {
        val connection = open("$API/files/$id?alt=media", "GET", token)
        try { return connection.readBody() } finally { connection.disconnect() }
    }

    /** Replaces file [id], or creates it complete in one request so it is never left empty. */
    internal fun writeSettings(token: String, id: String?, text: String, name: String = SettingsFile.NAME) {
        val boundary = "myplayer-${java.util.UUID.randomUUID()}"
        val connection = if (id != null) open("$UPLOAD/$id?uploadType=media&fields=id", "PATCH", token)
            else open("$UPLOAD?uploadType=multipart&fields=id", "POST", token)
        val body = if (id != null) text else settingsBody(boundary, JSONObject()
            .put("name", name).put("mimeType", "application/json")
            .put("parents", org.json.JSONArray().put(folderId(token))).toString(), text)
        try {
            connection.doOutput = true
            connection.setRequestProperty("Content-Type", if (id != null) "application/json; charset=UTF-8"
                else "multipart/related; boundary=$boundary")
            connection.outputStream.use { it.write(body.toByteArray()) }
            connection.readBody()
        } finally {
            connection.disconnect()
        }
    }

    internal fun settingsBody(boundary: String, metadata: String, text: String): String =
        listOf(metadata, text).joinToString("") {
            "--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$it\r\n"
        } + "--$boundary--\r\n"

    /** Moves the backup to Drive's trash (recoverable there for 30 days). */
    fun trash(token: String, media: LocalMedia) {
        val id = media.uri.pathSegments.lastOrNull() ?: return
        jsonRequest("$API/files/$id?fields=id", "PATCH", token, JSONObject().put("trashed", true))
    }

    /**
     * Resumable chunked upload. The session is saved ([UploadSessions]), so a file
     * interrupted by the system, a restart or a lost network continues where it
     * stopped. Afterwards Google's checksum is compared with the local file.
     * [tokenProvider] is asked again for every chunk. [stopped] ends the waiting between
     * tries; [cancelUpload] ends a request that is being sent.
     */
    fun upload(
        context: Context,
        media: LocalMedia,
        account: String,
        folderId: String,
        tokenProvider: () -> String,
        stopped: () -> Boolean,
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
                // put(null) leaves the key out.
                .put("relativePath", pathProperty(media.relativePath))
                .put("dateAdded", media.dateAdded.toString())
                .put("durationMs", media.durationMs.toString()))
        val mime = media.mime.ifBlank { if (media.isVideo) "video/mp4" else "image/jpeg" }
        var finished: JSONObject? = null
        val saved = UploadSessions.get(context, media.key)
            ?.takeIf { it.account == account && it.folderId == folderId && it.size == total }
        val resumeAt = saved?.let {
            try {
                renewing(tokenProvider, ::replaceRejected) { token ->
                    uploadStatus(it.url, total, token) { done -> finished = done }
                }
            } catch (e: DriveHttpException) {
                if (e.temporary || e.code == 401) throw e
                null // Google no longer knows this session: start over.
            }
        }
        if (resumeAt != null && resumeAt > 0)
            AppLog.i("CloudDrive", "${AppLog.file(media.name)} 從 ${readableSize(resumeAt)} / ${readableSize(total)} 接續上傳")
        val session = if (saved != null && resumeAt != null) saved.url else
        renewing(tokenProvider, ::replaceRejected) { token ->
        val start = open("$UPLOAD?uploadType=resumable&fields=id,md5Checksum", "POST", token)
        try {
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
        }.also { UploadSessions.put(context, media.key, UploadSessions.Saved(it, account, folderId, total)) }
        // Send in chunks. A dropped connection or timeout does not fail the
        // file: ask Google how much it already has and resume from there.
        var sent = resumeAt ?: 0L
        var stream: InputStream = openAt(context, media, sent)
        try {
            val buffer = ByteArray(CHUNK)
            var failures = 0
            while (sent < total) {
                var filled = 0
                while (filled < CHUNK && sent + filled < total) {
                    val read = stream.read(buffer, filled, CHUNK - filled)
                    if (read < 0) break
                    filled += read
                }
                if (filled == 0) throw IOException("檔案在上傳中變短了")
                val end = sent + filled - 1
                var usedToken = ""
                val received: Long = try {
                    usedToken = tokenProvider()
                    putChunk(session, usedToken, "bytes $sent-$end/$total", total, buffer, filled) { finished = it }
                } catch (e: IOException) {
                    val (offset, count) = try {
                        recoverUpload(e, failures, renew = { forgetToken(usedToken) }, wait = { cause, n ->
                            AppLog.w("CloudDrive", "${AppLog.file(media.name)} 上傳中斷（${cause.javaClass.simpleName}），第 $n 次重試")
                            val until = android.os.SystemClock.elapsedRealtime() + 2_000L * n
                            while (android.os.SystemClock.elapsedRealtime() < until) {
                                if (stopped()) throw java.io.InterruptedIOException("已取消")
                                Thread.sleep(100)
                            }
                        }) {
                            usedToken = tokenProvider()
                            uploadStatus(session, total, usedToken) { done -> finished = done }
                        }
                    } catch (fatal: DriveHttpException) {
                        // Google refused this upload for good: the next try starts over.
                        if (fatal.code != 401 && !fatal.temporary) UploadSessions.remove(context, media.key)
                        throw fatal
                    }
                    failures = count
                    offset
                }
                // Only failures in a row count; a long file may see many in total.
                if (received > sent) failures = 0
                if (received != sent + filled) {
                    // Google kept a different amount than we sent: continue from its offset.
                    stream.close()
                    stream = openAt(context, media, received)
                }
                sent = received
                onProgress(sent, total)
            }
        } finally {
            stream.close()
        }
        verifyUpload(context, media, finished, tokenProvider)
        UploadSessions.remove(context, media.key)
    }

    private const val UPLOAD_RETRIES = 5
    /** Written at a time; between two pieces a video on screen may go first. */
    private const val PIECE = 64 * 1024

    /**
     * A network can stop taking data without a word. The write timeout notices that, which
     * HttpURLConnection has not. Of its own, so that uploads never share a player's connection.
     */
    private val uploadClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
            .followRedirects(false) // 308 means "go on" here
            .connectTimeout(20, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    /** Ends the chunk that is being sent right now; its upload can be continued later. */
    fun cancelUpload() = uploadClient.dispatcher.cancelAll()

    /**
     * Sends [length] bytes to a resumable session (none: only asks). Returns the next byte
     * Google wants, [total] when the file is complete.
     */
    private fun putChunk(session: String, token: String, range: String, total: Long,
                         bytes: ByteArray, length: Int, onFinished: (JSONObject) -> Unit): Long {
        val body = object : okhttp3.RequestBody() {
            override fun contentType(): okhttp3.MediaType? = null
            override fun contentLength() = length.toLong()
            override fun writeTo(sink: okio.BufferedSink) {
                var at = 0
                while (at < length) {
                    CloudImages.yieldToPlayer(1_000)
                    val count = minOf(PIECE, length - at)
                    sink.write(bytes, at, count)
                    sink.flush()
                    at += count
                }
            }
        }
        val request = okhttp3.Request.Builder().url(session).put(body)
            .header("Authorization", "Bearer $token").header("Content-Range", range).build()
        return uploadClient.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            when (val code = response.code) {
                in 200..299 -> {
                    runCatching { JSONObject(text) }.onSuccess(onFinished)
                    total
                }
                308 -> rangeEnd(response.header("Range"))
                in 500..599 -> throw IOException("Google 暫時錯誤 $code")
                else -> throw refusal(code, text)
            }
        }
    }

    /** Compares Google's MD5 with the local file; a damaged upload is removed and reported. */
    private fun verifyUpload(context: Context, media: LocalMedia, finished: JSONObject?,
                             tokenProvider: () -> String) {
        val id = finished?.optString("id").orEmpty()
        val remote = finished?.optString("md5Checksum").orEmpty()
        if (id.isEmpty() || remote.isEmpty()) {
            AppLog.w("CloudDrive", "${AppLog.file(media.name)} 已上傳，但 Google 沒有回傳檢查碼，未核對內容")
            return
        }
        val local = openAt(context, media, 0L).use(::md5)
        if (local.equals(remote, ignoreCase = true)) return
        UploadSessions.remove(context, media.key)
        jsonRequest("$API/files/$id?fields=id", "PATCH", tokenProvider(), JSONObject().put("trashed", true))
        throw IOException("上傳後內容核對不符，已移除並會重新上傳")
    }

    private fun md5(input: InputStream): String {
        val digest = java.security.MessageDigest.getInstance("MD5")
        val buffer = ByteArray(1024 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            digest.update(buffer, 0, read)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun openAt(context: Context, media: LocalMedia, offset: Long): InputStream {
        val stream = context.contentResolver.openInputStream(media.uri)
            ?: throw IOException("無法開啟本機檔案")
        var left = offset
        while (left > 0) {
            val skipped = stream.skip(left)
            if (skipped <= 0) { stream.close(); throw IOException("無法定位到檔案位置 $offset") }
            left -= skipped
        }
        return stream
    }

    /** Next byte Google wants, from a 308 "Range: bytes=0-N" header (none means 0). */
    private fun rangeEnd(range: String?): Long =
        range?.substringAfterLast('-')?.trim()?.toLongOrNull()?.plus(1) ?: 0L

    /** Ask a resumable session how many bytes it has; [total] if it is already complete. */
    private fun uploadStatus(session: String, total: Long, token: String,
                             onFinished: (JSONObject) -> Unit): Long =
        putChunk(session, token, "bytes */$total", total, ByteArray(0), 0, onFinished)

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
        // Direct file access lets an interrupted download continue; without that
        // permission the media library is the only way in.
        if (MediaOperations.hasAllFilesAccess() || !MediaOperations.isNativeFolder(restoreTo, media.isVideo)) {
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
            (resolver.openOutputStream(target, "w") ?: throw IOException("無法寫入本機檔案")).use { output ->
                copyFromDrive(context, media, token, output, onProgress)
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

    private const val PARTS = "cloud_restore_parts"

    /** Deletes half-downloaded files (the user cancelled the downloads). */
    fun discardPartialDownloads(context: Context) {
        QueueStore.read(context, PARTS).forEach { java.io.File(it).delete() }
        QueueStore.clear(context, PARTS)
    }

    /**
     * Needs all-files access. Writes a hidden ".part" file next to the target; after
     * an interruption the next run continues it. It gets its real name only when
     * it is complete and matches Google's checksum.
     */
    private fun downloadToFile(
        context: Context, media: LocalMedia, token: String, folder: String,
        onProgress: (Long, Long) -> Unit
    ): Uri {
        val dir = java.io.File(MediaOperations.storageRoot(), folder)
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("無法建立資料夾 $folder")
        val part = java.io.File(dir, ".${fileId(media)}.part")
        QueueStore.add(context, PARTS, listOf(part.path))
        fun discard() {
            part.delete()
            QueueStore.remove(context, PARTS, listOf(part.path))
        }
        if (media.size <= 0 || part.length() > media.size) part.delete()
        val have = part.length()
        if (have > 0) AppLog.i("CloudDrive",
            "${AppLog.file(media.name)} 從 ${readableSize(have)} / ${readableSize(media.size)} 接續下載")
        if (dir.usableSpace < media.size - have + 50L * 1024 * 1024)
            throw IllegalStateException("手機空間不足，需要 ${readableSize(media.size - have)}")
        try {
            java.io.FileOutputStream(part, true).use { output ->
                copyFromDrive(context, media, token, output, onProgress, have)
            }
        } catch (e: DriveHttpException) {
            if (e.code == 404) discard()
            throw e
        }
        val expected = authed(context, media.cloudAccount ?: accounts(context).first()) {
            jsonRequest("$API/files/${fileId(media)}?fields=md5Checksum", "GET", it, null)
        }.optString("md5Checksum")
        if (expected.isNotEmpty() && !part.inputStream().use(::md5).equals(expected, ignoreCase = true)) {
            discard()
            throw IOException("下載後內容核對不符，會重新下載")
        }
        val file = MediaOperations.freeName(dir, media.name)
        if (!part.renameTo(file)) throw IOException("無法完成檔案 ${media.name}")
        QueueStore.remove(context, PARTS, listOf(part.path))
        // Wait until Android has indexed it, so the gallery shows it right away.
        val scanned = java.util.concurrent.CountDownLatch(1)
        android.media.MediaScannerConnection.scanFile(context, arrayOf(file.path), null) { _, _ ->
            scanned.countDown()
        }
        scanned.await(10, TimeUnit.SECONDS)
        return Uri.fromFile(file)
    }

    private const val DOWNLOAD_RETRIES = 5

    /**
     * Streams a Drive file into [output]. A dropped connection does not restart
     * the file: it reconnects and asks only for the missing bytes (HTTP Range).
     * A rejected token (401) is replaced and the request retried.
     */
    private fun copyFromDrive(
        context: Context, media: LocalMedia, firstToken: String,
        output: java.io.OutputStream, onProgress: (Long, Long) -> Unit,
        /** Bytes already in [output] from an earlier run. */
        start: Long = 0L
    ) {
        if (start > 0 && start == media.size) return
        var token = firstToken
        var received = start
        var total = media.size
        var failures = 0
        val buffer = ByteArray(256 * 1024)
        while (true) {
            val before = received
            try {
                val connection = open(media.uri.toString(), "GET", token)
                try {
                    if (received > 0) connection.setRequestProperty("Range", "bytes=$received-")
                    val code = connection.responseCode
                    if (code !in 200..299) connection.readBody()
                    if (received > 0 && code != 206) throw IOException("雲端不支援續傳（$code）")
                    if (total <= 0) total = connection.contentLengthLong.takeIf { it > 0 }
                        ?.plus(received) ?: 0L
                    connection.inputStream.use { input ->
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            output.write(buffer, 0, read)
                            received += read
                            onProgress(received, total)
                            CloudImages.yieldToPlayer(1_000)
                        }
                    }
                } finally {
                    connection.disconnect()
                }
                if (total > 0 && received < total) throw IOException("下載中斷（$received/$total）")
                return
            } catch (e: IOException) {
                if (e is java.io.InterruptedIOException && e.message == "已取消") throw e
                val expired = e is DriveHttpException && e.code == 401
                // Only failures in a row count; a long file may see many in total.
                if (received > before) failures = 0
                if ((e is DriveHttpException && !expired && !e.temporary) || ++failures > DOWNLOAD_RETRIES) throw e
                AppLog.w("CloudDrive", "${AppLog.file(media.name)} 下載中斷（${e.message}），從 $received 繼續，第 $failures 次")
                if (expired) {
                    forgetToken(token)
                    token = tokenFor(context, media)
                } else {
                    Thread.sleep(2_000L * failures)
                    token = runCatching { tokenFor(context, media) }.getOrDefault(token)
                }
            }
        }
    }

    /** On-disk cache for streamed Drive videos (LRU, shared by all players). */
    @Volatile private var videoCache: androidx.media3.datasource.cache.SimpleCache? = null
    private const val VIDEO_CACHE_BYTES = 1024L * 1024 * 1024

    @OptIn(UnstableApi::class)
    private fun videoCache(context: Context): androidx.media3.datasource.cache.SimpleCache =
        videoCache ?: synchronized(this) {
            videoCache ?: androidx.media3.datasource.cache.SimpleCache(
                java.io.File(context.applicationContext.cacheDir, "cloud_video"),
                androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(VIDEO_CACHE_BYTES),
                androidx.media3.database.StandaloneDatabaseProvider(context.applicationContext)
            ).also { videoCache = it }
        }

    /** Authorized Drive HTTP source behind the shared disk cache. */
    @OptIn(UnstableApi::class)
    private fun cacheFactory(context: Context, media: LocalMedia, client: okhttp3.OkHttpClient):
            androidx.media3.datasource.cache.CacheDataSource.Factory {
        // OkHttp uses HTTP/2: a seek ends one request and starts the next on the
        // same connection instead of connecting to Google again.
        val http = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(client)
        val authorized = ResolvingDataSource.Factory(http) { spec ->
            // tokenFor returns the remembered token without a Play services call
            // while it is fresh, so this only waits when the token must be renewed.
            val asked = android.os.SystemClock.elapsedRealtime()
            val value = try {
                tokenFor(context, media)
            } catch (e: Exception) {
                // Without a token Google would refuse the video for a reason that misleads.
                cachedToken(media.cloudAccount) ?: throw when {
                    e is CloudAuthRequired && e.account != null -> CloudAuthMissing(e.account)
                    e is IOException -> e
                    else -> IOException("無法取得 Google 權杖：${e.message}", e)
                }
            }
            val waited = android.os.SystemClock.elapsedRealtime() - asked
            if (waited > SLOW_MS) AppLog.i("Player", "開播慢：等 Google 權杖 $waited ms")
            spec.withAdditionalHeaders(mapOf("Authorization" to "Bearer $value"))
        }
        return androidx.media3.datasource.cache.CacheDataSource.Factory()
            .setCache(videoCache(context))
            .setUpstreamDataSourceFactory(authorized)
            // Same Drive file = same cache entry, whatever query or token is used.
            .setCacheKeyFactory { spec -> "gdrive:" + (spec.uri.pathSegments.lastOrNull() ?: spec.uri.toString()) }
            .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
    }

    /**
     * Blocking: downloads the start (and, for MP4s whose index is at the end,
     * that index) of a Drive video into the disk cache, so swiping to it
     * starts playing at once. Already-cached bytes are not downloaded again.
     * [seconds] of video are loaded. Stops early once [keepGoing] says no;
     * returns whether everything was loaded.
     */
    @OptIn(UnstableApi::class)
    fun prefetchVideo(context: Context, media: LocalMedia, seconds: Int, keepGoing: () -> Boolean): Boolean {
        // Unknown size: an open-ended range would download the whole video.
        if (!isCloud(media) || !media.isVideo || media.size <= 0) return true
        val source = cacheFactory(context, media, CloudImages.http).createDataSource()
        val metered = context.getSystemService(android.net.ConnectivityManager::class.java)
            ?.isActiveNetworkMetered != false
        val mb = 1024L * 1024
        fun load(position: Long, length: Long): Boolean {
            if (length <= 0) return true
            if (!keepGoing()) return false
            val spec = androidx.media3.datasource.DataSpec.Builder()
                .setUri(media.uri).setPosition(position).setLength(length).build()
            return writeToCache(source, spec, keepGoing)
        }
        val head = PlayerMath.prefetchBytes(media.size, media.durationMs, seconds,
            (if (metered) 4 else 10) * mb)
        if (!load(0L, head)) return false
        // The first bytes tell where an MP4 keeps its index.
        val start = ByteArray(minOf(4096L, media.size).toInt())
        var filled = 0
        try {
            source.open(androidx.media3.datasource.DataSpec.Builder().setUri(media.uri)
                .setPosition(0L).setLength(start.size.toLong()).build())
            while (filled < start.size) {
                val read = source.read(start, filled, start.size - filled)
                if (read < 0) break
                filled += read
            }
        } finally {
            source.close()
        }
        val index = PlayerMath.mp4IndexAt(start.copyOf(filled)) ?: (media.size - mb)
        val from = maxOf(index, head)
        // An index is a few MB even for a long film; anything larger is not one.
        return load(from, minOf(media.size - from, (if (metered) 4 else 10) * mb))
    }

    /** Larger videos are streamed only; a few of this size fit in the video cache. */
    private const val STORE_WHOLE_BYTES = 300L * 1024 * 1024

    private fun storable(media: LocalMedia) =
        isCloud(media) && media.isVideo && media.size in 1..STORE_WHOLE_BYTES

    /**
     * Blocking: stores the rest of the playing video in the disk cache, so seeking
     * needs no answer from Google. Parts the player is loading itself are left out.
     * Returns whether the whole video is stored now (or is too large for it);
     * false also when [keepGoing] stopped it.
     */
    @OptIn(UnstableApi::class)
    fun storeVideo(context: Context, media: LocalMedia, keepGoing: () -> Boolean): Boolean {
        if (!storable(media)) return true
        val cache = videoCache(context)
        val source = cacheFactory(context, media, CloudImages.http).createDataSource()
        val key = "gdrive:" + media.uri.pathSegments.last()
        var complete = true
        var position = 0L
        while (position < media.size) {
            if (!keepGoing()) return false
            val end = PartedSource.endOfPart(position, media.size)
            val stored = cache.getCachedLength(key, position, end - position)
            if (stored > 0) { position += stored; continue }
            // Null while the player holds this part: it stores it itself.
            val free = cache.startReadWriteNonBlocking(key, position, end - position)
            if (free == null) { complete = false; position = end; continue }
            if (free.isHoleSpan) cache.releaseHoleSpan(free)
            val spec = androidx.media3.datasource.DataSpec.Builder()
                .setUri(media.uri).setPosition(position).setLength(end - position).build()
            if (!writeToCache(source, spec, keepGoing)) return false
            position = end
        }
        return complete
    }

    /** False when [keepGoing] stopped it; what was loaded until then stays stored. */
    @OptIn(UnstableApi::class)
    private fun writeToCache(source: androidx.media3.datasource.cache.CacheDataSource,
            spec: androidx.media3.datasource.DataSpec, keepGoing: () -> Boolean): Boolean {
        var writer: androidx.media3.datasource.cache.CacheWriter? = null
        var stopped = false
        writer = androidx.media3.datasource.cache.CacheWriter(source, spec, null) { _, _, _ ->
            if (!stopped && !keepGoing()) { stopped = true; writer?.cancel() }
        }
        try {
            writer.cache()
        } catch (e: java.io.InterruptedIOException) {
            if (stopped) return false
            throw e
        }
        return true
    }

    /**
     * Two connections used in turn: the video being swiped away still holds one while
     * the next video starts on the other, which is usually still open from before.
     */
    private val playerClients by lazy {
        List(2) {
            CloudImages.http.newBuilder()
                // A dead connection is given up after seconds; the retry opens a new one.
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(6, TimeUnit.SECONDS)
                .eventListenerFactory { SlowRequests() }
                .connectionPool(okhttp3.ConnectionPool(1, 3, TimeUnit.MINUTES)).build()
        }
    }

    /** After a network change or a long pause, old connections may be dead without notice. */
    fun dropIdleConnections() {
        // Closing sockets is network work: not allowed on the UI thread.
        kotlin.concurrent.thread {
            runCatching {
                CloudImages.http.connectionPool.evictAll()
                playerClients.forEach { it.connectionPool.evictAll() }
            }
        }
    }

    private const val WARM_UP_PATH = "/generate_204"

    /**
     * Opens the video cache and both player connections before the first video is
     * chosen, so that one does not have to wait for them.
     */
    fun warmUp(context: Context) {
        if (accounts(context).isEmpty()) return
        val app = context.applicationContext
        kotlin.concurrent.thread {
            runCatching { videoCache(app).cacheSpace }
            playerClients.forEach { client ->
                runCatching {
                    client.newCall(okhttp3.Request.Builder()
                        .url("https://www.googleapis.com$WARM_UP_PATH").build()).execute().close()
                }
            }
        }
    }

    private const val SLOW_MS = 1_500L

    /** Writes to the debug log which step made a video request slow. */
    private class SlowRequests : okhttp3.EventListener() {
        private fun now() = android.os.SystemClock.elapsedRealtime()
        private var started = 0L
        private var dnsAt = 0L
        private var dnsMs = 0L
        private var connectAt = 0L
        private var connectMs = -1L
        private var sentAt = 0L
        override fun callStart(call: okhttp3.Call) { started = now() }
        override fun dnsStart(call: okhttp3.Call, domainName: String) { dnsAt = now() }
        override fun dnsEnd(call: okhttp3.Call, domainName: String,
            inetAddressList: List<java.net.InetAddress>) { dnsMs += now() - dnsAt }
        override fun connectStart(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress,
            proxy: java.net.Proxy) { if (connectAt == 0L) connectAt = now() }
        override fun connectEnd(call: okhttp3.Call, inetSocketAddress: java.net.InetSocketAddress,
            proxy: java.net.Proxy, protocol: okhttp3.Protocol?) { connectMs = now() - connectAt }
        override fun requestHeadersStart(call: okhttp3.Call) { sentAt = now() }
        override fun responseHeadersStart(call: okhttp3.Call) {
            if (call.request().url.encodedPath == WARM_UP_PATH) return
            val total = now() - started
            if (total > SLOW_MS) AppLog.i("Player", "開播慢：連線共 $total ms（查網址 $dnsMs，" +
                (if (connectMs >= 0) "新連線 $connectMs" else "沿用連線") +
                "，等 Google 回應 ${now() - sentAt}）")
        }
    }
    private val nextClient = java.util.concurrent.atomic.AtomicInteger()

    /** The account to connect again, if that is why a video could not be read. */
    fun authMissing(error: Throwable): String? =
        generateSequence(error) { it.cause }.take(10).filterIsInstance<CloudAuthMissing>().firstOrNull()?.account

    /** Retries up to 8 times; a token Google rejected is replaced before the retry. */
    @OptIn(UnstableApi::class)
    private object StreamErrors :
        androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy(8) {
        override fun getRetryDelayMsFor(
            loadErrorInfo: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy.LoadErrorInfo
        ): Long {
            // Only the user can help: no reason to try again.
            if (authMissing(loadErrorInfo.exception) != null) return androidx.media3.common.C.TIME_UNSET
            val refused = generateSequence<Throwable>(loadErrorInfo.exception) { it.cause }
                .filterIsInstance<androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException>()
                .firstOrNull()
            if (refused?.responseCode == 401) {
                AppLog.w("Player", "播放中權杖被拒絕（401），重新取得")
                forgetToken(refused.dataSpec.httpRequestHeaders["Authorization"].orEmpty()
                    .removePrefix("Bearer "))
            }
            AppLog.w("Player", "讀取失敗第 ${loadErrorInfo.errorCount} 次（等了 " +
                "${loadErrorInfo.loadEventInfo.loadDurationMs} ms），重試：${loadErrorInfo.exception.javaClass.simpleName} ${loadErrorInfo.exception.message.orEmpty()}")
            // The file itself ends too early: asking again does not make it longer.
            if (loadErrorInfo.errorCount >= 3 && PlayerMath.endsTooEarly(loadErrorInfo.exception))
                return androidx.media3.common.C.TIME_UNSET
            return super.getRetryDelayMsFor(loadErrorInfo)
        }
    }

    /**
     * ExoPlayer for Drive streaming: sends a Google token with every request,
     * keeps watched parts in a disk cache (seeking back or replaying needs no
     * download) and buffers further ahead than the default. Seek precision is
     * set per seek by the viewer (keyframe while dragging, exact on release).
     */
    @OptIn(UnstableApi::class)
    fun newPlayer(context: Context, media: LocalMedia): ViewerPlayer {
        if (!isCloud(media)) {
            val load = StandbyLoadControl(androidx.media3.exoplayer.DefaultLoadControl())
            return ViewerPlayer(ExoPlayer.Builder(context).setLoadControl(load).build(), load)
        }
        // Not the shared client: requests sharing one connection also share its receive window,
        // so a paused video with a full buffer would hold up everything else.
        val cached = cacheFactory(context, media, playerClients[nextClient.getAndIncrement() and 1])
        val loadControl = androidx.media3.exoplayer.DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 30_000,
                /* maxBufferMs = */ 120_000,
                /* bufferForPlaybackMs = */ 700,
                /* bufferForPlaybackAfterRebufferMs = */ 2_000)
            // High-bitrate 4K would need hundreds of MB for 30 s: memory comes first.
            .setTargetBufferBytes(PlayerMath.streamBufferBytes(Runtime.getRuntime().maxMemory()))
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val load = StandbyLoadControl(loadControl)
        return ViewerPlayer(ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(
                    if (storable(media)) androidx.media3.datasource.DataSource.Factory {
                        PartedSource(cached.createDataSource(), media.size)
                    } else cached)
                // Retry a failed network read several times before reporting an error.
                .setLoadErrorHandlingPolicy(StreamErrors))
            .setLoadControl(load)
            .build(), load)
    }
}
