package dev.stride.reader.record

import dev.stride.reader.MapPoint
import dev.stride.reader.geoPoint

enum class RecordingPhase { IDLE, RECORDING, PAUSED }

data class RecordingState(
    val phase: RecordingPhase = RecordingPhase.IDLE,
    val sport: WorkoutSport = WorkoutSport.RUN,
    // Off for a treadmill or a trainer: the distance comes from the sensors only.
    val gps: Boolean = true,
    // A run on a stadium, on the lane of [stadium]. The lane is remembered for the next one.
    val onStadium: Boolean = false,
    val stadium: StadiumLane = StadiumLane(),
    val autoLap: AutoLap = AutoLap.LAP,
    val points: List<FitRecord> = emptyList(),
    val currentLocation: MapPoint? = null,
    val compassAzimuthDeg: Float? = null,
    val hasCompass: Boolean = false,
    val trackBearingDeg: Float = 0f,
    val elapsedMs: Long = 0L,
    val distanceMeters: Double = 0.0,
    val speedMps: Double = 0.0,
    val heartRate: Int? = null,
    val cadence: Int? = null,
    val power: Int? = null,
    val temperatureC: Int? = null,
    val connectedSensors: Set<SensorRole> = emptySet(),
    val currentFile: FitFileRef? = null,
    val lastFile: FitFileRef? = null,
    val error: String? = null
) {
    // Without GPS there is no track to lay on a lane.
    val mode get() = if (onStadium && gps) RecordMode.STADIUM else RecordMode.entries.first { it.sport == sport }
    val lane get() = stadium.takeIf { mode == RecordMode.STADIUM }
}

// How the state changes. The service, the preview and the tests all go through these.

/** The file is open. [resumed] is what it already had when an earlier recording goes on. */
fun RecordingState.begun(file: FitFileRef, sport: WorkoutSport, resumed: FitSummary?, elapsedMs: Long,
                         indoor: Boolean = false, lane: StadiumLane? = null): RecordingState {
    val records = resumed?.records.orEmpty()
    val last = records.lastOrNull()
    val place = last?.takeIf { it.hasPosition }
    return copy(
        phase = RecordingPhase.RECORDING,
        sport = sport,
        gps = !indoor,
        onStadium = lane != null || indoor && onStadium && sport == WorkoutSport.RUN,
        stadium = lane ?: stadium,
        points = records,
        currentLocation = place?.let { geoPoint(it.lat, it.lon) } ?: currentLocation,
        trackBearingDeg = when {
            indoor -> trackBearingDeg
            records.size >= 2 -> records[records.lastIndex - 1].let { GeoMath.bearingDegrees(it.lat, it.lon, last!!.lat, last.lon) }
            resumed != null -> 0f
            else -> trackBearingDeg
        },
        elapsedMs = elapsedMs,
        distanceMeters = resumed?.totalDistanceMeters ?: 0.0,
        speedMps = last?.speedMps ?: 0.0,
        currentFile = file,
        lastFile = file,
        error = null
    )
}

/** Nothing is recorded any more. The track and its numbers stay on the screen. GPS is on again for the next one. */
fun RecordingState.ended(error: String?, latest: FitFileRef?, activeMs: Long?): RecordingState = withSensors(BleConnectionInfo()).copy(
    phase = RecordingPhase.IDLE,
    gps = true,
    elapsedMs = activeMs ?: elapsedMs,
    currentFile = null,
    lastFile = latest ?: lastFile,
    error = error
)

fun RecordingState.withSensors(info: BleConnectionInfo): RecordingState = copy(
    connectedSensors = info.connectedRoles,
    heartRate = info.heartRate,
    cadence = info.cadence,
    power = info.power,
    temperatureC = info.temperatureC
)

/** A fix before the start: only the cursor moves. The recording has its own way for fixes, see [TrackIntake]. */
fun RecordingState.previewed(lat: Double, lon: Double, speedMps: Float, bearingDeg: Float?): RecordingState =
    if (phase != RecordingPhase.IDLE) this else copy(
        currentLocation = geoPoint(lat, lon),
        trackBearingDeg = bearingDeg?.takeIf { speedMps > 0.5f } ?: trackBearingDeg
    )
