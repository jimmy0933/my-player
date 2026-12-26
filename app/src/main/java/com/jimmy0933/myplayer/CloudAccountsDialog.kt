package com.jimmy0933.myplayer

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex

private const val FULL_BELOW_BYTES = 100L * 1024 * 1024

/**
 * Drag-and-drop state of the account list. The dragged card follows the finger
 * and changes places with a neighbour once it covers that card's middle.
 */
private class AccountDrag(val list: androidx.compose.foundation.lazy.LazyListState) {
    var order by mutableStateOf(emptyList<String>())
    var dragged by mutableStateOf<String?>(null)
        private set
    /** Where the dragged card's top should be in the list's viewport. */
    private var top by mutableFloatStateOf(0f)
    private var byHandle = false

    private fun info(email: String) = list.layoutInfo.visibleItemsInfo.firstOrNull { it.key == email }

    /** Distance between the card's place in the list and the finger. */
    fun shift(email: String): Float =
        if (email != dragged) 0f else info(email)?.let { top - it.offset } ?: 0f

    /** False if a drag is already going on (handle and long press overlap). */
    fun start(email: String, handle: Boolean): Boolean {
        if (dragged != null) return false
        top = (info(email) ?: return false).offset.toFloat()
        byHandle = handle
        dragged = email
        return true
    }

    fun drag(delta: Float, handle: Boolean) {
        if (dragged == null || handle != byHandle) return
        top += delta
        swap()
    }

    /** True if this ended the current drag. */
    fun end(handle: Boolean): Boolean {
        if (dragged == null || handle != byHandle) return false
        dragged = null
        return true
    }

    private fun swap() {
        val email = dragged ?: return
        val own = info(email) ?: return
        val from = order.indexOf(email)
        val bottom = top + own.size
        val target = list.layoutInfo.visibleItemsInfo.filter { it.key != email }.firstOrNull {
            val at = order.indexOf(it.key)
            val middle = it.offset + it.size / 2f
            at >= 0 && if (at > from) it.offset > own.offset && bottom > middle
                else it.offset < own.offset && top < middle
        } ?: return
        // The list otherwise scrolls along with its first visible card.
        if (list.firstVisibleItemIndex == own.index || list.firstVisibleItemIndex == target.index)
            list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
        order = order.toMutableList().apply { add(order.indexOf(target.key), removeAt(from)) }
    }

    /** Scrolls while the dragged card is held against the top or bottom edge. */
    suspend fun autoScroll() {
        while (dragged != null) {
            withFrameNanos { }
            val size = dragged?.let(::info)?.size ?: continue
            val view = list.layoutInfo
            val step = when {
                top < view.viewportStartOffset -> -12f
                top + size > view.viewportEndOffset -> 12f
                else -> 0f
            }
            if (step != 0f && list.scrollBy(step) != 0f) swap()
        }
    }
}

/** What the accounts screen knows about one account's Drive space. */
data class AccountStatus(
    val loading: Boolean = true,
    val usage: Long = 0L,
    val limit: Long? = null,
    val usable: Long = 0L,
    val needsAuth: Boolean = false,
    val error: String? = null
) {
    val ready: Boolean get() = !loading && !needsAuth && error == null
    /** Under 100 MB of usable space is treated as full: too little for a typical video. */
    val full: Boolean get() = ready && limit != null && usable < FULL_BELOW_BYTES
    val fraction: Float get() =
        if (limit == null || limit <= 0L) 0f else (usage.toFloat() / limit).coerceIn(0f, 1f)
}

private val avatarColors = listOf(
    Color(0xFF86E6CB), Color(0xFF91A9FF), Color(0xFFFFC27A), Color(0xFFF59AC0), Color(0xFF8ED7FF)
)

/**
 * The app-managed pool of Google accounts. Backups fill them top to bottom,
 * keeping 1 GB free in each; the cloud tab shows all of them merged.
 */
