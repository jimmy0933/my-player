package com.jimmy0933.myplayer

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.border
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.ImageLoader
import coil.compose.AsyncImage
import coil.decode.VideoFrameDecoder
import coil.request.ImageRequest
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlin.math.roundToInt

/** For buttons that cannot be used right now. */
private const val DISABLED_ALPHA = .28f

object UiColors {
    val Background = Color(0xFF0B1120)
    val Panel = Color(0xFF172239)
    val PanelLight = Color(0xFF22314D)
    val Lavender = Color(0xFF91A9FF)
    val Mint = Color(0xFF86E6CB)
    val Subtle = Color(0xFFAFBDD3)
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun GalleryScreen(
    allMedia: List<LocalMedia>,
    visibleMedia: List<LocalMedia>,
    loading: Boolean,
    hasPermission: Boolean,
    notice: String,
    onNoticeShown: () -> Unit,
    backSteps: Int,
    browserMode: String,
    typeFilter: String,
    folder: String,
    /** The favorite folder that [folder] was entered through, in the 收藏 tab. */
    favoriteTop: String,
    search: String,
    sort: String,
    listMode: Boolean,
    selected: Set<String>,
    favorites: Set<String>,
    favoriteFolders: List<String>,
    playedVideos: Set<String>,
    lastPlayedVideoKey: String?,
    focusOnReturnKey: String?,
    /** The video or photo looked at last; it glows in the list. */
    focusedKey: String?,
    /** "移動" or "刪除" for the glowing file, without selecting it first. */
    onFocusAction: (LocalMedia, String) -> Unit,
    onReturnFocusHandled: () -> Unit,
    onRequestPermission: () -> Unit,
    onRefresh: () -> Unit,
    /** 重新掃描: also looks for files Android does not know yet. */
    onRescan: () -> Unit,
    onMode: (String) -> Unit,
    onType: (String) -> Unit,
    onFolder: (String) -> Unit,
    onFavoriteFolder: (String) -> Unit,
    /** The favorite folders in the order the user dragged them into. */
    onFavoriteOrder: (List<String>) -> Unit,
    onSearch: (String) -> Unit,
    onSort: (String) -> Unit,
    onListMode: () -> Unit,
    onOpen: (LocalMedia) -> Unit,
    onSelect: (LocalMedia) -> Unit,
    onFavoriteSelection: () -> Unit,
    onClearSelection: () -> Unit,
    onSelectAll: (List<LocalMedia>) -> Unit = {},
    onFileAction: (String) -> Unit,
    /** Name of the Secure Folder item; null where there is none. */
    onOpenSettings: () -> Unit,
    cloudStatus: String = "",
    cloudLoading: Boolean = false,
    onCloudConnect: () -> Unit = {},
    /** Number of Google accounts in the app's cloud pool. */
    cloudAccountCount: Int = 0,
    onCloudAccounts: () -> Unit = {},
    /** Brings back the backup accounts and settings kept in the main account. */
    onImportMain: () -> Unit = {},
    /** Running background transfers: kind ("上傳"/"下載"), text, fraction (-1 unknown). */
    transferLines: List<Triple<String, String, Float>> = emptyList(),
    onCancelTransfer: (String) -> Unit = {},
    onTransferClick: (String) -> Unit = {},
    /** Queued backups that are not running right now; 0 hides the menu entry. */
    unfinishedBackups: Int = 0,
    cloudAll: List<LocalMedia> = emptyList(),
    /** Drive folder paths, including empty ones. */
    cloudFolders: Set<String> = emptySet(),
    onCreateCloudFolder: (String) -> Unit = {},
    cloudFolder: String = "",
    onCloudFolder: (String) -> Unit = {},
    /** Whole-folder action: "備份" (local tab) or "下載" (cloud tab), path includes subfolders. */
    onFolderAction: (String, String) -> Unit = { _, _ -> }
) {
    val cloudMode = browserMode == "雲端"
    // The cloud tab browses Drive backups folder by folder, like the local folder tab.
    val favoriteMode = browserMode == "收藏"
    val folderMode = browserMode == "資料夾" || cloudMode || favoriteMode
    val favoriteList = favoriteMode && folder.isBlank()
    val shownFolder = if (cloudMode) cloudFolder else folder
    val goFolder: (String) -> Unit = if (cloudMode) onCloudFolder else onFolder
    var menuOpen by remember { mutableStateOf(false) }
    var searchOpen by remember { mutableStateOf(search.isNotBlank()) }
    val context = LocalContext.current
    val prefs = remember(context) {
        context.getSharedPreferences("my_player_preferences", android.content.Context.MODE_PRIVATE)
    }
    // One shared decoder/cache for the gallery instead of one ImageLoader per tile.
    // Kept between visits: coming back from a video shows the thumbnails at once.
    val galleryLoader = remember(context) { GalleryImages.loader(context) }
    val snackbar = remember { SnackbarHostState() }
    val selectionMode = GallerySelection.active(selected)
    val allFavorited = selectionMode && selected.all { it in favorites }
    // MediaStore directories only: root -> immediate child -> next level.
    var newCloudFolderOpen by remember { mutableStateOf(false) }
    val childFolders = remember(allMedia, folder, cloudAll, cloudFolders, cloudFolder, cloudMode, favoriteFolders, favoriteList) {
        if (favoriteList) FolderNavigation.favorites(allMedia.map { it.relativePath }, favoriteFolders)
        else (if (cloudMode) FolderNavigation.children(cloudAll.map { it.relativePath }, cloudFolder, cloudFolders)
        else FolderNavigation.children(allMedia.map { it.relativePath }, folder)).sortedWith(
            compareByDescending<FolderNavigation.Child> { it.path in favoriteFolders }
                .thenBy(String.CASE_INSENSITIVE_ORDER) { it.name }
        )
    }
    val folderSizes = remember(allMedia, cloudAll, cloudMode) {
        FolderNavigation.sizes((if (cloudMode) cloudAll else allMedia).map { it.relativePath to it.size })
    }
    val activeTab = when (browserMode) {
        "資料夾" -> "資料夾"
        "雲端" -> "雲端"
        "收藏" -> "收藏"
        else -> typeFilter
    }
    val isLandscape = LocalConfiguration.current.orientation ==
        android.content.res.Configuration.ORIENTATION_LANDSCAPE
    // Use the extra width in landscape without forcing the user back to portrait.
    val gridColumns = if (listMode) {
        if (isLandscape) 2 else 1
    } else {
        if (isLandscape) 5 else 3
    }
    val gridState = rememberLazyGridState()
    // The 收藏 list is arranged by dragging, like the cloud accounts.
    val drag = remember { RowDrag(DragList.OfGrid(gridState)) }
    val haptic = LocalHapticFeedback.current
    val rowKeys by rememberUpdatedState(childFolders.map { "folder:${it.path}" })
    val reorder by rememberUpdatedState(onFavoriteOrder)
    LaunchedEffect(favoriteList) { drag.cancel() }
    LaunchedEffect(drag.dragged) { drag.autoScroll() }
    fun startDrag(key: String, handle: Boolean) {
        if (drag.dragged == null) drag.order = rowKeys
        if (drag.start(key, handle)) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
    }
    // A folder chosen by long press, for the buttons in the top bar. Never together with files.
    var picked by remember(browserMode, shownFolder) { mutableStateOf<String?>(null) }
    val pickedFolder = picked?.takeIf { path -> !selectionMode && childFolders.any { it.path == path } }
    LaunchedEffect(pickedFolder) { if (pickedFolder == null) picked = null }
    androidx.activity.compose.BackHandler(pickedFolder != null) { picked = null }
    fun pick(path: String) {
        if (selectionMode) onClearSelection()
        picked = path
    }
    fun endDrag(handle: Boolean) {
        val key = drag.dragged
        if (!drag.end(handle)) return
        // Held without moving it: that selects the folder, like everywhere else.
        if (!handle && !drag.moved) key?.let { pick(it.removePrefix("folder:")) }
        else reorder(drag.order.map { it.removePrefix("folder:") })
    }
    val folderRows = if (!favoriteList || drag.dragged == null) childFolders else
        childFolders.associateBy { "folder:${it.path}" }.let { rows -> drag.order.mapNotNull { rows[it] } }
    // "日期分組": a full-width day header above each day's items.
    val dateHeaders = remember(visibleMedia, sort) {
        if (sort == DATE_GROUP_SORT) DateGroups.headers(visibleMedia.map { it.dateAdded }) else emptyList()
    }
    fun mediaGridIndex(mediaIndex: Int): Int = DateGroups.gridIndex(mediaIndex, dateHeaders) +
        if (folderMode) childFolders.size else 0
    // In a folder, the glow marks the video last played in that folder.
    val highlightKey = if (folderMode)
        prefs.getString(FolderMemory.key(shownFolder, cloudMode), null) ?: lastPlayedVideoKey
        else lastPlayedVideoKey
    // The one glowing file of this list, if it is in it.
    val focusedMedia = remember(visibleMedia, focusedKey, highlightKey) {
        visibleMedia.firstOrNull { it.key == focusedKey }
            ?: visibleMedia.firstOrNull { PlayerMath.isLastPlayedVideo(it.key, it.isVideo, highlightKey) }
    }
    // Save the browsing context alongside the exact first visible item/offset.
    // GalleryScreen is temporarily disposed while the fullscreen player is shown.
    val scrollContext = remember(browserMode, typeFilter, folder, cloudFolder, sort, listMode, search) {
        listOf(browserMode, typeFilter, folder, cloudFolder, sort, listMode.toString(), search)
            .joinToString("|")
    }
    var restoredScrollContext by remember { mutableStateOf<String?>(null) }
    val itemCount = visibleMedia.size + dateHeaders.size +
        if (folderMode) childFolders.size else 0

    fun saveScrollPosition() {
        prefs.edit().putString("gallery_scroll_key", scrollContext)
            .putInt("gallery_scroll_index", gridState.firstVisibleItemIndex)
            .putInt("gallery_scroll_offset", gridState.firstVisibleItemScrollOffset)
            .apply()
    }

    LaunchedEffect(scrollContext, loading, itemCount) {
        if (!loading && restoredScrollContext != scrollContext) {
            val savedHere = prefs.getString("gallery_scroll_key", null) == scrollContext
            val savedIndex = if (savedHere) prefs.getInt("gallery_scroll_index", 0) else 0
            val savedOffset = if (savedHere) prefs.getInt("gallery_scroll_offset", 0) else 0
            // Entering a folder: jump to the video last played in it (one row of
            // context above it), unless returning from the viewer does that already.
            val folderVideoIndex = if (folderMode && focusOnReturnKey == null) FolderMemory.gridIndex(
                focusedKey?.takeIf { it == focusedMedia?.key }
                    ?: prefs.getString(FolderMemory.key(shownFolder, cloudMode), null),
                visibleMedia.map { it.key }, 0)?.let { mediaGridIndex(it) } else null
            if (itemCount > 0 && folderVideoIndex != null) {
                snapshotFlow { gridState.layoutInfo.totalItemsCount }.first { it > 0 }
                gridState.scrollToItem((folderVideoIndex - gridColumns).coerceIn(0, itemCount - 1))
            } else if (itemCount > 0) {
                // Avoid clamping back to zero before the initial LazyGrid layout.
                snapshotFlow { gridState.layoutInfo.totalItemsCount }.first { it > 0 }
                gridState.scrollToItem(savedIndex.coerceIn(0, itemCount - 1),
                    savedOffset.coerceAtLeast(0))
            } else {
                gridState.scrollToItem(0)
            }
            restoredScrollContext = scrollContext
            saveScrollPosition()
        }
    }
    LaunchedEffect(scrollContext, restoredScrollContext, loading) {
        if (!loading && restoredScrollContext == scrollContext) {
            snapshotFlow {
                gridState.firstVisibleItemIndex to gridState.firstVisibleItemScrollOffset
            }.collectLatest { (index, offset) ->
                // Debounce scrolling so a fast fling does not write preferences every frame.
                delay(180)
                prefs.edit().putString("gallery_scroll_key", scrollContext)
                    .putInt("gallery_scroll_index", index)
                    .putInt("gallery_scroll_offset", offset).apply()
            }
        }
    }
    LaunchedEffect(focusOnReturnKey, restoredScrollContext, loading, visibleMedia, childFolders) {
        if (!loading && focusOnReturnKey != null && restoredScrollContext == scrollContext) {
            val mediaIndex = visibleMedia.indexOfFirst { it.key == focusOnReturnKey }
            if (mediaIndex >= 0) {
                val gridIndex = mediaGridIndex(mediaIndex)
                if (gridState.layoutInfo.visibleItemsInfo.none { it.index == gridIndex }) {
                    gridState.scrollToItem(gridIndex)
                }
                saveScrollPosition()
            }
            onReturnFocusHandled()
        }
    }
    if (newCloudFolderOpen) NewFolderDialog("建立", { newCloudFolderOpen = false }) { name ->
        newCloudFolderOpen = false
        onCreateCloudFolder(FolderNavigation.storable("$cloudFolder/$name"))
    }
    // Each message is shown once; it used to come back every time this list did.
    val noticeScope = rememberCoroutineScope()
    LaunchedEffect(notice) {
        if (notice.isBlank()) return@LaunchedEffect
        val text = notice
        onNoticeShown()
        if (text.startsWith("本機離線播放")) return@LaunchedEffect
        noticeScope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(text, duration = SnackbarDuration.Short)
        }
    }
    LaunchedEffect(backSteps) { snackbar.currentSnackbarData?.dismiss() }

