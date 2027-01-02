package com.jimmy0933.myplayer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** A favourite as stored in the settings file; local files also carry what identifies them. */
internal data class SavedFavorite(
    val key: String, val folder: String = "", val name: String = "", val size: Long = -1
) {
    /** Drive files keep the same address on every phone. */
    val cloud: Boolean get() = key.startsWith("https://")
}

/** Everything the settings file holds. No passwords or sign-in tokens. */
internal data class SavedSettings(
    val accounts: List<String> = emptyList(),
    val favorites: List<SavedFavorite> = emptyList(),
    /** In the order of the 收藏 tab. */
    val favoriteFolders: List<String> = emptyList(),
    val progressSize: Float = 1f,
    val progressOpacity: Float = .72f,
    val progressBottomOffset: Float = 0f,
    val progressHideDelay: Int = 5,
    val playButton: Boolean = false,
    val sort: String = "最新",
    val listMode: Boolean = false,
    val wifiOnly: Boolean = false,
    val mainAccount: String = ""
) {
    fun toJson(): String = JSONObject()
        .put("app", APP).put("format", FORMAT)
        .put("accounts", JSONArray(accounts))
        .put("favorites", JSONArray().also { array ->
            favorites.sortedBy { it.key }.forEach {
                val entry = JSONObject().put("key", it.key)
                if (it.name.isNotEmpty())
                    entry.put("folder", it.folder).put("name", it.name).put("size", it.size)
                array.put(entry)
            }
        })
        .put("favoriteFolders", JSONArray(favoriteFolders))
        .put("progressSize", progressSize.toDouble())
        .put("progressOpacity", progressOpacity.toDouble())
        .put("progressBottomOffset", progressBottomOffset.toDouble())
        .put("progressHideDelay", progressHideDelay)
        .put("playButton", playButton)
        .put("sort", sort).put("listMode", listMode)
        .put("wifiOnly", wifiOnly).put("mainAccount", mainAccount)
        .toString(2)

    /**
     * Favourites as keys of this phone's files. Another phone numbers its files
     * differently, so a number only counts when name and size agree; otherwise the
     * same folder, name and size, then a single file with that name and size.
     */
    fun favoriteKeys(gallery: List<LocalFile>): Set<String> = matchFavorites(gallery).first

    /** [favoriteKeys], and the favourites whose file is not on this phone (yet). */
    fun matchFavorites(gallery: List<LocalFile>): Pair<Set<String>, List<SavedFavorite>> {
        val byKey = gallery.associateBy { it.key }
        val byContent = gallery.groupBy { it.name to it.size }
        val waiting = mutableListOf<SavedFavorite>()
        val keys = favorites.mapNotNull { saved ->
            if (saved.cloud) return@mapNotNull saved.key
            val same = byContent[saved.name to saved.size].orEmpty()
            (byKey[saved.key]?.takeIf { it in same }
                ?: same.firstOrNull { it.folder == saved.folder }
                ?: same.singleOrNull())?.key
                // Without a name it could never be recognized.
                .also { if (it == null && saved.name.isNotEmpty()) waiting += saved }
        }.toSet()
        return keys to waiting
    }

    data class LocalFile(val key: String, val folder: String, val name: String, val size: Long)

    companion object {
        private const val APP = "MyPlayer"
        private const val FORMAT = 1

        fun parse(text: String): SavedSettings {
            val json = runCatching { JSONObject(text) }.getOrNull()
            if (json == null || json.optString("app") != APP) throw IOException("這不是 My Player 的設定檔")
            if (json.optInt("format") > FORMAT) throw IOException("設定檔來自較新的版本，請先更新 My Player")
            fun strings(name: String) = json.optJSONArray(name)?.let { a ->
                (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
            }.orEmpty()
            val none = SavedSettings()
            return SavedSettings(
                accounts = strings("accounts").distinct(),
                favorites = json.optJSONArray("favorites")?.let { a ->
                    (0 until a.length()).mapNotNull { a.optJSONObject(it) }.map {
                        SavedFavorite(it.optString("key"), it.optString("folder"),
                            it.optString("name"), it.optLong("size", -1))
                    }.filter { it.key.isNotBlank() }
                }.orEmpty(),
                favoriteFolders = strings("favoriteFolders").distinct(),
                progressSize = json.optDouble("progressSize", none.progressSize.toDouble()).toFloat(),
                progressOpacity = json.optDouble("progressOpacity", none.progressOpacity.toDouble()).toFloat(),
                progressBottomOffset = json.optDouble("progressBottomOffset", 0.0).toFloat(),
                progressHideDelay = json.optInt("progressHideDelay", none.progressHideDelay),
                playButton = json.optBoolean("playButton"),
                sort = json.optString("sort", none.sort), listMode = json.optBoolean("listMode"),
                wifiOnly = json.optBoolean("wifiOnly"),
                mainAccount = json.optString("mainAccount")
            )
        }

        /** File accounts first, in their order; accounts only this phone has follow. */
        fun mergeAccounts(saved: List<String>, current: List<String>) = (saved + current).distinct()
    }
}

/**
 * Restored favourites whose file is not on this phone. They stay in every saved copy
 * of the settings and become favourites again once the file is back.
 */
internal object WaitingFavorites {
    private fun file(context: Context) = File(context.filesDir, "waiting-favorites.json")

    @Synchronized
    fun read(context: Context): List<SavedFavorite> = file(context).takeIf { it.isFile }?.let {
        runCatching { SavedSettings.parse(it.readText()).favorites }.getOrNull()
    }.orEmpty()

    @Synchronized
    fun write(context: Context, list: List<SavedFavorite>) {
        if (list.isEmpty()) file(context).delete()
        else file(context).writeText(SavedSettings(favorites = list.distinct()).toJson())
    }
}

/**
 * The settings file in Documents/MyPlayer. Android leaves it in place when the app is
 * removed. It is kept up to date only after an export or import ([LINKED]), so a fresh
 * install can never replace a good file with empty settings.
 */
internal object SettingsFile {
    const val NAME = "MyPlayer-設定.json"
    const val PLACE = "Documents/MyPlayer"
    const val LINKED = "settings_file_linked"
    const val DECLINED = "settings_file_declined"
    private const val MAX_CHARS = 8_000_000

    /** Preferences whose change makes the file out of date. */
    val watched = setOf("cloud_accounts", "favorites", FavoriteFolders.SET, FavoriteFolders.ORDER, "progress_size",
        "progress_opacity", "progress_bottom_offset", "progress_hide_delay_seconds",
        "progress_play_button", "sort", "list", TransferNetwork.WIFI_ONLY, MainAccount.EMAIL, LINKED)

    val file: File get() = File(MediaOperations.storageRoot(), "$PLACE/$NAME")

    fun exists(): Boolean = MediaOperations.hasAllFilesAccess() && file.isFile

    fun read(input: java.io.InputStream): SavedSettings {
        val text = input.bufferedReader().use { reader ->
            val out = StringBuilder()
            val buffer = CharArray(16 * 1024)
            while (true) {
                val n = reader.read(buffer)
                if (n < 0) break
                out.append(buffer, 0, n)
                if (out.length > MAX_CHARS) throw IOException("這不是 My Player 的設定檔")
            }
            out.toString()
        }
        return SavedSettings.parse(text)
    }

    fun collect(context: Context, gallery: List<LocalMedia>): SavedSettings {
        val prefs = context.getSharedPreferences("my_player_preferences", Context.MODE_PRIVATE)
        val local = gallery.associateBy { it.key }
        // Files not visible right now (no permission, SD card out) keep their earlier details.
        val earlier = listOf(MainAccount.copy(context), file).filter { it.canRead() }.flatMap {
            runCatching { read(it.inputStream()) }.getOrNull()?.favorites.orEmpty()
        }.filter { it.name.isNotEmpty() }.associateBy { it.key }
        return SavedSettings(
            accounts = CloudDrive.accounts(context),
            favorites = prefs.getStringSet("favorites", emptySet()).orEmpty().map { key ->
                local[key]?.let { SavedFavorite(key, FolderNavigation.normalize(it.relativePath), it.name, it.size) }
                    ?: earlier[key] ?: SavedFavorite(key)
            } + WaitingFavorites.read(context),
            favoriteFolders = FavoriteFolders.read(prefs),
            progressSize = prefs.getFloat("progress_size", 1f),
            progressOpacity = prefs.getFloat("progress_opacity", .72f),
            progressBottomOffset = prefs.getFloat("progress_bottom_offset", 0f),
            progressHideDelay = prefs.getInt("progress_hide_delay_seconds", 5),
            playButton = prefs.getBoolean("progress_play_button", false),
            sort = prefs.getString("sort", null) ?: "最新",
            listMode = prefs.getBoolean("list", false),
            wifiOnly = TransferNetwork.wifiOnly(context),
            mainAccount = MainAccount.email(context).orEmpty()
        )
    }

    /** Writes the file if its content changed; [keepOld] leaves the replaced one beside it. */
    @Synchronized
    fun save(settings: SavedSettings, keepOld: Boolean) {
        val text = settings.toJson()
        val target = file
        if (target.isFile && runCatching { target.readText() }.getOrNull() == text) return
        val dir = target.parentFile!!
        if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) throw IOException("無法建立 $PLACE")
        if (keepOld && target.isFile)
            target.copyTo(File(dir, "MyPlayer-設定-上一份.json"), overwrite = true)
        // Complete file first, then swap: a stop halfway never damages the old one.
        val part = File(dir, "$NAME.tmp")
        part.writeText(text)
        if (!part.renameTo(target)) { part.delete(); throw IOException("無法寫入 $PLACE") }
    }
}
