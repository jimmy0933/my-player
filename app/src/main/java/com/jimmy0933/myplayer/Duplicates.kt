package com.jimmy0933.myplayer

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.FileInputStream
import java.io.IOException
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/**
 * Videos that belong together. Files inside one of the [sets] have exactly the same
 * content; different sets only look like the same video.
 */
data class DuplicateGroup(val sets: List<List<LocalMedia>>) {
    val items: List<LocalMedia> get() = sets.flatten()
    val exact: Boolean get() = sets.size == 1
    /** Can go without losing any version of the video. */
    val spare: List<LocalMedia> get() = sets.flatMap { it.drop(1) }
}

/** Finds files with exactly the same content, then videos that look the same. */
object Duplicates {
    /**
     * Adds likely duplicates to the [exact] groups: about the same length, and the
     * same pictures or the same name.
     */
    suspend fun withLookalikes(context: Context, items: List<LocalMedia>, exact: List<List<LocalMedia>>,
                               onProgress: (Float) -> Unit): List<DuplicateGroup> =
        withContext(Dispatchers.Default) {
            val grouped = exact.flatten().map { it.key }.toSet()
            val sets = exact + items.filter { it.isVideo && it.key !in grouped }.map { listOf(it) }
            val first = sets.map { it.first() }
            val pictures = HashMap<Int, List<Long?>>()
            suspend fun picturesOf(i: Int) = pictures.getOrPut(i) {
                withContext(Dispatchers.IO) { VideoLikeness.pictures(context, first[i]) }
            }
            val clusters = VideoLikeness.cluster(first.map { it.durationMs }, onProgress) { i, j ->
                coroutineContext.ensureActive()
                VideoLikeness.baseName(first[i].name) == VideoLikeness.baseName(first[j].name) ||
                    VideoLikeness.samePictures(picturesOf(i), picturesOf(j))
            }
            val used = clusters.flatten().toSet()
            exact.indices.filter { it !in used }.map { DuplicateGroup(listOf(sets[it])) } +
                clusters.map { cluster ->
                    // Largest file first: usually the best quality.
                    DuplicateGroup(cluster.map { sets[it] }.sortedByDescending { it.first().size })
                }
        }

    /** Items sharing the same [key], only where there are two or more. null = leave out. */
    suspend fun <T> alike(items: List<T>, key: suspend (T) -> Any?): List<List<T>> {
        val groups = LinkedHashMap<Any, MutableList<T>>()
        for (item in items) key(item)?.let { groups.getOrPut(it) { mutableListOf() } += item }
        return groups.values.filter { it.size > 1 }
    }

    /** Google already knows every file's checksum: nothing is downloaded. */
    suspend fun inCloud(items: List<LocalMedia>): List<List<LocalMedia>> =
        sorted(alike(items.filter { it.isVideo && it.size > 0 }) { item -> item.md5?.let { it to item.size } })

    /**
     * Only videos with exactly the same size are read: first three short samples,
     * then, if those match too, the whole file.
     */
    suspend fun onPhone(context: Context, items: List<LocalMedia>,
                        onProgress: (Float) -> Unit): List<List<LocalMedia>> = withContext(Dispatchers.IO) {
        val sameSize = alike(items.filter { it.isVideo && it.size > 0 }) { it.size }
        val candidates = sameSize.flatMap { group -> alike(group) { digest(context, it, full = false) {} } }
        val total = candidates.sumOf { group -> group.sumOf { it.size } }.coerceAtLeast(1)
        var read = 0L
        sorted(candidates.flatMap { group ->
            alike(group) { item ->
                digest(context, item, full = true) { read += it; onProgress((read.toFloat() / total).coerceAtMost(1f)) }
            }
        })
    }

    private fun sorted(groups: List<List<LocalMedia>>) =
        groups.map { group -> group.sortedWith(compareBy({ it.dateAdded }, { it.relativePath.length }, { it.name })) }
            .sortedByDescending { it.first().size * (it.size - 1) }

