package dev.stride.reader.record

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * A position the smoother takes in, with its own accuracy. GNSS fixes may add the Doppler velocity:
 * speed and bearing with [velocitySigmaMps], the error of each velocity component.
 */
data class TrackObservation(
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    val sigmaM: Double,
    val speedMps: Double? = null,
    val bearingDeg: Double? = null,
    val velocitySigmaMps: Double? = null
)

/** A raw GNSS fix for [smoothRecords]. Null for the other sources. */
fun rawPosition(fix: LocationFix): TrackObservation? =
    if (fix.source != TrackLogWriter.SOURCE_GPS) null
    else TrackObservation(fix.fixWallMs, fix.lat, fix.lon, fix.accuracyMeters.toDouble())

/**
 * What the FIT file does not keep and the smoothing needs: the raw GNSS fixes, the turns of the phone and the time of
 * every record in ms.
 * The file rounds times down to a second, which is 12 m on a fast descent.
 */
class RawTrack(val times: List<Long>, val gps: List<TrackObservation>, val turns: TurnTrack? = null)

data class SmoothedPoint(val timeMs: Long, val lat: Double, val lon: Double)

/** A number of the plane: east + i·north. Multiplying by [turn] rotates counter-clockwise. */
private data class Vec(val x: Double, val y: Double) {
    operator fun plus(o: Vec) = Vec(x + o.x, y + o.y)
    operator fun minus(o: Vec) = Vec(x - o.x, y - o.y)
    operator fun times(k: Double) = Vec(x * k, y * k)
    operator fun times(o: Vec) = Vec(x * o.x - y * o.y, x * o.y + y * o.x)
    fun conj() = Vec(x, -y)
    val squared get() = x * x + y * y

    companion object {
        val ZERO = Vec(0.0, 0.0)
        fun turn(radians: Double) = Vec(cos(radians), sin(radians))
    }
}

/** What is known about the movement between two moments besides the positions. */
interface MotionHint {
    /** Counter-clockwise turn of the course in radians. */
    fun turn(fromMs: Long, toMs: Long): Double
    /** White-noise acceleration in m/s² left over after the turn. */
    fun accelSigma(atMs: Long): Double
}

/**
 * Offline forward-backward (Rauch–Tung–Striebel) smoothing with a constant-velocity model on a local plane. A forward
 * filter alone, like the fused provider, lags behind a turn and then overshoots; the backward pass also uses the fixes
 * after each moment. [accelSigma] is the white-noise acceleration in m/s². With a [MotionHint] the velocity turns as
 * the hint says. An observation more than [gateSigmas] from the prediction counts for less the further away it is.
 * Ignoring it would lose the track: after an overshoot the true positions are the ones that look far away.
 */
class TrackSmoother(private val accelSigma: Double = 1.5, private val gateSigmas: Double = 3.0) {

    // Position and velocity with their covariance: pp and vv are equal in all directions, pv = E[p·conj(v)].
    private data class State(val p: Vec, val v: Vec, val pp: Double, val pv: Vec, val vv: Double) {
        fun predict(step: Step): State {
            val dt = step.dt
            val q2 = step.accel * step.accel
            return State(
                p + step.move * v, step.turn * v,
                pp + 2 * (step.move * pv.conj()).x + dt * dt * vv + q2 * dt * dt * dt / 3,
                step.turn.conj() * (pv + step.move * vv) + Vec(q2 * dt * dt / 2, 0.0),
                vv + q2 * dt
            )
        }

        fun position(z: Vec, r: Double): State {
            val s = pp + r
            val y = z - p
            return State(p + y * (pp / s), v + pv.conj() * y * (1 / s),
                pp - pp * pp / s, pv - pv * (pp / s), vv - pv.squared / s)
        }

        fun velocity(z: Vec, r: Double): State {
            val s = vv + r
            val y = z - v
            return State(p + pv * y * (1 / s), v + y * (vv / s),
                pp - pv.squared / s, pv - pv * (vv / s), vv - vv * vv / s)
        }
    }

    // move carries the velocity into the position: half the turn is done on the way.
    private class Step(val dt: Double, radians: Double, val accel: Double) {
        val turn = Vec.turn(radians)
        val move = Vec.turn(radians / 2) * dt
    }

    // How much to widen the variance of an observation at this squared distance in sigmas from the prediction. Squared
    // again, so a single far point hardly pulls.
    private fun doubt(squared: Double) = maxOf(1.0, squared / (gateSigmas * gateSigmas)).let { it * it }

