package dev.stride.reader.workout

import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import dev.stride.reader.*
import dev.stride.reader.R
import kotlin.math.abs
import kotlin.math.hypot

internal fun flybyLabelText(seconds: Int?) = when {
    seconds == null -> "N/A"
    seconds > 0 -> localized(R.string.ahead_seconds, seconds)
    seconds < 0 -> localized(R.string.behind_seconds, -seconds)
    else -> localized(R.string.zero_seconds)
}

internal fun flybyMarkerBounds(centers: List<IntOffset?>, radius: Int) = centers.mapNotNullTo(mutableListOf()) {
    it?.let { (x, y) -> IntRect(x - radius, y - radius, x + radius, y + radius) }
}

// Each track keeps its preferred side as the group moves or the selection changes.
private val labelSides = listOf(1 to 0, -1 to 0, 1 to -1, -1 to 1, -1 to -1, 1 to 1, 0 to -1, 0 to 1)

// CircleShape rounds the ends of the badge. Its outline is a line segment inflated by half its height.
internal fun flybyLabelDistance(center: IntOffset, rect: IntRect): Double {
    val cap = rect.height / 2.0
    val dx = maxOf(0.0, rect.left + cap - center.x, center.x - rect.right + cap)
    val dy = rect.top + cap - center.y
    return hypot(dx, dy) - cap
}

internal fun flybyLabelBounds(center: IntOffset, radius: Int, w: Int, h: Int, width: Int, height: Int,
                              preferred: Int, taken: List<IntRect>): IntRect? {
    val (x, y) = center
    if (x !in 0..width || y !in 0..height || w > width || h > height) return null
    val middle = (x - w / 2).coerceIn(0, width - w)
    val level = (y - h / 2).coerceIn(0, height - h)
    // Keep diagonal badges close by aligning the near rounded end directly above/below the marker.
    for (i in labelSides.indices) {
        val (dx, dy) = labelSides[(preferred + i).mod(labelSides.size)]
        val left = when {
            dy != 0 -> (x - w / 2 + dx * ((w - h) / 2)).coerceIn(0, width - w)
            dx < 0 -> x - radius - w
            else -> x + radius
        }
        val top = when (dy) {
            -1 -> y - radius - h
            1 -> y + radius
            else -> level
        }
        if (left < 0 || top < 0 || left + w > width || top + h > height) continue
        val rect = IntRect(left, top, left + w, top + h)
        if (taken.none { it.overlaps(rect) } && flybyLabelDistance(center, rect) <= radius + .5) return rect
    }

    // A closest free badge can slide toward the marker until it is level or touches an obstacle.
    // Scan the free horizontal intervals at those heights, including partial shifts between markers.
    val obstacles = taken.sortedBy { it.left }
    val rows = mutableSetOf(level)
    for (box in obstacles) {
        rows.add(box.top - h)
        rows.add(box.bottom)
    }
    var best: IntRect? = null
    var nearest = Double.POSITIVE_INFINITY
    for (top in rows) {
        if (top !in 0..height - h || abs(top + h / 2.0 - y) - h / 2.0 >= nearest) continue
        var start = 0
        fun consider(end: Int) {
            if (end - start < w) return
            val left = middle.coerceIn(start, end - w)
            val rect = IntRect(left, top, left + w, top + h)
            val distance = flybyLabelDistance(center, rect)
            if (distance < nearest) {
                best = rect
                nearest = distance
            }
        }
        for (box in obstacles) {
            if (box.left >= width) break
            if (box.bottom <= top || box.top >= top + h) continue
            consider(box.left)
            start = maxOf(start, box.right)
        }
        consider(width)
    }
    return best
}