@Composable
fun CloudAccountsDialog(
    accounts: List<String>,
    /** The account that holds only the app's settings, and how saving there goes. */
    mainAccount: String?,
    mainStatus: String,
    mainProblem: Boolean,
    onChooseMain: () -> Unit,
    onFixMain: () -> Unit,
    onClearMain: () -> Unit,
    statuses: Map<String, AccountStatus>,
    onAdd: () -> Unit,
    onMove: (String, Int) -> Unit,
    /** The accounts in the order the user dragged them into. */
    onReorder: (List<String>) -> Unit,
    onRemove: (String) -> Unit,
    /** Backups known to be in an account; 0 if the list was not read yet. */
    backupCount: (String) -> Int,
    onReconnect: (String) -> Unit,
    onDismiss: () -> Unit,
    onRefresh: () -> Unit = {}
) {
    var removing by remember { mutableStateOf<String?>(null) }
    var showHow by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val drag = remember { AccountDrag(listState).apply { order = accounts } }
    LaunchedEffect(accounts) { if (drag.dragged == null) drag.order = accounts }
    LaunchedEffect(drag.dragged) { drag.autoScroll() }
    val haptic = LocalHapticFeedback.current
    fun startDrag(email: String, handle: Boolean) {
        if (drag.start(email, handle)) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    fun endDrag(handle: Boolean) { if (drag.end(handle)) onReorder(drag.order) }
    // The account new backups go to: the first connected one that is not full.
    val active = drag.order.firstOrNull { it != mainAccount && statuses[it]?.let { s -> s.ready && !s.full } == true }
    val known = accounts.filter { it != mainAccount }.mapNotNull { statuses[it] }.filter { it.ready }
    val totalLimit = known.sumOf { it.limit ?: 0L }
    val totalUsage = known.sumOf { it.usage }
    val totalUsable = known.sumOf { if (it.limit == null) 0L else it.usable }

    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = UiColors.Background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                SettingsTopBar("雲端帳號", onDismiss) {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Default.Refresh, "重新讀取", tint = Color.White)
                    }
                }
                LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState,
                    contentPadding = PaddingValues(bottom = 16.dp)) {
                    // ---- Summary ----
                    item {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
                                .clip(RoundedCornerShape(22.dp))
                                .background(androidx.compose.ui.graphics.Brush.linearGradient(
                                    listOf(Color(0xFF1D3A4A), Color(0xFF1B2547))))
                                .padding(20.dp)
                        ) {
                            Text("還可以備份", color = UiColors.Subtle, fontSize = 13.sp)
                            Text(
                                if (accounts.isEmpty()) "—" else readableSize(totalUsable),
                                color = Color.White, fontSize = 34.sp, fontWeight = FontWeight.Bold
                            )
                            Spacer(Modifier.height(10.dp))
                            LinearProgressIndicator(
                                progress = { if (totalLimit > 0) (totalUsage.toFloat() / totalLimit).coerceIn(0f, 1f) else 0f },
                                color = UiColors.Mint, trackColor = Color.White.copy(alpha = .12f),
                                strokeCap = StrokeCap.Round,
                                modifier = Modifier.fillMaxWidth().height(8.dp)
                            )
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "${accounts.size} 個帳號" +
                                    if (totalLimit > 0) " · 已用 ${readableSize(totalUsage)} / ${readableSize(totalLimit)}" else "",
                                color = UiColors.Subtle, fontSize = 13.sp
                            )
                        }
                    }
                    // ---- How it works (collapsible) ----
                    item {
                        Column(
                            Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp)
                                .clip(RoundedCornerShape(16.dp)).background(SettingsColors.Card)
                                .clickable { showHow = !showHow }
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                                .animateContentSize()
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.Info, null, tint = UiColors.Lavender, modifier = Modifier.size(20.dp))
                                Spacer(Modifier.width(10.dp))
                                Text("備份怎麼分配到各帳號", color = Color.White, fontSize = 15.sp,
                                    modifier = Modifier.weight(1f))
                                Icon(if (showHow) Icons.Default.ExpandLess else Icons.Default.ExpandMore, null,
                                    tint = UiColors.Subtle)
                            }
                            if (showHow) {
                                Spacer(Modifier.height(8.dp))
                                listOf(
                                    "備份依清單順序放入帳號，從第 1 個開始。",
                                    "每個帳號保留 1 GB 給 Gmail 與相簿，快滿時自動改用下一個。",
                                    "雲端分頁會合併顯示所有帳號的備份。",
                                    "拖動「≡」或長按帳號調整順序；移除帳號不會刪除雲端上的檔案。"
                                ).forEach {
                                    Row(Modifier.padding(start = 30.dp, top = 4.dp)) {
                                        Text("•", color = UiColors.Mint)
                                        Spacer(Modifier.width(8.dp))
                                        Text(it, color = UiColors.Subtle, fontSize = 13.sp, lineHeight = 18.sp)
                                    }
                                }
                            }
                        }
                    }
                    // ---- Main account ----
                    item {
                        SectionLabel("主帳號（只存設定與觀看紀錄，不放備份）")
                        var menu by remember { mutableStateOf(false) }
                        SettingsCard {
                            SettingsRow(Icons.Default.Star, mainAccount ?: "選擇主帳號", mainStatus,
                                tint = if (mainProblem) SettingsColors.Warning else UiColors.Mint,
                                onClick = {
                                    when {
                                        mainAccount == null -> onChooseMain()
                                        mainProblem -> onFixMain()
                                        else -> menu = true
                                    }
                                },
                                trailing = if (mainAccount == null) null else ({
                                    Box {
                                        IconButton(onClick = { menu = true }) {
                                            Icon(Icons.Default.MoreVert, "主帳號選項", tint = UiColors.Subtle)
                                        }
                                        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                                            DropdownMenuItem(text = { Text("更換主帳號") },
                                                leadingIcon = { Icon(Icons.Default.SwapHoriz, null) },
                                                onClick = { menu = false; onChooseMain() })
                                            DropdownMenuItem(text = { Text("取消主帳號") },
                                                leadingIcon = { Icon(Icons.Default.Close, null) },
                                                onClick = { menu = false; onClearMain() })
                                        }
                                    }
                                }))
                        }
                    }
                    item { SectionLabel("備份帳號（依備份順序，可拖動調整）") }
                    itemsIndexed(drag.order, key = { _, email -> email }) { index, email ->
                        val held = drag.dragged == email
                        AccountCard(
                            modifier = (if (held) Modifier.zIndex(1f) else Modifier.animateItem())
                                .graphicsLayer {
                                    translationY = drag.shift(email)
                                    if (held) { scaleX = 1.02f; scaleY = 1.02f }
                                }
                                .pointerInput(email) {
                                    detectDragGesturesAfterLongPress(
                                        onDragStart = { startDrag(email, false) },
                                        onDragEnd = { endDrag(false) },
                                        onDragCancel = { endDrag(false) }
                                    ) { change, amount -> change.consume(); drag.drag(amount.y, false) }
                                },
                            handle = Modifier.pointerInput(email) {
                                awaitEachGesture {
                                    val down = awaitFirstDown()
                                    down.consume()
                                    startDrag(email, true)
                                    try {
                                        verticalDrag(down.id) { change ->
                                            drag.drag(change.positionChange().y, true)
                                            change.consume()
                                        }
                                    } finally {
                                        endDrag(true)
                                    }
                                }
                            },
                            held = held,
                            index = index, count = drag.order.size, email = email,
                            status = statuses[email] ?: AccountStatus(),
                            active = email == active,
                            main = email == mainAccount,
                            onMove = { onMove(email, it) },
                            onReconnect = { onReconnect(email) },
                            onRemove = { removing = email }
                        )
                    }
                    if (accounts.isEmpty()) {
                        item {
                            Column(Modifier.fillMaxWidth().padding(32.dp),
                                horizontalAlignment = Alignment.CenterHorizontally) {
                                Icon(Icons.Default.CloudOff, null, tint = UiColors.Subtle,
                                    modifier = Modifier.size(48.dp))
                                Spacer(Modifier.height(10.dp))
                                Text("還沒有帳號", color = Color.White, fontSize = 16.sp)
                                Text("按下方「新增 Google 帳號」開始備份", color = UiColors.Subtle, fontSize = 13.sp)
                            }
                        }
                    }
                }
                // ---- Bottom actions ----
                Column(Modifier.fillMaxWidth().background(SettingsColors.Card)
                    .padding(horizontal = 16.dp, vertical = 12.dp)) {
                    Button(
                        onClick = onAdd,
                        colors = ButtonDefaults.buttonColors(containerColor = UiColors.Mint,
                            contentColor = UiColors.Background),
                        modifier = Modifier.fillMaxWidth().height(50.dp)
                    ) {
                        Icon(Icons.Default.PersonAdd, null)
                        Spacer(Modifier.width(8.dp))
                        Text("新增 Google 帳號", fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                    }
                }
            }
        }
    }
    // Two steps, so one wrong tap cannot remove an account.
    removing?.let { email ->
        var confirmed by remember(email) { mutableStateOf(false) }
        val files = remember(email) { backupCount(email) }
        if (!confirmed) AlertDialog(
            onDismissRequest = { removing = null },
            icon = { Icon(Icons.Default.PersonRemove, null) },
            title = { Text("移除這個帳號？") },
            text = { Text("$email\n\n" +
                (if (files > 0) "這個帳號的 $files 個備份會從雲端分頁消失，也不能在 My Player 播放或下載。\n\n" else "") +
                "只會從 My Player 移除，雲端硬碟上的備份不會被刪除，之後重新新增就能再看到。") },
            confirmButton = { TextButton(onClick = { confirmed = true }) { Text("繼續") } },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("取消") } }
        ) else AlertDialog(
            onDismissRequest = { removing = null },
            icon = { Icon(Icons.Default.Warning, null, tint = SettingsColors.Danger) },
            title = { Text("最後確認") },
            text = { Text("確定要移除 $email 嗎？") },
            // The safe choice sits where 繼續 was, so a double tap does not remove anything.
            confirmButton = { TextButton(onClick = { removing = null }) { Text("保留帳號") } },
            dismissButton = { TextButton(onClick = { onRemove(email); removing = null }) {
                Text("確定移除", color = SettingsColors.Danger) } }
        )
    }
}

