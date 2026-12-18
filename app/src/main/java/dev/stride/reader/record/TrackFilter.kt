package dev.stride.reader.record

import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

internal data class GpsSample(
    val timestampMs: Long,
    val lat: Double,
    val lon: Double,
    val altitudeMeters: Double?,
    val accuracyMeters: Float,
    val gpsSpeedMps: Double?,
    val bearingDeg: Float?
)

internal data class SensorSnapshot(
    val heartRate: Int? = null,
    val cadence: Int? = null,
    val power: Int? = null,
    val temperatureC: Int? = null,
    val bikeSpeedMps: Double? = null,
    val bikeDistanceDeltaM: Double? = null,
    val runSpeedMps: Double? = null
)

internal object GeoMath {
    private const val EARTH_RADIUS_M = 6_371_000.0

    fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val a = sin(dLat / 2).pow(2) + cos(rLat1) * cos(rLat2) * sin(dLon / 2).pow(2)
        return 2.0 * EARTH_RADIUS_M * atan2(sqrt(a), sqrt((1.0 - a).coerceAtLeast(0.0)))
    }

    fun bearingDegrees(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Float {
        val rLat1 = Math.toRadians(lat1)
        val rLat2 = Math.toRadians(lat2)
        val dLon = Math.toRadians(lon2 - lon1)
        val y = sin(dLon) * cos(rLat2)
        val x = cos(rLat1) * sin(rLat2) - sin(rLat1) * cos(rLat2) * cos(dLon)
        val deg = Math.toDegrees(atan2(y, x))
        return ((deg + 360.0) % 360.0).toFloat()
    }
}

/**
 * Filters raw GPS fixes, applies low-speed & accelerometer stationary suppression,
 * resolves speed/distance priority per workout sport, and performs 30s speed-weighted
 * Catmull-Rom spline correction.
 */
