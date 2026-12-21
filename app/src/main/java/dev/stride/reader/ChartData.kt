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

internal enum class ChartView(val title: String) {
    KILOMETERS("Столбцы по километрам"),
    LAPS("Столбцы по кругам устройства"),
    LINE("Непрерывный график")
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

private fun axisFraction(at: Double, left: Double, right: Double, logarithmic: Boolean) =
    if (logarithmic && left > 0 && right > left) ln(at / left) / ln(right / left)
    else (at - left) / (right - left)

internal fun List<Point>.interpolate(meters: Double, logarithmic: Boolean = false): Double? {
    if (isEmpty()) return null
    if (meters <= first().meters) return first().value
    if (meters >= last().meters) return last().value
    val index = binarySearchBy(meters) { it.meters }
    if (index >= 0) return this[index].value
    val left = this[-index - 2]
    val right = this[-index - 1]
    val fraction = axisFraction(meters, left.meters, right.meters, logarithmic)
    return left.value + fraction * (right.value - left.value)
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
    val time = bestWindows(totals, false)
    val length = totals.meters[totals.size - 1]
    if (length < 100) return time.copy(pace = emptyList())
    return time.copy(byDistance = bestWindows(totals, true))
}

private fun tied(a: Double, b: Double) = abs(a - b) <= 1e-8 * max(1.0, abs(b))

// Mean of the narrowest contiguous cluster covering at least 80% of the values.
internal fun denseCore80(values: DoubleArray, size: Int = values.size): Double? {
    if (size == 0) return null
    if (size == 1) return values[0]
    values.sort(0, size)
    val count = (size * 4 + 4) / 5
    var sum = 0.0
    for (i in 0 until count) sum += values[i]
    var bestSpan = values[count - 1] - values[0]
    var tiedSum = sum
    var tiedCount = 1
    for (i in 1..size - count) {
        sum += values[i + count - 1] - values[i - 1]
        val span = values[i + count - 1] - values[i]
        val eps = 1e-9 * max(1.0, abs(bestSpan))
        if (span < bestSpan - eps) {
            bestSpan = span
            tiedSum = sum
            tiedCount = 1
        } else if (abs(span - bestSpan) <= eps) {
            tiedSum += sum
            tiedCount++
        }
    }
    return tiedSum / (count.toDouble() * tiedCount)
}

private class MetricCluster {
    private var values = DoubleArray(16)
    private var size = 0

    fun reset() {
        size = 0
    }

    fun add(value: Double?) {
        if (value == null) return
        if (size == values.size) values = values.copyOf(values.size * 2)
        values[size++] = value
    }

    fun addSpeed(pace: Double?) = add(pace?.takeIf { it > 0 }?.let { 1000 / it })

    fun center() = denseCore80(values, size)

