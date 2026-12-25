package dev.buyolitsez.b2player

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * Dragging a row of the queue. The row leaves an empty place in the list, and its picture is drawn over the list
 * under the finger. Near an edge the list scrolls a bit on every frame, and the empty place follows the picture.
 * The queue itself changes once, when the row is let go: with the whole library queued every change is slow.
 */
class QueueDrag(private val list: LazyListState, private val scope: CoroutineScope, private val maxSpeed: Float, private val onMove: (from: Int, to: Int) -> Unit) {
    /** The held row's index in the queue, -1 when none is held, and the place it is over. */
    var from by mutableIntStateOf(-1)
        private set
    private var to by mutableIntStateOf(-1)
    /** The top of the picture, in px from the top of the list. */
    var top by mutableFloatStateOf(0f)
        private set
    /** False while the row let go slides into its place. */
    var pulled by mutableStateOf(false)
        private set

    private var key: Any? = null
    private var height = 0
    private var finger = 0f
    private var highest = 0f
    private var lowest = 0f
    private var edgeTime = 0f

    private fun held() = list.layoutInfo.visibleItemsInfo.find { it.key == key }

    /** The index in the queue of the row shown at [place]. */
    fun rowAt(place: Int) = when {
        from < 0 -> place
        place == to -> from
        place in from until to -> place + 1
        place in to + 1..from -> place - 1
        else -> place
    }

    fun start(row: Int, rowKey: Any) {
        if (from >= 0) return
        val item = list.layoutInfo.visibleItemsInfo.find { it.key == rowKey } ?: return
        key = rowKey; height = item.size
        finger = item.offset.toFloat(); highest = finger; lowest = finger; top = finger; edgeTime = 0f
        from = row; to = row; pulled = true
    }

    fun drag(dy: Float) {
        if (!pulled) return
        finger += dy
        highest = minOf(highest, finger); lowest = maxOf(lowest, finger)
        top = finger.coerceIn(0f, (list.layoutInfo.viewportSize.height - height).toFloat().coerceAtLeast(0f))
    }

    /** One frame, [s] seconds after the last one: scrolls near an edge and moves the empty place under the picture. */
    fun frame(s: Float, rows: Int) {
        // From 0 a row away from the edge to 1 at it. A row picked up there scrolls only once it is pulled to the edge.
        val up = minOf(height - finger, lowest - finger) / height
        val down = minOf(finger + 2 * height - list.layoutInfo.viewportSize.height, finger - highest) / height
        val pull = if (up > down) -up.coerceIn(0f, 1f) else down.coerceIn(0f, 1f)
        // Held at the edge for longer than a second, the list speeds up, to get through a long queue.
        edgeTime = if (pull == 0f) 0f else edgeTime + s
        if (pull != 0f) list.dispatchRawDelta(pull * maxSpeed * edgeTime.coerceIn(1f, 4f) * s)

        val head = (held() ?: return).index - to
        val middle = top + height / 2
        val over = list.layoutInfo.visibleItemsInfo.find { middle >= it.offset && middle < it.offset + it.size } ?: return
        val place = (over.index - head).coerceIn(0, rows - 1)
        if (place == to) return
        to = place
        // Else the list would follow the row at its top when that one changes places.
        list.requestScrollToItem(list.firstVisibleItemIndex, list.firstVisibleItemScrollOffset)
    }

    fun stop() {
        if (!pulled) return
        pulled = false
        scope.launch {
            try {
                held()?.let { animate(top, it.offset.toFloat(), animationSpec = tween(120)) { v, _ -> top = v } }
            } finally {
                val row = from
                from = -1
                if (to != row) onMove(row, to)
            }
        }
    }
}

/** [ids] is the queue: when it changes by itself, the row is let go where it was. */
@Composable
fun rememberQueueDrag(list: LazyListState, ids: List<String>, onMove: (from: Int, to: Int) -> Unit): QueueDrag {
    val scope = rememberCoroutineScope()
    val speed = with(LocalDensity.current) { 750.dp.toPx() }
    val drag = remember(ids) { QueueDrag(list, scope, speed, onMove) }
    LaunchedEffect(drag, drag.pulled) {
        var last = withFrameNanos { it }
        while (drag.pulled) withFrameNanos { now ->
            drag.frame(((now - last) / 1e9f).coerceAtMost(0.05f), ids.size)
            last = now
        }
    }
    return drag
}

/** Takes the row [row] as soon as the finger moves, for its handle. */
fun Modifier.dragQueueRow(drag: QueueDrag, row: Int, key: Any) = pointerInput(drag, row) {
    detectVerticalDragGestures({ drag.start(row, key) }, { drag.stop() }, { drag.stop() }) { change, dy -> change.consume(); drag.drag(dy) }
}

/** Takes the row [row] by a long press anywhere but its handle; [onStart] gives the buzz that says it is held. */
fun Modifier.longPressDragQueueRow(drag: QueueDrag, row: Int, key: Any, onStart: () -> Unit) = pointerInput(drag, row) {
    var held = false
    fun stop() { if (held) drag.stop() }
    detectDragGesturesAfterLongPress({ held = it.x > DragHandleWidth.toPx(); if (held) { onStart(); drag.start(row, key) } }, ::stop, ::stop) { change, d ->
        if (held) { change.consume(); drag.drag(d.y) }
    }
}
