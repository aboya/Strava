package dev.stride.reader.workout

import androidx.compose.ui.geometry.Offset
import kotlin.math.abs

/** The lines of a track on the map: the part to keep and the rest. */
internal class SplitRoute(val kept: List<List<Offset>>, val other: List<List<Offset>>)

/**
 * Cuts the projected [points] into lines at the bounds of [keep] and at points without a position. A point closer than
 * a pixel to the last drawn one is left out. The distance is counted from the drawn one: on a track with a point per
 * second neighbours are always closer than that, and whole stretches would become straight.
 */
internal fun splitRoute(points: List<Offset?>, keep: IntRange): SplitRoute {
    val kept = mutableListOf<List<Offset>>()
    val other = mutableListOf<List<Offset>>()
    var line = mutableListOf<Offset>()
    for ((i, point) in points.withIndex()) {
        if (point == null) continue
        val inKeep = i in keep
        val previous = points.getOrNull(i - 1)
        if (previous == null || (i - 1 in keep) != inKeep) {
            line = mutableListOf()
            (if (inKeep) kept else other) += line
            // The parts meet without a gap.
            if (previous != null) line += previous
            line += point
            continue
        }
        val last = line.last()
        val ends = points.getOrNull(i + 1) == null || (i + 1 in keep) != inKeep
        if (ends || abs(point.x - last.x) + abs(point.y - last.y) >= 1f) line += point
    }
    return SplitRoute(kept, other)
}
