package dev.stride.reader.record

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * A position the smoother takes in, with its own accuracy. GNSS fixes may add the Doppler velocity:
 * speed and bearing with [velocitySigmaMps], the error of each velocity component.
 */
internal data class TrackObservation(
    val timeMs: Long,
    val lat: Double,
    val lon: Double,
    val sigmaM: Double,
    val speedMps: Double? = null,
    val bearingDeg: Double? = null,
    val velocitySigmaMps: Double? = null
)

internal data class SmoothedPoint(val timeMs: Long, val lat: Double, val lon: Double)

/**
 * Offline forward-backward (Rauch–Tung–Striebel) smoothing with a constant-velocity model, each axis of a local
 * plane on its own. A forward filter alone, like the fused provider, lags behind a turn and then overshoots;
 * the backward pass also uses the fixes after each moment. [accelSigma] is the white-noise acceleration in m/s².
 * A position more than [gateSigmas] from the prediction is ignored.
 */
internal class TrackSmoother(private val accelSigma: Double = 1.5, private val gateSigmas: Double = 5.0) {

    private class Axis(var p: Double, var v: Double, var pp: Double, var pv: Double, var vv: Double) {
        fun predict(dt: Double, q: Double) {
            val q2 = q * q
            pp += 2 * dt * pv + dt * dt * vv + q2 * dt * dt * dt / 3
            pv += dt * vv + q2 * dt * dt / 2
            vv += q2 * dt
            p += v * dt
        }

        fun position(z: Double, r: Double) {
            val s = pp + r
            val k0 = pp / s
            val k1 = pv / s
            val y = z - p
            p += k0 * y
            v += k1 * y
            vv -= k1 * pv
            pv -= k0 * pv
            pp -= k0 * pp
        }

        fun velocity(z: Double, r: Double) {
            val s = vv + r
            val k0 = pv / s
            val k1 = vv / s
            val y = z - v
            p += k0 * y
            v += k1 * y
            pp -= k0 * pv
            pv -= k0 * vv
            vv -= k1 * vv
        }

        fun innovation(z: Double, r: Double) = (z - p) * (z - p) / (pp + r)
        fun copy() = Axis(p, v, pp, pv, vv)
    }

