package dev.stride.reader

import com.google.gson.JsonParser
import java.util.Locale
import kotlin.math.*

internal data class Point(val meters: Double, val value: Double)
// temperature in °C and cadence in revolutions or strides per minute, as the streams give them.
internal data class Split(
    val meters: Double, val pace: Double, val elevation: Int?, val pulse: Int?, val start: Double = 0.0,
    val power: Double? = null, val climb: Int? = null, val descent: Int? = null,
    val seconds: Double = pace * meters / 1000, val temperature: Double? = null, val cadence: Double? = null
) {
    // Net grade as a fraction. Lap grade or the end-to-start height, else the measured climb minus descent.
    val grade get() = meters.takeIf { it >= 50 }?.let { length ->
        (elevation?.toDouble() ?: climb?.let { up -> descent?.let { down -> (up - down).toDouble() } })?.div(length)
    }
}
// The best window of a given moving time or length, with the distance and time it covered
// and the paired metrics measured on that same segment for MCP backdrop curves.
internal data class Effort(
    val seconds: Double,
    val value: Double,
    val meters: Double = 0.0,
    val pace: Double? = null,
    val heart: Double? = null,
    val power: Double? = null
)
internal data class Curves(val pace: List<Effort>, val heartHigh: List<Effort>, val heartLow: List<Effort>,
                           val power: List<Effort>, val byDistance: Curves? = null)
internal data class Profile(
    val distance: Double, val moving: Double, val elapsed: Double, val adjusted: Double?,
    val gain: Int?, val pulse: Int?, val maxPulse: Int?, val splits: List<Split>,
    val altitude: List<Point>, val heart: List<Point>, val pace: List<Point>,
    val byLap: Boolean = false, val power: List<Point> = emptyList(), val averagePower: Int? = null,
    val maxPower: Int? = null, val estimatedPower: Boolean = false, val curves: Curves? = null,
    val streams: SegmentStreams? = null,
    // Moving time reached at each distance, from zero to the end of the activity.
    val clock: List<Point> = emptyList()
) {
    val averagePace get() = moving * 1000 / distance
    val fastest get() = splits.filter { it.meters > 0 && (byLap || it.meters >= 999.99) }.minOfOrNull { it.pace }
        ?: splits.singleOrNull()?.pace
}

internal fun duration(seconds: Double): String {
    val s = seconds.roundToInt()
    return if (s >= 3600) String.format(Locale.ROOT, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
    else String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60)
}

internal fun clockSeconds(value: String?): Int? {
    val fields = value?.trim()?.split(':') ?: return null
    if (fields.size !in 2..3) return null
    return fields.fold(0) { total, field -> total * 60 + (field.toIntOrNull() ?: return null) }
}

internal fun Workout.stat(label: String) = metrics.firstOrNull { it.label == label }?.value

internal fun summaryMetrics(item: Workout, profile: Profile?): List<Metric> {
    if (item.kind?.onFoot != true) return item.metrics
    val moving = profile?.takeIf { it.moving > 0 }
    val gap = moving?.adjusted?.let { duration(moving.moving * 1000 / it) + " /км" }
    // Keep a pair of cells per row even before the streams arrive or when a sensor is absent.
    return buildList {
        fun metric(label: String, value: String?) {
            add(Metric(label, value?.takeIf { it.isNotBlank() } ?: "—"))
        }
        metric(MetricLabel.DISTANCE, item.stat(MetricLabel.DISTANCE) ?: profile?.let { String.format(Locale.ROOT, "%.2f км", it.distance / 1000) })
        metric(MetricLabel.ELEVATION, item.stat(MetricLabel.ELEVATION) ?: profile?.gain?.let { "$it м" })
        metric(MetricLabel.MOVING, item.stat(MetricLabel.MOVING) ?: moving?.let { duration(it.moving) } ?: item.stat(MetricLabel.TIME))
        metric("Средний темп", item.stat(MetricLabel.PACE) ?: moving?.let { duration(it.averagePace) + " /км" })
        metric("Средний GAP", item.stat(MetricLabel.GAP) ?: gap)
        metric(MetricLabel.CALORIES, item.stat(MetricLabel.CALORIES)?.let { if (it.any(Char::isLetter)) it else "$it ккал" })
    }
}

