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

/** Finds files with exactly the same content; names and folders do not matter. */
object Duplicates {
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
                               onRead: (Int) -> Unit): String? = try {
        val digest = MessageDigest.getInstance("MD5")
        val buffer = ByteArray(1024 * 1024)
        (context.contentResolver.openFileDescriptor(media.uri, "r")
            ?: throw IOException("無法開啟檔案")).use { descriptor ->
            FileInputStream(descriptor.fileDescriptor).use { input ->
                if (full) {
                    var count = 0L
                    while (true) {
                        coroutineContext.ensureActive()
                        val n = input.read(buffer)
                        if (n < 0) break
                        digest.update(buffer, 0, n)
                        count += n
                        onRead(n)
                    }
                    if (count != media.size) throw IOException("大小與媒體庫記錄不同")
                } else for (position in listOf(0L, media.size / 2, (media.size - buffer.size).coerceAtLeast(0))) {
                    coroutineContext.ensureActive()
                    input.channel.position(position)
                    val n = input.read(buffer, 0, 64 * 1024)
                    if (n > 0) digest.update(buffer, 0, n)
                }
            }
        }
        digest.digest().joinToString("") { "%02x".format(it) }
    } catch (e: IOException) {
        AppLog.w("Duplicates", "略過 ${media.name}：${e.message}"); null
    } catch (e: SecurityException) {
        AppLog.w("Duplicates", "略過 ${media.name}：${e.message}"); null
    }
}

/** One duplicate check; kept outside the dialog so playing a video does not lose it. */
class DuplicateCheck(val cloud: Boolean) {
    /** null while still checking. */
    var found by mutableStateOf<List<List<LocalMedia>>?>(null)
    var progress by mutableFloatStateOf(-1f)
    var error by mutableStateOf<String?>(null)
    /** Keys chosen for deletion. */
    var marked by mutableStateOf(emptySet<String>())

    /** Groups as they are now: files deleted since the check are gone from them. */
    fun groups(existing: Set<String>): List<List<LocalMedia>> = found.orEmpty()
        .map { group -> group.filter { it.key in existing } }.filter { it.size > 1 }
}

@Composable
internal fun DuplicatesDialog(
    check: DuplicateCheck,
    existing: Set<String>,
    onPlay: (LocalMedia) -> Unit,
    onDelete: (List<LocalMedia>) -> Unit,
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
        val marked = group.filter { it.key in check.marked }
        if (marked.size == group.size) marked.drop(1) else marked
    }
    var confirming by remember { mutableStateOf(false) }

    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = UiColors.Background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                SettingsTopBar(if (check.cloud) "雲端重複影片" else "本機重複影片", onDismiss) {
                    if (groups.isNotEmpty()) TextButton(onClick = {
                        check.marked = if (chosen.isEmpty())
                            groups.flatMap { it.drop(1) }.map { it.key }.toSet() else emptySet()
                    }) { Text(if (chosen.isEmpty()) "每組只留一個" else "清除選取", color = UiColors.Mint) }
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
                        Text(if (check.progress >= 0f) "比對影片內容 ${(check.progress * 100).toInt()}%"
                            else "正在尋找重複影片…", color = Color.White)
                    }
                    groups.isEmpty() -> Message(Icons.Default.CheckCircle, "沒有重複的影片",
                        "只會列出內容完全相同的影片。")
                    else -> {
                        Text("${groups.size} 組重複，可釋放 " +
                            readableSize(groups.sumOf { it.first().size * (it.size - 1) }) +
                            "。勾選要刪除的影片，每組至少會保留一個。",
                            color = UiColors.Subtle, fontSize = 13.sp,
                            modifier = Modifier.padding(horizontal = 18.dp, vertical = 6.dp))
                        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(bottom = 12.dp)) {
                            items(groups, key = { it.first().key }) { group ->
                                Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 5.dp)
                                    .clip(RoundedCornerShape(16.dp)).background(SettingsColors.Card)
                                    .padding(vertical = 8.dp)) {
                                    Text("${group.size} 個相同 · 每個 ${readableSize(group.first().size)}",
                                        color = UiColors.Lavender, fontSize = 13.sp,
                                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp))
                                    group.forEach { item ->
                                        val marked = item in chosen
                                        val last = !marked && group.count { it !in chosen } == 1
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
        text = { Text("這些檔案會從手機永久刪除，無法還原。每組會保留一個內容相同的影片。") },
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
        val thumb = if (cloud) produceState(CloudThumbs.cached(context, item), item.key) {
            if (value == null) value = CloudThumbs.load(context, item)
        }.value else null
        Box(Modifier.size(width = 84.dp, height = 60.dp).clip(RoundedCornerShape(8.dp))
            .background(UiColors.PanelLight).clickable(onClick = onPlay),
            contentAlignment = Alignment.Center) {
            AsyncImage(model = ImageRequest.Builder(context).data(if (cloud) thumb else item.uri).build(),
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