    Column(Modifier.fillMaxSize().background(UiColors.Background).statusBarsPadding().navigationBarsPadding()) {
        // Only one compact title/action row. Bulk actions live in the top-right overflow.
        Row(
            Modifier.fillMaxWidth().height(52.dp)
                .padding(start = 13.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // While selecting, its place goes to the buttons.
            if (!selectionMode && pickedFolder == null) Box(
                Modifier.size(30.dp).background(
                    Brush.linearGradient(listOf(UiColors.Lavender, UiColors.Mint)),
                    RoundedCornerShape(9.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Default.PlayArrow, null, modifier = Modifier.size(22.dp),
                    tint = UiColors.Background)
            }
            Spacer(Modifier.width(10.dp))
            Text(
                if (selectionMode) "已選 ${selected.size} 項"
                    else pickedFolder?.let { "已選「${it.substringAfterLast('/')}」" } ?: "My Player",
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = if (selectionMode || pickedFolder != null) UiColors.Mint else Color.White
            )
            if (selectionMode) {
                val allShownSelected = visibleMedia.isNotEmpty() &&
                    visibleMedia.all { it.key in selected }
                IconButton(onClick = { onSelectAll(visibleMedia) }) {
                    Icon(if (allShownSelected) Icons.Default.Deselect else Icons.Default.SelectAll,
                        if (allShownSelected) "取消全選" else "全選此處的影片與照片",
                        tint = UiColors.Mint)
                }
                IconButton(onClick = { onFileAction("移動") }) {
                    Icon(Icons.Default.DriveFileMove, "移動已選影片或照片", tint = Color.White)
                }
                IconButton(onClick = { onFileAction("刪除") }) {
                    Icon(Icons.Default.DeleteOutline, "刪除已選影片或照片",
                        tint = Color(0xFFFFA4A9))
                }
                IconButton(onClick = onClearSelection) {
                    Icon(Icons.Default.Close, "退出多選", tint = UiColors.Subtle)
                }
            } else {
                // For the selected folder, otherwise for the glowing file; without either they
                // are off. Whole folders move in the cloud only.
                val canMove = if (pickedFolder != null) cloudMode else focusedMedia != null
                val canDelete = pickedFolder != null || focusedMedia != null
                val targetName = pickedFolder?.substringAfterLast('/') ?: focusedMedia?.name
                fun act(kind: String) {
                    if (pickedFolder != null) onFolderAction(pickedFolder, kind)
                    else focusedMedia?.let { onFocusAction(it, kind) }
                }
                IconButton(onClick = { act("移動") }, enabled = canMove) {
                    Icon(Icons.Default.DriveFileMove, targetName?.let { "移動「$it」" } ?: "移動",
                        tint = Color.White.copy(alpha = if (canMove) 1f else DISABLED_ALPHA))
                }
                IconButton(onClick = { act("刪除") }, enabled = canDelete) {
                    Icon(Icons.Default.DeleteOutline, targetName?.let { "刪除「$it」" } ?: "刪除",
                        tint = if (canDelete) Color(0xFFFFA4A9)
                            else Color.White.copy(alpha = DISABLED_ALPHA))
                }
                if (pickedFolder != null) IconButton(onClick = { picked = null }) {
                    Icon(Icons.Default.Close, "取消選取資料夾", tint = UiColors.Subtle)
                } else IconButton(onClick = { searchOpen = !searchOpen }) {
                    Icon(Icons.Default.Search, "搜尋影片、照片與資料夾", tint = Color.White)
                }
            }
            Box {
                IconButton(onClick = { menuOpen = true }) {
                    Icon(Icons.Default.MoreVert,
                        if (selectionMode) "選取操作" else "更多功能",
                        tint = Color.White)
                }
                DropdownMenu(
                    expanded = menuOpen,
                    onDismissRequest = { menuOpen = false }
                ) {
                    if (!selectionMode) {
                        DropdownMenuItem(
                            text = { Text("設定") },
                            leadingIcon = { Icon(Icons.Default.Settings, null) },
                            onClick = { menuOpen = false; onOpenSettings() }
                        )
                        DropdownMenuItem(
                            text = { Text(if (cloudAccountCount == 0) "雲端帳號管理"
                                else "雲端帳號管理（$cloudAccountCount）") },
                            leadingIcon = { Icon(Icons.Default.ManageAccounts, null) },
                            onClick = { menuOpen = false; onCloudAccounts() }
                        )
                        HorizontalDivider()
                    }
                    if (selectionMode && !cloudMode) {
                        DropdownMenuItem(
                            text = { Text("備份到 Google 雲端（${selected.size}）") },
                            leadingIcon = { Icon(Icons.Default.CloudUpload, null) },
                            onClick = { menuOpen = false; onFileAction("備份") }
                        )
                        DropdownMenuItem(
                            text = { Text("複製選取（${selected.size}）") },
                            leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                            onClick = { menuOpen = false; onFileAction("複製") }
                        )
                    }
                    if (selectionMode) {
                        if (cloudMode) {
                            DropdownMenuItem(
                                text = { Text("下載回本機（${selected.size}）") },
                                leadingIcon = { Icon(Icons.Default.CloudDownload, null) },
                                onClick = { menuOpen = false; onFileAction("下載") }
                            )
                            DropdownMenuItem(
                                text = { Text("在雲端複製（${selected.size}）") },
                                leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                                onClick = { menuOpen = false; onFileAction("複製") }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(if (allFavorited) "取消選取的收藏" else "收藏選取項目") },
                            leadingIcon = { Icon(Icons.Default.FavoriteBorder, null) },
                            onClick = { menuOpen = false; onFavoriteSelection() }
                        )
                        DropdownMenuItem(
                            text = { Text("取消選取") },
                            onClick = { menuOpen = false; onClearSelection() }
                        )
                        HorizontalDivider()
                    }
                    DropdownMenuItem(
                        text = { Text(if (listMode) "改為縮圖模式" else "改為清單模式") },
                        leadingIcon = { Icon(Icons.Default.ViewModule, null) },
                        onClick = { menuOpen = false; onListMode() }
                    )
                    for (choice in listOf("最新", DATE_GROUP_SORT, "最舊", "名稱", "大小")) {
                        DropdownMenuItem(
                            text = { Text("排序：$choice${if (sort == choice) " ✓" else ""}") },
                            onClick = { menuOpen = false; onSort(choice) }
                        )
                    }
                    if (!selectionMode && cloudMode && cloudAccountCount > 0) {
                        DropdownMenuItem(
                            text = { Text("在這裡新增雲端資料夾") },
                            leadingIcon = { Icon(Icons.Default.CreateNewFolder, null) },
                            onClick = { menuOpen = false; newCloudFolderOpen = true }
                        )
                    }
                    if (!selectionMode && folderMode && shownFolder.isNotBlank()) {
                        DropdownMenuItem(
                            text = { Text(if (cloudMode) "下載整個「${shownFolder.substringAfterLast('/')}」回本機"
                                else "備份整個「${shownFolder.substringAfterLast('/')}」（含子資料夾）") },
                            leadingIcon = { Icon(if (cloudMode) Icons.Default.CloudDownload
                                else Icons.Default.CloudUpload, null) },
                            onClick = { menuOpen = false
                                onFolderAction(shownFolder, if (cloudMode) "下載" else "備份") }
                        )
                        if (cloudMode) DropdownMenuItem(
                            text = { Text("將「${shownFolder.substringAfterLast('/')}」改名") },
                            leadingIcon = { Icon(Icons.Default.DriveFileRenameOutline, null) },
                            onClick = { menuOpen = false; onFolderAction(shownFolder, "改名") }
                        )
                        if (cloudMode) DropdownMenuItem(
                            text = { Text("複製整個「${shownFolder.substringAfterLast('/')}」") },
                            leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                            onClick = { menuOpen = false; onFolderAction(shownFolder, "複製") }
                        )
                    }
                    if (!selectionMode && visibleMedia.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text("全選（${visibleMedia.size}）") },
                            leadingIcon = { Icon(Icons.Default.SelectAll, null) },
                            onClick = { menuOpen = false; onSelectAll(visibleMedia) }
                        )
                    }
                    if (!selectionMode && unfinishedBackups > 0) {
                        DropdownMenuItem(
                            text = { Text("繼續未完成的備份（$unfinishedBackups）") },
                            leadingIcon = { Icon(Icons.Default.CloudUpload, null) },
                            onClick = { menuOpen = false; onFileAction("繼續備份") }
                        )
                    }
                    if (!selectionMode && !cloudMode && allMedia.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text(if (folderMode && shownFolder.isNotBlank())
                                "檢查「${shownFolder.substringAfterLast('/')}」是否都已備份"
                                else if (favoriteList) "檢查收藏的資料夾是否都已備份"
                                else if (folderMode) "檢查全部是否都已備份" else "檢查目前列表是否都已備份") },
                            leadingIcon = { Icon(Icons.Default.CloudDone, null) },
                            onClick = { menuOpen = false; onFileAction("檢查備份") }
                        )
                    }
                    if (!selectionMode && !cloudMode && visibleMedia.isNotEmpty()) {
                        DropdownMenuItem(
                            text = { Text("備份目前列表到 Google 雲端（${visibleMedia.size}）") },
                            leadingIcon = { Icon(Icons.Default.CloudUpload, null) },
                            onClick = { menuOpen = false; onFileAction("備份列表") }
                        )
                    }
                    if (!selectionMode && (if (cloudMode) cloudAccountCount > 0 else allMedia.isNotEmpty())) {
                        DropdownMenuItem(
                            text = { Text(if (cloudMode) "檢查雲端重複影片" else "檢查本機重複影片") },
                            leadingIcon = { Icon(Icons.Default.FileCopy, null) },
                            onClick = { menuOpen = false; onFileAction("檢查重複") }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("重新掃描") },
                        leadingIcon = { Icon(Icons.Default.Refresh, null) },
                        onClick = { menuOpen = false; onRescan() }
                    )
                }
            }
        }

        // Uploads/downloads run in the background; this bar shows on every tab
        // while you keep browsing or watching.
        transferLines.forEach { (kind, text, fraction) ->
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 2.dp)
                    .clip(RoundedCornerShape(10.dp)).background(UiColors.Panel)
                    .clickable(enabled = kind == "檢查重複" || CloudWorkRun.needsAuth && kind.startsWith("雲端")) { onTransferClick(kind) }
                    .padding(start = 10.dp, end = 2.dp, top = 4.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(when (kind) {
                    "上傳" -> Icons.Default.CloudUpload
                    "下載" -> Icons.Default.CloudDownload
                    else -> Icons.Default.ContentCopy
                },
                    null, tint = UiColors.Mint, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(text, color = Color.White, fontSize = 12.sp, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(3.dp))
                    if (fraction >= 0f) LinearProgressIndicator(progress = { fraction },
                        modifier = Modifier.fillMaxWidth(), color = UiColors.Mint)
                    else LinearProgressIndicator(modifier = Modifier.fillMaxWidth(), color = UiColors.Mint)
                }
                IconButton(onClick = { onCancelTransfer(kind) }, modifier = Modifier.size(34.dp)) {
                    Icon(Icons.Default.Close, "取消$kind", tint = UiColors.Subtle,
                        modifier = Modifier.size(18.dp))
                }
            }
        }

        if (searchOpen && !selectionMode) {
            OutlinedTextField(
                value = search, onValueChange = onSearch,
                placeholder = { Text("搜尋檔名或資料夾") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 2.dp),
                trailingIcon = {
                    IconButton(onClick = { onSearch(""); searchOpen = false }) {
                        Icon(Icons.Default.Close, "關閉搜尋")
                    }
                }
            )
        }

        // One slim scrollable navigation row replaces the old two chip rows and statistics.
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 1.dp),
            horizontalArrangement = Arrangement.spacedBy(7.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            for (choice in listOf("雲端", "收藏", "影片", "照片", "資料夾")) {
                FilterChip(
                    selected = activeTab == choice,
                    onClick = {
                        when (choice) {
                            "資料夾", "雲端", "收藏" -> {
                                onType("全部")
                                onMode(choice)
                                onFolder("")
                            }
                            else -> {
                                onMode("全部")
                                onType(choice)
                                onFolder("")
                            }
                        }
                        onClearSelection()
                    },
                    label = { Text(choice, style = MaterialTheme.typography.labelMedium) },
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = UiColors.Panel,
                        labelColor = UiColors.Subtle,
                        selectedContainerColor = UiColors.Lavender,
                        selectedLabelColor = UiColors.Background
                    )
                )
            }
        }

        if (folderMode) {
            // Always display which level is open. Back goes one directory, not
            // all the way to root, and root is the initial folder view.
            Row(
                Modifier.fillMaxWidth().height(39.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (shownFolder.isNotBlank()) {
                    IconButton(
                        onClick = {
                            if (cloudMode) onCloudFolder(FolderNavigation.parent(cloudFolder))
                            else onFolder(if (favoriteMode) FolderNavigation.favoriteParent(folder, favoriteTop)
                                else FolderNavigation.parent(folder))
                            onClearSelection()
                        },
                        modifier = Modifier.size(38.dp)
                    ) {
                        Icon(Icons.Default.ArrowBack, "上一層資料夾", tint = UiColors.Mint,
                            modifier = Modifier.size(21.dp))
                    }
                } else {
                    Icon(if (cloudMode) Icons.Default.Cloud else if (favoriteMode) Icons.Default.Star
                        else Icons.Default.Storage, null, tint = UiColors.Mint,
                        modifier = Modifier.padding(start = 10.dp).size(21.dp))
                    Spacer(Modifier.width(7.dp))
                }
                // Explorer-style breadcrumb: every level is tappable, root first.
                val crumbScroll = rememberScrollState()
                LaunchedEffect(shownFolder) { crumbScroll.scrollTo(crumbScroll.maxValue) }
                FolderBreadcrumbs(
                    current = shownFolder,
                    rootName = if (cloudMode) "Google 雲端" else if (favoriteMode) "收藏" else "內部儲存空間",
                    top = if (favoriteMode) favoriteTop else "",
                    onNavigate = { goFolder(it); onClearSelection() },
                    modifier = Modifier.weight(1f).horizontalScroll(crumbScroll)
                )
            }
        }

        if (cloudMode) {
            // Google Drive backups: status line plus a connect / reload action.
            Row(
                Modifier.fillMaxWidth().height(39.dp).padding(start = 20.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Cloud, null, tint = UiColors.Mint, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    cloudStatus.ifBlank { "Google 雲端 · ${CloudDrive.FOLDER_NAME}" },
                    color = Color.White, fontSize = 13.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f)
                )
                if (cloudAccountCount > 0) {
                    TextButton(onClick = onCloudAccounts) {
                        Text("帳號 $cloudAccountCount", color = UiColors.Subtle)
                    }
                }
                TextButton(onClick = onCloudConnect, enabled = !cloudLoading) {
                    Text(if (cloudAccountCount == 0) "連結 Google" else "重新整理",
                        color = UiColors.Mint)
                }
            }
        }

        // Native pull-to-refresh works on both grid and list layouts, and only
        // begins when the current list has been scrolled to its top.
        PullToRefreshBox(
            isRefreshing = if (cloudMode) cloudLoading else loading && allMedia.isNotEmpty(),
            onRefresh = { if (cloudMode) onCloudConnect() else if (!loading) onRefresh() },
            modifier = Modifier.weight(1f).fillMaxWidth()
        ) {
            Box(Modifier.fillMaxSize()) {
            when {
                cloudMode && cloudAccountCount == 0 && !cloudLoading ->
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Spacer(Modifier.height(48.dp))
                        Icon(Icons.Default.Cloud, null, tint = UiColors.Mint, modifier = Modifier.size(56.dp))
                        Spacer(Modifier.height(16.dp))
                        Text("以前用過 My Player？", color = Color.White, fontSize = 18.sp)
                        Text("選擇主帳號，備份帳號、收藏、觀看紀錄和設定會一起帶回來。",
                            color = UiColors.Subtle, fontSize = 14.sp,
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                        Spacer(Modifier.height(12.dp))
                        Button(onClick = onImportMain, modifier = Modifier.fillMaxWidth()) { Text("匯入主帳號") }
                        Spacer(Modifier.height(28.dp))
                        Text("第一次使用", color = UiColors.Subtle, fontSize = 14.sp)
                        OutlinedButton(onClick = onCloudConnect, modifier = Modifier.fillMaxWidth()) {
                            Text("新增備份帳號")
                        }
                    }
                cloudMode && cloudAll.isEmpty() && cloudFolders.isEmpty() -> EmptyGallery(
                    Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                    when {
                        cloudLoading -> "正在讀取 Google 雲端…"
                        else -> "雲端還沒有備份。長按選取本機影片或照片，\n從右上選單選「備份到 Google 雲端」。"
                    }
                )
                loading && allMedia.isEmpty() -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = UiColors.Mint)
                }
                !cloudMode && !hasPermission && galleryIsEmpty(allMedia) ->
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Default.PermMedia, null, tint = UiColors.Lavender,
                                modifier = Modifier.size(50.dp))
                            Spacer(Modifier.height(12.dp))
                            Text("需要照片與影片讀取權限", color = UiColors.Subtle)
                            Spacer(Modifier.height(12.dp))
                            Button(onClick = onRequestPermission) { Text("授權讀取") }
                        }
                    }
                folderMode -> {
                    if (childFolders.isEmpty() && visibleMedia.isEmpty()) {
                        EmptyGallery(Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                            if (favoriteList) "還沒有收藏的資料夾。到「資料夾」，\n點資料夾右邊的 ☆ 就會出現在這裡。"
                            else "此資料夾沒有可讀取的照片或影片")
                    } else {
                        // A single scrollable surface for child directories and
                        // direct media in the current folder. Folder rows always
                        // span the full grid width, including three-column mode.
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(gridColumns),
                            state = gridState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(
                                start = 9.dp, end = 9.dp, top = 4.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            items(
                                folderRows,
                                key = { "folder:${it.path}" },
                                span = { GridItemSpan(maxLineSpan) }
                            ) { entry ->
                                val rowKey = "folder:${entry.path}"
                                val sortable = favoriteList && childFolders.size > 1
                                val held = sortable && drag.dragged == rowKey
                                val chosen = entry.path == pickedFolder
                                Row(
                                    // Animated only while sorting and never faded out: a row fading out
                                    // while a folder opens could stay behind that folder's files.
                                    (if (!sortable || drag.dragged == null) Modifier
                                        else if (held) Modifier.zIndex(1f)
                                        else Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null))
                                        .graphicsLayer { if (held) translationY = drag.shift(rowKey) }
                                        .fillMaxWidth()
                                        .clip(RoundedCornerShape(12.dp))
                                        .background(if (held || chosen) UiColors.PanelLight else UiColors.Panel)
                                        .then(if (chosen) Modifier.border(
                                            2.dp, UiColors.Mint, RoundedCornerShape(12.dp)) else Modifier)
                                        .combinedClickable(
                                            // The sortable list handles the long press itself.
                                            onLongClick = if (sortable) null else ({ pick(entry.path) })
                                        ) {
                                            if (pickedFolder != null) picked = entry.path.takeIf { !chosen }
                                            else {
                                                goFolder(entry.path)
                                                onClearSelection()
                                            }
                                        }
                                        .then(if (!sortable) Modifier else Modifier.dragByLongPress(
                                            rowKey, drag, { startDrag(rowKey, it) }, { endDrag(it) }))
                                        .padding(
                                            start = 12.dp, end = 5.dp,
                                            top = 7.dp, bottom = 7.dp
                                        ),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        if (chosen) Icons.Default.CheckCircle else Icons.Default.Folder,
                                        if (chosen) "已選取" else null,
                                        tint = UiColors.Mint,
                                        modifier = Modifier.size(27.dp)
                                    )
                                    Spacer(Modifier.width(12.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            entry.name,
                                            // Explicit contrast on dark custom background:
                                            // MaterialTheme default onSurface can be black.
                                            color = Color.White,
                                            fontWeight = FontWeight.SemiBold,
                                            fontSize = 17.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            "${entry.mediaCount} 個檔案 · " +
                                                readableSize(folderSizes[entry.path] ?: 0L) +
                                                // Names repeat in different places: say where it is.
                                                if (!favoriteList) "（含子資料夾）"
                                                else if ('/' in entry.path) " · ${FolderNavigation.parent(entry.path)}"
                                                else "",
                                            color = UiColors.Subtle,
                                            fontSize = 12.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    // Whole folder (with subfolders): back up / download / delete.
                                    var folderMenu by remember { mutableStateOf(false) }
                                    Box {
                                        IconButton(onClick = { folderMenu = true }) {
                                            Icon(Icons.Default.MoreVert, "資料夾操作", tint = UiColors.Subtle)
                                        }
                                        DropdownMenu(expanded = folderMenu,
                                            onDismissRequest = { folderMenu = false }) {
                                            DropdownMenuItem(
                                                text = { Text(if (cloudMode) "下載整個資料夾回本機"
                                                    else "備份整個資料夾到 Google 雲端") },
                                                leadingIcon = { Icon(if (cloudMode) Icons.Default.CloudDownload
                                                    else Icons.Default.CloudUpload, null) },
                                                onClick = { folderMenu = false
                                                    onFolderAction(entry.path, if (cloudMode) "下載" else "備份") }
                                            )
                                            if (cloudMode) DropdownMenuItem(
                                                text = { Text("資料夾改名") },
                                                leadingIcon = { Icon(Icons.Default.DriveFileRenameOutline, null) },
                                                onClick = { folderMenu = false
                                                    onFolderAction(entry.path, "改名") }
                                            )
                                            if (cloudMode) DropdownMenuItem(
                                                text = { Text("複製整個資料夾") },
                                                leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                                                onClick = { folderMenu = false
                                                    onFolderAction(entry.path, "複製") }
                                            )
                                            if (cloudMode) DropdownMenuItem(
                                                text = { Text("移動整個資料夾") },
                                                leadingIcon = { Icon(Icons.Default.DriveFileMove, null) },
                                                onClick = { folderMenu = false
                                                    onFolderAction(entry.path, "移動") }
                                            )
                                            DropdownMenuItem(
                                                text = { Text(if (cloudMode) "從雲端刪除整個資料夾"
                                                    else "刪除整個資料夾", color = Color(0xFFFFA4A9)) },
                                                leadingIcon = { Icon(Icons.Default.DeleteOutline, null,
                                                    tint = Color(0xFFFFA4A9)) },
                                                onClick = { folderMenu = false
                                                    onFolderAction(entry.path, "刪除") }
                                            )
                                        }
                                    }
                                    if (!cloudMode) IconButton(onClick = { onFavoriteFolder(entry.path) }) {
                                        Icon(
                                            if (entry.path in favoriteFolders) Icons.Default.Star
                                            else Icons.Default.StarBorder,
                                            "收藏資料夾",
                                            tint = if (entry.path in favoriteFolders) UiColors.Mint
                                                else UiColors.Subtle
                                        )
                                    }
                                    if (sortable) Box(
                                        Modifier.dragByHandle(rowKey, drag, { startDrag(rowKey, it) }, { endDrag(it) })
                                            .size(width = 40.dp, height = 48.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.DragHandle, "拖動調整順序",
                                            tint = if (held) UiColors.Mint else UiColors.Subtle)
                                    } else Icon(
                                        Icons.Default.ChevronRight,
                                        "進入子資料夾",
                                        tint = UiColors.Subtle,
                                        modifier = Modifier.size(19.dp)
                                    )
                                }
                            }
                            mediaItems(visibleMedia, dateHeaders) { entry ->
                                MediaTile(
                                    entry = entry, listMode = listMode,
                                    imageLoader = galleryLoader,
                                    selectionMode = selectionMode,
                                    checked = entry.key in selected,
                                    favorite = entry.key in favorites,
                                    hasBeenPlayed = entry.key in playedVideos,
                                    isLastPlayed = PlayerMath.isLastPlayedVideo(
                                        entry.key, entry.isVideo, focusedMedia?.key
                                    ),
                                    isFocused = entry.key == focusedMedia?.key,
                                    onClick = {
                                        if (selectionMode) onSelect(entry) else {
                                            saveScrollPosition()
                                            onOpen(entry)
                                        }
                                    },
                                    onLongPress = { onSelect(entry) },
                                    onSelect = { onSelect(entry) }
                                )
                            }
                        }
                    }
                }
                visibleMedia.isEmpty() ->
                    EmptyGallery(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), "目前沒有符合條件的照片或影片")
                else -> {
                    Box(Modifier.fillMaxSize()) {
                        LazyVerticalGrid(
                            columns = GridCells.Fixed(gridColumns),
                            state = gridState,
                            modifier = Modifier.fillMaxSize().padding(end = 18.dp),
                            contentPadding = PaddingValues(
                                start = 7.dp, end = 2.dp, top = 4.dp, bottom = 7.dp),
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            mediaItems(visibleMedia, dateHeaders) { entry ->
                                MediaTile(
                                    entry = entry, listMode = listMode,
                                    imageLoader = galleryLoader,
                                    selectionMode = selectionMode,
                                    checked = entry.key in selected,
                                    favorite = entry.key in favorites,
                                    hasBeenPlayed = entry.key in playedVideos,
                                    isLastPlayed = PlayerMath.isLastPlayedVideo(
                                        entry.key, entry.isVideo, focusedMedia?.key
                                    ),
                                    isFocused = entry.key == focusedMedia?.key,
                                    onClick = {
                                        if (selectionMode) onSelect(entry) else {
                                            saveScrollPosition()
                                            onOpen(entry)
                                        }
                                    },
                                    onLongPress = { onSelect(entry) },
                                    onSelect = { onSelect(entry) }
                                )
                            }
                        }
                        if (visibleMedia.size > if (listMode) 8 else 21) {
                            GridFastScroll(
                                gridState, visibleMedia.size + dateHeaders.size,
                                modifier = Modifier.align(Alignment.CenterEnd)
                                    .fillMaxHeight().width(20.dp)
                            )
                        }
                    }
                }
            }
            }
        }
        // Allocate room for feedback instead of covering the grid or system navigation.
        SnackbarHost(hostState = snackbar,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp))
        // Deliberately NO bottom bulk-action strip. All actions live in the top-right menu.
    }
}