    /** null if the file cannot be read: it is then never reported as a duplicate. */
    private suspend fun digest(context: Context, media: LocalMedia, full: Boolean,
                               onRead: (Long) -> Unit): String? = try {
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(1024 * 1024)
        (context.contentResolver.openFileDescriptor(media.uri, "r")
            ?: throw IOException("無法開啟檔案")).use { descriptor ->
            // Same file, unchanged since it was last read: a changed one has another time.
            val changed = android.system.Os.fstat(descriptor.fileDescriptor).st_mtime
            if (full) VideoPrints.get("md5", media, changed)?.let { onRead(media.size); return it }
            FileInputStream(descriptor.fileDescriptor).use { input ->
                if (full) {
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        onRead(n.toLong())
                    }
                    return digest.digest().joinToString("") { "%02x".format(it) }
                        .also { VideoPrints.put("md5", media, changed, it) }
                } else for (position in listOf(0L, media.size / 2, (media.size - buffer.size).coerceAtLeast(0))) {
                    coroutineContext.ensureActive()
                    input.channel.position(position)
                    var filled = 0
                    while (filled < 64 * 1024) {
                        val n = input.read(buffer, filled, 64 * 1024 - filled)
                        if (n < 0) break
                        filled += n
                    }
                    digest.update(buffer, 0, filled)
                }
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (e: IOException) {
        AppLog.w("Duplicates", "略過 ${AppLog.file(media.name)}：${e.message}"); null
    } catch (e: SecurityException) {
        AppLog.w("Duplicates", "略過 ${AppLog.file(media.name)}：${e.message}"); null
    }
}

/** One duplicate check; [DuplicateWorker] fills it, so it goes on without the dialog. */
class DuplicateCheck(val cloud: Boolean) {
    /** null while still checking. */
    var found by mutableStateOf<List<DuplicateGroup>?>(null)
    var progress by mutableFloatStateOf(-1f)
    var step by mutableStateOf("正在尋找重複影片…")
    var error by mutableStateOf<String?>(null)
    /** Here, not in the window: it is gone while one of its videos plays. */
    val scroll = androidx.compose.foundation.lazy.LazyListState()
    /** What the cloud check read, for the cloud tab. */
    @Volatile var listing: CloudDrive.Listing? = null
    val running: Boolean get() = found == null && error == null
    /** False if the shown percentage stays the same: many reports a second are normal. */
    fun report(value: Float): Boolean {
        if ((value * 100).toInt() == (progress * 100).toInt() && progress >= 0f) return false
        progress = value
        return true
    }
    /** Keys chosen for deletion. */
    var marked by mutableStateOf(emptySet<String>())

    /** Groups as they are now: files deleted since the check are gone from them. */
    fun groups(existing: Set<String>): List<DuplicateGroup> = found.orEmpty()
        .map { group -> DuplicateGroup(group.sets.map { set -> set.filter { it.key in existing } }
            .filter { it.isNotEmpty() }) }
        .filter { it.items.size > 1 }
}

@Composable
internal fun DuplicatesDialog(
    check: DuplicateCheck,
    existing: Set<String>,
    onPlay: (LocalMedia) -> Unit,
    onDelete: (List<LocalMedia>) -> Unit,
    onCancel: () -> Unit,
    /** While checking this only hides the window. */
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val loader = remember {
        ImageLoader.Builder(context).components { add(VideoFrameDecoder.Factory()) }.build()
    }
    DisposableEffect(loader) { onDispose { loader.shutdown() } }
    val groups = remember(check.found, existing) { check.groups(existing) }
    // Whatever was tapped, one file of every group always stays.
    val chosen = groups.flatMap { group ->
        val marked = group.items.filter { it.key in check.marked }
        if (marked.size == group.items.size) marked.drop(1) else marked
    }
    var confirming by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = UiColors.Background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                SettingsTopBar(if (check.cloud) "雲端重複影片" else "本機重複影片", onDismiss) {
                    if (chosen.isNotEmpty() || groups.any { it.spare.isNotEmpty() }) TextButton(onClick = {
                        check.marked = if (chosen.isEmpty())
                            groups.flatMap { it.spare }.map { it.key }.toSet() else emptySet()
                    }) { Text(if (chosen.isEmpty()) "選取完全相同的" else "清除選取", color = UiColors.Mint) }
                }
                when {
                    check.error != null -> Message(Icons.Default.ErrorOutline, "檢查失敗", check.error!!)
                    check.found == null -> Column(Modifier.weight(1f).fillMaxWidth().padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center) {
                        if (check.progress >= 0f) LinearProgressIndicator(progress = { check.progress },
                            color = UiColors.Mint, modifier = Modifier.fillMaxWidth())
                        else CircularProgressIndicator(color = UiColors.Mint)
                        Spacer(Modifier.height(14.dp))
                        Text(check.step + if (check.progress >= 0f) " ${(check.progress * 100).toInt()}%" else "",
                            color = Color.White)
                        Spacer(Modifier.height(10.dp))
                        Text("可以先離開這裡或切到其他 App，檢查會在背景繼續，完成後通知你。",
                            color = UiColors.Subtle, fontSize = 13.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        Spacer(Modifier.height(20.dp))
                        Button(onClick = onDismiss, modifier = Modifier.fillMaxWidth()) { Text("在背景繼續") }
                        TextButton(onClick = onCancel) { Text("取消檢查", color = SettingsColors.Danger) }
                    }
                    groups.isEmpty() -> Message(Icons.Default.CheckCircle, "沒有重複的影片",
                        "已比對檔案內容，以及長度相同的影片的畫面和檔名。")
                    else -> {
                        val exactCount = groups.count { it.exact }
                        Text("完全相同 $exactCount 組，疑似重複 ${groups.size - exactCount} 組。" +
                            "疑似的請先點縮圖播放確認。每組至少會保留一個。",
                            color = UiColors.Subtle, fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
                        LazyColumn(Modifier.weight(1f), state = check.scroll, contentPadding = PaddingValues(bottom = 12.dp)) {
                            items(groups, key = { it.items.first().key }) { group ->
                                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp)
                                    .clip(RoundedCornerShape(16.dp)).background(SettingsColors.Card)
                                    .padding(vertical = 8.dp)) {
                                    Text(if (group.exact) "完全相同 · ${group.items.size} 個"
                                        else "疑似重複 · ${group.items.size} 個" +
                                            if (group.spare.isEmpty()) "（檔案內容不同）" else "（其中 ${group.spare.size} 個有完全相同的檔案）",
                                        color = if (group.exact) UiColors.Lavender else SettingsColors.Warning, fontSize = 13.sp,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                                    group.items.forEach { item ->
                                        val marked = item in chosen
                                        val last = !marked && group.items.count { it !in chosen } == 1
                                        DuplicateRow(item, marked, last, loader, onPlay = { onPlay(item) }) {
                                            check.marked = chosen.map { it.key }.toSet().let {
                                                if (marked) it - item.key else it + item.key }
                                        }
                                    }
                                }
                            }
                        }
                        Button(onClick = { if (check.cloud) onDelete(chosen) else confirming = true },
                            enabled = chosen.isNotEmpty(),
                            colors = ButtonDefaults.buttonColors(containerColor = SettingsColors.Danger,
                                contentColor = UiColors.Background),
                            modifier = Modifier.fillMaxWidth().padding(14.dp).height(48.dp)) {
                            Text(if (chosen.isEmpty()) "尚未選取"
                                else "刪除 ${chosen.size} 個（${readableSize(chosen.sumOf { it.size })}）",
                                fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
    // Cloud files get the usual "move to Drive's trash" question instead.
    if (confirming) AlertDialog(
        onDismissRequest = { confirming = false },
        title = { Text("從手機刪除 ${chosen.size} 個重複影片？") },
        text = { Text("這些檔案會從手機永久刪除，無法還原。每組會保留你沒有勾選的影片。") },
        confirmButton = { TextButton(onClick = { confirming = false; onDelete(chosen) }) {
            Text("刪除", color = SettingsColors.Danger) } },
        dismissButton = { TextButton(onClick = { confirming = false }) { Text("取消") } }
    )
}

@Composable
private fun DuplicateRow(item: LocalMedia, marked: Boolean, last: Boolean, loader: ImageLoader,
                         onPlay: () -> Unit, onToggle: () -> Unit) {
    val context = LocalContext.current
    Row(Modifier.fillMaxWidth().clickable(enabled = !last, onClick = onToggle)
        .padding(start = 14.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically) {
        val cloud = CloudDrive.isCloud(item)
        val thumb by produceState(if (cloud) CloudThumbs.cached(context, item)
            else VideoFrames.cached(context, item), item.key) {
            if (value == null) value = if (cloud) CloudThumbs.load(context, item)
                else VideoFrames.load(context, item)
        }
        Box(Modifier.size(width = 84.dp, height = 60.dp).clip(RoundedCornerShape(8.dp))
            .background(UiColors.PanelLight).clickable(onClick = onPlay),
            contentAlignment = Alignment.Center) {
            AsyncImage(model = ImageRequest.Builder(context).data(thumb).build(),
                imageLoader = loader, contentDescription = "播放 ${item.name}",
                contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            Icon(Icons.Default.PlayArrow, null, tint = Color.White.copy(alpha = .85f))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(item.name, color = Color.White, fontSize = 14.sp, maxLines = 1,
                overflow = TextOverflow.Ellipsis)
            Text(item.relativePath.trimEnd('/').ifBlank { "最上層" }, color = UiColors.Subtle,
                fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Text("${readableSize(item.size)} · ${PlayerMath.durationLabel(item.durationMs)}",
                color = Color.White, fontSize = 12.sp)
            Text(listOfNotNull(
                java.text.DateFormat.getDateInstance().format(java.util.Date(item.dateAdded * 1000)),
                item.cloudAccount, "保留".takeIf { last }).joinToString(" · "),
                color = if (last) UiColors.Mint else UiColors.Subtle, fontSize = 12.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Checkbox(checked = marked, onCheckedChange = { onToggle() }, enabled = !last,
            colors = CheckboxDefaults.colors(checkedColor = SettingsColors.Danger))
    }
}

@Composable
private fun ColumnScope.Message(icon: androidx.compose.ui.graphics.vector.ImageVector,
                                title: String, text: String) {
    Column(Modifier.weight(1f).fillMaxWidth().padding(32.dp),
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Icon(icon, null, tint = UiColors.Mint, modifier = Modifier.size(48.dp))
        Spacer(Modifier.height(12.dp))
        Text(title, color = Color.White, fontSize = 17.sp)
        Spacer(Modifier.height(4.dp))
        Text(text, color = UiColors.Subtle, fontSize = 13.sp)
    }
}
