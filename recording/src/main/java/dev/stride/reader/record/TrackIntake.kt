package dev.stride.reader.record

import dev.stride.reader.geoPoint

/** What the filter was given besides the fix. */
data class FilterInput(val sport: WorkoutSport, val pollMs: Long, val moving: Boolean?, val sensors: SensorSnapshot)

/**
 * The way of a location fix through a recording: the source is chosen, the cursor moves, and while the recording
 * runs the point goes through the filter to the file and to the screen. No Android types, so the whole way is
 * covered by tests; the service builds the fix and answers [Inputs].
 */
class TrackIntake(
    private val session: RecordingSession,
    private val state: () -> RecordingState,
    private val update: ((RecordingState) -> RecordingState) -> Unit,
    private val inputs: Inputs
) {
    interface Inputs {
        val pollMs: Long
        // The values now and the wheel's distance since the last call.
        fun sensors(): SensorSnapshot
        // Null without a motion sensor.
        fun moving(nowMs: Long): Boolean?
        // For the raw log. The second one is asked when the fix arrives and called in the queue after the filter.
        fun sourceChanged(from: String?, to: String, nowMs: Long) = Unit
        fun filterLog(nowMs: Long): ((GpsSample, FilterInput, FilterTrace) -> Unit)? = null
    }

    /**
     * On the main thread. [seaLevel] is the platform geoid model: it reads files and may block, so it is asked in
     * the queue and only when the fix has no sea-level altitude. Null leaves the altitude empty.
     */
    fun offer(fix: LocationFix, seaLevel: () -> Double? = { null }) {
        val before = state()
        val pipeline = session.pipeline
        if (before.phase == RecordingPhase.RECORDING) rawPosition(fix)?.let(session::keepRaw)
        val decision = pipeline.select(fix)
        if (!decision.taken) return
        if (decision.switched(fix.source)) inputs.sourceChanged(decision.previous, fix.source, fix.wallMs)

        val course = course(fix, before.points.lastOrNull()) ?: before.trackBearingDeg
        update { it.copy(currentLocation = geoPoint(fix.lat, fix.lon), trackBearingDeg = course) }
        if (before.phase != RecordingPhase.RECORDING) return

        val moving = inputs.moving(fix.wallMs)
        val log = inputs.filterLog(fix.wallMs)
        val sample = pipeline.sample(fix)
        val needsGeoid = pipeline.needsGeoid(sample, fix)
        val input = FilterInput(before.sport, inputs.pollMs, moving, inputs.sensors())

        // In arrival order even when the geoid lookup blocks.
        session.withFile { writer ->
            val resolved = if (needsGeoid) seaLevel()?.let { pipeline.withSeaLevel(sample, fix.altitudeMeters, it) } ?: sample else sample
            // A new recording may have replaced the pipeline since the fix was selected.
            val active = session.pipeline
            val trace = active.offer(resolved, input.sport, input.sensors, input.moving, input.pollMs)
            log?.invoke(resolved, input, trace)
            val accepted = trace.accepted
            if (accepted == null) {
                update { it.copy(speedMps = active.filter.smoothedSpeedMps()) }
                return@withFile
            }
            var live: LiveSmoother.Result? = null
            session.writing {
                writer.appendRecord(accepted)
                for ((index, fixed) in trace.splineUpdates) writer.updateRecordInPlace(index, fixed)
                // The live smoother finalizes points past the lag; they replace the raw ones in the file.
                val result = session.smoothLive(accepted, trace.splineUpdates)
                for ((index, fixed) in result.finalized) writer.updateRecordInPlace(index, fixed)
                live = result
                if (writer.recordCount % FLUSH_EVERY == 0 || result.finalized.isNotEmpty() || trace.splineUpdates.isNotEmpty()) {
                    writer.flushHeaderAndCrc()
                }
            }
            val result = live
            if (result != null) {
                update { it.copy(points = result.points, distanceMeters = result.distanceMeters, speedMps = accepted.speedMps) }
            }
        }
    }

    /** Every second while recording. Without GPS no fix brings the points, so the timer does. */
    fun tick(wallMs: Long, monoMs: Long) {
        val before = state()
        if (before.gps || before.phase != RecordingPhase.RECORDING) return
        val sensors = inputs.sensors()
        session.withFile { writer ->
            val track = session.pipeline.indoor
            val record = track.add(wallMs, monoMs, before.sport, sensors)
            session.writing {
                writer.appendRecord(record)
                if (writer.recordCount % FLUSH_EVERY == 0) writer.flushHeaderAndCrc()
            }
            val points = track.currentPoints()
            update { it.copy(points = points, distanceMeters = record.distanceMeters, speedMps = record.speedMps) }
        }
    }

    companion object {
        private const val FLUSH_EVERY = 5

        /** Where the cursor points. Null at a crawl: the direction of the fix is noise then. */
        fun course(fix: LocationFix, last: FitRecord?): Float? = when {
            (fix.speedMps ?: 0.0) <= 0.8 -> null
            fix.bearingDeg != null -> fix.bearingDeg
            last != null && GeoMath.distanceMeters(last.lat, last.lon, fix.lat, fix.lon) > 3.5 ->
                GeoMath.bearingDegrees(last.lat, last.lon, fix.lat, fix.lon)
            else -> null
        }
    }
}