@Composable
private fun AccountCard(
    modifier: Modifier, handle: Modifier, held: Boolean,
    index: Int, count: Int, email: String, status: AccountStatus, active: Boolean, main: Boolean,
    onMove: (Int) -> Unit, onReconnect: () -> Unit, onRemove: () -> Unit
) {
    var menu by remember { mutableStateOf(false) }
    val color = avatarColors[(email.hashCode() and 0x7fffffff) % avatarColors.size]
    val (stateText, stateColor) = when {
        status.loading -> "讀取中" to UiColors.Subtle
        status.needsAuth -> "需重新連結" to SettingsColors.Warning
        status.error != null -> "無法讀取" to SettingsColors.Danger
        main -> "主帳號 · 不放新備份" to UiColors.Subtle
        status.full -> "已滿" to SettingsColors.Danger
        active -> "備份中使用" to UiColors.Mint
        else -> "待用" to UiColors.Lavender
    }
    Column(
        modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 5.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(if (held) Color(0xFF2B3654) else SettingsColors.Card)
            .padding(start = 4.dp, end = 4.dp, top = 12.dp, bottom = 14.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(handle.size(width = 40.dp, height = 48.dp), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.DragHandle, "拖動調整順序",
                    tint = if (held) UiColors.Mint else UiColors.Subtle)
            }
            Box(Modifier.size(42.dp).clip(CircleShape).background(color.copy(alpha = .2f)),
                contentAlignment = Alignment.Center) {
                Text(email.take(1).uppercase(), color = color, fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(email, color = Color.White, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(3.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("#${index + 1}", color = UiColors.Subtle, fontSize = 12.sp)
                    Spacer(Modifier.width(8.dp))
                    StatusPill(stateText, stateColor)
                }
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Default.MoreVert, "帳號選項", tint = UiColors.Subtle)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("往前移") }, enabled = index > 0,
                        leadingIcon = { Icon(Icons.Default.ArrowUpward, null) },
                        onClick = { menu = false; onMove(-1) })
                    DropdownMenuItem(text = { Text("往後移") }, enabled = index < count - 1,
                        leadingIcon = { Icon(Icons.Default.ArrowDownward, null) },
                        onClick = { menu = false; onMove(1) })
                    DropdownMenuItem(text = { Text("重新連結") },
                        leadingIcon = { Icon(Icons.Default.Link, null) },
                        onClick = { menu = false; onReconnect() })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("移除帳號", color = SettingsColors.Danger) },
                        leadingIcon = { Icon(Icons.Default.PersonRemove, null, tint = SettingsColors.Danger) },
                        onClick = { menu = false; onRemove() })
                }
            }
        }
        Column(Modifier.padding(start = 94.dp, end = 12.dp, top = 10.dp)) {
            when {
                status.loading -> LinearProgressIndicator(Modifier.fillMaxWidth().height(6.dp),
                    color = UiColors.Subtle, trackColor = SettingsColors.Divider, strokeCap = StrokeCap.Round)
                status.needsAuth -> {
                    Text("授權已失效，重新連結後才能備份到這個帳號。", color = UiColors.Subtle, fontSize = 13.sp)
                    OutlinedButton(onClick = onReconnect, modifier = Modifier.padding(top = 6.dp)) {
                        Icon(Icons.Default.Link, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("重新連結")
                    }
                }
                status.error != null ->
                    Text("讀取失敗：${status.error}", color = UiColors.Subtle, fontSize = 13.sp)
                else -> {
                    LinearProgressIndicator(
                        progress = { status.fraction },
                        color = if (status.full || status.fraction > .93f) SettingsColors.Danger else color,
                        trackColor = SettingsColors.Divider, strokeCap = StrokeCap.Round,
                        modifier = Modifier.fillMaxWidth().height(6.dp)
                    )
                    Spacer(Modifier.height(6.dp))
                    Row {
                        Text(
                            if (status.limit == null) "已用 ${readableSize(status.usage)}"
                            else "${readableSize(status.usage)} / ${readableSize(status.limit)}",
                            color = UiColors.Subtle, fontSize = 13.sp, modifier = Modifier.weight(1f)
                        )
                        Text(
                            if (main) "" else if (status.limit == null) "無上限" else "可備份 ${readableSize(status.usable)}",
                            color = if (status.full) SettingsColors.Danger else Color.White,
                            fontSize = 13.sp, fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }
}
