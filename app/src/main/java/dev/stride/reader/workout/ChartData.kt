package dev.stride.reader.workout

import androidx.annotation.StringRes
import dev.stride.reader.*
import dev.stride.reader.R
import kotlin.math.*

internal data class Axis(val from: Double, val to: Double, val tick: Double)

internal enum class Scale(val ticks: List<Int>, val padding: Double) {
    PACE(listOf(2, 5, 10, 15, 20, 30, 60, 120, 300, 600), 3.0),
    PULSE(listOf(1, 2, 3, 5, 10, 15, 20, 30, 40), 1.0),
    POWER(listOf(5, 10, 20, 25, 50, 100, 200, 250, 500), 5.0)
}

internal fun chartAxis(values: List<Double>, average: Double?, scale: Scale): Axis {
    val low = min(values.min(), average ?: Double.MAX_VALUE)
    val high = max(values.max(), average ?: -Double.MAX_VALUE)
    val padding = max((high - low) * .08, scale.padding)
    val span = high - low + 2 * padding
    val tick = scale.ticks.firstOrNull { it * 6 >= span }?.toDouble() ?: ceil(span / 6)
    val from = max(0.0, floor((low - padding) / tick) * tick)
    val to = ceil((high + padding) / tick) * tick
    return Axis(from, max(from + tick, to), tick)
}

internal enum class ChartView(@StringRes private val titleText: Int) {
    KILOMETERS(R.string.bars_by_km),
    LAPS(R.string.bars_by_laps),
    LINE(R.string.line_chart);

    val title get() = localized(titleText)
}

internal data class ChartBar(val start: Double, val end: Double, val value: Double?)

internal fun Profile.chartViews(channel: Channel, device: List<Split>): Map<ChartView, List<ChartBar>> {
    fun value(split: Split) = when (channel) {
        Channel.PACE -> split.pace.takeIf { it > 0 }
        Channel.HEART -> split.pulse?.toDouble()
        Channel.POWER -> split.power
    }
    val km = kilometers(channel == Channel.PACE, ::value)
    // When streams are unavailable, the profile itself was built from device laps.
    val laps = (if (byLap) splits else device).mapNotNull { lap ->
        val end = min(distance, lap.start + lap.meters)
        if (end > lap.start) ChartBar(lap.start, end, value(lap)) else null
    }
    return buildMap {
        if (km.any { it.value != null }) put(ChartView.KILOMETERS, km)
        if (laps.any { it.value != null }) put(ChartView.LAPS, laps)
        put(ChartView.LINE, emptyList())
    }
}

// Allocate laps that straddle kilometre boundaries proportionally to distance.
// Pace is measured per unit distance, heart rate and power are averaged over moving time.
internal fun Profile.kilometers(pace: Boolean,
                                value: (Split) -> Double? = { if (pace) it.pace else it.pulse?.toDouble() }): List<ChartBar> {
    if (splits.isEmpty() || distance !in 0.1..10_000_000.0) return emptyList()
    val count = ceil(distance / 1000).toInt()
    val sums = DoubleArray(count)
    val weights = DoubleArray(count)
    for (split in splits) {
        val sample = value(split) ?: continue
        val end = split.start + split.meters
        val first = (split.start / 1000).toInt()
        val limit = ceil(end / 1000).toInt().coerceAtMost(count)
        for (i in first until limit) {
            val overlap = min(end, (i + 1) * 1000.0) - max(split.start, i * 1000.0)
            val weight = if (pace) overlap else overlap * split.pace / 1000
            weights[i] += weight
            sums[i] += sample * weight
        }
    }
    return List(count) { i ->
        ChartBar(i * 1000.0, min(distance, (i + 1) * 1000.0), if (weights[i] > 0) sums[i] / weights[i] else null)
    }
}

internal fun List<ChartBar>.barAt(meters: Double): Double? {
    // At a shared boundary select the next bar. Include the finish in the last bar.
    val index = binarySearchBy(meters) { it.start }
    val bar = getOrNull(if (index >= 0) index else -index - 2) ?: return null
    return bar.value.takeIf { meters <= bar.end }
}

internal fun Profile.heightAt(meters: Double): Double? {
    if (altitude.isEmpty() || meters !in altitude.first().meters..altitude.last().meters) return null
    return altitude.interpolate(meters)
}

// Windows grow along time or along distance. Between two windows the value follows the
// chosen axis scale, and the covered distance or time is interpolated geometrically.
internal fun List<Effort>.effortAt(at: Double, byDistance: Boolean = false, logarithmic: Boolean = true): Effort? {
    if (isEmpty()) return null
    val key: (Effort) -> Double = if (byDistance) Effort::meters else Effort::seconds
    if (at <= key(first())) return first()
    if (at >= key(last())) return last()
    val index = binarySearchBy(at, selector = key)
    if (index >= 0) return this[index]
    val left = this[-index - 2]
    val right = this[-index - 1]
    val fraction = axisFraction(at, key(left), key(right), logarithmic)
    val value = left.value + fraction * (right.value - left.value)
    fun across(a: Double, b: Double) = if (a > 0 && b > 0) exp(ln(a) + fraction * ln(b / a)) else a + fraction * (b - a)
    return if (byDistance) Effort(across(left.seconds, right.seconds), value, at)
    else Effort(at, value, across(left.meters, right.meters))
}

