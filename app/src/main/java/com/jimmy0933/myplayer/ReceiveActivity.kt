package com.jimmy0933.myplayer

import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Stores files that My Player on the other side of the phone hands over; see [OtherSpace]. */
class ReceiveActivity : ComponentActivity() {
    private var current by mutableIntStateOf(0)
    private var fraction by mutableFloatStateOf(0f)
    private var stopping by mutableStateOf(false)
    private var work: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AppLog.init(this)
        val offers = OtherSpace.offers(intent)
        if (offers.isEmpty()) {
            AppLog.w("OtherSpace", "收到的內容不完整，未處理")
            finish()
            return
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = UiColors.Lavender)) {
                BackHandler { stop() }
                Column(Modifier.fillMaxSize().background(UiColors.Background).padding(32.dp),
                    Arrangement.spacedBy(16.dp, Alignment.CenterVertically), Alignment.CenterHorizontally) {
                    Text("正在接收 ${current + 1} / ${offers.size}", color = Color.White,
                        style = MaterialTheme.typography.titleLarge)
                    LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
                    Text("完成前請不要離開這個畫面", color = Color.White.copy(alpha = .7f))
                    TextButton(onClick = { stop() }, enabled = !stopping) { Text("停止") }
                }
            }
        }
        work = lifecycleScope.launch { receive(offers) }
    }

    /** Files that are already complete are still reported. */
    private fun stop() {
        stopping = true
        work?.cancel()
    }

    private suspend fun receive(offers: List<OtherSpace.Offer>) {
        val received = mutableListOf<String>()
        val errors = mutableListOf<String>()
        try {
            withContext(Dispatchers.IO) {
                offers.forEachIndexed { index, offer ->
                    current = index
                    fraction = 0f
                    try {
                        OtherSpace.receive(this@ReceiveActivity, offer) { copied ->
                            if (offer.size > 0) fraction = (copied.toFloat() / offer.size).coerceIn(0f, 1f)
                        }
                        received += offer.key
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLog.e("OtherSpace", "接收失敗：${AppLog.file(offer.name)}", e)
                        errors += e.message ?: e.javaClass.simpleName
                    }
                }
            }
        } catch (e: CancellationException) {
            errors += "已停止"
        }
        AppLog.i("OtherSpace", "接收 ${offers.size} 個，完成 ${received.size} 個")
        setResult(RESULT_OK, Intent().putExtra(OtherSpace.RECEIVED, received.toTypedArray())
            .putExtra(OtherSpace.ERROR, errors.distinct().take(3).joinToString("；")))
        if (!isFinishing) {
            Toast.makeText(this, "已接收 ${received.size} / ${offers.size} 個", Toast.LENGTH_LONG).show()
            finish()
        }
    }
}
