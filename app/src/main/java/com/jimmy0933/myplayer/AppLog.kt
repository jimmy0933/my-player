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
 * Never logs tokens, file contents, or names of files and folders: these appear
 * as a code ("檔案#1a2b3c(mp4)") that is the same each time for the same name.
 */
object AppLog {
    private const val TAG = "MyPlayer"
    private const val MAX_BYTES = 256 * 1024
    @Volatile private var file: File? = null
    private val time = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    fun init(context: Context) {
        if (file != null) return
        val dir = context.applicationContext.filesDir
        val saltFile = File(dir, "log_salt")
        val saved = runCatching { saltFile.readText() }.getOrNull().orEmpty()
        if (saved.isNotEmpty()) salt = saved else {
            // First start of a version that hides names: the old log still has them.
            runCatching { File(dir, "debug.log").delete() }
            runCatching { saltFile.writeText(salt) }
        }
        file = File(dir, "debug.log")
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            e("Crash", "未處理的例外（${thread.name}）", error)
            previous?.uncaughtException(thread, error)
        }
        i("App", "啟動 v${versionName(context)}")
    }

    /** Random per installation, so a code cannot be matched against a list of names. */
    @Volatile private var salt = java.util.UUID.randomUUID().toString()
    /** Names used in the log so far with their codes; error texts often repeat them. */
    private val hidden = LinkedHashMap<String, String>()

    private fun code(name: String): String =
        java.security.MessageDigest.getInstance("SHA-256").digest((salt + name).toByteArray())
            .take(3).joinToString("") { "%02x".format(it) }

    @Synchronized
    private fun hide(name: String, code: String) {
        if (name.length < 2) return
        hidden.remove(name)
        hidden[name] = code
        if (hidden.size > 500) hidden.remove(hidden.keys.first())
    }

    /** Code to log instead of a file name. */
    fun file(name: String): String {
        val type = name.substringAfterLast('.', "")
            .takeIf { it.length in 1..5 && it.all { c -> c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' } }
        return ("檔案#" + code(name) + if (type != null) "($type)" else "").also { hide(name, it) }
    }

    /** Code to log instead of a folder path. */
    fun folder(path: String): String {
        val clean = path.trim('/')
        if (clean.isEmpty()) return "根目錄"
        return ("資料夾#" + code(clean)).also {
            hide(clean, it)
            hide(clean.substringAfterLast('/'), it)
        }
    }

    private val storagePath = Regex("/(?:storage|sdcard|mnt|data)/.*?(?=: [a-z ]+ failed: E|$)", RegexOption.MULTILINE)
    private val mediaName = Regex("[^\\s/：:，；（）()「」]+\\.(?:mp4|m4v|mov|mkv|webm|avi|3gp|ts|wmv|flv|jpe?g|png|gif|webp|heic|heif|bmp|dng)(?![A-Za-z0-9])",
        RegexOption.IGNORE_CASE)

    /** Hides names inside other text, such as system error messages. */
    @Synchronized
    fun redact(text: String): String {
        var result = storagePath.replace(text, "〈路徑〉")
        for ((name, code) in hidden.entries.sortedByDescending { it.key.length }) result = result.replace(name, code)
        return mediaName.replace(result, "〈檔名〉")
    }

    fun i(area: String, message: String) = write("I", area, message, null)
    fun w(area: String, message: String, error: Throwable? = null) = write("W", area, message, error)
    fun e(area: String, message: String, error: Throwable? = null) = write("E", area, message, error)

    @Synchronized
    private fun write(level: String, area: String, message: String, error: Throwable?) {
        val line = buildString {
            append(time.format(Date())).append(' ').append(level).append('/').append(area)
                .append(": ").append(redact(message))
            if (error != null) {
                append("\n  ").append(error.javaClass.name).append(": ").append(redact(error.message.orEmpty()))
                error.stackTrace.take(8).forEach { append("\n    at ").append(it) }
                error.cause?.let { append("\n  caused by ").append(it.javaClass.name).append(": ").append(redact(it.message.orEmpty())) }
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
        return "$header\n===== My Player 紀錄 =====\n$saved\n===== 系統 logcat（本 App）=====\n${redact(logcat)}"
            .maskEmails()
    }

    /** Google accounts are shown shortened, on screen and in a copied log. */
    private val email = Regex("([A-Za-z0-9._%+-]{2})[A-Za-z0-9._%+-]*@([A-Za-z0-9.-]+)")
    private fun String.maskEmails() = replace(email, "$1***@$2")

    /** Blocking: the saved log, for reading in the app. */
    fun text(): String = runCatching { file?.readText() }.getOrNull().orEmpty().maskEmails()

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