    /** Smoothed positions at [times], in ms. Times before the first observation take its position. */
    fun smooth(observations: List<TrackObservation>, times: List<Long>, hint: MotionHint? = null): List<SmoothedPoint> {
        if (observations.isEmpty() || times.isEmpty()) return emptyList()
        val sorted = observations.sortedBy { it.timeMs }
        val lat0 = sorted.first().lat
        val lon0 = sorted.first().lon
        val mx = METERS_PER_DEGREE * cos(lat0 * PI / 180)
        val moments = (sorted.map { it.timeMs } + times).distinct().sorted()
        val byTime = sorted.groupBy { it.timeMs }
        // steps[i] leads from moment i to i + 1.
        val steps = moments.zipWithNext { a, b ->
            Step((b - a) / 1000.0, hint?.turn(a, b) ?: 0.0, hint?.accelSigma(b) ?: accelSigma)
        }

        val first = sorted.first()
        var state = State(Vec.ZERO, Vec.ZERO, first.sigmaM * first.sigmaM, Vec.ZERO, START_VELOCITY_VARIANCE)
        val predicted = ArrayList<State>(moments.size)
        val filtered = ArrayList<State>(moments.size)
        moments.forEachIndexed { i, t ->
            if (i > 0) state = state.predict(steps[i - 1])
            predicted.add(state)
            byTime[t]?.forEach { o ->
                val z = Vec((o.lon - lon0) * mx, (o.lat - lat0) * METERS_PER_DEGREE)
                val r = o.sigmaM * o.sigmaM
                state = state.position(z, if (i == 0) r else r * doubt((z - state.p).squared / (state.pp + r)))
                val speed = o.speedMps
                val bearing = o.bearingDeg
                val sigma = o.velocitySigmaMps
                if (speed != null && bearing != null && sigma != null && sigma > 0) {
                    val rv = sigma * sigma
                    val zv = Vec(sin(bearing * PI / 180), cos(bearing * PI / 180)) * speed
                    state = state.velocity(zv, rv * doubt((zv - state.v).squared / (state.vv + rv)))
                }
            }
            filtered.add(state)
        }

        // Backward pass, means only: smoothed(k) = filtered(k) + C (smoothed(k+1) - predicted(k+1)).
        val positions = Array(moments.size) { filtered[it].p }
        var velocity = filtered.last().v
        for (k in moments.lastIndex - 1 downTo 0) {
            val f = filtered[k]
            val next = predicted[k + 1]
            val step = steps[k]
            val det = next.pp * next.vv - next.pv.squared
            if (det <= 0) {
                velocity = f.v
                continue
            }
            // C = Pf Fᴴ Pp⁻¹ with F = [[1, move], [0, turn]].
            val m00 = f.pv * step.move.conj() + Vec(f.pp, 0.0)
            val m01 = f.pv * step.turn.conj()
            val m10 = f.pv.conj() + step.move.conj() * f.vv
            val m11 = step.turn.conj() * f.vv
            val dp = positions[k + 1] - next.p
            val dv = velocity - next.v
            // Pp⁻¹ (dp, dv)
            val a = (dp * next.vv - next.pv * dv) * (1 / det)
            val b = (dv * next.pp - next.pv.conj() * dp) * (1 / det)
            positions[k] = f.p + m00 * a + m01 * b
            velocity = f.v + m10 * a + m11 * b
        }
        val index = moments.withIndex().associate { it.value to it.index }
        return times.map { t ->
            val p = positions[index.getValue(t)]
            SmoothedPoint(t, lat0 + p.y / METERS_PER_DEGREE, lon0 + p.x / mx)
        }
    }

    companion object {
        private const val METERS_PER_DEGREE = 111_195.0
        private const val START_VELOCITY_VARIANCE = 25.0
    }
}

/**
 * The track after the run, before the FIT file is finalized. Fused positions wobble a few metres around
 * the path, most after turns, and the wobble adds to the distance. Compared with a watch on the same runs
 * (2026-12-19 and 2026-12-22, `recordreplay --peer`), smoothing the recorded points with σ 5 m and 1 m/s²
 * halved the heading change per km and brought the distance from +1.1…+2.4 % to −0.5…−0.1 % of the watch;
 * the distance from the watch line stayed the same (p90 3 m). Stretches split at gaps longer than [GAP_MS]
 * (pauses, lost signal) are smoothed separately. The distance follows the smoothed path; where the filter
 * added none it still adds none. Only a stretch of a ride measured by a wheel sensor keeps its distance, see
 * [measuredByWheel].
 *
 * [gps] are raw GNSS positions with the reported accuracy as sigma, see [rawPosition], and [turns] the turns of the
 * phone. Both count only at speed, see [SourceBlend] and [TurnHint].
 */
