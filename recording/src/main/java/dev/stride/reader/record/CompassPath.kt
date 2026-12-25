package dev.stride.reader.record

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sqrt

/** A fused fix for [compassCorrections]. Speed and bearing are null where the provider gave none. */
data class CourseFix(val timeMs: Long, val lat: Double, val lon: Double, val speedMps: Double?, val bearingDeg: Double?)

/** The path walked by the compass between two moments, one point a second. */
class CompassCorrection(val fromMs: Long, val toMs: Long, val path: List<SmoothedPoint>)

/** What [compassCorrections] did with every stretch of bad reception. */
class CompassResult(val corrections: List<CompassCorrection>, val stretches: Int, val refusals: Map<String, Int>)

/**
 * East and north rows of the phone-to-world rotation, averaged over each second of wall clock. The averaging takes the
 * swing of a step out.
 */
class PhoneAttitude {
    private val sums = HashMap<Long, DoubleArray>()

    /** Vector part of the unit quaternion of the rotation vector with the magnetometer, w ≥ 0. */
    fun add(timeMs: Long, x: Double, y: Double, z: Double) {
        val w = sqrt((1 - x * x - y * y - z * z).coerceAtLeast(0.0))
        val sum = sums.getOrPut(Math.floorDiv(timeMs, 1000L)) { DoubleArray(7) }
        sum[0] += 1 - 2 * (y * y + z * z)
        sum[1] += 2 * (x * y - z * w)
        sum[2] += 2 * (x * z + y * w)
        sum[3] += 2 * (x * y + z * w)
        sum[4] += 1 - 2 * (x * x + z * z)
        sum[5] += 2 * (y * z - x * w)
        sum[6] += 1.0
    }

    /** The first two rows of a rotation matrix from the phone to the world. */
    fun addRows(timeMs: Long, rows: FloatArray) {
        val sum = sums.getOrPut(Math.floorDiv(timeMs, 1000L)) { DoubleArray(7) }
        for (i in 0 until 6) sum[i] += rows[i].toDouble()
        sum[6] += 1.0
    }

    internal fun at(second: Long): DoubleArray? = sums[second]?.let { s -> DoubleArray(6) { s[it] / s[6] } }
}

/** The attitude of the phone from an .imu file. */
fun readAttitude(stream: InputStream): PhoneAttitude {
    val bytes = ByteArray(ImuLog.RECORD_BYTES)
    val record = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun next(): Boolean {
        var got = 0
        while (got < bytes.size) {
            val n = stream.read(bytes, got, bytes.size - got)
            if (n < 0) return false
            got += n
        }
        return true
    }
    require(next() && bytes.copyOf(ImuLog.MAGIC.size).contentEquals(ImuLog.MAGIC)) { "imu_header" }
    val attitude = PhoneAttitude()
    var offsetMs: Long? = null
    while (next()) {
        val word = record.getLong(0)
        val tMs = (word and ImuLog.TIME_MASK) / 1_000_000
        val tag = (word ushr ImuLog.TIME_BITS).toInt()
        if (tag == 0) offsetMs = record.getLong(8) - tMs
        else if (tag and ((1 shl ImuLog.KIND_BITS) - 1) == ImuKind.ROT.code) offsetMs?.let {
            attitude.add(it + tMs, record.getFloat(8).toDouble(), record.getFloat(12).toDouble(), record.getFloat(16).toDouble())
        }
    }
    return attitude
}

/**
 * Replaces the fused path where the reception is bad and the compass can be trusted. Between buildings fused may leave
 * the street for half a minute and still claim 4 m (2026-12-25 walk, 11 m into a house); only the accuracy of the raw
 * GNSS fixes [gpsAccuracy] (time in ms to metres) tells that the reception is bad. Raw positions are not used: on foot
 * they are worse than fused.
 *
 * The phone lies in a pocket at any angle, so the direction of travel in its own axes is learnt from the fused course
 * on both sides of the stretch. The two sides must agree, else the phone was moved or the compass is disturbed. The path
 * by the compass and the fused speed is then turned and stretched to join the fused positions at the ends; a large turn
 * or stretch also means it is wrong.
 *
 * Only a walk is corrected. On a run (2026-12-24) the result looked no better than fused on the map, and a ride already
 * follows raw GNSS and the turns of the phone in [smoothRecords].
 */