    fun centerPace() = center()?.takeIf { it > 0 }?.let { 1000 / it }
}

// Windows of a fixed moving time, or of a fixed length starting at 50 m.
private fun bestWindows(totals: Totals, byDistance: Boolean): Curves {
    val axis = if (byDistance) totals.meters else totals.clock
    val total = axis[totals.size - 1]
    val step = max(1.0, ceil(total / 20_000))
    val cells = (total / step).toInt()
    // Values at whole multiples of the step. Stops have equal axis values and equal sums.
    fun grid(series: DoubleArray): DoubleArray {
        val result = DoubleArray(cells + 1)
        var j = 0
        for (k in 0..cells) {
            val at = k * step
            while (j < totals.size - 2 && axis[j + 1] < at) j++
            val a = axis[j]
            val b = axis[j + 1]
            val f = if (b > a) ((at - a) / (b - a)).coerceIn(0.0, 1.0) else 1.0
            result[k] = series[j] + (series[j + 1] - series[j]) * f
        }
        return result
    }
    val clock = grid(totals.clock)
    val meters = grid(totals.meters)
    val beats = grid(totals.beats)
    val pulsed = grid(totals.pulsed)
    val joules = grid(totals.joules)
    val powered = grid(totals.powered)
    val windows = sortedSetOf<Int>()
    var w = if (byDistance) max(1.0, ceil(50 / step)) else 1.0
    while (w <= cells) {
        windows += w.toInt()
        w = max(w + 1, w * 1.12)
    }
    if (cells >= 1 && (!byDistance || total >= 50)) windows += cells
    val pace = mutableListOf<Effort>()
    val high = mutableListOf<Effort>()
    val low = mutableListOf<Effort>()
    val power = mutableListOf<Effort>()
    val fastestPower = MetricCluster()
    val fastestHeart = MetricCluster()
    val hottestPace = MetricCluster()
    val hottestPower = MetricCluster()
    val calmestPace = MetricCluster()
    val calmestPower = MetricCluster()
    val strongestPace = MetricCluster()
    val strongestHeart = MetricCluster()
    for (window in windows) {
        // Along either axis the fastest window has the lowest ratio of time to distance.
        var fastest: Effort? = null
        var hottest: Effort? = null
        var calmest: Effort? = null
        var strongest: Effort? = null
        for (k in 0..cells - window) {
            val seconds = clock[k + window] - clock[k]
            if (seconds <= 0) continue
            val covered = meters[k + window] - meters[k]
            if (covered > 0) {
                val value = seconds * 1000 / covered
                if (fastest == null || value < fastest.value) fastest = Effort(seconds, value, covered)
            }
            val measured = pulsed[k + window] - pulsed[k]
            if (measured >= seconds * .9) {
                val average = (beats[k + window] - beats[k]) / measured
                if (hottest == null || average > hottest.value) hottest = Effort(seconds, average, covered)
                if (calmest == null || average < calmest.value) calmest = Effort(seconds, average, covered)
            }
            val metered = powered[k + window] - powered[k]
            if (metered >= seconds * .9) {
                val average = (joules[k + window] - joules[k]) / metered
                if (strongest == null || average > strongest.value) strongest = Effort(seconds, average, covered)
            }
        }
        // Second pass gathers backdrop averages from every segment achieving the primary MCP value,
        // then reduces each set via its 80% densest cluster.
        val paceAllowed = byDistance || window * step >= 10
        val hasPace = fastest != null && paceAllowed
        val hasHeart = hottest != null && hottest.value > 0
        fastestPower.reset()
        fastestHeart.reset()
        hottestPace.reset()
        hottestPower.reset()
        calmestPace.reset()
        calmestPower.reset()
        strongestPace.reset()
        strongestHeart.reset()
        if (hasPace || hasHeart || strongest != null) {
            for (k in 0..cells - window) {
                val seconds = clock[k + window] - clock[k]
                if (seconds <= 0) continue
                val covered = meters[k + window] - meters[k]
                val p = if (covered > 0) seconds * 1000 / covered else null
                val measured = pulsed[k + window] - pulsed[k]
                val h = if (measured >= seconds * .9) (beats[k + window] - beats[k]) / measured else null
                val metered = powered[k + window] - powered[k]
                val pw = if (metered >= seconds * .9) (joules[k + window] - joules[k]) / metered else null
                if (hasPace && p != null && tied(p, fastest.value)) {
                    fastestPower.add(pw)
                    fastestHeart.add(h)
                }
                if (hasHeart && h != null) {
                    val paceOk = if (paceAllowed) p else null
                    if (tied(h, hottest.value)) {
                        hottestPace.addSpeed(paceOk)
                        hottestPower.add(pw)
                    }
                    if (tied(h, calmest!!.value)) {
                        calmestPace.addSpeed(paceOk)
                        calmestPower.add(pw)
                    }
                }
                if (strongest != null && pw != null && tied(pw, strongest.value)) {
                    strongestPace.addSpeed(if (paceAllowed) p else null)
                    strongestHeart.add(h)
                }
            }
        }
        // The window keeps its exact size on its own axis, so the curve stays sorted along it.
        fun Effort.aligned() = if (byDistance) copy(meters = window * step) else copy(seconds = window * step)
        if (hasPace) pace += fastest.aligned().copy(heart = fastestHeart.center(), power = fastestPower.center())
        if (hasHeart) {
            high += hottest.aligned().copy(pace = hottestPace.centerPace(), power = hottestPower.center())
            low += calmest!!.aligned().copy(pace = calmestPace.centerPace(), power = calmestPower.center())
        }
        if (strongest != null) power += strongest.aligned().copy(pace = strongestPace.centerPace(), heart = strongestHeart.center())
    }
    return Curves(pace, high, low, power)
}
