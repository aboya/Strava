package dev.stride.reader

import com.google.gson.JsonParser
import java.util.Locale
import kotlin.math.*

internal data class Point(val meters: Double, val value: Double)
internal data class Split(
    val meters: Double, val pace: Double, val elevation: Int?, val pulse: Int?, val start: Double = 0.0,
    val power: Double? = null, val climb: Int? = null, val descent: Int? = null
)
internal data class Effort(val seconds: Double, val value: Double)
internal data class Curves(val pace: List<Effort>, val heartHigh: List<Effort>, val heartLow: List<Effort>,
                           val power: List<Effort>)
internal data class Profile(
    val distance: Double, val moving: Double, val elapsed: Double, val adjusted: Double?,
    val gain: Int?, val pulse: Int?, val maxPulse: Int?, val splits: List<Split>,
    val altitude: List<Point>, val heart: List<Point>, val pace: List<Point>,
    val byLap: Boolean = false, val power: List<Point> = emptyList(), val averagePower: Int? = null,
    val maxPower: Int? = null, val estimatedPower: Boolean = false, val curves: Curves? = null,
    val streams: SegmentStreams? = null
) {
    val averagePace get() = moving * 1000 / distance
    val fastest get() = splits.filter { byLap || it.meters >= 999.99 }.minOfOrNull { it.pace }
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
    if (item.sport !in listOf("Бег", "Трейл", "Ходьба", "Поход", "VirtualRun")) return item.metrics
    val moving = profile?.takeIf { it.moving > 0 }
    val gap = moving?.adjusted?.let { duration(moving.moving * 1000 / it) + " /км" }
    val result = buildList {
        fun metric(label: String, value: String?) {
            if (!value.isNullOrBlank()) add(Metric(label, value))
        }
        metric("Дистанция", item.stat("Дистанция") ?: profile?.let { String.format(Locale.ROOT, "%.2f км", it.distance / 1000) })
        metric("Набор высоты", item.stat("Набор высоты") ?: profile?.gain?.let { "$it м" })
        metric("В движении", item.stat("В движении") ?: moving?.let { duration(it.moving) } ?: item.stat("Время"))
        metric("Средний темп", item.stat("Темп") ?: moving?.let { duration(it.averagePace) + " /км" })
        metric("Средний GAP", item.stat("GAP") ?: gap)
        metric("Калории", item.stat("Калории")?.let { if (it.any(Char::isLetter)) it else "$it ккал" })
    }
    return result.ifEmpty { item.metrics }
}

