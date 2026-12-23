package com.jimmy0933.myplayer

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Last known list of cloud backups, kept in the app's private storage, so the
 * cloud tab shows its content at once while the current list is being read.
 */
object CloudListCache {
    private fun file(context: Context) = File(context.filesDir, "cloud_list.json")

    @Synchronized
    fun save(context: Context, items: List<LocalMedia>, folders: Set<String>) {
        runCatching {
            val array = JSONArray()
            items.forEach {
                array.put(JSONObject().put("u", it.uri.toString()).put("i", it.id)
                    .put("n", it.name).put("m", it.mime).put("s", it.size).put("d", it.dateAdded)
                    .put("l", it.durationMs).put("p", it.relativePath).put("v", it.isVideo)
                    .put("t", it.thumbnailUrl).put("k", it.cloudSourceKey).put("a", it.cloudAccount))
            }
            // Written beside the old file first, so an interrupted write cannot damage it.
            val fresh = File(context.filesDir, "cloud_list.tmp")
            fresh.writeText(JSONObject().put("items", array)
                .put("folders", JSONArray(folders.toList())).toString())
            fresh.renameTo(file(context))
        }.onFailure { AppLog.w("Cloud", "無法保存雲端清單：${it.message}") }
    }

    /** Items of accounts that are still linked, and the folders; null if nothing is saved. */
    @Synchronized
    fun load(context: Context): Pair<List<LocalMedia>, Set<String>>? = runCatching {
        val file = file(context)
        if (!file.isFile) return null
        val json = JSONObject(file.readText())
        val accounts = CloudDrive.accounts(context).toSet()
        val array = json.getJSONArray("items")
        val folders = json.getJSONArray("folders")
        fun JSONObject.text(key: String) = optString(key).takeIf { it.isNotEmpty() }
        val items = (0 until array.length()).map { array.getJSONObject(it) }.map {
            LocalMedia(uri = Uri.parse(it.getString("u")), id = it.getLong("i"),
                name = it.getString("n"), mime = it.getString("m"), size = it.getLong("s"),
                dateAdded = it.getLong("d"), durationMs = it.getLong("l"),
                relativePath = it.getString("p"), isVideo = it.getBoolean("v"),
                thumbnailUrl = it.text("t"), cloudSourceKey = it.text("k"), cloudAccount = it.text("a"))
        }.filter { it.cloudAccount in accounts }
        items to (0 until folders.length()).map { folders.getString(it) }.toSet()
    }.getOrNull()
}