// A lap provides a mean, placed at its midpoint, and sometimes an average grade.
// Grade determines height relative to the start, not altitude above sea level.
internal fun parseLaps(body: String, streams: SegmentStreams? = null): Profile? {
    val laps = JsonParser.parseString(body).asJsonArray
    val splits = mutableListOf<Split>()
    val heart = mutableListOf<Point>()
    val powers = mutableListOf<Point>()
    val pace = mutableListOf<Point>()
    val heights = mutableListOf(Point(0.0, 0.0))
    var distance = 0.0
    var elapsed = 0.0
    var moving = 0.0
    var measured = 0.0
    var beats = 0.0
    var peak = 0.0
    var powered = 0.0
    var joules = 0.0
    var previousEnd: Int? = null
    for (record in laps) {
        if (!record.isJsonObject) continue
        val lap = record.asJsonObject
        fun number(key: String) = lap[key]?.takeIf { it.isJsonPrimitive }?.asString
            ?.toDoubleOrNull()?.takeIf(Double::isFinite)
        val first = number("start_index")?.toInt()
        val last = number("end_index")?.toInt()
        // Consecutive inclusive lap ranges start one sample after the preceding end.
        // The interval ending at that first sample belongs to the new lap.
        val start = if (first != null && previousEnd == first - 1) previousEnd else first
        previousEnd = last
        val stats = if (start != null && last != null) streams?.interval(start..last) else null
        val meters = number("distance")?.takeIf { it >= 0 } ?: continue
        val active = number("moving_time")?.takeIf { it >= 0 }
        val seconds = active?.takeIf { it > 0 } ?: number("elapsed_time")?.takeIf { it > 0 }
            ?: stats?.seconds?.takeIf { it > 0 } ?: continue
        val hr = number("avg_hr")?.takeIf { it > 0 } ?: stats?.pulse?.toDouble()
        val watts = number("avg_watts")?.takeIf { it >= 0 } ?: stats?.power
        val value = if (meters > 0) seconds * 1000 / meters else 0.0
        val delta = number("avg_grade")?.let { meters * it / 100 }
        if (delta != null && heights.last().meters == distance) {
            heights += Point(distance + meters, heights.last().value + delta)
        }
        splits += Split(meters, value, delta?.roundToInt(), hr?.roundToInt(), distance, watts,
            stats?.climbMeters, stats?.descentMeters, seconds, stats?.temperature, stats?.cadence)
        val midpoint = distance + meters / 2
        if (meters > 0) pace += Point(midpoint, value)
        if (watts != null) {
            powers += Point(midpoint, watts)
            powered += seconds
            joules += watts * seconds
        }
        if (hr != null) {
            heart += Point(midpoint, hr)
            measured += seconds
            beats += hr * seconds
        }
        peak = max(peak, number("max_hr") ?: 0.0)
        elapsed += number("elapsed_time") ?: seconds
        moving += active ?: seconds
        distance += meters
    }
    if (distance <= 0) return null
    val average = if (measured > 0) (beats / measured).roundToInt() else null
    return Profile(distance, moving, elapsed, null, null, average, peak.takeIf { it > 0 }?.roundToInt(),
        splits, heights.takeIf { it.size > 1 }.orEmpty(), heart, pace, byLap = true, power = powers,
        averagePower = if (powered > 0) (joules / powered).roundToInt() else null,
        clock = splits.runningFold(Point(0.0, 0.0)) { at, lap -> Point(lap.start + lap.meters, at.value + lap.seconds) })
}

// Synthetic streams match the fictional 9.93 km run in sample.json.
internal fun sampleProfile(): Profile? {
    val data = com.google.gson.JsonObject()
    fun series(key: String, sample: (Double) -> Double) {
        data.add(key, com.google.gson.JsonArray().apply {
            for (i in 0..500) add(sample(i / 500.0))
        })
    }
    series("distance") { 9930 * it }
    series("time") { 2096 * it + 136 * sin(PI * it) + 2 * sin(30 * PI * it) }
    series("altitude") { 20 + 85 * sin(PI * it) + 2 * sin(12 * PI * it) }
    series("heartrate") { 85 + 64 * (1 - exp(-it * 40)) + 11 * sin(2 * PI * it) + 3 * sin(62 * PI * it) }
    series("grade_adjusted_distance") { 10200 * it }
    series("watts") { 238 + 22 * sin(2 * PI * it) - 30 * exp(-it * 25) + 9 * sin(46 * PI * it) }
    return parseProfile(data.toString(), keepStreams = true)
}

internal fun sampleLaps(profile: Profile): List<Split> {
    val streams = profile.streams ?: return emptyList()
    return listOf(0, 100, 120, 180, 200, 260, 280, 340, 360, 420, 500).zipWithNext { first, last ->
        val stats = requireNotNull(streams.interval(first..last))
        val start = requireNotNull(streams.meters(first))
        val meters = requireNotNull(streams.meters(last)) - start
        Split(meters, stats.seconds * 1000 / meters, null, stats.pulse, start, stats.power,
            stats.climbMeters, stats.descentMeters, temperature = stats.temperature, cadence = stats.cadence)
    }
}

