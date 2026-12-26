package com.jimmy0933.myplayer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Shows the debug log inside the app, newest entry first. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LogScreen(onCopy: () -> Unit, onDismiss: () -> Unit) {
    var filter by remember { mutableStateOf("全部") }
    var reload by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }
    var entries by remember { mutableStateOf<List<LogEntry>?>(null) }
    LaunchedEffect(reload) {
        entries = withContext(Dispatchers.IO) { LogEntry.parse(AppLog.text()).asReversed() }
    }
    val shown = remember(entries, filter) {
        entries.orEmpty().filter {
            when (filter) {
                "錯誤與警告" -> it.level != 'I'
                "播放" -> it.area == "Player" || it.area == "Prefetch"
                else -> true
            }
        }
    }
    Dialog(onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = UiColors.Background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                SettingsTopBar("除錯紀錄", onDismiss) {
                    IconButton(onClick = { copied = false; reload++ }) {
                        Icon(Icons.Default.Refresh, "重新整理", tint = Color.White)
                    }
                    IconButton(onClick = { onCopy(); copied = true }) {
                        Icon(if (copied) Icons.Default.Check else Icons.Default.ContentCopy,
                            if (copied) "已複製" else "複製全部",
                            tint = if (copied) UiColors.Mint else Color.White)
                    }
                }
                Row(Modifier.padding(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("全部", "錯誤與警告", "播放").forEach { name ->
                        FilterChip(selected = filter == name, onClick = { filter = name },
                            label = { Text(name) })
                    }
                }
                if (shown.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(if (entries == null) "讀取中…" else "沒有紀錄", color = UiColors.Subtle)
                    }
                } else LazyColumn(Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(shown) { entry -> LogRow(entry) }
                }
            }
        }
    }
}

@Composable
private fun LogRow(entry: LogEntry) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp))
        .background(UiColors.Panel).padding(horizontal = 12.dp, vertical = 8.dp)) {
        Text("${entry.time}  ${entry.area}", fontSize = 11.sp, color = when (entry.level) {
            'E' -> SettingsColors.Danger
            'W' -> SettingsColors.Warning
            else -> UiColors.Subtle
        })
        SelectionContainer {
            Text(entry.message, color = Color.White, fontSize = 13.sp, lineHeight = 18.sp)
        }
    }
}

/** One log entry; error details on the following lines belong to it. */
internal data class LogEntry(val time: String, val level: Char, val area: String, val message: String) {
    companion object {
        private val head = Regex("^(\\d\\d-\\d\\d \\d\\d:\\d\\d:\\d\\d)\\.\\d{3} ([IWE])/([^:]+): (.*)$")

        fun parse(text: String): List<LogEntry> {
            val result = mutableListOf<LogEntry>()
            var first: LogEntry? = null
            val lines = mutableListOf<String>()
            fun finish() {
                first?.let { result += it.copy(message = lines.joinToString("\n").trimEnd()) }
                lines.clear()
            }
            for (line in text.lineSequence()) {
                val match = head.find(line)
                if (match != null) {
                    finish()
                    val (time, level, area, message) = match.destructured
                    first = LogEntry(time, level[0], area, "")
                    lines += message
                } else if (first != null) lines += line
            }
            finish()
            return result
        }
    }
}
