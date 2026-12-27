package com.jimmy0933.myplayer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/**
 * What was watched, independent of one phone. A Drive video is named by its address, a
 * video on the phone by "folder/name|size", because every phone numbers its files anew.
 */
internal data class WatchHistory(
    val played: Set<String> = emptySet(),
    /** Where to go on, in milliseconds. Only videos on the phone have one. */
    val positions: Map<String, Long> = emptyMap(),
    /** "local:Movies" or "cloud:Movies" -> the video last played there. */
    val folders: Map<String, String> = emptyMap(),
    val last: String? = null
) {
    val isEmpty: Boolean get() = played.isEmpty() && positions.isEmpty() && folders.isEmpty() && last == null

    /** Entries of both; where they differ this one counts. */
    operator fun plus(other: WatchHistory) = WatchHistory(played + other.played,
        other.positions + positions, other.folders + folders, last ?: other.last)

    fun toJson(): String = JSONObject().put("app", APP).put("format", FORMAT)
        .put("played", JSONArray(played.sorted()))
        .put("positions", JSONObject().also { json -> positions.toSortedMap().forEach { (k, v) -> json.put(k, v) } })
        .put("folders", JSONObject().also { json -> folders.toSortedMap().forEach { (k, v) -> json.put(k, v) } })
        .put("last", last ?: "").toString()

    /** This history with the keys of one phone's files, and what has no file there (yet). */
    fun resolve(gallery: List<SavedSettings.LocalFile>): Pair<WatchHistory, WatchHistory> {
        val exact = gallery.associate { id(it.folder, it.name, it.size) to it.key }
        val byContent = gallery.groupBy { "${it.name}|${it.size}" }
        fun key(id: String): String? = if (isCloud(id)) id
            else exact[id] ?: byContent[id.substringAfterLast('/')]?.singleOrNull()?.key
        fun <T> split(map: Map<String, T>, id: (Map.Entry<String, T>) -> String) =
            map.entries.partition { key(id(it)) != null }
        val (here, gone) = played.partition { key(it) != null }
        val (positionsHere, positionsGone) = split(positions) { it.key }
        val (foldersHere, foldersGone) = split(folders) { it.value }
        return WatchHistory(here.mapNotNull(::key).toSet(),
            positionsHere.associate { key(it.key)!! to it.value },
            foldersHere.associate { it.key to key(it.value)!! }, last?.let(::key)) to
            WatchHistory(gone.toSet(), positionsGone.associate { it.key to it.value },
                foldersGone.associate { it.key to it.value }, last?.takeIf { key(it) == null })
    }

    companion object {
        private const val APP = "MyPlayer-history"
        private const val FORMAT = 1

        fun id(folder: String, name: String, size: Long) = "$folder/$name|$size"
        fun isCloud(id: String) = id.startsWith("https://")

        fun parse(text: String): WatchHistory {
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (json == null || json.optString("app") != APP) throw IOException("這不是 My Player 的觀看紀錄")
            if (json.optInt("format") > FORMAT) throw IOException("觀看紀錄來自較新的版本，請先更新 My Player")
            fun keys(name: String) = json.optJSONObject(name)?.let { o -> o.keys().asSequence().map { it to o } }
                .orEmpty().toList()
            return WatchHistory(
                json.optJSONArray("played")?.let { a -> (0 until a.length()).map { a.optString(it) } }
                    .orEmpty().filter { it.isNotBlank() }.toSet(),
                keys("positions").associate { (k, o) -> k to o.optLong(k) }.filterValues { it > 0L },
                keys("folders").associate { (k, o) -> k to o.optString(k) }.filterValues { it.isNotBlank() },
                json.optString("last").takeIf { it.isNotBlank() })
        }
    }
}

/** Keeps the watch history in the main account, in a file of its own beside the settings. */
internal object WatchHistorySync {
    private const val NAME = "MyPlayer-觀看紀錄.json"
    /** Checksum of the file in Drive that this phone's history already includes. */
    const val SEEN = "main_account_history_seen"
    /** As in [MainAccount]: a write whose answer has not arrived. */
    const val SENDING = "main_account_history_sending"
    private const val PLAYED = "played_video_keys"
    private const val LAST = "last_played_video_key"
    private const val POSITION = "resume_position_"

    private fun prefs(context: Context) =
        context.getSharedPreferences("my_player_preferences", Context.MODE_PRIVATE)
    private fun waitingFile(context: Context) = File(context.filesDir, "waiting-history.json")
    private fun files(gallery: List<LocalMedia>) = gallery.map { SavedSettings.LocalFile(
        it.key, FolderNavigation.normalize(it.relativePath), it.name, it.size) }

