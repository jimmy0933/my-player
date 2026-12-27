package com.jimmy0933.myplayer

import android.content.ClipData
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.CrossProfileApps
import android.net.Uri
import android.os.UserManager
import android.provider.MediaStore
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext

/**
 * Moving files between the phone and the separate space ("壺中界") that the Island app
 * creates: a work profile. My Player is installed on both sides; one hands its files to
 * the other through Android's own forwarding, which Island allows in both directions.
 * The receiving copy stores them and reports which ones are complete.
 */
object OtherSpace {
    const val NAME = "壺中界"
    /** Only My Player takes this type, so it does not show up when other apps share. */
    const val TYPE = "application/vnd.com.jimmy0933.myplayer.transfer"
    /** More files than this do not reliably fit in one hand-over between apps. */
    const val MAX_ITEMS = 300
    const val KEYS = "keys"
    const val NAMES = "names"
    const val MIMES = "mimes"
    const val FOLDERS = "folders"
    const val SIZES = "sizes"
    const val DATES = "dates"
    /** In the answer: keys of the files that arrived complete, and what went wrong. */
    const val RECEIVED = "received"
    const val ERROR = "error"

    fun inside(context: Context): Boolean = runCatching {
        context.getSystemService(UserManager::class.java).isManagedProfile
    }.getOrDefault(false)

    fun action(inside: Boolean) = if (inside) "移出$NAME" else "移至$NAME"

    private fun hasOtherCopy(context: Context): Boolean = runCatching {
        context.getSystemService(CrossProfileApps::class.java).targetUserProfiles.isNotEmpty()
    }.getOrDefault(false)

    /** Android's own entry that passes an intent on to the other side of the phone. */
    fun isForwarder(packageName: String, activity: String) = packageName == "android" &&
        activity.substringAfterLast('.').startsWith("ForwardIntentTo")

    /** What stands in the way, in words for the user; null when files can be handed over. */
    fun problem(context: Context): String? = when {
        forwarder(context) != null -> null
        hasOtherCopy(context) -> "另一邊的 My Player 沒有回應。請確認${NAME}已啟用、沒有暫停，" +
            "而且兩邊都是 v1.1.84 以上的版本"
        inside(context) -> "外面的 My Player 找不到或版本太舊，請先安裝 v1.1.84 以上的版本"
        else -> "還沒有找到${NAME}裡的 My Player。\n1. 安裝「煉妖壺（Island）」並建立$NAME\n" +
            "2. 在煉妖壺裡選 My Player →「分身」\n3. 打開${NAME}裡的 My Player 一次，再回來移動檔案"
    }

    private fun forwarder(context: Context): Intent? =
        listOf(Intent.ACTION_VIEW, Intent.ACTION_SEND).firstNotNullOfOrNull { action ->
            val intent = Intent(action).setType(TYPE).addCategory(Intent.CATEGORY_DEFAULT)
            context.packageManager.queryIntentActivities(intent, 0)
                .firstOrNull { isForwarder(it.activityInfo.packageName, it.activityInfo.name) }
                ?.let { intent.setComponent(ComponentName(it.activityInfo.packageName, it.activityInfo.name)) }
        }

    fun handOver(context: Context, items: List<LocalMedia>): Intent? = forwarder(context)?.apply {
        clipData = ClipData.newRawUri(null, items[0].uri).apply {
            items.drop(1).forEach { addItem(ClipData.Item(it.uri)) }
        }
        putExtra(KEYS, items.map { it.key }.toTypedArray())
        putExtra(NAMES, items.map { it.name }.toTypedArray())
        putExtra(MIMES, items.map { it.mime }.toTypedArray())
        putExtra(FOLDERS, items.map { it.relativePath }.toTypedArray())
        putExtra(SIZES, items.map { it.size }.toLongArray())
        putExtra(DATES, items.map { it.dateAdded }.toLongArray())
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** One file offered by the other side. */
    data class Offer(val uri: Uri, val key: String, val name: String, val mime: String,
        val folder: String, val size: Long, val date: Long) {
        val isVideo get() = mime.startsWith("video/")
    }

    /**
     * Only media of the *other* side is accepted ("0@media"). Anything else would let any
     * app make My Player open files on its behalf.
     */
    fun fromOtherSide(scheme: String?, authority: String?) =
        scheme == "content" && authority != null && Regex("\\d+@media").matches(authority)

    /** Empty if [intent] is not a complete, sensible hand-over. */
    fun offers(intent: Intent?): List<Offer> = runCatching {
        val clip = intent?.clipData ?: return emptyList()
        val keys = intent.getStringArrayExtra(KEYS)!!
        val names = intent.getStringArrayExtra(NAMES)!!
        val mimes = intent.getStringArrayExtra(MIMES)!!
        val folders = intent.getStringArrayExtra(FOLDERS)!!
        val sizes = intent.getLongArrayExtra(SIZES)!!
        val dates = intent.getLongArrayExtra(DATES)!!
        require(keys.size == clip.itemCount)
        List(clip.itemCount) { i ->
            val uri = clip.getItemAt(i).uri
            require(fromOtherSide(uri.scheme, uri.authority))
            require(mimes[i].startsWith("video/") || mimes[i].startsWith("image/"))
            Offer(uri, keys[i], names[i], mimes[i], folders[i], sizes[i], dates[i])
        }
    }.getOrDefault(emptyList())

    /** Stores one file in the same folder as on the other side; throws unless complete. */
    suspend fun receive(context: Context, offer: Offer, progress: (Long) -> Unit) {
        val resolver = context.contentResolver
        val collection = if (offer.isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
            else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val target = resolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, offer.name)
            put(MediaStore.MediaColumns.MIME_TYPE, offer.mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, MediaOperations.cleanFolder(offer.folder, offer.isVideo))
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }) ?: error("無法建立檔案")
        var complete = false
        try {
            var copied = 0L
            val source = resolver.openFileDescriptor(offer.uri, "r") ?: error("來源檔無法開啟")
            source.use { from ->
                val expected = from.statSize
                val output = resolver.openFileDescriptor(target, "w") ?: error("目的檔無法開啟")
                output.use { to ->
                    val input = java.io.FileInputStream(from.fileDescriptor)
                    val out = java.io.FileOutputStream(to.fileDescriptor)
                    val buffer = ByteArray(1024 * 1024)
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        out.write(buffer, 0, n)
                        copied += n
                        progress(copied)
                    }
                    // The original may be deleted next: be sure this one is on the disk.
                    to.fileDescriptor.sync()
                }
                check(copied == expected && copied > 0) { "大小不符（$copied / $expected）" }
            }
            // Keeps its place when sorted by date.
            if (offer.date > 0) runCatching {
                resolver.query(target, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use {
                    if (it.moveToFirst()) java.io.File(it.getString(0)).setLastModified(offer.date * 1000)
                }
            }
            check(resolver.update(target, ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }, null, null) == 1) { "無法完成存檔" }
            complete = true
        } finally {
            if (!complete) runCatching { resolver.delete(target, null, null) }
        }
    }
}