fun smoothRecords(records: List<FitRecord>, sport: WorkoutSport, gps: List<TrackObservation> = emptyList(),
                  turns: TurnTrack? = null): List<FitRecord> {
    // Without GPS there is no path, the distance is that of the sensors.
    if (records.size < 3 || records.any { !it.hasPosition }) return records
    val stretches = mutableListOf<List<FitRecord>>()
    var from = 0
    for (i in 1..records.size) {
        if (i == records.size || records[i].timestampMs - records[i - 1].timestampMs > GAP_MS) {
            stretches.add(records.subList(from, i))
            from = i
        }
    }
    val accel = if (sport == WorkoutSport.BIKE) RIDE_ACCEL else TRACK_ACCEL
    val smoother = TrackSmoother(accel)
    val sortedGps = gps.sortedBy { it.timeMs }
    val positions = stretches.flatMap { stretch ->
        if (stretch.size < 3) stretch.map { SmoothedPoint(it.timestampMs, it.lat, it.lon) }
        else {
            val observations = SourceBlend.observations(stretch, sortedGps)
            val times = stretch.map { it.timestampMs }
            val plain = smoother.smooth(observations, times)
            if (turns == null || stretch.none { SourceBlend.share(it.speedMps) > 0 }) plain
            else smoother.smooth(observations, times, TurnHint(stretch, plain, turns, accel))
        }
    }
    val wheel = stretches.flatMap { stretch ->
        val measured = sport == WorkoutSport.BIKE && measuredByWheel(stretch)
        stretch.map { measured }
    }
    var distance = records.first().distanceMeters
    return records.mapIndexed { i, r ->
        val p = positions[i]
        if (i > 0) {
            val added = r.distanceMeters - records[i - 1].distanceMeters
            distance += when {
                wheel[i] -> added
                added <= 0 -> 0.0
                else -> GeoMath.distanceMeters(positions[i - 1].lat, positions[i - 1].lon, p.lat, p.lon)
            }
        }
        r.copy(lat = p.lat, lon = p.lon, distanceMeters = distance)
    }
}

/**
 * The file does not say where the distance of a ride came from. Without a wheel sensor each step is the distance
 * between the two points; wheel meters agree with it only by chance. In doubt the distance is kept.
 */
private fun measuredByWheel(stretch: List<FitRecord>): Boolean {
    val steps = stretch.zipWithNext { a, b ->
        abs(b.distanceMeters - a.distanceMeters - GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon))
    }
    return steps.count { it <= STEP_ROUNDING_M } < steps.size * 0.9
}

/**
 * How much the smoother trusts the recorded (fused) positions and the raw GNSS ones, by speed. Fused positions turn
 * about 1.75 s late: on foot that is within its noise, on a fast descent (2026-12-22 ride, 12 m/s) the track ran up to
 * 30 m straight on past a bend, onto the houses. Raw positions are noisier but turn on time (both measured against
 * the gyro). Their Doppler course is as late as fused, so it is not used. Up to [SLOW_MPS] only the recorded points
 * count: raw ones make a run worse (p90 3 → 9 m from the watch). From [FAST_MPS] mostly the raw ones do: points
 * further than 10 m from the watch went from 37 to 6 on that ride.
 */
private object SourceBlend {
    private const val SLOW_MPS = 5.0
    private const val FAST_MPS = 8.0
    private const val FAST_SIGMA_M = 20.0
    // The reported accuracy is pessimistic.
    private const val GPS_SCALE = 0.4
    private const val MIN_GPS_ACCURACY_M = 4.0
    private const val MAX_GPS_ACCURACY_M = 50.0
    private const val NEAR_MS = 1_500L

    // 0 on foot and on a climb, 1 at the speed of a descent.
    fun share(speedMps: Double) = ((speedMps - SLOW_MPS) / (FAST_MPS - SLOW_MPS)).coerceIn(0.0, 1.0)

