package dev.stride.reader

import kotlin.math.roundToInt

internal class SegmentTrace(
    val meters: Double, val time: List<Point>, val pace: List<Point>, val height: List<Point>,
    val heart: List<Point>, val power: List<Point>, val estimated: Boolean, val pulse: Int?, val watts: Int?
) {
    fun elapsed(fraction: Float) = time.interpolate(meters * fraction)

    // Share of the segment covered after this many seconds. Elapsed time never decreases along the trace.
    fun fractionAt(seconds: Double): Double? {
        if (time.size < 2) return null
        if (seconds >= time.last().value) return 1.0
        val i = time.indexOfFirst { it.value >= seconds }
        if (i <= 0) return 0.0
        val a = time[i - 1]
        val b = time[i]
        return ((a.meters + (b.meters - a.meters) * (seconds - a.value) / (b.value - a.value)) / meters).coerceIn(0.0, 1.0)
    }

    // Both traces are piecewise linear. Keep the bends of both, even if GPS distances differ.
    fun timeGap(previous: SegmentTrace): List<Point> {
        fun SegmentTrace.hasTiming() = time.size >= 2 && time.first().meters == 0.0 && time.last().meters == meters
        if (!hasTiming() || !previous.hasTiming()) return emptyList()
        val positions = time.map { it.meters } + previous.time.map { it.meters / previous.meters * meters }
        return positions.toSortedSet().map { x ->
            Point(x, time.interpolate(x)!! - previous.time.interpolate(x / meters * previous.meters)!!)
        }
    }

    fun grade(at: Double): Double? {
        val left = (at - 25).coerceAtLeast(0.0)
        val right = (at + 25).coerceAtMost(meters)
        if (height.size < 2 || left < height.first().meters || right > height.last().meters) return null
        return (height.interpolate(right)!! - height.interpolate(left)!!) * 100 / (right - left)
    }
}

// The chart in the workout is already downsampled. Slice the original streams before smoothing.
internal class SegmentStreams(
    private val distance: List<Double?>, private val time: List<Double?>, private val altitude: List<Double?>,
    private val heart: List<Double?>, private val watts: List<Double?>, private val estimated: Boolean
) {
    fun meters(index: Int) = distance.getOrNull(index)

    fun section(range: IntRange?): SegmentTrace? {
        if (range == null || range.first < 0 || range.last !in distance.indices || range.first >= range.last) return null
        val origin = distance[range.first] ?: return null
        val length = (distance[range.last] ?: return null) - origin
        if (length <= 0) return null
        val start = time.getOrNull(range.first)
        val elapsed = mutableListOf<Point>()
        val heights = mutableListOf<Point>()
        val pulse = mutableListOf<Point>()
        val power = mutableListOf<Point>()
        var last = 0.0
        var previousTime = start
        var beats = 0.0
        var measured = 0.0
        var joules = 0.0
        var powered = 0.0
        for (i in range) {
            val x = (distance[i] ?: continue) - origin
            if (x !in last..length) continue
            last = x
            val t = time.getOrNull(i)
            val dt = if (t != null && previousTime != null) (t - previousTime).coerceAtLeast(0.0) else 0.0
            previousTime = t
            if (start != null && t != null && t >= start) {
                if (elapsed.lastOrNull()?.meters == x) elapsed.removeAt(elapsed.lastIndex)
                elapsed += Point(x, t - start)
            }
            altitude.getOrNull(i)?.let { heights += Point(x, it) }
            heart.getOrNull(i)?.let {
                pulse += Point(x, it)
                beats += it * dt
                measured += dt
            }
            watts.getOrNull(i)?.let {
                power += Point(x, it)
                joules += it * dt
                powered += dt
            }
        }
        // Elapsed pace, including stops, over equal distance intervals.
        val count = (length / 30).roundToInt().coerceIn(2, 100)
        val width = length / count
        val pace = (0 until count).mapNotNull { i ->
            val t0 = elapsed.interpolate(i * width) ?: return@mapNotNull null
            val t1 = elapsed.interpolate((i + 1) * width) ?: return@mapNotNull null
            if (t1 > t0) Point((i + .5) * width, (t1 - t0) * 1000 / width) else null
        }
        return SegmentTrace(length, elapsed, pace, heights, pulse, power, estimated,
            if (measured > 0) (beats / measured).roundToInt() else null,
            if (powered > 0) (joules / powered).roundToInt() else null)
    }
}
