package com.jimmy0933.myplayer

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Small persistent debug log (app files dir, about 256 KB kept), so problems
 * on the phone can be copied from Settings and pasted for debugging.
 * Never logs tokens or file contents; file names and error messages only.
 */
object AppLog {
    private const val TAG = "MyPlayer"
    private const val MAX_BYTES = 256 * 1024
    @Volatile private var file: File? = null
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        if (file != null) return
        file = File(context.applicationContext.filesDir, "debug.log")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            e("Crash", "未處理的例外（${thread.name}）", error)
            previous?.uncaughtException(thread, error)
        }
        i("App", "啟動 v${versionName(context)}")
    }

    fun i(area: String, message: String) = write("I", area, message, null)
    fun w(area: String, message: String, error: Throwable? = null) = write("W", area, message, error)
    fun e(area: String, message: String, error: Throwable? = null) = write("E", area, message, error)

    @Synchronized
    private fun write(level: String, area: String, message: String, error: Throwable?) {
        val line = buildString {
            append(time.format(Date())).append(' ').append(level).append('/').append(area)
                .append(": ").append(message)
            if (error != null) {
                append("\n  ").append(error.javaClass.name).append(": ").append(error.message)
                error.stackTrace.take(8).forEach { append("\n    at ").append(it) }
                error.cause?.let { append("\n  caused by ").append(it.javaClass.name).append(": ").append(it.message) }
            }
            append('\n')
        }
        when (level) {
            "E" -> Log.e(TAG, line.trimEnd())
            "W" -> Log.w(TAG, line.trimEnd())
            else -> Log.i(TAG, line.trimEnd())
        }
        val target = file ?: return
        runCatching {
            target.appendText(line)
            if (target.length() > MAX_BYTES) {
                // Keep the newest half.
                val text = target.readText()
                target.writeText(text.takeLast(MAX_BYTES / 2).substringAfter('\n'))
            }
        }
    }

    private fun versionName(context: Context): String = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull() ?: "?"

    /** Device summary + saved log + this process's recent system log, for pasting. */
    fun report(context: Context): String {
        val header = buildString {
            append("My Player v").append(versionName(context)).append('\n')
            append("裝置：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
                .append(" · Android ").append(Build.VERSION.RELEASE)
                .append(" (API ").append(Build.VERSION.SDK_INT).append(")\n")
            append("所有檔案存取權：").append(MediaOperations.hasAllFilesAccess()).append('\n')
            append("媒體管理權限：").append(Build.VERSION.SDK_INT >= 31 &&
                android.provider.MediaStore.canManageMedia(context)).append('\n')
            val accounts = CloudDrive.accounts(context)
            append("雲端帳號：").append(accounts.size).append(" 個，已取得權杖 ")
                .append(accounts.count { CloudDrive.cachedToken(it) != null }).append('\n')
            append("套件：").append(context.packageName).append(" · 簽章 SHA-1：")
                .append(signingSha1(context)).append('\n')
            append("Google Play 服務：").append(runCatching {
                context.packageManager.getPackageInfo("com.google.android.gms", 0).versionName
            }.getOrNull() ?: "未安裝").append('\n')
            append("待備份：").append(CloudBackupWorker.pending(context)).append('\n')
        }
        val saved = runCatching { file?.readText() }.getOrNull().orEmpty().takeLast(60_000)
        val logcat = runCatching {
            // Warnings/errors only, plus My Player's own lines: skips UI drawing noise.
            val process = Runtime.getRuntime().exec(arrayOf(
                "logcat", "-d", "-t", "300", "--pid=${android.os.Process.myPid()}",
                "MyPlayer:I", "ExoPlayerImplInternal:V", "WM-WorkerWrapper:V", "*:W"))
            process.inputStream.bufferedReader().use { it.readText() }
        }.getOrDefault("").takeLast(40_000)
            // Defensive: never leak OAuth tokens if a library printed one.
            .replace(Regex("ya29\\.[A-Za-z0-9._-]+"), "ya29.***")
        // Mask e-mail addresses (Google accounts) before the log leaves the phone.
        val email = Regex("([A-Za-z0-9._%+-]{2})[A-Za-z0-9._%+-]*@([A-Za-z0-9.-]+)")
        return "$header\n===== My Player 紀錄 =====\n$saved\n===== 系統 logcat（本 App）=====\n$logcat"
            .replace(email, "$1***@$2")
    }

    /** The certificate Google matches against the OAuth client's SHA-1. */
    fun signingSha1(context: Context): String = runCatching {
        val info = context.packageManager.getPackageInfo(context.packageName,
            android.content.pm.PackageManager.GET_SIGNING_CERTIFICATES)
        val cert = info.signingInfo!!.apkContentsSigners.first().toByteArray()
        java.security.MessageDigest.getInstance("SHA-1").digest(cert)
            .joinToString(":") { "%02X".format(it) }
    }.getOrDefault("?")

    fun clear() {
        runCatching { file?.writeText("") }
    }
}
