package dev.stride.reader.workout

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.stride.reader.*
import dev.stride.reader.R

internal class SplitSelection {
    var marked by mutableStateOf(emptySet<Int>())
        private set
    var preview by mutableIntStateOf(-1)
        private set

    fun pointAt(row: Int) { preview = row }
    fun cancel() { preview = -1 }

    fun finish(start: Int, end: Int = start) {
        marked = if (start == end && end in marked) marked - end else marked + end
        cancel()
    }
}

// All data rows have the same single-line layout. Use its measured height, including font scaling.
internal fun splitRowAt(y: Float, height: Int, count: Int): Int =
    (y / height * count).toInt().coerceIn(0, count - 1)

internal fun Modifier.splitGestures(selection: SplitSelection, count: Int) = pointerInput(selection, count) {
    awaitEachGesture {
        val down = awaitFirstDown()
        val start = splitRowAt(down.position.y, size.height, count)
        var tracking = down.type == PointerType.Mouse
        selection.pointAt(start)
        try {
            while (true) {
                val change = awaitPointerEvent().changes.singleOrNull() ?: break
                if (change.id != down.id || change.isConsumed) break
                // Give ordinary swipes to the activity list. A brief hold captures subsequent moves.
                if (change.uptimeMillis - down.uptimeMillis >= 180L) tracking = true
                val row = if (tracking) splitRowAt(change.position.y, size.height, count) else start
                if (!change.pressed) {
                    change.consume()
                    selection.finish(start, row)
                    break
                }
                if (tracking) {
                    change.consume()
                    selection.pointAt(row)
                } else if (awaitPointerEvent(PointerEventPass.Final).changes.any { it.isConsumed }) break
            }
        } finally {
            selection.cancel()
        }
    }
}

internal fun Modifier.splitHighlight(selection: SplitSelection, index: Int, color: Color) =
    semantics(mergeDescendants = true) {
        selected = index in selection.marked
        onClick(if (index in selection.marked) localized(R.string.selection_clear) else localized(R.string.split_select)) {
            selection.finish(index)
            true
        }
    }.drawBehind {
        val active = selection.preview == index
        if (!active && index !in selection.marked) return@drawBehind
        val pad = 7.dp.toPx()
        val inset = 1.dp.toPx()
        val origin = Offset(-pad, inset)
        val bounds = Size(size.width + 2 * pad, size.height - 2 * inset)
        val radius = CornerRadius(6.dp.toPx())
        val alpha = if (active) .45f else .30f
        val fill = Brush.horizontalGradient(listOf(color.copy(alpha = alpha), color.copy(alpha = alpha * .45f)))
        drawRoundRect(fill, origin, bounds, radius)
        drawRoundRect(color.copy(alpha = if (active) .95f else .58f), origin, bounds, radius,
            style = Stroke(1.dp.toPx()))
    }