internal class TrackFilter(
    initialRecords: List<FitRecord> = emptyList(),
    initialDistanceMeters: Double = initialRecords.lastOrNull()?.distanceMeters ?: 0.0
) {
    private val points = initialRecords.toMutableList()
    private var totalDistance = initialDistanceMeters
    private var smoothedGpsSpeed = initialRecords.lastOrNull()?.speedMps ?: 0.0
    private var lastFix: GpsSample? = null
    private var estLat: Double = initialRecords.lastOrNull()?.lat ?: Double.NaN
    private var estLon: Double = initialRecords.lastOrNull()?.lon ?: Double.NaN
    private var lastEstSampleMs: Long = initialRecords.lastOrNull()?.timestampMs ?: 0L
    private var movingStreak: Int = 0
    private var lastSplineRunMs = initialRecords.firstOrNull()?.timestampMs ?: 0L

    fun currentPoints(): List<FitRecord> = points.toList()
    fun totalDistanceMeters(): Double = totalDistance
    fun smoothedSpeedMps(): Double = smoothedGpsSpeed

    fun resolveSpeedAndDistance(
        sport: WorkoutSport,
        gpsDeltaM: Double,
        dtSeconds: Double,
        rawGpsSpeed: Double?,
        sensors: SensorSnapshot
    ): Pair<Double, Double> {
        val instantGpsSpeed = rawGpsSpeed?.takeIf { it.isFinite() && it >= 0.0 }
            ?: if (dtSeconds > 0.2) (gpsDeltaM / dtSeconds) else smoothedGpsSpeed
        smoothedGpsSpeed = if (smoothedGpsSpeed == 0.0) instantGpsSpeed
        else 0.35 * instantGpsSpeed + 0.65 * smoothedGpsSpeed

        return when (sport) {
            WorkoutSport.BIKE -> {
                val speed = sensors.bikeSpeedMps ?: smoothedGpsSpeed
                val distDelta = sensors.bikeDistanceDeltaM ?: gpsDeltaM
                speed to distDelta
            }
            WorkoutSport.RUN -> {
                val speed = sensors.runSpeedMps ?: smoothedGpsSpeed
                // Distance for Run always comes from GPS even if Stryd/footpod is connected.
                speed to gpsDeltaM
            }
            WorkoutSport.WALK -> {
                val speed = sensors.runSpeedMps ?: smoothedGpsSpeed
                speed to gpsDeltaM
            }
        }
    }

    /**
     * Evaluates a new GPS sample. Returns the accepted FitRecord (or null if filtered out)
     * plus any spline-updated (index, FitRecord) pairs when the 30s spline pass runs.
     */
    fun offer(
        sample: GpsSample,
        sport: WorkoutSport,
        sensors: SensorSnapshot,
        accelMoving: Boolean?,
        pollIntervalMs: Long = 1_000L
    ): Pair<FitRecord?, List<Pair<Int, FitRecord>>> {
        // 1. Accuracy gate: keep <= 20m to avoid multipath jumps under buildings/trees.
        if (sample.accuracyMeters.isNaN() || sample.accuracyMeters > 20f) {
            return null to emptyList()
        }

        val lastRecorded = points.lastOrNull()
        if (lastRecorded == null) {
            val speed = resolveSpeedAndDistance(sport, 0.0, 0.0, sample.gpsSpeedMps, sensors).first
            val first = FitRecord(
                timestampMs = sample.timestampMs,
                lat = sample.lat,
                lon = sample.lon,
                altitudeMeters = sample.altitudeMeters,
                distanceMeters = totalDistance,
                speedMps = speed,
                heartRate = sensors.heartRate,
                cadence = sensors.cadence,
                power = sensors.power,
                temperatureC = sensors.temperatureC
            )
            points.add(first)
            lastFix = sample
            estLat = sample.lat
            estLon = sample.lon
            lastEstSampleMs = sample.timestampMs
            lastSplineRunMs = sample.timestampMs
            return first to emptyList()
        }

        val dtMs = sample.timestampMs - lastRecorded.timestampMs
        // 2. Respect configured GPS polling cadence with 15% clock jitter tolerance.
        val minGapMs = (pollIntervalMs * 0.85).toLong().coerceAtLeast(500L)
        if (dtMs < minGapMs) return null to emptyList()

        val rawDeltaM = GeoMath.distanceMeters(lastRecorded.lat, lastRecorded.lon, sample.lat, sample.lon)
        val dtSec = dtMs / 1000.0
        val rawGeoSpeed = rawDeltaM / dtSec

        // 3. Sport-aware spike & GPS-speed consistency rejection.
        val maxSportSpeed = when (sport) {
            WorkoutSport.WALK -> 5.0
            WorkoutSport.RUN -> 9.5
            WorkoutSport.BIKE -> 35.0
        }
        val dopplerSpeed = sample.gpsSpeedMps?.takeIf { it.isFinite() && it >= 0.0 }
        if (rawGeoSpeed > maxSportSpeed) {
            return null to emptyList()
        }
        if (dopplerSpeed != null && rawGeoSpeed > maxOf(dopplerSpeed * 2.8, 3.5)) {
            return null to emptyList()
        }

        // 4. Stationary drift suppression ("hairball" prevention when standing still).
        val stepFromLastFix = lastFix?.let {
            GeoMath.distanceMeters(it.lat, it.lon, sample.lat, sample.lon)
        } ?: rawDeltaM
        if (dopplerSpeed != null && dopplerSpeed >= 0.70 && stepFromLastFix >= 0.5) {
            movingStreak = (movingStreak + 1).coerceAtMost(10)
        } else {
            movingStreak = 0
        }
        lastFix = sample

        if (dopplerSpeed != null && dopplerSpeed < 0.60 && rawDeltaM < 10.0) {
            smoothedGpsSpeed = 0.0
            estLat = lastRecorded.lat
            estLon = lastRecorded.lon
            lastEstSampleMs = sample.timestampMs
            return null to emptyList()
        }
        if (rawGeoSpeed < 0.55 && movingStreak < 2 && rawDeltaM < 10.0) {
            smoothedGpsSpeed *= 0.5
            estLat = lastRecorded.lat
            estLon = lastRecorded.lon
            lastEstSampleMs = sample.timestampMs
            return null to emptyList()
        }
        if (accelMoving == false && (dopplerSpeed == null || dopplerSpeed < 1.2) && rawDeltaM < 8.0) {
            smoothedGpsSpeed = 0.0
            estLat = lastRecorded.lat
            estLon = lastRecorded.lon
            lastEstSampleMs = sample.timestampMs
            return null to emptyList()
        }
        // Reject back-and-forth GPS oscillation around the same spot at low speed.
        if (points.size >= 2 && (dopplerSpeed ?: rawGeoSpeed) < 2.0 && rawDeltaM < 6.0) {
            val prev2 = points[points.size - 2]
            if (GeoMath.distanceMeters(prev2.lat, prev2.lon, sample.lat, sample.lon) < 2.5) {
                return null to emptyList()
            }
        }

        // 5. Smooth 1Hz GPS positions using accuracy-weighted filtering before recording.
        val sampleGapSec = ((sample.timestampMs - lastEstSampleMs).coerceAtLeast(0L)) / 1000.0
        val alpha = if (estLat.isNaN() || sampleGapSec > 5.0) {
            0.85
        } else {
            (5.0 / sample.accuracyMeters.coerceIn(3f, 20f)).coerceIn(0.30, 0.85)
        }
        val smoothLat = if (estLat.isNaN()) sample.lat else estLat + alpha * (sample.lat - estLat)
        val smoothLon = if (estLon.isNaN()) sample.lon else estLon + alpha * (sample.lon - estLon)
        estLat = smoothLat
        estLon = smoothLon
        lastEstSampleMs = sample.timestampMs

        val gpsDeltaM = GeoMath.distanceMeters(lastRecorded.lat, lastRecorded.lon, smoothLat, smoothLon)
        val (effectiveSpeed, distDelta) = resolveSpeedAndDistance(
            sport, gpsDeltaM, dtSec, sample.gpsSpeedMps, sensors
        )

        val minDisplacementM = if (sport == WorkoutSport.WALK || effectiveSpeed < 1.8) 3.5 else 2.0
        if (gpsDeltaM < minDisplacementM) return null to emptyList()

        totalDistance += distDelta.coerceAtLeast(0.0)
        val record = FitRecord(
            timestampMs = sample.timestampMs,
            lat = smoothLat,
            lon = smoothLon,
            altitudeMeters = sample.altitudeMeters,
            distanceMeters = totalDistance,
            speedMps = effectiveSpeed.coerceAtLeast(0.0),
            heartRate = sensors.heartRate,
            cadence = sensors.cadence,
            power = sensors.power,
            temperatureC = sensors.temperatureC
        )
        points.add(record)

        // 6. After 30 seconds of recording, perform speed-weighted spline correction on recent points.
        val elapsedFromStart = sample.timestampMs - points.first().timestampMs
        val splineUpdates = if (elapsedFromStart >= 30_000L && points.size >= 5 &&
            sample.timestampMs - lastSplineRunMs >= 5_000L
        ) {
            lastSplineRunMs = sample.timestampMs
            applySplineWindow()
        } else {
            emptyList()
        }

        return record to splineUpdates
    }

    private fun applySplineWindow(): List<Pair<Int, FitRecord>> {
        val windowSize = minOf(points.size, 30)
        val startIdx = points.size - windowSize
        if (windowSize < 5) return emptyList()

        val updated = mutableListOf<Pair<Int, FitRecord>>()
        // Smooth interior points [startIdx + 1 .. points.lastIndex - 1]
        for (i in (startIdx + 1) until points.lastIndex) {
            val p0 = points[(i - 2).coerceAtLeast(0)]
            val p1 = points[i - 1]
            val p2 = points[i]
            val p3 = points[i + 1]
            val p4 = points[(i + 2).coerceAtMost(points.lastIndex)]

            // Centripetal Catmull-Rom midpoint around p2 using neighbors p1, p2, p3, p4
            // Blend p2 with the chord-midpoint of the Catmull-Rom curve passing through p1..p4.
            val splineLat = (-p0.lat + 4.0 * p1.lat + 10.0 * p2.lat + 4.0 * p3.lat - p4.lat) / 16.0
            val splineLon = (-p0.lon + 4.0 * p1.lon + 10.0 * p2.lon + 4.0 * p3.lon - p4.lon) / 16.0

            // Weight correction by speed: faster motion -> stronger smoothing (up to 0.35),
            // slower motion -> lighter smoothing (0.10) to preserve tight turns.
            val speedNorm = (p2.speedMps / 8.0).coerceIn(0.0, 1.0)
            val alpha = 0.10 + 0.25 * speedNorm

            val newLat = p2.lat + alpha * (splineLat - p2.lat)
            val newLon = p2.lon + alpha * (splineLon - p2.lon)
            if (newLat != p2.lat || newLon != p2.lon) {
                val fixed = p2.copy(lat = newLat, lon = newLon)
                points[i] = fixed
                updated.add(i to fixed)
            }
        }
        return updated
    }
}