fun compassCorrections(fused: List<CourseFix>, gpsAccuracy: List<Pair<Long, Double>>, attitude: PhoneAttitude,
                       sport: WorkoutSport): CompassResult {
    if (sport != WorkoutSport.WALK || fused.size < 2) return CompassResult(emptyList(), 0, emptyMap())
    return CompassPath(fused, gpsAccuracy, attitude).run()
}

private class CompassPath(fused: List<CourseFix>, gpsAccuracy: List<Pair<Long, Double>>, private val attitude: PhoneAttitude) {
    private class Refused(val reason: String) : Exception(reason, null, false, false)
    private class Candidate(val from: Long, val to: Long, val path: Map<Long, Point>, val cost: Double)
    private class Point(val x: Double, val y: Double)

    private fun second(ms: Long) = (ms / 1000.0).roundToLong()
    private val fixes = fused.associateBy { second(it.timeMs) }
    private val accuracy = gpsAccuracy.associate { second(it.first) to it.second }
    private val first = fixes.keys.min()
    private val last = fixes.keys.max()
    private val lat0 = fused.first().lat
    private val lon0 = fused.first().lon
    private val mx = METERS_PER_DEGREE * cos(lat0 * PI / 180)
    private val points = fixes.mapValues { (_, f) -> Point((f.lon - lon0) * mx, (f.lat - lat0) * METERS_PER_DEGREE) }

    fun run(): CompassResult {
        val stretches = badStretches()
        val refusals = LinkedHashMap<String, Int>()
        // Each with the bad stretch it was made for.
        val found = mutableListOf<Pair<LongRange, Candidate>>()
        for (stretch in stretches) {
            val best = widen(stretch.first, stretch.last, refusals) ?: continue
            val previous = found.lastOrNull()
            if (previous == null || best.from >= previous.second.to) {
                found.add(stretch to best)
                continue
            }
            // Widened stretches met: fused did not recover between them, so they are one. Else the better one stays.
            val whole = previous.first.first..stretch.last
            val joined = widen(whole.first, whole.last, LinkedHashMap())
            val before = found.getOrNull(found.lastIndex - 1)
            if (joined != null && (before == null || joined.from >= before.second.to)) found[found.lastIndex] = whole to joined
            else if (best.cost < previous.second.cost) found[found.lastIndex] = stretch to best
        }
        return CompassResult(found.map { (_, c) ->
            CompassCorrection(c.from * 1000, c.to * 1000, c.path.entries.sortedBy { it.key }.map { (t, p) ->
                SmoothedPoint(t * 1000, lat0 + p.y / METERS_PER_DEGREE, lon0 + p.x / mx)
            })
        }, stretches.size, refusals)
    }

    private fun meanAccuracy(t: Long, half: Long): Double {
        val near = (t - half..t + half).mapNotNull { accuracy[it] }
        return if (near.isEmpty()) NO_FIX_ACCURACY_M else near.average()
    }

    private fun badStretches(): List<LongRange> {
        val out = mutableListOf<LongRange>()
        for (t in first..last) {
            if (meanAccuracy(t, 3) <= BAD_ACCURACY_M) continue
            val open = out.lastOrNull()
            if (open != null && t - open.last <= JOIN_S) out[out.lastIndex] = open.first..t else out.add(t..t)
        }
        return out.map { it.first - EDGE_S..it.last + EDGE_S }.filter { it.last - it.first in MIN_S..MAX_S }
    }