    private fun waiting(context: Context): WatchHistory = waitingFile(context).takeIf { it.isFile }
        ?.let { runCatching { WatchHistory.parse(it.readText()) }.getOrNull() } ?: WatchHistory()

    private fun write(context: Context, history: WatchHistory) {
        if (history.isEmpty) { waitingFile(context).delete(); return }
        val part = File(context.filesDir, "waiting-history.tmp")
        part.writeText(history.toJson())
        if (!part.renameTo(waitingFile(context))) throw IOException("無法儲存觀看紀錄")
    }

    /** Null while the phone's files cannot be read: their entries would be missing. */
    private fun collect(context: Context, gallery: List<LocalMedia>): WatchHistory? {
        val all = prefs(context).all
        val played = (all[PLAYED] as? Set<*>).orEmpty().filterIsInstance<String>()
        if (gallery.isEmpty() && played.any { !WatchHistory.isCloud(it) }) return null
        val ids = files(gallery).associate { it.key to WatchHistory.id(it.folder, it.name, it.size) }
        fun id(key: String) = if (WatchHistory.isCloud(key)) key else ids[key]
        val positions = mutableMapOf<String, Long>()
        val folders = mutableMapOf<String, String>()
        all.forEach { (name, value) ->
            if (name.startsWith(POSITION) && value is Long && value > 0L)
                ids[name.removePrefix(POSITION)]?.let { positions[it] = value }
            if (name.startsWith(FolderMemory.PREFIX) && value is String)
                id(value)?.let { folders[name.removePrefix(FolderMemory.PREFIX)] = it }
        }
        return WatchHistory(played.mapNotNull(::id).toSet(), positions, folders,
            (all[LAST] as? String)?.let(::id)) + waiting(context)
    }

    /**
     * Blocking. Adds [history] and whatever still waited for its file to this phone's own
     * history, which counts where both know a video. True if something was added.
     */
    @Synchronized
    fun merge(context: Context, gallery: List<LocalMedia>, history: WatchHistory = WatchHistory()): Boolean {
        val waited = waiting(context)
        val all = waited + history
        if (all.isEmpty) return false
        val (here, rest) = all.resolve(files(gallery))
        // Everything first, so that a stop in between loses nothing.
        if (all != waited) write(context, all)
        var added = false
        if (!here.isEmpty) {
            val prefs = prefs(context)
            val played = prefs.getStringSet(PLAYED, emptySet()).orEmpty().toSet()
            prefs.edit().apply {
                if (!played.containsAll(here.played)) { putStringSet(PLAYED, played + here.played); added = true }
                // Played here and without a position: watched to the end.
                here.positions.forEach { (key, at) ->
                    if (key !in played && !prefs.contains(POSITION + key)) {
                        putLong(POSITION + key, at)
                        added = true
                    }
                }
                here.folders.forEach { (folder, key) ->
                    if (!prefs.contains(FolderMemory.PREFIX + folder)) {
                        putString(FolderMemory.PREFIX + folder, key)
                        added = true
                    }
                }
                if (!prefs.contains(LAST)) here.last?.let { putString(LAST, it); added = true }
            }.commit()
        }
        if (rest != all) write(context, rest)
        return added
    }

    /**
     * Blocking. Saves the history if it changed. When another phone (or this one before
     * a reinstall) saved entries not seen here, they are merged first. True if entries were added here.
     */
    @Synchronized
    fun sync(context: Context, gallery: List<LocalMedia>): Boolean {
        val email = MainAccount.email(context) ?: return false
        val before = collect(context, gallery) ?: return false
        val seen = prefs(context).getString(SEEN, null)
        val sending = prefs(context).getString(SENDING, null)
        if (seen != null && sending == null && MainAccount.md5(before.toJson()) == seen) return false
        var added = false
        CloudDrive.authed(context, email) { token ->
            val remote = CloudDrive.findSettings(token, NAME)
            if (remote != null && remote.second != seen && remote.second != sending) {
                val history = WatchHistory.parse(CloudDrive.readSettings(token, remote.first))
                added = merge(context, gallery, history) || added
            }
            val text = (collect(context, gallery) ?: return@authed).toJson()
            val mine = MainAccount.md5(text)
            if (remote?.second != mine) {
                if (before.isEmpty && remote == null) return@authed
                prefs(context).edit().putString(SEEN, remote?.second).putString(SENDING, mine).commit()
                CloudDrive.writeSettings(token, remote?.first, text, NAME)
                AppLog.i("Settings", "觀看紀錄已存到主帳號（${text.length} 字）")
            }
            if (MainAccount.email(context) == email) prefs(context).edit().putString(SEEN, mine).remove(SENDING).apply()
        }
        if (added) AppLog.i("Settings", "已從主帳號帶回觀看紀錄")
        return added
    }
}