internal class SplitBucket {
    var seconds = 0.0
    var beats = 0.0
    var measured = 0.0
    var joules = 0.0
    var powered = 0.0
    var startHeight: Double? = null
    var endHeight: Double? = null
    private var climb = 0.0
    private var descent = 0.0
    private var heights = false
    private var warmth = 0.0
    private var warmed = 0.0
    private var steps = 0.0
    private var stepping = 0.0
    val pulse get() = if (measured > 0) (beats / measured).roundToInt() else null
    val power get() = if (powered > 0) joules / powered else null
    val climbMeters get() = climb.takeIf { heights }?.roundToInt()
    val descentMeters get() = descent.takeIf { heights }?.roundToInt()
    val temperature get() = if (warmed > 0) warmth / warmed else null
    // Stops record zero cadence. Average only the time with steps or pedal strokes.
    val cadence get() = if (stepping > 0) steps / stepping else null

    fun add(dt: Double, hr: Double?, watts: Double?, rise: Double?, temp: Double? = null, rate: Double? = null) {
        seconds += dt
        if (hr != null && hr > 0) {
            beats += hr * dt
            measured += dt
        }
        if (watts != null && watts.isFinite() && watts >= 0) {
            joules += watts * dt
            powered += dt
        }
        if (rise != null) {
            heights = true
            if (rise > 0) climb += rise else descent -= rise
        }
        if (temp != null && temp.isFinite() && temp in -60.0..70.0) {
            warmth += temp * dt
            warmed += dt
        }
        if (rate != null && rate.isFinite() && rate > 0) {
            steps += rate * dt
            stepping += dt
        }
    }
}

// Each measurement describes the interval ending at its sample, including zero watts.
internal fun intervalStats(range: IntRange, time: List<Double?>, watts: List<Double?>,
                           heart: List<Double?> = emptyList(), level: List<Double?> = emptyList(),
                           resting: BooleanArray = booleanArrayOf(), temp: List<Double?> = emptyList(),
                           cadence: List<Double?> = emptyList()): SplitBucket? {
    if (range.first < 0 || range.last !in time.indices || range.first >= range.last) return null
    val bucket = SplitBucket()
    for (i in range.first + 1..range.last) {
        val dt = if (resting.getOrNull(i) == true) 0.0 else
            ((time[i] ?: continue) - (time[i - 1] ?: continue)).takeIf { it.isFinite() && it >= 0 } ?: continue
        val rise = level.getOrNull(i)?.let { h -> level.getOrNull(i - 1)?.let { h - it } }
        bucket.add(dt, heart.getOrNull(i), watts.getOrNull(i), rise, temp.getOrNull(i), cadence.getOrNull(i))
    }
    return bucket
}