    /** Fused recovers later than the reception, so the ends move out to where the two paths agree. */
    private fun widen(from: Long, to: Long, refusals: MutableMap<String, Int>): Candidate? {
        var best: Candidate? = null
        val reasons = LinkedHashMap<String, Int>()
        for (before in 0L..30L step 10) for (after in 0L..60L step 10) {
            val a = maxOf(first, from - before)
            val b = minOf(last, to + after)
            if (b - a > MAX_S) continue
            val path = try {
                solve(a, b)
            } catch (e: Refused) {
                reasons.merge(e.reason, 1, Int::plus)
                continue
            }
            val outside = path.filterKeys { it !in from..to }.mapNotNull { (t, p) -> points[t]?.let { hypot(p.x - it.x, p.y - it.y) } }
            if (before + after > 0 && outside.size < 8) continue
            val cost = (if (outside.isEmpty()) UNKNOWN_FIT_M else outside.average()) + WIDEN_COST * (before + after)
            if (best == null || cost < best.cost) best = Candidate(path.keys.min(), path.keys.max(), path, cost)
        }
        val result = best
        val reason = when {
            result == null -> reasons.maxByOrNull { it.value }?.key ?: "length"
            result.cost > MAX_COST_M -> "ends"
            else -> return result
        }
        refusals.merge(reason, 1, Int::plus)
        return null
    }

    private class Calibration(val second: Long, val axis: DoubleArray, val east: Double, val north: Double)

    // The direction of travel in the axes of the phone, for every second with good reception.
    private fun calibration(seconds: LongRange) = seconds.mapNotNull { t ->
        val fix = fixes[t] ?: return@mapNotNull null
        val bearing = fix.bearingDeg ?: return@mapNotNull null
        val m = attitude.at(t) ?: return@mapNotNull null
        if ((fix.speedMps ?: 0.0) <= MOVING_MPS || meanAccuracy(t, 2) >= BAD_ACCURACY_M) return@mapNotNull null
        val east = sin(bearing * PI / 180)
        val north = cos(bearing * PI / 180)
        Calibration(t, DoubleArray(3) { m[it] * east + m[it + 3] * north }, east, north)
    }

    private fun mean(side: List<Calibration>) = DoubleArray(3) { j -> side.sumOf { it.axis[j] } / side.size }

    private fun heading(m: DoubleArray, axis: DoubleArray) =
        Point((0..2).sumOf { m[it] * axis[it] }, (0..2).sumOf { m[it + 3] * axis[it] })

    // Degrees between the course predicted by the other side and the fused one.
    private fun misses(side: List<Calibration>, axis: DoubleArray) = side.mapNotNull { c ->
        val h = heading(attitude.at(c.second)!!, axis)
        if (hypot(h.x, h.y) <= MIN_HORIZONTAL) null
        else abs(atan2(h.x * c.north - h.y * c.east, h.x * c.east + h.y * c.north)) * 180 / PI
    }

    private fun solve(from: Long, to: Long): Map<Long, Point> {
        var a = from
        while (a > first && a !in points) a--
        var b = to
        while (b < last && b !in points) b++
        val start = points[a] ?: throw Refused("edge")
        val end = points[b] ?: throw Refused("edge")
        val left = calibration(a - CALIBRATION_S until a)
        val right = calibration(b + 1..b + CALIBRATION_S)
        if (left.size < MIN_CALIBRATION || right.size < MIN_CALIBRATION) throw Refused("calibration")
        val axisLeft = mean(left)
        val axisRight = mean(right)
        val angles = (misses(right, axisLeft) + misses(left, axisRight)).sorted()
        if (angles.isEmpty() || angles[(angles.size - 1) / 2] > MAX_MISS_DEG) throw Refused("compass")

        val path = LinkedHashMap<Long, Point>()
        var x = 0.0
        var y = 0.0
        var speed = 0.0
        path[a] = Point(x, y)
        for (t in a until b) {
            val m = attitude.at(t) ?: throw Refused("no_sensor")
            val share = (t - a).toDouble() / (b - a)
            val h = heading(m, DoubleArray(3) { axisLeft[it] * (1 - share) + axisRight[it] * share })
            val length = hypot(h.x, h.y)
            fixes[t]?.let { speed = it.speedMps ?: 0.0 }
            if (length > 0) {
                x += speed * h.x / length
                y += speed * h.y / length
            }
            path[t + 1] = Point(x, y)
        }
        // Join the ends: a rotation and a scale, as the complex number net / walked.
        val netX = end.x - start.x
        val netY = end.y - start.y
        val walked = x * x + y * y
        if (hypot(netX, netY) < MIN_NET_M || sqrt(walked) < MIN_NET_M) throw Refused("short")
        val kx = (netX * x + netY * y) / walked
        val ky = (netY * x - netX * y) / walked
        if (hypot(kx, ky) !in MIN_SCALE..MAX_SCALE || abs(atan2(ky, kx)) * 180 / PI > MAX_TURN_DEG) throw Refused("closure")
        return path.mapValues { (_, p) -> Point(start.x + p.x * kx - p.y * ky, start.y + p.x * ky + p.y * kx) }
    }

