package dev.stride.reader.record

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Straightens the bends of a run where fused was carried away. With bad reception fused runs on past a bend at speed and
 * comes back later (2026-12-26 run, up to 12 m from the watch), while the gyroscope sees the bend at the right moment.
 * So there the path is smoothed again with the turns of the phone and little trust in the fused positions.
 *
 * Everywhere else fused is better than the gyroscope, so a stretch is replaced only if all of this holds:
 * - the two paths part by more than [APART_M];
 * - the reception is bad: the median accuracy of the raw GNSS [gps] is over [BAD_ACCURACY_M], or it is further than
 *   [FAR_GPS_M] from the track, whatever it claims. Lost altogether ([LOST_ACCURACY_M]) there is nothing to go by;
 * - there is a bend, and the turns of the phone follow the course of the track. Else the phone was moved.
 * Thresholds were chosen on the runs of 2026-12-23, 12-24 and 12-26 against a watch: the first two stay as they were.
 *
 * [turns] come from [GyroTurns]. Their drift is the difference from the course of the track averaged over a minute: over
 * so long the track is right. The paths are given at whole seconds, as the FIT file keeps the times of its records.
 */
fun bendCorrections(fused: List<TrackObservation>, gps: List<TrackObservation>, turns: TurnTrack): CompassResult {
    val fixes = increasing(fused)
    val raw = increasing(gps)
    if (raw.isEmpty() || fixes.isEmpty()) return CompassResult(emptyList(), 0, emptyMap())
    val corrections = mutableListOf<CompassCorrection>()
    val refusals = LinkedHashMap<String, Int>()
    var found = 0
    val settled = fixes.first().timeMs + START_MS
    var from = 0
    for (i in 1..fixes.size) if (i == fixes.size || fixes[i].timeMs - fixes[i - 1].timeMs > SPLIT_MS) {
        val stretch = fixes.subList(from, i)
        from = i
        if (stretch.last().timeMs - stretch.first().timeMs < 2 * EDGE_MS) continue
        val path = BendPath(stretch, raw, turns, settled)
        val accepted = mutableListOf<IntRange>()
        for (bend in path.bends()) {
            found++
            val refused = path.refusal(bend)
            if (refused == null) accepted.add(bend) else refusals.merge(refused, 1, Int::plus)
        }
        corrections.addAll(path.corrections(accepted))
    }
    return CompassResult(corrections, found, refusals)
}

private fun increasing(fixes: List<TrackObservation>) = fixes.sortedBy { it.timeMs }.distinctBy { it.timeMs }