/** Asks for a folder name; "a/b" makes nested folders. */
@Composable
private fun NewFolderDialog(confirm: String, onDismiss: () -> Unit, onCreate: (String) -> Unit) {
    var name by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("新增資料夾") },
        text = {
            OutlinedTextField(value = name, onValueChange = { name = it },
                singleLine = true, label = { Text("資料夾名稱") })
        },
        confirmButton = {
            TextButton(enabled = FolderNavigation.normalize(name).isNotBlank(),
                onClick = { onCreate(name) }) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}

private fun galleryIsEmpty(items: List<LocalMedia>) = items.isEmpty()

const val DATE_GROUP_SORT = "日期分組"

/** Media tiles, with a full-width day header before each day when [headers] is not empty. */
private fun androidx.compose.foundation.lazy.grid.LazyGridScope.mediaItems(
    media: List<LocalMedia>,
    headers: List<DateGroups.Header>,
    tile: @Composable (LocalMedia) -> Unit
) {
    if (headers.isEmpty()) {
        items(media, key = { it.key }) { tile(it) }
        return
    }
    headers.forEachIndexed { i, header ->
        val end = headers.getOrNull(i + 1)?.firstIndex ?: media.size
        item(key = "date:${header.key}", span = { GridItemSpan(maxLineSpan) }) {
            Text(header.label, color = Color.White, fontWeight = FontWeight.SemiBold,
                fontSize = 17.sp,
                modifier = Modifier.padding(start = 4.dp, top = 14.dp, bottom = 4.dp))
        }
        items(media.subList(header.firstIndex, end), key = { it.key }) { tile(it) }
    }
}