    /** Smoothed positions at [times], in ms. Times before the first observation take its position. */
    fun smooth(observations: List<TrackObservation>, times: List<Long>): List<SmoothedPoint> {
        if (observations.isEmpty() || times.isEmpty()) return emptyList()
        val sorted = observations.sortedBy { it.timeMs }
        val lat0 = sorted.first().lat
        val lon0 = sorted.first().lon
        val mx = METERS_PER_DEGREE * cos(lat0 * PI / 180)
        val steps = (sorted.map { it.timeMs } + times).distinct().sorted()
        val byTime = sorted.groupBy { it.timeMs }

        val first = sorted.first()
        val r0 = first.sigmaM * first.sigmaM
        var x = Axis(0.0, 0.0, r0, 0.0, START_VELOCITY_VARIANCE)
        var y = Axis(0.0, 0.0, r0, 0.0, START_VELOCITY_VARIANCE)
        val predicted = ArrayList<Pair<Axis, Axis>>(steps.size)
        val filtered = ArrayList<Pair<Axis, Axis>>(steps.size)
        steps.forEachIndexed { i, t ->
            if (i > 0) {
                val dt = (t - steps[i - 1]) / 1000.0
                x.predict(dt, accelSigma)
                y.predict(dt, accelSigma)
            }
            predicted.add(x.copy() to y.copy())
            byTime[t]?.forEach { o ->
                val zx = (o.lon - lon0) * mx
                val zy = (o.lat - lat0) * METERS_PER_DEGREE
                val r = o.sigmaM * o.sigmaM
                if (i == 0 || x.innovation(zx, r) + y.innovation(zy, r) <= gateSigmas * gateSigmas) {
                    x.position(zx, r)
                    y.position(zy, r)
                }
                val speed = o.speedMps
                val bearing = o.bearingDeg
                val sigma = o.velocitySigmaMps
                if (speed != null && bearing != null && sigma != null && sigma > 0) {
                    val rv = sigma * sigma
                    val vx = speed * sin(bearing * PI / 180)
                    val vy = speed * cos(bearing * PI / 180)
                    if ((vx - x.v) * (vx - x.v) / (x.vv + rv) + (vy - y.v) * (vy - y.v) / (y.vv + rv) <= gateSigmas * gateSigmas) {
                        x.velocity(vx, rv)
                        y.velocity(vy, rv)
                    }
                }
            }
            filtered.add(x.copy() to y.copy())
        }

        // Backward pass, means only: smoothed(k) = filtered(k) + C (smoothed(k+1) - predicted(k+1)).
        val sx = DoubleArray(steps.size)
        val sy = DoubleArray(steps.size)
        val svx = DoubleArray(steps.size)
        val svy = DoubleArray(steps.size)
        val last = steps.lastIndex
        sx[last] = filtered[last].first.p; svx[last] = filtered[last].first.v
        sy[last] = filtered[last].second.p; svy[last] = filtered[last].second.v
        for (k in last - 1 downTo 0) {
            val dt = (steps[k + 1] - steps[k]) / 1000.0
            fun back(f: Axis, p: Axis, sp: Double, sv: Double): Pair<Double, Double> {
                // C = Pf Fᵀ Pp⁻¹ with F = [[1, dt], [0, 1]].
                val m00 = f.pp + f.pv * dt
                val m01 = f.pv
                val m10 = f.pv + f.vv * dt
                val m11 = f.vv
                val det = p.pp * p.vv - p.pv * p.pv
                if (det <= 0) return f.p to f.v
                val i00 = p.vv / det
                val i01 = -p.pv / det
                val i11 = p.pp / det
                val dp = sp - p.p
                val dv = sv - p.v
                val c00 = m00 * i00 + m01 * i01
                val c01 = m00 * i01 + m01 * i11
                val c10 = m10 * i00 + m11 * i01
                val c11 = m10 * i01 + m11 * i11
                return (f.p + c00 * dp + c01 * dv) to (f.v + c10 * dp + c11 * dv)
            }
            back(filtered[k].first, predicted[k + 1].first, sx[k + 1], svx[k + 1]).let { sx[k] = it.first; svx[k] = it.second }
            back(filtered[k].second, predicted[k + 1].second, sy[k + 1], svy[k + 1]).let { sy[k] = it.first; svy[k] = it.second }
        }
        val index = steps.withIndex().associate { it.value to it.index }
        return times.map { t ->
            val k = index.getValue(t)
            SmoothedPoint(t, lat0 + sy[k] / METERS_PER_DEGREE, lon0 + sx[k] / mx)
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
 * (pauses, lost signal) are smoothed separately. Run and walk distance follows the smoothed path; where the
 * filter added no distance it still adds none. A ride keeps its distance, which may come from a wheel sensor.
 */
internal fun smoothRecords(records: List<FitRecord>, sport: WorkoutSport): List<FitRecord> {
    if (records.size < 3) return records
    val stretches = mutableListOf<List<FitRecord>>()
    var from = 0
    for (i in 1..records.size) {
        if (i == records.size || records[i].timestampMs - records[i - 1].timestampMs > GAP_MS) {
            stretches.add(records.subList(from, i))
            from = i
        }
    }
    val smoother = TrackSmoother(TRACK_ACCEL)
    val positions = stretches.flatMap { stretch ->
        if (stretch.size < 3) stretch.map { SmoothedPoint(it.timestampMs, it.lat, it.lon) }
        else smoother.smooth(stretch.map { TrackObservation(it.timestampMs, it.lat, it.lon, TRACK_SIGMA_M) },
            stretch.map { it.timestampMs })
    }
    var distance = records.first().distanceMeters
    return records.mapIndexed { i, r ->
        val p = positions[i]
        if (i > 0) {
            val added = r.distanceMeters - records[i - 1].distanceMeters
            distance += when {
                sport == WorkoutSport.BIKE -> added
                added <= 0 -> 0.0
                else -> GeoMath.distanceMeters(positions[i - 1].lat, positions[i - 1].lon, p.lat, p.lon)
            }
        }
        r.copy(lat = p.lat, lon = p.lon, distanceMeters = distance)
    }
}

private const val GAP_MS = 10_000L
private const val TRACK_SIGMA_M = 5.0
private const val TRACK_ACCEL = 1.0
