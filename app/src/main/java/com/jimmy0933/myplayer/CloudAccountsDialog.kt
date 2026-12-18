package com.jimmy0933.myplayer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * The app-managed pool of Google accounts. Backups fill them top to bottom,
 * keeping 1 GB free in each; the cloud tab shows all of them merged.
 * [quotas]: email -> (text, used fraction; -1 unknown, -2 needs reconnect).
 */
@Composable
fun CloudAccountsDialog(
    accounts: List<String>,
    quotas: Map<String, Pair<String, Float>>,
    onAdd: () -> Unit,
    onMove: (String, Int) -> Unit,
    onRemove: (String) -> Unit,
    onReconnect: (String) -> Unit,
    onGuide: () -> Unit,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit = {}
) {
    var removing by remember { mutableStateOf<String?>(null) }
    // The account new backups go to: the first one that is connected and not full.
    val active = accounts.firstOrNull { email ->
        val q = quotas[email]
        q != null && q.second >= 0f && "已滿" !in q.first
    }
    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = UiColors.Background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "關閉", tint = Color.White) }
                    Text("雲端帳號", color = Color.White, fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                    IconButton(onClick = onRefresh) { Icon(Icons.Default.Refresh, "重新讀取狀態", tint = Color.White) }
                    TextButton(onClick = onGuide) { Text("設定教學", color = UiColors.Subtle) }
                }
                Text(
                    "備份會依下方順序放進帳號：第一個帳號快滿時（每個帳號保留 1 GB 給 Gmail 與相簿），" +
                        "自動改用下一個。雲端分頁會合併顯示所有帳號的備份。",
                    color = UiColors.Subtle, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 4.dp)
                )
                LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 12.dp)) {
                    itemsIndexed(accounts, key = { _, email -> email }) { index, email ->
                        val (text, fraction) = quotas[email] ?: ("讀取中…" to -1f)
                        Column(Modifier.fillMaxWidth().padding(vertical = 5.dp)
                            .background(UiColors.Panel, RoundedCornerShape(12.dp))
                            .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text("${index + 1}", color = UiColors.Mint, fontWeight = FontWeight.Bold,
                                    modifier = Modifier.width(22.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(email, color = Color.White, maxLines = 1,
                                        overflow = TextOverflow.Ellipsis)
                                    val state = when {
                                        fraction == -2f -> "狀態：需要重新連結" to Color(0xFFFFD18A)
                                        "已滿" in text -> "狀態：已滿，備份改用下一個帳號" to Color(0xFFFFA4A9)
                                        email == active -> "狀態：目前備份使用中" to UiColors.Mint
                                        fraction >= 0f -> "狀態：已連結，待用" to UiColors.Subtle
                                        else -> "狀態：讀取中或無法連線" to UiColors.Subtle
                                    }
                                    Text(state.first, color = state.second,
                                        style = MaterialTheme.typography.labelSmall)
                                }
                                IconButton(onClick = { onMove(email, -1) }, enabled = index > 0) {
                                    Icon(Icons.Default.KeyboardArrowUp, "往前")
                                }
                                IconButton(onClick = { onMove(email, 1) }, enabled = index < accounts.lastIndex) {
                                    Icon(Icons.Default.KeyboardArrowDown, "往後")
                                }
                                IconButton(onClick = { removing = email }) {
                                    Icon(Icons.Default.DeleteOutline, "移除帳號", tint = Color(0xFFFFA4A9))
                                }
                            }
                            Text(text, color = if (fraction == -2f) Color(0xFFFFD18A) else UiColors.Subtle,
                                style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(start = 22.dp, top = 2.dp))
                            if (fraction >= 0f) {
                                LinearProgressIndicator(progress = { fraction },
                                    color = if (fraction > .93f) Color(0xFFFFA4A9) else UiColors.Mint,
                                    modifier = Modifier.fillMaxWidth().padding(start = 22.dp, end = 12.dp, top = 6.dp))
                            }
                            if (fraction == -2f) {
                                TextButton(onClick = { onReconnect(email) },
                                    modifier = Modifier.padding(start = 12.dp)) { Text("重新連結") }
                            }
                        }
                    }
                    if (accounts.isEmpty()) {
                        item {
                            Text("還沒有帳號。按下方「新增 Google 帳號」開始。",
                                color = UiColors.Subtle, modifier = Modifier.padding(16.dp))
                        }
                    }
                }
                Column(Modifier.fillMaxWidth().background(UiColors.Panel).padding(14.dp)) {
                    Text("Google Cloud 專案若已發布成正式版，任何帳號都能直接新增；若仍在「測試中」，需先把帳號加入「測試使用者」（見設定教學）。",
                        color = UiColors.Subtle, style = MaterialTheme.typography.labelSmall)
                    Spacer(Modifier.height(6.dp))
                    Button(onClick = onAdd, modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.PersonAdd, null)
                        Spacer(Modifier.width(8.dp))
                        Text("新增 Google 帳號")
                    }
                }
            }
        }
    }
    removing?.let { email ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("移除這個帳號？") },
            text = { Text("$email\n\n只會從 My Player 移除，雲端硬碟上的備份檔案不會被刪除；之後重新新增即可再看到。") },
            confirmButton = { TextButton(onClick = { onRemove(email); removing = null }) { Text("移除") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("取消") } }
        )
    }
}