// A lap provides a mean, placed at its midpoint, and sometimes an average grade.
// Grade determines height relative to the start, not altitude above sea level.
internal fun parseLaps(body: String): Profile? {
    val laps = JsonParser.parseString(body).asJsonArray
    val splits = mutableListOf<Split>()
    val heart = mutableListOf<Point>()
    val pace = mutableListOf<Point>()
    val heights = mutableListOf(Point(0.0, 0.0))
    var distance = 0.0
    var elapsed = 0.0
    var moving = 0.0
    var measured = 0.0
    var beats = 0.0
    var peak = 0.0
    for (record in laps) {
        val lap = record.asJsonObject
        fun number(key: String) = lap[key]?.takeIf { it.isJsonPrimitive }?.asString
            ?.toDoubleOrNull()?.takeIf(Double::isFinite)
        val meters = number("distance")?.takeIf { it > 0 } ?: return null
        val seconds = number("moving_time")?.takeIf { it > 0 } ?: return null
        val hr = number("avg_hr")?.takeIf { it > 0 }
        val value = seconds * 1000 / meters
        val delta = number("avg_grade")?.let { meters * it / 100 }
        if (delta != null && heights.last().meters == distance) {
            heights += Point(distance + meters, heights.last().value + delta)
        }
        splits += Split(meters, value, delta?.roundToInt(), hr?.roundToInt(), distance)
        val midpoint = distance + meters / 2
        pace += Point(midpoint, value)
        if (hr != null) {
            heart += Point(midpoint, hr)
            measured += seconds
            beats += hr * seconds
        }
        peak = max(peak, number("max_hr") ?: 0.0)
        elapsed += number("elapsed_time") ?: seconds
        moving += seconds
        distance += meters
    }
    if (splits.isEmpty()) return null
    val average = if (measured > 0) (beats / measured).roundToInt() else null
    return Profile(distance, moving, elapsed, null, null, average, peak.takeIf { it > 0 }?.roundToInt(),
        splits, heights.takeIf { it.size > 1 }.orEmpty(), heart, pace, byLap = true)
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

private class Bucket {
    var seconds = 0.0
    var beats = 0.0
    var measured = 0.0
    var joules = 0.0
    var powered = 0.0
    var startHeight: Double? = null
    var endHeight: Double? = null
    var climb = 0.0
    var descent = 0.0
    var heights = false
    val pulse get() = if (measured > 0) (beats / measured).roundToInt() else null
    val power get() = if (powered > 0) joules / powered else null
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
    val resting = stream("resting")
    val total = meters.lastOrNull() ?: return null
    if (total !in 0.1..10_000_000.0 || distance.size() < 2) return null
    val adjusted = samples("grade_adjusted_distance").lastOrNull()?.takeIf { it > 0 }
    val heights = mutableListOf<Point>()
    val hearts = mutableListOf<Point>()
    val powers = mutableListOf<Point>()
    val km = List(ceil(total / 1000).toInt()) { Bucket() }
    val bins = List((total / 20).toInt().coerceIn(2, 100)) { Bucket() }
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
        val paused = resting != null && i < resting.size() && resting[i].let { it.isJsonPrimitive && it.asBoolean }
        val dt = if (paused) 0.0 else max(0.0, (time.getOrNull(i) ?: continue) - (time.getOrNull(j) ?: continue))
        val h0 = altitude.getOrNull(j)
        fun height(f: Double) = if (h != null && h0 != null) h0 + (h - h0) * f else null
        val l0 = level.getOrNull(j)
        val rise = if (l != null && l0 != null) l - l0 else null
        // Distribute a recording interval over every boundary it crosses.
        fun distribute(width: Double, buckets: List<Bucket>) {
            val first = floor(start / width).toInt().coerceAtMost(buckets.lastIndex)
            val last = max(first, ceil(x / width).toInt() - 1).coerceAtMost(buckets.lastIndex)
            for (index in first..last) {
                val a = if (delta == 0.0) 0.0 else ((index * width - start) / delta).coerceIn(0.0, 1.0)
                val b = if (delta == 0.0) 1.0 else (((index + 1) * width - start) / delta).coerceIn(0.0, 1.0)
                val seconds = dt * (b - a)
                val bucket = buckets[index]
                bucket.seconds += seconds
                if (hr != null) {
                    bucket.beats += hr * seconds
                    bucket.measured += seconds
                }
                if (w != null) {
                    bucket.joules += w * seconds
                    bucket.powered += seconds
                }
                if (bucket.startHeight == null) bucket.startHeight = height(a)
                bucket.endHeight = height(b)
                // Height is linear inside an interval, so its share counts as a climb or a descent.
                if (rise != null) {
                    bucket.heights = true
                    if (rise > 0) bucket.climb += rise * (b - a) else bucket.descent -= rise * (b - a)
                }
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
            bucket.climb.takeIf { bucket.heights }?.roundToInt(), bucket.descent.takeIf { bucket.heights }?.roundToInt())
    }
    val pace = bins.mapIndexedNotNull { i, bin ->
        if (bin.seconds > 0) Point((i + .5) * binWidth, bin.seconds * 1000 / binWidth) else null
    }
    val powered = km.sumOf { it.powered }
    fun binned(points: List<Point>, value: (Bucket) -> Double?) = if (points.size <= bins.size) points
        else bins.mapIndexedNotNull { i, bin -> value(bin)?.let { Point((i + .5) * binWidth, it) } }.ifEmpty { points }
    return Profile(total, moving, elapsed, adjusted, if (heights.size > 1) gain.roundToInt() else null,
        average, hearts.maxOfOrNull { it.value }?.roundToInt(), splits, heights,
        binned(hearts) { it.pulse?.toDouble() }, pace, power = binned(powers) { it.power },
        averagePower = if (powered > 0) (km.sumOf { it.joules } / powered).roundToInt() else null,
        maxPower = powers.maxOfOrNull { it.value }?.roundToInt(), estimatedPower = estimated && powers.isNotEmpty(),
        streams = if (keepStreams) SegmentStreams(meters, time, altitude, heart, watts, estimated) else null,
        curves = effortCurves(time, meters, heart, watts) { i ->
            resting != null && i < resting.size() && resting[i].let { it.isJsonPrimitive && it.asBoolean }
        })
}
