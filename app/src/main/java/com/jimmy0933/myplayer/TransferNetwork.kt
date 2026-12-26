package com.jimmy0933.myplayer

import android.content.Context
import android.net.ConnectivityManager
import androidx.work.Constraints
import androidx.work.NetworkType
import androidx.work.WorkManager

/** Which network backups and downloads to the phone may use. Playing is not affected. */
internal object TransferNetwork {
    const val WIFI_ONLY = "transfer_wifi_only"

    private fun prefs(context: Context) =
        context.getSharedPreferences("my_player_preferences", Context.MODE_PRIVATE)

    fun wifiOnly(context: Context): Boolean = prefs(context).getBoolean(WIFI_ONLY, false)

    /**
     * UNMETERED is what Android calls a network without a data limit: normal Wi-Fi, but
     * not another phone's hotspot. Losing it stops a run; WorkManager goes on later.
     */
    fun constraints(context: Context): Constraints = Constraints.Builder()
        .setRequiredNetworkType(if (wifiOnly(context)) NetworkType.UNMETERED else NetworkType.CONNECTED)
        .build()

    /** Transfers are held back now because only Wi-Fi may be used. */
    fun waitingForWifi(context: Context): Boolean = wifiOnly(context) &&
        context.getSystemService(ConnectivityManager::class.java)?.isActiveNetworkMetered != false

    /**
     * Saves the choice and applies it to transfers already waiting or running.
     * One the user cancelled stays cancelled. Blocking: call on IO.
     */
    fun setWifiOnly(context: Context, value: Boolean) {
        if (wifiOnly(context) == value) return
        prefs(context).edit().putBoolean(WIFI_ONLY, value).commit()
        AppLog.i("Cloud", if (value) "備份與下載改為只用 Wi-Fi" else "備份與下載改為任何網路")
        fun live(name: String) = runCatching {
            WorkManager.getInstance(context).getWorkInfosForUniqueWork(name).get()
        }.getOrDefault(emptyList()).any { !it.state.isFinished }
        if (live(CloudBackupWorker.WORK_NAME)) CloudBackupWorker.resume(context, restart = true)
        if (live(CloudRestoreWorker.WORK_NAME)) CloudRestoreWorker.resume(context, restart = true)
    }
}
