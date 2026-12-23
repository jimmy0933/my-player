package com.jimmy0933.myplayer

import android.content.Context
import org.json.JSONObject

/**
 * Google upload sessions of files that are not finished yet, so a large file
 * continues where it stopped even after the app or phone was restarted.
 * Google keeps a session for one week. The address works like a key to that
 * one upload: it stays in private preferences and is never logged.
 */
object UploadSessions {
    data class Saved(val url: String, val account: String, val folderId: String, val size: Long)

    private const val MAX_AGE_MS = 6L * 24 * 60 * 60 * 1000

    private fun prefs(context: Context) =
        context.getSharedPreferences("upload_sessions", Context.MODE_PRIVATE)

    fun get(context: Context, key: String): Saved? = runCatching {
        val json = JSONObject(prefs(context).getString(key, null) ?: return null)
        if (System.currentTimeMillis() - json.getLong("at") > MAX_AGE_MS) {
            remove(context, key)
            return null
        }
        Saved(json.getString("url"), json.getString("account"),
            json.getString("folder"), json.getLong("size"))
    }.getOrNull()

    fun put(context: Context, key: String, saved: Saved) {
        prefs(context).edit().putString(key, JSONObject()
            .put("url", saved.url).put("account", saved.account)
            .put("folder", saved.folderId).put("size", saved.size)
            .put("at", System.currentTimeMillis()).toString()).commit()
    }

    fun remove(context: Context, key: String) {
        prefs(context).edit().remove(key).commit()
    }
}

/** Fast "is this file already in the cloud?" lookup over all backups. */
class BackupIndex(entries: List<Entry>) {
    /** [key]: MediaStore key of the original; [folder]: normalized folder path. */
    data class Entry(val key: String?, val name: String, val size: Long, val folder: String)

    private val byKey = entries.filter { it.key != null }.map { it.key!! to it.size }.toSet()
    private val byPlace = entries.map { Triple(it.folder, it.name, it.size) }.toSet()

    /**
     * The same MediaStore item with the same size, or the same name and size in
     * the same folder. The size matters: another phone can reuse a MediaStore
     * number for a different file, and an edited file needs a new backup.
     */
    operator fun contains(local: Entry): Boolean =
        (local.key != null && local.key to local.size in byKey) ||
            Triple(local.folder, local.name, local.size) in byPlace

    companion object {
        fun ofCloud(cloud: List<LocalMedia>) = BackupIndex(cloud.map {
            Entry(it.cloudSourceKey, it.name, it.size, FolderNavigation.normalize(it.relativePath))
        })

        fun local(media: LocalMedia) =
            Entry(media.key, media.name, media.size, FolderNavigation.normalize(media.relativePath))
    }
}
