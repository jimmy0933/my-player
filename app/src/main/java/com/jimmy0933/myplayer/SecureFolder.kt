package com.jimmy0933.myplayer

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.ResolveInfo
import android.net.Uri
import android.os.Build
import android.os.Process

/**
 * Samsung's Secure Folder is a separate space on the phone that no other app can reach
 * into. Files are handed to Samsung's own import, the way its Gallery offers it; getting
 * them out again is only possible with Samsung's Gallery inside the folder.
 */
object SecureFolder {
    private const val GALLERY = "com.sec.android.gallery3d"
    /** More files than this do not reliably fit in one hand-over between apps. */
    const val MAX_ITEMS = 500

    private val samsung = Build.MANUFACTURER.equals("samsung", ignoreCase = true)

    /** This copy of My Player is the one installed inside the Secure Folder. */
    val inside: Boolean = samsung && isSecureUser(Process.myUid() / 100_000)

    /** Samsung numbers Secure Folder from 150; 0 is the phone itself, 95 the second messenger. */
    fun isSecureUser(user: Int) = user in 150..199

    /** Name of the menu item; null on phones without a Secure Folder. */
    fun action(context: Context): String? = when {
        inside -> "移出安全資料夾"
        samsung || target(context, share(emptyList())) != null -> "移至安全資料夾"
        else -> null
    }

    /** Whether an app that accepts shared files is the Secure Folder itself. */
    fun isSecureFolder(packageName: String, activity: String, label: String): Boolean =
        listOf(packageName, activity).any { it.contains("securefolder", ignoreCase = true) } ||
            (packageName.startsWith("com.samsung.") &&
                label.trim().lowercase() in setOf("安全資料夾", "安全文件夹", "secure folder"))

    private fun share(items: List<LocalMedia>): Intent {
        val uris = ArrayList<Uri>(items.map { it.uri })
        val type = when {
            items.isEmpty() -> "video/mp4"
            items.size == 1 -> items[0].mime
            items.all { it.isVideo } -> "video/*"
            items.none { it.isVideo } -> "image/*"
            else -> "*/*"
        }
        val intent = if (uris.size == 1) Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            else Intent(if (uris.isEmpty()) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        intent.type = type
        if (uris.isNotEmpty()) intent.clipData = ClipData.newRawUri(null, uris[0]).apply {
            uris.drop(1).forEach { addItem(ClipData.Item(it)) }
        }
        return intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    private fun target(context: Context, intent: Intent): ResolveInfo? {
        val manager = context.packageManager
        return manager.queryIntentActivities(intent, 0).firstOrNull {
            it.activityInfo.exported && isSecureFolder(it.activityInfo.packageName, it.activityInfo.name,
                it.loadLabel(manager).toString())
        }
    }

    /**
     * Opens Samsung's import with [items]. False if it is not offered directly: then the
     * share sheet was opened, where it has to be chosen.
     */
    fun send(context: Context, items: List<LocalMedia>): Boolean {
        val intent = share(items)
        val target = target(context, intent)?.activityInfo
        AppLog.i("SecureFolder", "移至安全資料夾：${items.size} 個，" +
            (target?.let { "${it.packageName}/${it.name}" } ?: "沒有直接入口，改用分享選單"))
        if (target == null) {
            context.startActivity(Intent.createChooser(intent, "選擇「安全資料夾」"))
            return false
        }
        intent.setClassName(target.packageName, target.name)
        try {
            // Moving, instead of copying, needs leave to delete the original.
            context.startActivity(Intent(intent).addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION))
        } catch (e: SecurityException) {
            AppLog.w("SecureFolder", "只能讓安全資料夾讀取原檔", e)
            context.startActivity(intent)
        }
        return true
    }

    /** Opens Samsung's Gallery (at [item] if given), whose menu can move files out. */
    fun openGallery(context: Context, item: LocalMedia?) {
        val intent = item?.let {
            Intent(Intent.ACTION_VIEW).setDataAndType(it.uri, it.mime).setPackage(GALLERY)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } ?: context.packageManager.getLaunchIntentForPackage(GALLERY)
            ?: throw IllegalStateException("找不到三星相簿")
        context.startActivity(intent)
    }
}