/** Root › level › level; the current level is white, the rest are links. */
@Composable
private fun FolderBreadcrumbs(
    current: String, onNavigate: (String) -> Unit, modifier: Modifier = Modifier,
    rootName: String = "內部儲存空間", top: String = ""
) {
    val crumbs = FolderNavigation.breadcrumbs(current, rootName, top)
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        crumbs.forEachIndexed { index, crumb ->
            val last = index == crumbs.lastIndex
            if (index > 0) {
                Icon(Icons.Default.ChevronRight, null, tint = UiColors.Subtle,
                    modifier = Modifier.size(16.dp))
            }
            Text(
                crumb.name,
                color = if (last) Color.White else UiColors.Mint,
                fontWeight = if (last) FontWeight.SemiBold else FontWeight.Medium,
                fontSize = 14.sp,
                maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(6.dp))
                    .clickable(enabled = !last) { onNavigate(crumb.path) }
                    .padding(horizontal = 5.dp, vertical = 6.dp)
            )
        }
    }
}

@Composable
private fun EmptyGallery(modifier: Modifier, text: String) {
    Box(modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        Column(Modifier.fillMaxWidth().background(UiColors.Panel, RoundedCornerShape(20.dp))
            .padding(30.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Default.Collections, null, tint = UiColors.Subtle,
                modifier = Modifier.size(60.dp))
            Spacer(Modifier.height(14.dp))
            Text(text, color = UiColors.Subtle)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MediaTile(
    entry: LocalMedia,
    listMode: Boolean,
    imageLoader: ImageLoader,
    selectionMode: Boolean,
    checked: Boolean,
    favorite: Boolean,
    hasBeenPlayed: Boolean,
    isLastPlayed: Boolean,
    /** The video or photo looked at last. */
    isFocused: Boolean,
    onClick: () -> Unit,
    onLongPress: () -> Unit,
    onSelect: () -> Unit
) {
    val context = LocalContext.current
    // Clear mark on the video or photo looked at last: thick mint frame, no text.
    // Fade in once when it appears; do not blink continuously or cover the thumbnail.
    var focused by remember(entry.key) { mutableStateOf(false) }
    LaunchedEffect(isFocused, selectionMode) {
        focused = isFocused && !selectionMode
    }
    val focusAlpha by animateFloatAsState(
        targetValue = if (focused) 1f else 0f,
        animationSpec = tween(durationMillis = 420),
        label = "last-played-hover"
    )
    val hoverShape = RoundedCornerShape(if (listMode) 11.dp else 9.dp)
    val hoverLift = Modifier.graphicsLayer {
        translationY = -1.5.dp.toPx() * focusAlpha
        shadowElevation = 10.dp.toPx() * focusAlpha
        shape = hoverShape
        clip = false
    }
    val hoverOutline = Modifier.border(
        3.dp, UiColors.Mint.copy(alpha = focusAlpha), hoverShape
    )
    val hoverA11y = if (isLastPlayed) {
        Modifier.semantics { stateDescription = "最後播放的影片" }
    } else if (isFocused) {
        Modifier.semantics { stateDescription = "最後看的照片" }
    } else Modifier
    val picture: @Composable () -> Unit = {
        Box(
            Modifier.then(if (listMode) Modifier.size(96.dp) else Modifier.fillMaxSize())
                .clip(RoundedCornerShape(if (listMode) 10.dp else 8.dp))
                .background(UiColors.PanelLight)
        ) {
            // Cloud backups: cached thumbnail made by CloudThumbs (never the whole video).
            val cloudThumb = if (CloudDrive.isCloud(entry)) {
                produceState(CloudThumbs.cached(context, entry), entry.key) {
                    if (value == null) value = CloudThumbs.load(context, entry)
                    if (value == null && !isOnline(context)) {
                        // Offline: filled in by itself once there is a network again.
                        while (!isOnline(context)) delay(3_000)
                        value = CloudThumbs.load(context, entry)
                    }
                }.value
            } else null
            // Videos on the phone: a saved frame that is not black. The video itself is
            // decoded only if no frame could be saved.
            val localThumb: Any? = if (!CloudDrive.isCloud(entry) && entry.isVideo) {
                produceState<Any?>(VideoFrames.cached(context, entry), entry.key) {
                    if (value == null) value = VideoFrames.load(context, entry) ?: entry.uri
                }.value
            } else entry.uri
            if (CloudDrive.isCloud(entry) && cloudThumb == null) {
                Icon(if (entry.isVideo) Icons.Default.Movie else Icons.Default.Image, null,
                    tint = UiColors.Subtle.copy(alpha = .5f),
                    modifier = Modifier.align(Alignment.Center).size(30.dp))
            }
            AsyncImage(
                model = if (CloudDrive.isCloud(entry)) {
                    ImageRequest.Builder(context).data(cloudThumb).crossfade(true).build()
                } else ImageRequest.Builder(context).data(localThumb).crossfade(false).build(),
                imageLoader = imageLoader,
                contentDescription = entry.name, modifier = Modifier.fillMaxSize(),
                contentScale = androidx.compose.ui.layout.ContentScale.Crop
            )
            if (checked) {
                Box(Modifier.fillMaxSize().background(UiColors.Lavender.copy(alpha = .22f)))
            }
            if (selectionMode) {
                IconButton(
                    onClick = onSelect,
                    modifier = Modifier.align(Alignment.TopStart).size(34.dp)
                ) {
                    Icon(
                        if (checked) Icons.Default.CheckCircle
                        else Icons.Default.RadioButtonUnchecked,
                        if (checked) "取消選取" else "選取媒體",
                        tint = if (checked) UiColors.Mint else Color.White,
                        modifier = Modifier.size(23.dp)
                    )
                }
            }
            if (favorite) {
                Icon(
                    Icons.Default.Favorite, "已收藏",
                    tint = Color(0xFFFF9DBA),
                    modifier = Modifier.align(Alignment.TopEnd)
                        .padding(5.dp).size(15.dp)
                )
            }
            if (entry.isVideo && !hasBeenPlayed && !selectionMode) {
                // Minimal red N in the corner. No ribbon, background or animation.
                Text(
                    "N",
                    modifier = Modifier.align(Alignment.TopStart)
                        .padding(start = 6.dp, top = 3.dp),
                    color = Color(0xFFE95C66),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
            if (entry.isVideo) {
                // Only the duration in the bottom-right corner. No size badge
                // across the thumbnail; a soft, translucent backing preserves video.
                Text(
                    PlayerMath.durationLabel(entry.durationMs),
                    color = Color.White.copy(alpha = .88f),
                    fontSize = 10.sp,
                    maxLines = 1,
                    modifier = Modifier.align(Alignment.BottomEnd)
                        .padding(3.dp)
                        .background(Color.Black.copy(alpha = .36f), RoundedCornerShape(4.dp))
                        .padding(horizontal = 3.dp, vertical = 1.dp)
                )
            }
        }
    }
    if (listMode) {
        Row(
            Modifier.fillMaxWidth()
                .then(hoverLift)
                .clip(RoundedCornerShape(11.dp))
                .background(UiColors.Panel)
                .background(UiColors.Mint.copy(alpha = .18f * focusAlpha))
                .then(hoverOutline)
                .then(hoverA11y)
                .combinedClickable(onClick = onClick, onLongClick = onLongPress)
                .padding(5.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            picture()
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(entry.name, maxLines = 2,
                    color = if (focused) UiColors.Mint else Color.White,
                    fontWeight = if (focused) FontWeight.Bold else null,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(4.dp))
                Text(
                    if (entry.isVideo) "${entry.folder}  ·  ${readableSize(entry.size)}"
                    else entry.folder,
                    color = UiColors.Subtle, maxLines = 1,
                    style = MaterialTheme.typography.labelSmall,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    } else {
        Box(
            Modifier.fillMaxWidth().aspectRatio(.95f)
                .then(hoverLift)
                .clip(RoundedCornerShape(9.dp))
                .then(hoverOutline)
                .then(hoverA11y)
                .combinedClickable(onClick = onClick, onLongClick = onLongPress)
        ) {
            picture()
        }
    }
}

@Composable
private fun GridFastScroll(
    state: androidx.compose.foundation.lazy.grid.LazyGridState, count: Int, modifier: Modifier
) {
    val scope = rememberCoroutineScope()
    BoxWithConstraints(modifier, contentAlignment = Alignment.TopCenter) {
        val height = maxHeight
        val trackPx = with(androidx.compose.ui.platform.LocalDensity.current) { height.toPx() }
        val thumbHeight = 54.dp
        val thumbHeightPx = with(androidx.compose.ui.platform.LocalDensity.current) { thumbHeight.toPx() }
        val fraction by remember(state, count) {
            derivedStateOf {
                val visible = state.layoutInfo.visibleItemsInfo.size.coerceAtLeast(1)
                (state.firstVisibleItemIndex.toFloat() / (count - visible).coerceAtLeast(1)).coerceIn(0f, 1f)
            }
        }
        var pointer by remember { mutableFloatStateOf(0f) }
        Box(Modifier.fillMaxHeight().width(22.dp)
            .pointerInput(count, trackPx) {
                detectDragGestures(
                    onDragStart = { pos ->
                        pointer = pos.y
                        val target = ((pointer / trackPx) * (count - 1)).roundToInt()
                            .coerceIn(0, count - 1)
                        scope.launch { state.scrollToItem(target) }
                    },
                    onDrag = { change, delta ->
                        change.consume()
                        pointer = (pointer + delta.y).coerceIn(0f, trackPx)
                        val target = ((pointer / trackPx) * (count - 1)).roundToInt()
                            .coerceIn(0, count - 1)
                        scope.launch { state.scrollToItem(target) }
                    }
                )
            }, contentAlignment = Alignment.TopCenter) {
            Box(Modifier.fillMaxHeight().width(3.dp).background(
                UiColors.Subtle.copy(alpha = .24f), CircleShape))
            Box(Modifier.offset(y = (height - thumbHeight) * fraction)
                .width(9.dp).height(thumbHeight).background(UiColors.Mint, CircleShape))
        }
    }
}

@Composable
fun FolderDestinationDialog(
    folders: List<String>, operation: String, entries: List<LocalMedia>,
    /** Browse Google Drive folders ([folders]) instead of the phone's storage. */
    cloud: Boolean = false,
    /** Set when a whole folder is moved or copied: its path. The top level is then allowed too. */
    movedFolder: String? = null,
    onDismiss: () -> Unit, onApply: (String) -> Unit
) {
    val context = LocalContext.current
    val defaults = if (cloud) emptyList() else listOf("DCIM/Camera", "Movies", "Movies/MyPlayer",
        "Pictures", "Pictures/MyPlayer", "Download")
    var created by remember { mutableStateOf(emptyList<String>()) }
    val choices = (defaults + folders + created).distinct().sorted()
    // Open where the selected files already are, like a file explorer.
    var destination by remember(operation) {
        mutableStateOf((movedFolder?.let { FolderNavigation.parent(it) }
            ?: FolderNavigation.normalize(entries.firstOrNull()?.relativePath.orEmpty()))
            .ifBlank { if (cloud) "" else if (operation == "移動") "Movies/MyPlayer" else "Pictures/MyPlayer" })
    }
    // Re-check "All files access" when returning from Android settings.
    // Drive has no such limit: every folder is a valid destination.
    var allFiles by remember { mutableStateOf(cloud || MediaOperations.hasAllFilesAccess()) }
    var resumeTick by remember { mutableIntStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                allFiles = cloud || MediaOperations.hasAllFilesAccess()
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val browsing = FolderNavigation.normalize(destination)
    val subfolders = remember(choices, browsing, allFiles, resumeTick) {
        val known = FolderNavigation.children(choices, browsing).map { it.name }
        val real = if (allFiles && !cloud) runCatching { MediaOperations.listDirectories(browsing) }
            .getOrDefault(emptyList()) else emptyList()
        (known + real).distinct().sortedWith(String.CASE_INSENSITIVE_ORDER)
    }
    val actualTargets = remember(destination, entries) {
        entries.map { entry -> entry.isVideo to MediaOperations.cleanFolder(destination, entry.isVideo) }
            .distinct()
    }
    // With all-files access the files go exactly where the user is browsing.
    val redirected = !allFiles && actualTargets.any { (_, actual) ->
        actual.trimEnd('/') != browsing
    }
    var newFolderOpen by remember { mutableStateOf(false) }
    val verb = if (operation == "移動") "移到這裡" else "複製到這裡"

    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(Modifier.fillMaxSize(), color = UiColors.Background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                // Title bar
                Row(Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onDismiss) { Icon(Icons.Default.Close, "取消", tint = Color.White) }
                    Text(if (movedFolder != null) "$operation「${movedFolder.substringAfterLast('/')}」到…"
                        else "$operation${entries.singleOrNull()?.let { "「${it.name}」" } ?: " ${entries.size} 個項目"}到…", color = Color.White,
                        fontWeight = FontWeight.SemiBold, fontSize = 18.sp,
                        modifier = Modifier.weight(1f), maxLines = 1)
                    IconButton(onClick = { newFolderOpen = true }) {
                        Icon(Icons.Default.CreateNewFolder, "新增資料夾", tint = UiColors.Mint)
                    }
                }
                // Address bar: storage icon + clickable path
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 10.dp)
                        .clip(RoundedCornerShape(10.dp)).background(UiColors.Panel)
                        .padding(start = 10.dp, end = 4.dp, top = 2.dp, bottom = 2.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(if (cloud) Icons.Default.Cloud else Icons.Default.PhoneAndroid, null, tint = UiColors.Subtle,
                        modifier = Modifier.size(18.dp))
                    val crumbScroll = rememberScrollState()
                    LaunchedEffect(browsing) { crumbScroll.scrollTo(crumbScroll.maxValue) }
                    FolderBreadcrumbs(
                        current = browsing,
                        onNavigate = { destination = it },
                        rootName = if (cloud) "Google 雲端" else "內部儲存空間",
                        modifier = Modifier.weight(1f).horizontalScroll(crumbScroll)
                    )
                }
                if (!allFiles) {
                    Row(
                        Modifier.fillMaxWidth().padding(10.dp)
                            .clip(RoundedCornerShape(10.dp)).background(Color(0x33FFD18A))
                            .padding(start = 12.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("要把影片放在 Movies 以外（Download、自建資料夾等），請開啟「所有檔案存取權」。",
                            color = Color(0xFFFFD18A), style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = {
                            val app = android.content.Intent(
                                android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                android.net.Uri.parse("package:${context.packageName}"))
                            runCatching { context.startActivity(app) }.onFailure {
                                runCatching { context.startActivity(android.content.Intent(
                                    android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                            }
                        }) { Text("開啟", color = UiColors.Mint) }
                    }
                } else Spacer(Modifier.height(8.dp))
                // Folder list
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    if (browsing.isNotEmpty()) {
                        item(key = "up") {
                            Row(Modifier.fillMaxWidth()
                                .clickable { destination = FolderNavigation.parent(browsing) }
                                .padding(horizontal = 18.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.DriveFolderUpload, null, tint = UiColors.Subtle,
                                    modifier = Modifier.size(28.dp))
                                Spacer(Modifier.width(16.dp))
                                Text("上一層", color = UiColors.Subtle, fontSize = 16.sp)
                            }
                        }
                    }
                    items(subfolders, key = { it }) { name ->
                        Row(Modifier.fillMaxWidth()
                            .clickable { destination = if (browsing.isEmpty()) name else "$browsing/$name" }
                            .padding(horizontal = 18.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Default.Folder, null, tint = Color(0xFFFFC857),
                                modifier = Modifier.size(28.dp))
                            Spacer(Modifier.width(16.dp))
                            Text(name, color = Color.White, fontSize = 16.sp, maxLines = 1,
                                overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                            Icon(Icons.Default.ChevronRight, null, tint = UiColors.Subtle)
                        }
                        HorizontalDivider(Modifier.padding(start = 62.dp), color = UiColors.Panel)
                    }
                    if (subfolders.isEmpty()) {
                        item(key = "none") {
                            Text("此資料夾沒有子資料夾，可直接${verb}，或按右上角新增資料夾。",
                                color = UiColors.Subtle, style = MaterialTheme.typography.bodySmall,
                                modifier = Modifier.padding(20.dp))
                        }
                    }
                }
                // Bottom bar: final location + actions
                Column(Modifier.fillMaxWidth().background(UiColors.Panel).padding(14.dp)) {
                    if (allFiles) {
                        Text("目的地：${if (cloud) "Google 雲端" else "內部儲存空間"}/${browsing}", color = UiColors.Mint,
                            style = MaterialTheme.typography.bodySmall, maxLines = 2,
                            overflow = TextOverflow.Ellipsis)
                    } else {
                        actualTargets.forEach { (video, path) ->
                            Text("${if (video) "影片" else "照片"}目的地：$path",
                                color = if (redirected) Color(0xFFFFD18A) else UiColors.Mint,
                                style = MaterialTheme.typography.bodySmall, maxLines = 2,
                                overflow = TextOverflow.Ellipsis)
                        }
                        if (redirected) {
                            Text("未開啟所有檔案存取權，Android 只允許放在媒體資料夾，已自動改放上方位置。",
                                color = Color(0xFFFFD18A), style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = onDismiss) { Text("取消") }
                        Spacer(Modifier.width(8.dp))
                        Button(enabled = browsing.isNotBlank() || (allFiles && !cloud) || movedFolder != null,
                            onClick = { onApply(browsing) }) { Text(verb) }
                    }
                }
            }
        }
    }

    if (newFolderOpen) NewFolderDialog("建立並進入", { newFolderOpen = false }) { name ->
        val path = if (cloud) FolderNavigation.storable("$browsing/$name")
            else FolderNavigation.normalize("$browsing/$name")
        // Drive folders are made together with the move/copy itself.
        if (allFiles && !cloud) runCatching {
            java.io.File(MediaOperations.storageRoot(), path).mkdirs()
        }
        created = created + path
        destination = path
        newFolderOpen = false
    }
}

fun readableSize(size: Long): String = when {
    size >= 1_073_741_824L -> "%.1f GB".format(size / 1_073_741_824.0)
    size >= 1_048_576L -> "%.1f MB".format(size / 1_048_576.0)
    size >= 1024 -> "%.1f KB".format(size / 1024.0)
    else -> "$size B"
}

private object GalleryImages {
    @Volatile private var loader: ImageLoader? = null
    fun loader(context: android.content.Context): ImageLoader = loader ?: synchronized(this) {
        loader ?: ImageLoader.Builder(context.applicationContext)
            .components { add(VideoFrameDecoder.Factory()) }.build().also { loader = it }
    }
}
