package com.jimmy0933.myplayer

import androidx.compose.foundation.gestures.ScrollableState
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.verticalDrag
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange

/** What [RowDrag] needs to know of a list or of a grid with full-width rows. */
internal interface DragList {
    class Row(val key: Any, val index: Int, val offset: Int, val size: Int)

    val rows: List<Row>
    val start: Int
    val end: Int
    val firstIndex: Int
    val scroll: ScrollableState
    /** Keeps the scroll position although the first row changes. */
    fun stay()

    class OfList(private val list: LazyListState) : DragList {
        override val rows get() = list.layoutInfo.visibleItemsInfo.map { Row(it.key, it.index, it.offset, it.size) }
        override val start get() = list.layoutInfo.viewportStartOffset
        override val end get() = list.layoutInfo.viewportEndOffset
        override val firstIndex get() = list.firstVisibleItemIndex
        override val scroll get() = list
        override fun stay() = list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
    }

    class OfGrid(private val grid: LazyGridState) : DragList {
        override val rows get() = grid.layoutInfo.visibleItemsInfo
            .map { Row(it.key, it.index, it.offset.y, it.size.height) }
        override val start get() = grid.layoutInfo.viewportStartOffset
        override val end get() = grid.layoutInfo.viewportEndOffset
        override val firstIndex get() = grid.firstVisibleItemIndex
        override val scroll get() = grid
        override fun stay() = grid.requestScrollToItem(grid.firstVisibleItemIndex, grid.firstVisibleItemScrollOffset)
    }
}

/**
 * Drag-and-drop state of a list whose rows have the keys in [order]. The dragged row
 * follows the finger and changes places with a neighbour once it covers that row's middle.
 */
internal class RowDrag(private val list: DragList) {
    var order by mutableStateOf(emptyList<String>())
    var dragged by mutableStateOf<String?>(null)
        private set
    /** Where the dragged row's top should be in the list's viewport. */
    private var top by mutableFloatStateOf(0f)
    private var byHandle = false
    private var travel = 0f
    /** False if the last drag was only a long press. */
    val moved: Boolean get() = travel > 24f

    private fun info(key: String) = list.rows.firstOrNull { it.key == key }

    /** Distance between the row's place in the list and the finger. */
    fun shift(key: String): Float =
        if (key != dragged) 0f else info(key)?.let { top - it.offset } ?: 0f

    /** False if a drag is already going on (handle and long press overlap). */
    fun start(key: String, handle: Boolean): Boolean {
        if (dragged != null) return false
        top = (info(key) ?: return false).offset.toFloat()
        byHandle = handle
        travel = 0f
        dragged = key
        return true
    }

    fun drag(delta: Float, handle: Boolean) {
        if (dragged == null || handle != byHandle) return
        top += delta
        travel += kotlin.math.abs(delta)
        swap()
    }

    /** True if this ended the current drag. */
    fun end(handle: Boolean): Boolean {
        if (dragged == null || handle != byHandle) return false
        dragged = null
        return true
    }

    /** The list went away during a drag. */
    fun cancel() { dragged = null }

    private fun swap() {
        val key = dragged ?: return
        val own = info(key) ?: return
        val from = order.indexOf(key)
        val bottom = top + own.size
        val target = list.rows.filter { it.key != key }.firstOrNull {
            val at = order.indexOf(it.key)
            val middle = it.offset + it.size / 2f
            at >= 0 && if (at > from) it.offset > own.offset && bottom > middle
                else it.offset < own.offset && top < middle
        } ?: return
        // The list otherwise scrolls along with its first visible row.
        if (list.firstIndex == own.index || list.firstIndex == target.index) list.stay()
        order = order.toMutableList().apply { add(order.indexOf(target.key), removeAt(from)) }
    }

    /** Scrolls while the dragged row is held against the top or bottom edge. */
    suspend fun autoScroll() {
        while (dragged != null) {
            withFrameNanos { }
            val size = dragged?.let(::info)?.size ?: continue
            val step = when {
                top < list.start -> -12f
                top + size > list.end -> 12f
                else -> 0f
            }
            if (step != 0f && list.scroll.scrollBy(step) != 0f) swap()
        }
    }
}

/** Drags the row [key] after a long press anywhere on it. */
internal fun Modifier.dragByLongPress(key: String, drag: RowDrag, onStart: (Boolean) -> Unit,
                                      onEnd: (Boolean) -> Unit): Modifier = pointerInput(key) {
    detectDragGesturesAfterLongPress(
        onDragStart = { onStart(false) }, onDragEnd = { onEnd(false) }, onDragCancel = { onEnd(false) }
    ) { change, amount -> change.consume(); drag.drag(amount.y, false) }
}

/** Drags the row [key] at once, by its handle. */
internal fun Modifier.dragByHandle(key: String, drag: RowDrag, onStart: (Boolean) -> Unit,
                                   onEnd: (Boolean) -> Unit): Modifier = pointerInput(key) {
    awaitEachGesture {
        val down = awaitFirstDown()
        down.consume()
        onStart(true)
        try {
            verticalDrag(down.id) { change ->
                drag.drag(change.positionChange().y, true)
                change.consume()
            }
        } finally {
            onEnd(true)
        }
    }
}
