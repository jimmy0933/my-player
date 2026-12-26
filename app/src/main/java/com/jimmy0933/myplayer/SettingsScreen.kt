package com.jimmy0933.myplayer

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties

/**
 * Full-screen settings: player look (with a live preview), cloud backup,
 * permissions, debug log and app info, grouped into cards.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsScreen(
    size: Float, opacity: Float, hideDelaySeconds: Int, bottomOffset: Float, playButton: Boolean,
    canManage: Boolean,
    cloudAccountCount: Int,
    onCopyLog: () -> Unit,
    onClearLog: () -> Unit,
    onCloudAccounts: () -> Unit,
    mainAccount: String?,
    mainStatus: String,
    /** Takes effect at once, without 儲存. */
    wifiOnly: Boolean,
    onWifiOnly: (Boolean) -> Unit,
    /** Whether the settings file is kept up to date; null before the first export. */
    settingsFileStatus: String?,
    onExportSettings: () -> Unit,
    onImportSettings: () -> Unit,
    onDismiss: () -> Unit,
    onSave: (Float, Float, Int, Float, Boolean) -> Unit,
    onRequestManage: () -> Unit
) {
    var scale by remember(size) { mutableFloatStateOf(size) }
    var hideDelay by remember(hideDelaySeconds) { mutableIntStateOf(hideDelaySeconds) }
    // Further right means more transparent; the saved value stays opacity.
    var transparency by remember(opacity) { mutableFloatStateOf(1f - opacity) }
    var playBtn by remember(playButton) { mutableStateOf(playButton) }
    var offset by remember(bottomOffset) { mutableFloatStateOf(bottomOffset) }
    var showLog by remember { mutableStateOf(false) }
    if (showLog) LogScreen(onCopyLog) { showLog = false }
    var previewProgress by remember { mutableFloatStateOf(.4f) }
    val changed = scale != size || hideDelay != hideDelaySeconds || 1f - transparency != opacity ||
        playBtn != playButton || offset != bottomOffset
    val context = LocalContext.current
    val version = remember {
        runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }
            .getOrNull().orEmpty()
    }

    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = UiColors.Background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                SettingsTopBar("設定", onDismiss) {
                    Button(
                        onClick = { onSave(scale, 1f - transparency, hideDelay, offset, playBtn) },
                        enabled = changed,
                        colors = ButtonDefaults.buttonColors(containerColor = UiColors.Mint,
                            contentColor = UiColors.Background),
                        modifier = Modifier.padding(end = 10.dp)
                    ) { Text("儲存", fontWeight = FontWeight.SemiBold) }
                }
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    // ---- Cloud ----
                    SectionLabel("Google 雲端備份")
                    SettingsCard {
                        SettingsRow(Icons.Default.Cloud, "雲端帳號管理",
                            if (cloudAccountCount == 0) "尚未新增帳號" else "$cloudAccountCount 個帳號 · 新增、排序、查看空間",
                            onClick = onCloudAccounts)
                        CardDivider()
                        SettingsRow(Icons.Default.Star, "主雲端帳號",
                            if (mainAccount == null) mainStatus else "$mainAccount\n$mainStatus",
                            onClick = onCloudAccounts)
                        CardDivider()
                        SettingsRow(Icons.Default.Wifi, "只用 Wi-Fi 備份和下載",
                            if (wifiOnly) "沒有 Wi-Fi 時暫停，連上後自動繼續" else "目前也會使用行動網路",
                            onClick = { onWifiOnly(!wifiOnly) }) {
                            Switch(checked = wifiOnly, onCheckedChange = onWifiOnly,
                                colors = SwitchDefaults.colors(checkedTrackColor = UiColors.Mint,
                                    checkedThumbColor = UiColors.Background))
                        }
                    }
                    Text("只有你選擇「備份到 Google 雲端」的檔案會上傳到雲端硬碟的「${CloudDrive.FOLDER_NAME}」資料夾。",
                        color = UiColors.Subtle, fontSize = 12.sp, lineHeight = 17.sp,
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 8.dp))

                    // ---- Settings file ----
                    SectionLabel("設定備份")
                    SettingsCard {
                        SettingsRow(Icons.Default.Upload, "匯出設定",
                            settingsFileStatus ?: "雲端帳號、收藏與播放器設定，移除 App 後仍保留",
                            onClick = onExportSettings)
                        CardDivider()
                        SettingsRow(Icons.Default.Download, "匯入設定",
                            "重新安裝或換手機後，還原匯出的設定", onClick = onImportSettings)
                    }
                    Text("存在手機的 ${SettingsFile.PLACE}。檔案含帳號 email，不含密碼與登入權杖。",
                        color = UiColors.Subtle, fontSize = 12.sp, lineHeight = 17.sp,
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 8.dp))

                    // ---- Player ----
                    SectionLabel("播放器")
                    SettingsCard {
                        // Live preview of the progress bar as it will look on a video.
                        Box(
                            Modifier.fillMaxWidth().padding(12.dp).height(150.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(androidx.compose.ui.graphics.Brush.verticalGradient(
                                    listOf(Color(0xFF2A3A5E), Color(0xFF05080F))))
                        ) {
                            Text("預覽（可拖動）", color = Color.White.copy(alpha = .6f), fontSize = 12.sp,
                                modifier = Modifier.align(Alignment.TopStart).padding(12.dp))
                            Row(
                                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                                    .padding(bottom = (offset * .35f).dp, start = 8.dp, end = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (playBtn) {
                                    Icon(Icons.Default.Pause, null,
                                        tint = Color.White.copy(alpha = PlayerMath.progressOpacity(1f - transparency)),
                                        modifier = Modifier.size(28.dp))
                                }
                                Timeline(previewProgress, { previewProgress = it }, scale, 1f - transparency,
                                    modifier = Modifier.weight(1f))
                            }
                        }
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            IconBadge(Icons.Default.Timer)
                            Spacer(Modifier.width(14.dp))
                            Column {
                                Text("進度條自動隱藏", color = Color.White, fontSize = 16.sp)
                                Text("隱藏後單點畫面即可再顯示", color = UiColors.Subtle, fontSize = 13.sp)
                            }
                        }
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
                                .padding(start = 64.dp, end = 14.dp, bottom = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            PlayerMath.progressHideDelayOptions.forEach { seconds ->
                                FilterChip(
                                    selected = hideDelay == seconds,
                                    onClick = { hideDelay = seconds },
                                    label = { Text(if (seconds == 0) "永不" else "${seconds} 秒") },
                                    colors = FilterChipDefaults.filterChipColors(
                                        selectedContainerColor = UiColors.Mint,
                                        selectedLabelColor = UiColors.Background,
                                        labelColor = UiColors.Subtle
                                    )
                                )
                            }
                        }
                        CardDivider()
                        SliderRow(Icons.Default.LineWeight, "粗細",
                            "${PlayerMath.progressThicknessDp(scale).toInt()} dp", scale, .8f..2.5f) { scale = it }
                        SliderRow(Icons.Default.Opacity, "透明度",
                            "${(transparency * 100f).toInt()}%", transparency, 0f..0.85f) { transparency = it }
                        SliderRow(Icons.Default.VerticalAlignBottom, "離底部距離",
                            "${offset.toInt()} dp", offset, 0f..PlayerMath.PROGRESS_MAX_BOTTOM_OFFSET_DP) { offset = it }
                        CardDivider()
                        SettingsRow(Icons.Default.PlayCircleOutline, "顯示播放／暫停鈕",
                            "放在進度條左邊", onClick = { playBtn = !playBtn }) {
                            Switch(checked = playBtn, onCheckedChange = { playBtn = it },
                                colors = SwitchDefaults.colors(checkedTrackColor = UiColors.Mint,
                                    checkedThumbColor = UiColors.Background))
                        }
                    }
                    TextButton(
                        onClick = {
                            scale = 1f; transparency = 1f - .72f; hideDelay = 5; offset = 0f; playBtn = false
                        },
                        modifier = Modifier.padding(start = 20.dp, top = 2.dp)
                    ) { Text("恢復播放器預設值", color = UiColors.Subtle) }

                    // ---- Permissions ----
                    SectionLabel("權限")
                    SettingsCard {
                        SettingsRow(Icons.Default.Shield, "媒體管理權限",
                            if (canManage) "刪除、移動檔案時不必再確認" else "未啟用時，刪除檔案會由 Android 再確認一次",
                            tint = if (canManage) UiColors.Mint else SettingsColors.Warning,
                            onClick = onRequestManage) {
                            StatusPill(if (canManage) "已啟用" else "未啟用",
                                if (canManage) UiColors.Mint else SettingsColors.Warning)
                        }
                    }

                    // ---- Debug ----
                    SectionLabel("問題回報")
                    SettingsCard {
                        SettingsRow(Icons.Default.Description, "查看除錯紀錄",
                            "檔案與資料夾名稱以代號顯示", tint = UiColors.Lavender,
                            onClick = { showLog = true })
                        CardDivider()
                        SettingsRow(Icons.Default.ContentCopy, "複製除錯紀錄",
                            "含裝置資訊與錯誤訊息，不含檔案名稱、帳號權杖與檔案內容", tint = UiColors.Lavender,
                            onClick = onCopyLog)
                        CardDivider()
                        SettingsRow(Icons.Default.DeleteSweep, "清除除錯紀錄",
                            tint = SettingsColors.Danger, onClick = onClearLog)
                    }

                    // ---- About ----
                    Column(Modifier.fillMaxWidth().padding(top = 28.dp, bottom = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(Modifier.size(44.dp).clip(CircleShape).background(UiColors.Mint.copy(alpha = .16f)),
                            contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.PlayArrow, null, tint = UiColors.Mint)
                        }
                        Spacer(Modifier.height(8.dp))
                        Text("My Player", color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text("版本 $version", color = UiColors.Subtle, fontSize = 12.sp,
                            textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}