private class BendPath(private val fixes: List<TrackObservation>, private val gps: List<TrackObservation>,
                       private val turns: TurnTrack, private val settledMs: Long) {
    private val times = fixes.map { it.timeMs }
    private val start = times.first()
    private val end = times.last()
    private val lat0 = fixes.first().lat
    private val lon0 = fixes.first().lon
    private val mx = METERS_PER_DEGREE * cos(lat0 * PI / 180)
    private val plain = smooth(TRACK_SIGMA_M, TrackSmoother(TRACK_ACCEL), null)
    private val gridSize = ((end - start) / GRID_MS).toInt() + 1
    // Unwrapped, counter-clockwise from the east, on the grid.
    private val course = DoubleArray(gridSize)
    // The turns of the phone without the drift, on the same grid, and where the gyroscope was silent.
    private val turned: DoubleArray
    private val silent = BooleanArray(gridSize)
    private val bent: List<SmoothedPoint>
    private val apart: DoubleArray

    init {
        for (i in 0 until gridSize) {
            val at = start + i * GRID_MS
            val x = at(plain, at + COURSE_MS) { (it.lon - lon0) * mx } - at(plain, at - COURSE_MS) { (it.lon - lon0) * mx }
            val y = at(plain, at + COURSE_MS) { (it.lat - lat0) * METERS_PER_DEGREE } -
                at(plain, at - COURSE_MS) { (it.lat - lat0) * METERS_PER_DEGREE }
            val now = atan2(y, x)
            course[i] = if (i == 0) now else course[i - 1] + TurnTracker.normal(now - course[i - 1])
        }
        val angles = DoubleArray(gridSize)
        for (i in 1 until gridSize) {
            val step = turns.between(start + (i - 1) * GRID_MS, start + i * GRID_MS)
            silent[i] = step == null
            angles[i] = angles[i - 1] + (step ?: (course[i] - course[i - 1]))
        }
        // Twice: the swing of a step goes out.
        val even = average(average(angles, STEP_CELLS), STEP_CELLS)
        val drift = DoubleArray(gridSize) { even[it] - course[it] }.let { average(average(it, DRIFT_CELLS), DRIFT_CELLS) }
        turned = DoubleArray(gridSize) { even[it] - drift[it] }
        bent = smooth(LOOSE_SIGMA_M, TrackSmoother(BEND_ACCEL), object : MotionHint {
            override fun turn(fromMs: Long, toMs: Long) = grid(turned, toMs) - grid(turned, fromMs)
            override fun accelSigma(atMs: Long) = BEND_ACCEL
        })
        apart = DoubleArray(times.size) { GeoMath.distanceMeters(plain[it].lat, plain[it].lon, bent[it].lat, bent[it].lon) }
    }

    private fun smooth(sigma: Double, smoother: TrackSmoother, hint: MotionHint?) =
        smoother.smooth(fixes.map { TrackObservation(it.timeMs, it.lat, it.lon, sigma) }, times, hint)

    private fun at(points: List<SmoothedPoint>, time: Long, of: (SmoothedPoint) -> Double): Double {
        val i = times.binarySearch(time)
        if (i >= 0) return of(points[i])
        val next = -i - 1
        if (next == 0) return of(points.first())
        if (next == points.size) return of(points.last())
        val a = of(points[next - 1])
        return a + (of(points[next]) - a) * (time - times[next - 1]) / (times[next] - times[next - 1])
    }

    private fun grid(values: DoubleArray, time: Long): Double {
        val place = ((time - start).toDouble() / GRID_MS).coerceIn(0.0, (values.size - 1).toDouble())
        val i = place.toInt().coerceAtMost(values.size - 2)
        return values[i] + (values[i + 1] - values[i]) * (place - i)
    }

    // A running mean over [cells], the ends are mirrored.
    private fun average(values: DoubleArray, cells: Int): DoubleArray {
        val n = values.size
        fun mirrored(i: Int): Double {
            val j = Math.floorMod(i, 2 * n)
            return values[if (j < n) j else 2 * n - 1 - j]
        }
        val before = cells / 2
        var sum = (-before until cells - before).sumOf(::mirrored)
        return DoubleArray(n) { i ->
            val mean = sum / cells
            sum += mirrored(i + cells - before) - mirrored(i - before)
            mean
        }
    }

    /** Where the two paths part, as indices of the fixes. */
    fun bends(): List<IntRange> {
        val out = mutableListOf<IntRange>()
        for (i in times.indices) {
            if (apart[i] <= APART_M) continue
            val open = out.lastOrNull()
            if (open != null && times[i] - times[open.last] <= JOIN_MS) out[out.lastIndex] = open.first..i else out.add(i..i)
        }
        // Near an end, and in the first minutes of a run, the drift is not known well.
        return out.filter { times[it.first] >= maxOf(settledMs, start + EDGE_MS) && times[it.last] <= end - EDGE_MS }
    }

    /** Why the turns of the phone are not used in this bend, null if they are. */
    fun refusal(bend: IntRange): String? {
        val from = times[bend.first] - AROUND_MS
        val to = times[bend.last] + AROUND_MS
        val near = gps.filter { it.timeMs in from..times[bend.last] + AROUND_MS / 2 }
        if (near.isEmpty() || near.maxOf { it.sigmaM } >= LOST_ACCURACY_M) return "no_gps"
        val accuracy = near.map { it.sigmaM }.sorted()[near.size / 2]
        val far = near.maxOf { fix ->
            GeoMath.distanceMeters(fix.lat, fix.lon, at(plain, fix.timeMs) { it.lat }, at(plain, fix.timeMs) { it.lon })
        }
        if (accuracy <= BAD_ACCURACY_M && far <= FAR_GPS_M) return "good_gps"
        val cells = ((from - start) / GRID_MS).toInt()..((to - start) / GRID_MS).toInt()
        // The averages reach further than the bend, and a silent sensor there spoils them.
        val reach = maxOf(cells.first - DRIFT_CELLS, 1)..minOf(cells.last + DRIFT_CELLS, gridSize - 1)
        if (reach.any { silent[it] }) return "no_sensor"
        // Turned in a hand nearby: the average spreads that over the bend.
        val hands = (cells.first - HANDS_CELLS).coerceAtLeast(0)..(cells.last + HANDS_CELLS).coerceAtMost(gridSize - 1) - BEND_CELLS
        if (hands.any { abs(turned[it + BEND_CELLS] - course[it + BEND_CELLS] - turned[it] + course[it]) * 180 / PI > MAX_JUMP_DEG })
            return "phone_moved"
        val sharpest = (cells.first..cells.last - BEND_CELLS).maxOf { abs(turned[it + BEND_CELLS] - turned[it]) }
        if (sharpest * 180 / PI <= MIN_BEND_DEG) return "straight"
        val differences = cells.map { turned[it] - course[it] }
        if (deviation(differences) * 180 / PI >= MAX_DEVIATION_DEG) return "phone_moved"
        val phone = cells.drop(1).map { turned[it] - turned[it - 1] }
        val track = cells.drop(1).map { course[it] - course[it - 1] }
        return if (correlation(phone, track) <= MIN_CORRELATION) "phone_moved" else null
    }

    private fun deviation(values: List<Double>): Double {
        val mean = values.average()
        return sqrt(values.sumOf { (it - mean) * (it - mean) } / values.size)
    }

    private fun correlation(a: List<Double>, b: List<Double>): Double {
        val spread = deviation(a) * deviation(b)
        if (spread == 0.0) return 0.0
        val ma = a.average()
        val mb = b.average()
        return a.indices.sumOf { (a[it] - ma) * (b[it] - mb) } / a.size / spread
    }

    /**
     * The paths through the [bends]. Each leaves the smoothed one where the two are close and returns to it softly.
     * Neighbours whose ends meet make one path: cut in two, its middle would be pulled back to the smoothed one.
     */
    fun corrections(bends: List<IntRange>): List<CompassCorrection> {
        val shares = DoubleArray(times.size)
        for (bend in bends) {
            var a = bend.first
            while (a > 0 && apart[a] > CLOSE_M && apart[a - 1] < apart[a]) a--
            var b = bend.last
            while (b < times.lastIndex && apart[b] > CLOSE_M && apart[b + 1] < apart[b]) b++
            for (i in maxOf(a - RAMP, 0)..minOf(b + RAMP, times.lastIndex))
                shares[i] = maxOf(shares[i], 1 - maxOf(a - i, i - b, 0).toDouble() / RAMP)
        }
        val out = mutableListOf<CompassCorrection>()
        var from = 0
        while (from < times.size) {
            if (shares[from] == 0.0) {
                from++
                continue
            }
            var to = from
            while (to < times.lastIndex && shares[to + 1] > 0) to++
            // With the untouched points on both sides, there the ends are joined to the track.
            val path = (maxOf(from - 1, 0)..minOf(to + 1, times.lastIndex)).map { i ->
                SmoothedPoint(Math.floorDiv(times[i], 1000L) * 1000, plain[i].lat + (bent[i].lat - plain[i].lat) * shares[i],
                    plain[i].lon + (bent[i].lon - plain[i].lon) * shares[i])
            }.distinctBy { it.timeMs }
            out.add(CompassCorrection(path.first().timeMs, path.last().timeMs, path))
            from = to + 1
        }
        return out
    }
}

private const val METERS_PER_DEGREE = 111_195.0
private const val TRACK_SIGMA_M = 5.0
private const val TRACK_ACCEL = 1.0
private const val LOOSE_SIGMA_M = 12.0
private const val BEND_ACCEL = 0.3
private const val SPLIT_MS = 10_000L
private const val START_MS = 120_000L
private const val EDGE_MS = 35_000L
private const val GRID_MS = GyroTurns.PERIOD_MS
private const val COURSE_MS = 1_500L
// Of the grid: 1 s, 30 s, 4 s and 15 s.
private const val STEP_CELLS = 5
private const val DRIFT_CELLS = 150
private const val BEND_CELLS = 20
private const val HANDS_CELLS = 75
private const val APART_M = 2.5
private const val CLOSE_M = 0.7
private const val JOIN_MS = 5_000L
private const val AROUND_MS = 6_000L
private const val BAD_ACCURACY_M = 17.0
private const val FAR_GPS_M = 30.0
private const val LOST_ACCURACY_M = 100.0
private const val MIN_BEND_DEG = 35.0
private const val MAX_DEVIATION_DEG = 30.0
private const val MAX_JUMP_DEG = 65.0
private const val MIN_CORRELATION = 0.4
private const val RAMP = 4