    /** [stretch] and [gps] are in time order. */
    fun observations(stretch: List<FitRecord>, gps: List<TrackObservation>): List<TrackObservation> {
        val times = stretch.map { it.timestampMs }
        val near = gps.filter { it.timeMs in times.first()..times.last() && it.sigmaM <= MAX_GPS_ACCURACY_M }
        // Without a raw position nearby the recorded one is all there is.
        fun hasGps(at: Long): Boolean {
            val i = near.binarySearchBy(at) { it.timeMs }.let { if (it < 0) -it - 1 else it }
            return listOfNotNull(near.getOrNull(i - 1), near.getOrNull(i)).any { abs(it.timeMs - at) <= NEAR_MS }
        }
        val own = stretch.map {
            val share = if (hasGps(it.timestampMs)) share(it.speedMps) else 0.0
            TrackObservation(it.timestampMs, it.lat, it.lon, TRACK_SIGMA_M + share * (FAST_SIGMA_M - TRACK_SIGMA_M))
        }
        val raw = near.mapNotNull { fix ->
            val i = times.binarySearch(fix.timeMs).let { if (it < 0) -it - 1 else it }
            val share = share(stretch[i].speedMps)
            if (share <= 0) null
            else fix.copy(sigmaM = GPS_SCALE * fix.sigmaM.coerceAtLeast(MIN_GPS_ACCURACY_M) / sqrt(share))
        }
        return own + raw
    }
}

/**
 * Turns of the phone as turns of the bike. Fused and raw positions both cut a quick left-right bend (2026-12-22 ride,
 * 17 m from the road, over the houses), the gyroscope sees it at the right moment. The phone may also be turned in a
 * hand or a pocket: then its turn over a longer window does not agree with [plain], the path smoothed without it, and
 * there the turns are not used.
 */
private class TurnHint(stretch: List<FitRecord>, plain: List<SmoothedPoint>, private val turns: TurnTrack,
                       private val plainAccel: Double) : MotionHint {
    private val times = stretch.map { it.timestampMs }
    private val shares: List<Double>

    init {
        // Unwrapped, counter-clockwise from the east.
        val courses = DoubleArray(times.size)
        for (i in times.indices) {
            val a = plain[maxOf(i - 1, 0)]
            val b = plain[minOf(i + 1, times.lastIndex)]
            val course = atan2(b.lat - a.lat, (b.lon - a.lon) * cos(a.lat * PI / 180))
            courses[i] = if (i == 0) course else courses[i - 1] + TurnTracker.normal(course - courses[i - 1])
        }
        fun agrees(i: Int): Boolean {
            val from = maxOf(times[i] - WINDOW_MS, times.first())
            val to = minOf(times[i] + WINDOW_MS, times.last())
            val phone = turns.between(from, to) ?: return false
            return abs(TurnTracker.normal(value(courses::get, to) - value(courses::get, from) - phone)) <= MAX_DIFFERENCE
        }
        val doubtful = times.indices.filter { SourceBlend.share(stretch[it].speedMps) > 0 && !agrees(it) }.map { times[it] }
        shares = times.mapIndexed { i, t ->
            val near = doubtful.binarySearch(t).let { if (it < 0) -it - 1 else it }
            val close = listOfNotNull(doubtful.getOrNull(near - 1), doubtful.getOrNull(near)).any { abs(it - t) <= DOUBT_MS }
            if (close) 0.0 else SourceBlend.share(stretch[i].speedMps)
        }
    }

    private fun value(of: (Int) -> Double, at: Long): Double {
        val i = times.binarySearch(at)
        if (i >= 0) return of(i)
        val next = -i - 1
        if (next == 0) return of(0)
        if (next == times.size) return of(times.lastIndex)
        return of(next - 1) + (of(next) - of(next - 1)) * (at - times[next - 1]) / (times[next] - times[next - 1])
    }

    override fun turn(fromMs: Long, toMs: Long) = value(shares::get, toMs) * (turns.between(fromMs, toMs) ?: 0.0)
    override fun accelSigma(atMs: Long) = plainAccel + (TURN_ACCEL - plainAccel) * value(shares::get, atMs)

    private companion object {
        const val WINDOW_MS = 8_000L
        const val DOUBT_MS = 2_000L
        const val MAX_DIFFERENCE = PI / 3
    }
}

private const val GAP_MS = 10_000L
// The file keeps distances and coordinates to a centimetre.
private const val STEP_ROUNDING_M = 0.05
private const val TRACK_SIGMA_M = 5.0
private const val TRACK_ACCEL = 1.0
// A bend at speed takes more sideways acceleration than one on foot.
private const val RIDE_ACCEL = 1.5
// What the known turns leave: braking, speeding up and leaning.
private const val TURN_ACCEL = 0.4
