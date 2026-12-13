package dev.stride.reader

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

// Allocate laps that straddle kilometre boundaries proportionally to distance.
// Pace is measured per unit distance, heart rate and power are averaged over moving time.
internal fun Profile.kilometers(pace: Boolean,
                                value: (Split) -> Double? = { if (pace) it.pace else it.pulse?.toDouble() }): List<Double?> {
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
    return List(count) { i -> if (weights[i] > 0) sums[i] / weights[i] else null }
}

internal fun List<Double?>.barAt(meters: Double): Double? =
    if (isEmpty()) null else this[(meters / 1000).toInt().coerceIn(0, lastIndex)]

internal fun List<Point>.interpolate(meters: Double): Double? {
    if (isEmpty()) return null
    if (meters <= first().meters) return first().value
    if (meters >= last().meters) return last().value
    val index = binarySearchBy(meters) { it.meters }
    if (index >= 0) return this[index].value
    val left = this[-index - 2]
    val right = this[-index - 1]
    val fraction = (meters - left.meters) / (right.meters - left.meters)
    return left.value + fraction * (right.value - left.value)
}

internal fun Profile.heightAt(meters: Double): Double? {
    if (altitude.isEmpty() || meters !in altitude.first().meters..altitude.last().meters) return null
    return altitude.interpolate(meters)
}

internal fun List<Effort>.effortAt(seconds: Double): Double? {
    if (isEmpty()) return null
    if (seconds <= first().seconds) return first().value
    if (seconds >= last().seconds) return last().value
    val index = binarySearchBy(seconds) { it.seconds }
    if (index >= 0) return this[index].value
    val left = this[-index - 2]
    val right = this[-index - 1]
    val fraction = ln(seconds / left.seconds) / ln(right.seconds / left.seconds)
    return left.value + fraction * (right.value - left.value)
}

// Cumulative sums on a moving-time axis. An interval flagged as resting or longer
// than 30 s between samples counts as a stop and adds neither time nor distance.
private class Totals(capacity: Int) {
    val clock = DoubleArray(capacity)
    val meters = DoubleArray(capacity)
    val beats = DoubleArray(capacity)
    val pulsed = DoubleArray(capacity)
    val joules = DoubleArray(capacity)
    val powered = DoubleArray(capacity)
    var size = 0
}

// Best sustained values for every duration: the fastest pace, the highest and lowest
// average heart rate and the highest average power over any window of that length.
internal fun effortCurves(time: List<Double?>, distance: List<Double?>, heart: List<Double?>, watts: List<Double?>,
                          resting: (Int) -> Boolean): Curves? {
    val count = min(time.size, distance.size)
    val totals = Totals(count)
    var previous = -1
    for (i in 0 until count) {
        val t = time[i] ?: continue
        val d = distance[i] ?: continue
        val n = totals.size
        if (previous < 0) {
            totals.size = 1
            previous = i
            continue
        }
        val dt = t - time[previous]!!
        val moving = dt > 0 && dt <= 30 && !resting(i)
        val seconds = if (moving) dt else 0.0
        totals.clock[n] = totals.clock[n - 1] + seconds
        totals.meters[n] = totals.meters[n - 1] + if (moving) max(0.0, d - distance[previous]!!) else 0.0
        val hr = heart.getOrNull(i)?.takeIf { moving }
        totals.beats[n] = totals.beats[n - 1] + (hr ?: 0.0) * seconds
        totals.pulsed[n] = totals.pulsed[n - 1] + if (hr != null) seconds else 0.0
        val w = watts.getOrNull(i)?.takeIf { moving }
        totals.joules[n] = totals.joules[n - 1] + (w ?: 0.0) * seconds
        totals.powered[n] = totals.powered[n - 1] + if (w != null) seconds else 0.0
        totals.size = n + 1
        previous = i
    }
    val total = if (totals.size > 1) totals.clock[totals.size - 1] else 0.0
    if (total < 10) return null
    val step = max(1.0, ceil(total / 20_000))
    val cells = (total / step).toInt()
    // Values at whole multiples of the step. Stops have equal clock values and equal sums.
    fun grid(series: DoubleArray): DoubleArray {
        val result = DoubleArray(cells + 1)
        var j = 0
        for (k in 0..cells) {
            val at = k * step
            while (j < totals.size - 2 && totals.clock[j + 1] < at) j++
            val a = totals.clock[j]
            val b = totals.clock[j + 1]
            val f = if (b > a) ((at - a) / (b - a)).coerceIn(0.0, 1.0) else 1.0
            result[k] = series[j] + (series[j + 1] - series[j]) * f
        }
        return result
    }
    val meters = grid(totals.meters)
    val beats = grid(totals.beats)
    val pulsed = grid(totals.pulsed)
    val joules = grid(totals.joules)
    val powered = grid(totals.powered)
    val windows = sortedSetOf<Int>()
    var w = 1.0
    while (w <= cells) {
        windows += w.toInt()
        w = max(w + 1, w * 1.12)
    }
    windows += cells
    val pace = mutableListOf<Effort>()
    val high = mutableListOf<Effort>()
    val low = mutableListOf<Effort>()
    val power = mutableListOf<Effort>()
    for (window in windows) {
        val seconds = window * step
        var farthest = 0.0
        var hottest = -1.0
        var calmest = Double.MAX_VALUE
        var strongest = -1.0
        for (k in 0..cells - window) {
            farthest = max(farthest, meters[k + window] - meters[k])
            val measured = pulsed[k + window] - pulsed[k]
            if (measured >= seconds * .9) {
                val average = (beats[k + window] - beats[k]) / measured
                hottest = max(hottest, average)
                calmest = min(calmest, average)
            }
            val metered = powered[k + window] - powered[k]
            if (metered >= seconds * .9) strongest = max(strongest, (joules[k + window] - joules[k]) / metered)
        }
        if (seconds >= 10 && farthest > 0) pace += Effort(seconds, seconds * 1000 / farthest)
        if (hottest > 0) {
            high += Effort(seconds, hottest)
            low += Effort(seconds, calmest)
        }
        if (strongest >= 0) power += Effort(seconds, strongest)
    }
    return Curves(pace.takeIf { meters[cells] >= 100 }.orEmpty(), high, low, power)
}
