package dev.buyolitsez.b2player

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Dragging a row of a list, in the queue and in playlists. The row leaves an empty place in the list ([DragPlace]), and
 * its picture is drawn over the list under the finger ([DraggedRow]). Near an edge the list scrolls a bit on every frame,
 * and the empty place follows the picture. [onMove] is called once, when the row is let go: with the whole library
 * queued every change is slow. The rows may change meanwhile (the next track on the computer, tracks added to the end):
 * the row stays held as long as it is among them.
 */
class RowDrag(
    private val list: LazyListState, private val scope: CoroutineScope, private val maxSpeed: Float,
    private val onMove: (from: Int, to: Int) -> Unit,
) {
    /** The held row's index, -1 when none is held, and the place it is over. */
    var from by mutableIntStateOf(-1)
        private set
    private var to by mutableIntStateOf(-1)
    /** The top of the picture, in px from the top of the list. */
    var top by mutableFloatStateOf(0f)
        private set
    /** False while the row let go slides into its place. */
    var pulled by mutableStateOf(false)
        private set

    private var keys = emptyList<String>()
    private var bottom = 0f
    private var key: String? = null
    private var height = 0
    private var finger = 0f
    private var highest = 0f
    private var lowest = 0f
    private var edgeTime = 0f

    private val end get() = list.layoutInfo.viewportSize.height - bottom

    /** The [keys] of the rows now; the last [bottom] px of the list are covered by the bars. */
    fun update(keys: List<String>, bottom: Float) {
        this.bottom = bottom
        if (keys == this.keys) return
        this.keys = keys
        if (from < 0) return
        val row = keys.indexOf(key)
        if (row >= 0) {
            // The place moves with its row, and the list with the place: off the screen the drag would end.
            val place = (row + to - from).coerceIn(keys.indices)
            Snapshot.withoutReadObservation {
                list.requestScrollToItem((list.firstVisibleItemIndex + place - to).coerceAtLeast(0), list.firstVisibleItemScrollOffset)
            }
            to = place
        } else pulled = false
        from = row
    }

    private fun held() = list.layoutInfo.visibleItemsInfo.find { it.key == key }

    /** The index of the row shown at [place]. */
    fun rowAt(place: Int) = when {
        from < 0 -> place
        place == to -> from
        place in from until to -> place + 1
        place in to + 1..from -> place - 1
        else -> place
    }

    fun start(rowKey: String) {
        val row = keys.indexOf(rowKey)
        if (from >= 0 || row < 0) return
        val item = list.layoutInfo.visibleItemsInfo.find { it.key == rowKey } ?: return
        key = rowKey; height = item.size
        finger = item.offset.toFloat(); highest = finger; lowest = finger; top = finger; edgeTime = 0f
        from = row; to = row; pulled = true
    }

    fun drag(dy: Float) {
        if (!pulled) return
        finger += dy
        highest = minOf(highest, finger); lowest = maxOf(lowest, finger)
        top = finger.coerceIn(0f, (end - height).coerceAtLeast(0f))
    }

    /** One frame, [s] seconds after the last one: scrolls near an edge and moves the empty place under the picture. */
    fun frame(s: Float) {
        val held = held() ?: return
        // From 0 a row away from the edge to 1 at it. A row picked up there scrolls only once it is pulled to the edge.
        val up = minOf(height - finger, lowest - finger) / height
        val down = minOf(finger + 2 * height - end, finger - highest) / height
        // Not past the first and the last place: the held row would leave the screen there, and that ends the drag.
        val pull = if (up > down) (if (to == 0 && held.offset >= 0) 0f else -up.coerceIn(0f, 1f))
            else if (to == keys.lastIndex && held.offset + height <= end) 0f else down.coerceIn(0f, 1f)
        // Held at the edge for longer than a second, the list speeds up, to get through a long list.
        edgeTime = if (pull == 0f) 0f else edgeTime + s
        if (pull != 0f) list.dispatchRawDelta(pull * maxSpeed * edgeTime.coerceIn(1f, 4f) * s)

        val head = (held() ?: return).index - to
        val middle = top + height / 2
        val over = list.layoutInfo.visibleItemsInfo.find { middle >= it.offset && middle < it.offset + it.size } ?: return
        val place = (over.index - head).coerceIn(keys.indices)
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
                if (row >= 0 && to != row) onMove(row, to)
            }
        }
    }
}

/** [keys] are the keys of the rows in the list, [bottom] is how much of its end the bars cover. */
@Composable
fun rememberRowDrag(list: LazyListState, keys: List<String>, bottom: Dp = 0.dp, onMove: (from: Int, to: Int) -> Unit): RowDrag {
    val scope = rememberCoroutineScope()
    val density = LocalDensity.current
    val move by rememberUpdatedState(onMove)
    val drag = remember { RowDrag(list, scope, with(density) { 750.dp.toPx() }) { from, to -> move(from, to) } }
    drag.update(keys, with(density) { bottom.toPx() })
    LaunchedEffect(drag, drag.pulled) {
        var last = withFrameNanos { it }
        while (drag.pulled) withFrameNanos { now ->
            drag.frame(((now - last) / 1e9f).coerceAtMost(0.05f))
            last = now
        }
    }
    return drag
}

/** A row in the list: invisible while it is held, and the others slide to make room for it. */
@Composable
fun LazyItemScope.DragPlace(drag: RowDrag, row: Int, content: @Composable () -> Unit) =
    Box(if (row == drag.from) Modifier.alpha(0f) else Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null)) { content() }

/** The picture of the held row; goes over the list, in a Box with it. */
@Composable
fun DraggedRow(drag: RowDrag, content: @Composable (row: Int) -> Unit) {
    if (drag.from >= 0) Box(Modifier.offset { IntOffset(0, drag.top.roundToInt()) }.shadow(8.dp).background(Gray2)) { content(drag.from) }
}

/**
 * Takes the row [key] as soon as the finger moves, for its handle. The row under it gets no tap or long press, which would
 * stop the drag. The detector leaves sideways moves alone, so they are consumed here: the list would take the finger over
 * with one, jump by all the way it has gone, and the held row would drop.
 */
fun Modifier.dragRow(drag: RowDrag, key: String) = pointerInput(drag) {
    awaitEachGesture {
        awaitFirstDown().consume()
        do { val e = awaitPointerEvent(); if (drag.pulled) e.changes.forEach { it.consume() } } while (e.changes.any { it.pressed })
    }
}.pointerInput(drag, key) {
    detectVerticalDragGestures({ drag.start(key) }, { drag.stop() }, { drag.stop() }) { change, dy -> change.consume(); drag.drag(dy) }
}

/** Takes the row [key] by a long press anywhere but its handle; [onStart] gives the buzz that says it is held. */
fun Modifier.longPressDragRow(drag: RowDrag, key: String, onStart: () -> Unit) = pointerInput(drag, key) {
    var held = false
    fun stop() { if (held) drag.stop() }
    detectDragGesturesAfterLongPress({ held = it.x > DragHandleWidth.toPx(); if (held) { onStart(); drag.start(key) } }, ::stop, ::stop) { change, d ->
        if (held) { change.consume(); drag.drag(d.y) }
    }
}