    private companion object {
        const val METERS_PER_DEGREE = 111_195.0
        const val BAD_ACCURACY_M = 20.0
        const val NO_FIX_ACCURACY_M = 99.0
        const val JOIN_S = 10L
        const val EDGE_S = 3L
        const val MIN_S = 15L
        const val MAX_S = 150L
        const val CALIBRATION_S = 90L
        const val MIN_CALIBRATION = 20
        const val MOVING_MPS = 0.7
        const val MIN_HORIZONTAL = 0.05
        const val MAX_MISS_DEG = 15.0
        const val MIN_NET_M = 10.0
        const val MIN_SCALE = 0.75
        const val MAX_SCALE = 1.33
        const val MAX_TURN_DEG = 20.0
        const val WIDEN_COST = 0.03
        const val UNKNOWN_FIT_M = 6.0
        const val MAX_COST_M = 6.0
    }
}

/**
 * Smoothed [records] with the positions inside the [corrections] moved onto the path of the compass. The path was joined
 * to raw fused positions, so what smoothing has moved at its ends is spread along it. The distance follows the new line,
 * where there was none it stays none.
 */
fun applyCorrections(records: List<FitRecord>, corrections: List<CompassCorrection>): List<FitRecord> {
    val out = records.toMutableList()
    val moved = BooleanArray(records.size)
    for (c in corrections) {
        val inside = records.indices.filter { records[it].timestampMs in c.fromMs..c.toMs }
        if (inside.size < 3) continue
        val first = records[inside.first()]
        val last = records[inside.last()]
        val (startLat, startLon) = c.at(first.timestampMs)
        val (endLat, endLon) = c.at(last.timestampMs)
        for (i in inside) {
            val r = records[i]
            val f = (r.timestampMs - first.timestampMs).toDouble() / (last.timestampMs - first.timestampMs)
            val (lat, lon) = c.at(r.timestampMs)
            out[i] = r.copy(lat = lat + (first.lat - startLat) * (1 - f) + (last.lat - endLat) * f,
                lon = lon + (first.lon - startLon) * (1 - f) + (last.lon - endLon) * f)
            moved[i] = true
        }
    }
    for (i in 1 until out.size) {
        val step = records[i].distanceMeters - records[i - 1].distanceMeters
        val length = if (step > 0 && moved[i] && moved[i - 1])
            GeoMath.distanceMeters(out[i - 1].lat, out[i - 1].lon, out[i].lat, out[i].lon) else step
        out[i] = out[i].copy(distanceMeters = out[i - 1].distanceMeters + length)
    }
    return out
}

private fun CompassCorrection.at(timeMs: Long): Pair<Double, Double> {
    val i = path.indexOfLast { it.timeMs <= timeMs }.coerceAtLeast(0)
    val a = path[i]
    val b = path.getOrNull(i + 1) ?: return a.lat to a.lon
    val f = (timeMs - a.timeMs).toDouble() / (b.timeMs - a.timeMs)
    return a.lat + (b.lat - a.lat) * f to a.lon + (b.lon - a.lon) * f
}
