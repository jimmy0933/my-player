package com.jimmy0933.myplayer

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * Last known list of cloud backups, kept in the app's private storage, so the
 * cloud tab shows its content at once while changes are being looked for.
 */
object CloudListCache {
    /** What one account held when it was last read. */
    data class Account(
        val items: List<LocalMedia>, val folders: Set<String>,
        /** Google's mark for "changes after this reading"; null = has to be read in full. */
        val mark: String? = null,
        /** When it was last read in full. */
        val readAt: Long = 0L
    ) {
        /** Now and then everything is read anew, also because thumbnail links expire. */
        fun usable(now: Long): Boolean = mark != null && now - readAt in 0 until FULL_READ_MS
    }

    private const val FULL_READ_MS = 24L * 60 * 60 * 1000
    private var memory: Map<String, Account>? = null

    private fun file(context: Context) = File(context.filesDir, "cloud_list.json")

    private fun JSONObject.text(key: String) = optString(key).takeIf { it.isNotEmpty() }

    private fun encode(accounts: Map<String, Account>): String {
        val marks = JSONObject()
        val items = JSONArray()
        accounts.forEach { (email, account) ->
            marks.put(email, JSONObject().put("mark", account.mark).put("at", account.readAt)
                .put("folders", JSONArray(account.folders.toList())))
            account.items.forEach {
                items.put(JSONObject().put("u", it.uri.toString()).put("i", it.id)
                    .put("n", it.name).put("m", it.mime).put("s", it.size).put("d", it.dateAdded)
                    .put("l", it.durationMs).put("p", it.relativePath).put("v", it.isVideo)
                    .put("t", it.thumbnailUrl).put("k", it.cloudSourceKey).put("a", email).put("h", it.md5))
            }
        }
        return JSONObject().put("items", items).put("accounts", marks).toString()
    }

    private fun decode(text: String): Map<String, Account> {
        val json = JSONObject(text)
        val array = json.getJSONArray("items")
        val items = (0 until array.length()).map { array.getJSONObject(it) }.map {
            LocalMedia(uri = Uri.parse(it.getString("u")), id = it.getLong("i"),
                name = it.getString("n"), mime = it.getString("m"), size = it.getLong("s"),
                dateAdded = it.getLong("d"), durationMs = it.getLong("l"),
                relativePath = it.getString("p"), isVideo = it.getBoolean("v"),
                thumbnailUrl = it.text("t"), cloudSourceKey = it.text("k"),
                cloudAccount = it.text("a"), md5 = it.text("h"))
        }.groupBy { it.cloudAccount.orEmpty() }
        fun JSONArray?.strings() = (0 until (this?.length() ?: 0)).map { this!!.getString(it) }.toSet()
        // Written by v1.1.93 and older: no marks, and one set of folders for all accounts.
        val marks = json.optJSONObject("accounts")
            ?: return items.mapValues { (_, list) -> Account(list, json.optJSONArray("folders").strings()) }
        return marks.keys().asSequence().associateWith { email ->
            val account = marks.getJSONObject(email)
            Account(items[email].orEmpty(), account.optJSONArray("folders").strings(),
                account.text("mark"), account.optLong("at"))
        }
    }

    /** Blocking. Every linked account whose content is known. */
    @Synchronized
    fun read(context: Context): Map<String, Account> {
        val known = memory ?: runCatching { file(context).takeIf { it.isFile }?.let { decode(it.readText()) } }
            .onFailure { AppLog.w("Cloud", "無法讀取保存的雲端清單：${it.message}") }
            .getOrNull().orEmpty().also { memory = it }
        val linked = CloudDrive.accounts(context).toSet()
        return known.filterKeys { it in linked }
    }

    /** Blocking. Keeps newly read [accounts]; the others stay as they were. */
    @Synchronized
    fun save(context: Context, accounts: Map<String, Account>) {
        val before = read(context)
        val now = before + accounts
        if (now == before && file(context).isFile) return
        memory = now
        runCatching {
            // Written beside the old file first, so an interrupted write cannot damage it.
            val fresh = File(context.filesDir, "cloud_list.tmp")
            fresh.writeText(encode(now))
            if (!fresh.renameTo(file(context))) throw IOException("rename")
        }.onFailure { AppLog.w("Cloud", "無法保存雲端清單：${it.message}") }
    }

    /** Items of accounts that are still linked, and the folders; null if nothing is saved. */
    fun load(context: Context): Pair<List<LocalMedia>, Set<String>>? =
        read(context).values.takeIf { it.isNotEmpty() }?.let { accounts ->
            accounts.flatMap { it.items }.sortedByDescending { it.dateAdded } to
                accounts.flatMap { it.folders }.toSet()
        }
}
