package com.jimmy0933.myplayer

/** A move, copy or delete inside Google Drive that is running now, as the progress bar shows it. */
data class CloudWork(val kind: String, val done: Int = 0, val total: Int = 0, val name: String = "") {
    /** The file being worked on counts as "n/total"; [done] ones are finished. */
    fun text(stopping: Boolean): String = when {
        stopping -> "正在停止雲端$kind，等目前這個完成…"
        total == 0 -> "雲端$kind 準備中…"
        else -> "雲端$kind ${minOf(done + 1, total)}/$total" + if (name.isEmpty()) "" else " · $name"
    }

    /** -1 = unknown, the bar then just moves. */
    val fraction: Float get() = if (total <= 1) -1f else (done.toFloat() / total).coerceIn(0f, 1f)
}
