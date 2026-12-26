package com.jimmy0933.myplayer

import android.content.Context
import java.io.File
import java.io.IOException

/**
 * The main cloud account: one Google account whose Drive holds only the app's own
 * settings (list of backup accounts, favourites, player settings) and watch history. New backups never
 * go there. It need not be one of the backup accounts.
 */
internal object MainAccount {
    const val EMAIL = "main_account"
    /** Checksum of the file in Drive when this phone last read or wrote it. */
    private const val SEEN = "main_account_seen"
    private const val SAVED_AT = "main_account_saved_at"

    /** The settings found in an account's Drive. */
    data class Remote(val md5: String, val settings: SavedSettings)

    /** Someone else changed the file since [SEEN]: the user has to choose. */
    class Changed : IOException("雲端上的設定被另一支手機改過")

    private fun prefs(context: Context) =
        context.getSharedPreferences("my_player_preferences", Context.MODE_PRIVATE)

    fun email(context: Context): String? = prefs(context).getString(EMAIL, null)?.takeIf { it.isNotBlank() }
    fun savedAt(context: Context): Long = prefs(context).getLong(SAVED_AT, 0L)
    fun seen(context: Context): String? = prefs(context).getString(SEEN, null)

    /** [seen]: the file there that may be replaced; null if there is none or it is unknown. */
    fun set(context: Context, email: String, seen: String?) {
        prefs(context).edit().putString(EMAIL, email).putString(SEEN, seen).remove(SAVED_AT)
            .apply { if (email(context) != email) remove(WatchHistorySync.SEEN) }.apply()
    }

    /** The settings already in Drive stay there. */
    fun clear(context: Context) {
        prefs(context).edit().remove(EMAIL).remove(SEEN).remove(SAVED_AT)
            .remove(WatchHistorySync.SEEN).apply()
    }

    /** Accounts that may receive new backups. */
    fun backupAccounts(context: Context): List<String> = CloudDrive.accounts(context) - setOfNotNull(email(context))

    fun mayReplace(remote: String?, seen: String?, mine: String): Boolean =
        remote == null || remote == seen || remote == mine

    /** Last text sent; keeps details of favourites that are not visible right now. */
    fun copy(context: Context) = File(context.filesDir, "main-account-settings.json")

    /** Blocking. Null if this account holds no settings. */
    fun read(context: Context, email: String): Remote? = CloudDrive.authed(context, email) { token ->
        CloudDrive.findSettings(token)?.let { (id, _) ->
            val text = CloudDrive.readSettings(token, id)
            Remote(md5(text), SavedSettings.parse(text))
        }
    }

    /** Blocking. Writes [settings] if they changed; throws [Changed] instead of replacing another phone's. */
    @Synchronized
    fun save(context: Context, settings: SavedSettings) {
        val email = email(context) ?: return
        val text = settings.toJson()
        val mine = md5(text)
        val seen = seen(context)
        if (mine == seen) return
        CloudDrive.authed(context, email) { token ->
            val remote = CloudDrive.findSettings(token)
            if (!mayReplace(remote?.second, seen, mine)) throw Changed()
            if (remote?.second != mine) CloudDrive.writeSettings(token, remote?.first, text)
        }
        // The user may have picked another account meanwhile.
        if (email(context) != email) return
        prefs(context).edit().putString(SEEN, mine).putLong(SAVED_AT, System.currentTimeMillis()).apply()
        runCatching { copy(context).writeText(text) }
        AppLog.i("Settings", "設定已存到主帳號（${text.length} 字）")
    }

    fun md5(text: String): String = java.security.MessageDigest.getInstance("MD5")
        .digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
