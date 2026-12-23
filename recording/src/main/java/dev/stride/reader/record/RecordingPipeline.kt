package dev.stride.reader.record

/**
 * One location fix as it arrives, without Android types. The service builds it from a Location,
 * the replay of a raw log from a "loc" line, so both feed the same [RecordingPipeline].
 */
data class LocationFix(
    val source: String,
    val lat: Double,
    val lon: Double,
    // 999 m when the provider gives no accuracy.
    val accuracyMeters: Float,
    // Wall clock and elapsed-realtime clock at delivery, in ms.
    val wallMs: Long,
    val monoMs: Long,
    // How long ago the fix was taken. Raw GPS arrives ~120 ms late.
    val ageMs: Long,
    // Above the WGS84 ellipsoid and above mean sea level; either can be missing.
    val altitudeMeters: Double?,
    val mslAltitudeMeters: Double?,
    val speedMps: Double?,
    val bearingDeg: Float?
) {
    // The fix is stamped with its own time, not the delivery time.
    val fixWallMs get() = wallMs - ageMs
    val fixMonoMs get() = monoMs - ageMs

    companion object {
        const val UNKNOWN_ACCURACY = 999f

        fun ageMs(deliveryMonoNs: Long, fixMonoNs: Long): Long =
            if (fixMonoNs > 0L) ((deliveryMonoNs - fixMonoNs) / 1_000_000L).coerceIn(0L, 10_000L) else 0L

        fun clampAge(ageMs: Long?): Long = ageMs?.coerceIn(0L, 10_000L) ?: 0L
    }
}

// The track source decision for one fix. switchedFrom is the source used before, when it changed.
data class SourceDecision(val taken: Boolean, val previous: String?) {
    fun switched(source: String) = taken && previous != source
}

/**
 * From a location fix to a track point, the same for the recording service and the replay of a raw log:
 * geoid reference, track source choice ([TrackSourceSelector]), sea-level altitude ([MslAltitude]) and
 * the [TrackFilter]. [mslSupported] is Android 14+, where fixes may carry the sea-level altitude.
 * The service adds only what needs Android: the platform geoid model when a fix has no sea-level altitude.
 */
class RecordingPipeline(
    private val mslSupported: Boolean,
    val selector: TrackSourceSelector = TrackSourceSelector(),
    val seaLevel: MslAltitude = MslAltitude(),
    val filter: TrackFilter = TrackFilter()
) {
    /** Takes the place of all the rest in a recording without GPS. */
    val indoor = IndoorTrack(filter.currentPoints(), filter.totalDistanceMeters())

    // Every fix updates the geoid offset, then the selector decides whether it builds the track.
    // force replaces the selector, as the replay does to compare one source alone.
    fun select(fix: LocationFix, force: ((String) -> Boolean)? = null): SourceDecision {
        seaLevel.observe(fix.altitudeMeters, fix.mslAltitudeMeters)
        val previous = selector.current
        val taken = force?.invoke(fix.source) ?: selector.accept(fix.source, fix.fixMonoMs, fix.accuracyMeters)
        return SourceDecision(taken, previous)
    }

    fun sample(fix: LocationFix) = GpsSample(
        timestampMs = fix.fixWallMs,
        lat = fix.lat,
        lon = fix.lon,
        altitudeMeters = if (mslSupported) seaLevel.resolve(fix.altitudeMeters, fix.mslAltitudeMeters) else fix.altitudeMeters,
        accuracyMeters = fix.accuracyMeters,
        gpsSpeedMps = fix.speedMps,
        bearingDeg = fix.bearingDeg,
        source = fix.source
    )

    // Without a sea-level altitude the service asks the platform geoid model, then calls [withSeaLevel].
    fun needsGeoid(sample: GpsSample, fix: LocationFix) =
        mslSupported && sample.altitudeMeters == null && fix.altitudeMeters != null

    fun withSeaLevel(sample: GpsSample, altitudeMeters: Double?, mslAltitudeMeters: Double?) =
        sample.copy(altitudeMeters = seaLevel.resolve(altitudeMeters, mslAltitudeMeters))

    fun offer(sample: GpsSample, sport: WorkoutSport, sensors: SensorSnapshot, accelMoving: Boolean?, pollMs: Long): FilterTrace =
        filter.offerWithTrace(sample, sport, sensors, accelMoving, pollMs)

    companion object {
        // sdkInt 0 is a log without the field. The replay has always resolved its altitude like Android 14+.
        fun mslSupported(sdkInt: Int) = sdkInt == 0 || sdkInt >= 34
    }
}