internal fun parseProfile(body: String, movingSeconds: Int? = null, elapsedSeconds: Int? = null,
                          keepStreams: Boolean = false): Profile? {
    val data = JsonParser.parseString(body).asJsonObject
    fun stream(name: String) = data[name]?.takeIf { it.isJsonArray }?.asJsonArray
    val distance = stream("distance") ?: return null
    fun samples(name: String) = stream(name)?.map {
        if (it.isJsonPrimitive) it.asString.toDoubleOrNull()?.takeIf(Double::isFinite) else null
    }.orEmpty()
    val meters = samples("distance")
    val time = samples("time")
    val altitude = samples("altitude")
    // A dead band of ±1 m drops altimeter jitter from climbs. On seven recorded runs and rides
    // the total gain matched the figure Strava shows within 2 m.
    var held: Double? = null
    val level = altitude.map { h -> h?.let { (held ?: it).coerceIn(it - 1, it + 1) }?.also { held = it } }
    val heart = samples("heartrate").map { it?.takeIf { v -> v > 0 } }
    // Measured power is preferred. Strava estimates watts_calc for some rides.
    val estimated = stream("watts") == null && stream("watts_calc") != null
    val watts = samples(if (estimated) "watts_calc" else "watts").map { it?.takeIf { v -> v >= 0 } }
    val temp = samples("temp")
    val cadence = samples("cadence")
    val resting = stream("resting")?.let { values ->
        BooleanArray(values.size()) { i -> values[i].let { it.isJsonPrimitive && it.asBoolean } }
    } ?: booleanArrayOf()
    val total = meters.lastOrNull() ?: return null
    if (total !in 0.1..10_000_000.0 || distance.size() < 2) return null
    val adjusted = samples("grade_adjusted_distance").lastOrNull()?.takeIf { it > 0 }
    val heights = mutableListOf<Point>()
    val hearts = mutableListOf<Point>()
    val powers = mutableListOf<Point>()
    val km = List(ceil(total / 1000).toInt()) { SplitBucket() }
    val bins = List((total / 20).toInt().coerceIn(2, 100)) { SplitBucket() }
    val binWidth = total / bins.size
    var gain = 0.0
    var lastLevel: Double? = null
    var previous = -1
    for (i in meters.indices) {
        val x = meters[i] ?: continue
        if (x !in 0.0..total) continue
        val j = previous
        if (j >= 0 && x < meters[j]!!) continue
        previous = i
        val h = altitude.getOrNull(i)
        if (h != null) {
            heights.add(Point(x, h))
        }
        val l = level.getOrNull(i)
        if (l != null) {
            gain += max(0.0, l - (lastLevel ?: l))
            lastLevel = l
        }
        val hr = heart.getOrNull(i)
        if (hr != null) hearts.add(Point(x, hr))
        val w = watts.getOrNull(i)
        if (w != null) powers.add(Point(x, w))
        if (j < 0) continue
        val start = meters[j]!!
        val delta = x - start
        val paused = resting.getOrNull(i) == true
        val dt = if (paused) 0.0 else max(0.0, (time.getOrNull(i) ?: continue) - (time.getOrNull(j) ?: continue))
        val h0 = altitude.getOrNull(j)
        fun height(f: Double) = if (h != null && h0 != null) h0 + (h - h0) * f else null
        val l0 = level.getOrNull(j)
        val rise = if (l != null && l0 != null) l - l0 else null
        // Distribute a recording interval over every boundary it crosses.
        fun distribute(width: Double, buckets: List<SplitBucket>) {
            val first = floor(start / width).toInt().coerceAtMost(buckets.lastIndex)
            val last = max(first, ceil(x / width).toInt() - 1).coerceAtMost(buckets.lastIndex)
            for (index in first..last) {
                val a = if (delta == 0.0) 0.0 else ((index * width - start) / delta).coerceIn(0.0, 1.0)
                val b = if (delta == 0.0) 1.0 else (((index + 1) * width - start) / delta).coerceIn(0.0, 1.0)
                val seconds = dt * (b - a)
                val bucket = buckets[index]
                bucket.add(seconds, hr, w, rise?.times(b - a), temp.getOrNull(i), cadence.getOrNull(i))
                if (bucket.startHeight == null) bucket.startHeight = height(a)
                bucket.endHeight = height(b)
            }
        }
        distribute(1000.0, km)
        distribute(binWidth, bins)
    }
    val sampled = km.sumOf { it.seconds }
    val moving = movingSeconds?.takeIf { it > 0 }?.toDouble() ?: sampled
    val elapsed = elapsedSeconds?.takeIf { it > 0 }?.toDouble() ?: time.lastOrNull() ?: moving
    val measured = km.sumOf { it.measured }
    val average = if (measured > 0) (km.sumOf { it.beats } / measured).roundToInt() else null
    val splits = km.mapIndexedNotNull { i, bucket ->
        val length = min(1000.0, total - i * 1000.0)
        if (bucket.seconds <= 0 || length < 0.1) return@mapIndexedNotNull null
        val elevation = bucket.startHeight?.let { start -> bucket.endHeight?.let { (it - start).roundToInt() } }
        Split(length, bucket.seconds * 1000 / length, elevation, bucket.pulse, i * 1000.0, bucket.power,
            bucket.climbMeters, bucket.descentMeters, temperature = bucket.temperature, cadence = bucket.cadence)
    }
    val pace = bins.mapIndexedNotNull { i, bin ->
        if (bin.seconds > 0) Point((i + .5) * binWidth, bin.seconds * 1000 / binWidth) else null
    }
    val powered = km.sumOf { it.powered }
    fun binned(points: List<Point>, value: (SplitBucket) -> Double?) = if (points.size <= bins.size) points
        else bins.mapIndexedNotNull { i, bin -> value(bin)?.let { Point((i + .5) * binWidth, it) } }.ifEmpty { points }
    return Profile(total, moving, elapsed, adjusted, if (heights.size > 1) gain.roundToInt() else null,
        average, hearts.maxOfOrNull { it.value }?.roundToInt(), splits, heights,
        binned(hearts) { it.pulse?.toDouble() }, pace, power = binned(powers) { it.power },
        averagePower = if (powered > 0) (km.sumOf { it.joules } / powered).roundToInt() else null,
        maxPower = powers.maxOfOrNull { it.value }?.roundToInt(), estimatedPower = estimated && powers.isNotEmpty(),
        streams = if (keepStreams) SegmentStreams(meters, time, altitude, heart, watts, estimated, level, resting,
            temp, cadence) else null,
        curves = effortCurves(time, meters, heart, watts) { i -> resting.getOrNull(i) == true },
        clock = bins.runningFold(0.0) { sum, bin -> sum + bin.seconds }.mapIndexed { i, s -> Point(i * binWidth, s) })
}
