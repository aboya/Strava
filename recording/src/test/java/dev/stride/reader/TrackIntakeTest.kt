package dev.stride.reader

import dev.stride.reader.record.*
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

/** From a location fix to the FIT file and the screen, as in the service but without Android. */
class TrackIntakeTest : RecordingSession.Host, TrackIntake.Inputs {
    private val dir = Files.createTempDirectory("intake-check").toFile()
    private var time = 1_700_000_000_000L
    private var saved: String? = null
    private var state = RecordingState()
    private val events = mutableListOf<String>()
    private val decisions = mutableListOf<String>()
    private var sensors = SensorSnapshot()
    private var sensorReads = 0
    private var error: String? = null
    private var rawTrack: RawTrack? = null
    private val smoothInputs = mutableListOf<Map<String, Any?>>()

    // The file queue runs only when told to, as a busy disk would.
    private val tasks = ArrayDeque<Runnable>()
    private val queue = object : CoroutineDispatcher() {
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks += block }
    }
    private fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }

    private val files = object : RecordingFiles {
        private val copies = FitCopies()
        override fun create(sport: WorkoutSport, atMs: Long, indoor: Boolean, track: Boolean): OpenedRecording {
            val file = File(dir, "Stride_$atMs.fit")
            val raf = RandomAccessFile(file, "rw")
            return OpenedRecording(FitFileHandle(FitFileRef(file.name, null, file, 0, atMs), raf.channel, raf), FitWriter(raf.channel, sport, atMs, indoor = indoor, track = track), sport)
        }
        override fun resume(source: FitFileRef, replaces: List<FitFileRef>, atMs: Long): OpenedRecording {
            val copy = copies.resume(source, atMs)
            return OpenedRecording(copy.handle, copy.writer, copy.previous.sport, copy.previous, listOf(source) + replaces)
        }
        override fun latest() = dir.listFiles()?.singleOrNull()?.let { FitFileRef(it.name, null, it, it.length(), 0) }
        override fun finish(raw: FitFileRef, endMs: Long, activeMs: Long, smoothFrom: Int, count: Int, replaces: List<FitFileRef>,
                            track: RawTrack?, smooth: Boolean, laps: LapRule?) =
            copies.finish(raw, endMs, activeMs, smoothFrom, count, replaces.lastOrNull(), laps) { if (smooth) { rawTrack = track; it.smoothTrack(track) } }
        override fun count(raw: FitFileRef) = copies.count(raw)
    }

    private val session = RecordingSession(this, files, RecordingMarker({ saved }) { saved = it }, CoroutineScope(queue),
        Dispatchers.Unconfined, RecordingClock { time }, { time }) { old ->
        RecordingPipeline(mslSupported = true, filter = if (old == null) TrackFilter() else TrackFilter(old.records, old.totalDistanceMeters))
    }
    private val intake = TrackIntake(session, { state }, { state = it(state) }, this)

    override fun started(recording: OpenedRecording, elapsedMs: Long) {
        state = state.begun(recording.handle.ref, recording.sport, recording.resumed, elapsedMs, recording.indoor)
    }
    override fun paused(elapsedMs: Long) { state = state.copy(phase = RecordingPhase.PAUSED, elapsedMs = elapsedMs) }
    override fun resumed() { state = state.copy(phase = RecordingPhase.RECORDING) }
    override fun openFailed(message: String) { error = message }
    override fun writeFailed(message: String?) { state = state.copy(error = message) }
    override fun finished(error: String?, latest: FitFileRef?, activeMs: Long?) { state = state.ended(error, latest, activeMs) }

    override val pollMs = 1_000L
    override fun sensors() = sensors.also { sensorReads++ }
    override fun moving(nowMs: Long): Boolean? = true
    override fun sourceChanged(from: String?, to: String, nowMs: Long) { events += "$from>$to" }
    override fun event(type: String, payload: Map<String, Any?>) { if (type == "smooth_input") smoothInputs += payload }
    override fun filterLog(nowMs: Long): (GpsSample, FilterInput, FilterTrace) -> Unit = { _, _, trace -> decisions += trace.reason }

    @After fun clean() {
        session.abandon { }
        drain()
        dir.deleteRecursively()
    }

    private var lat = 10.0
    private fun fix(source: String = TrackLogWriter.SOURCE_GMS_FUSED, seconds: Int = 1, step: Double = 0.00003, speed: Double? = 3.3,
                    bearing: Float? = 0f, alt: Double? = 124.0, msl: Double? = 100.0, accuracy: Float = 4f): LocationFix {
        time += seconds * 1_000L
        lat += step
        return LocationFix(source, lat, 20.0, accuracy, time, time - 1_600_000_000_000L, 0, alt, msl, speed, bearing)
    }
    private fun start() = apply { session.start(WorkoutSport.RUN); drain() }
    private fun read() = dir.listFiles().orEmpty().single().let { file -> RandomAccessFile(file, "r").use { FitReader.read(it.channel) } }

    @Test fun fixesReachTheScreenAndTheFile() {
        start()
        sensors = SensorSnapshot(heartRate = 141, power = 250)
        repeat(12) { intake.offer(fix()) }
        // The cursor moves at once, the track when the file has the point.
        assertEquals(geoPoint(lat, 20.0), state.currentLocation)
        assertTrue(state.points.isEmpty())
        drain()
        assertEquals(12, state.points.size)
        assertEquals(state.points.last().distanceMeters, state.distanceMeters, 0.0)
        // The shown distance is the live-smoothed one, slightly under the raw 36.7 m of the straight fixes.
        assertEquals(36.4, state.distanceMeters, 0.2)
        session.stop()
        drain()
        val file = read()
        assertEquals(12, file.records.size)
        assertEquals(141, file.records.last().heartRate)
        assertEquals(100.0, file.records.last().altitudeMeters!!, 0.2)
        assertEquals(RecordingPhase.IDLE, state.phase)
        assertEquals(12, state.points.size)
        assertNull(state.error)
    }

    @Test fun beforeTheStartAndInAPauseOnlyTheCursorMoves() {
        intake.offer(fix(bearing = 90f))
        assertEquals(90f, state.trackBearingDeg)
        assertEquals(0, sensorReads)
        start()
        repeat(3) { intake.offer(fix()) }
        drain()
        session.pause()
        repeat(5) { intake.offer(fix()) }
        drain()
        assertEquals(3, state.points.size)
        assertEquals(geoPoint(lat, 20.0), state.currentLocation)
        // The wheel's distance of a pause is dropped by the service, not taken here.
        assertEquals(3, sensorReads)
        val paused = state.distanceMeters
        session.resume()
        intake.offer(fix())
        drain()
        assertEquals(4, state.points.size)
        // 6 steps of 3.3 m from the last point before the pause; live smoothing of the single wide gap lengthens
        // the shown jump a little past the raw 20.04 m.
        assertEquals(21.2, state.distanceMeters - paused, 0.3)
        assertEquals(1, read().timerEvents.count { !it.start })
    }

    @Test fun gpsFillsInWhileFusedIsSilent() {
        start()
        repeat(3) { intake.offer(fix()) }
        intake.offer(fix(TrackLogWriter.SOURCE_GPS, step = 0.0))
        assertEquals(listOf("null>gms_fused"), events)
        intake.offer(fix(TrackLogWriter.SOURCE_GPS, seconds = 2, step = 0.00006))
        intake.offer(fix())
        assertEquals(listOf("null>gms_fused", "gms_fused>gps", "gps>gms_fused"), events)
        drain()
        assertEquals(5, state.points.size)
    }

    @Test fun rawFixesOfTheRecordingReachTheSmoothing() {
        intake.offer(fix(TrackLogWriter.SOURCE_GPS))
        start()
        repeat(6) {
            intake.offer(fix())
            intake.offer(fix(TrackLogWriter.SOURCE_GPS, seconds = 0, step = 0.0))
        }
        drain()
        session.pause()
        intake.offer(fix(TrackLogWriter.SOURCE_GPS))
        session.resume()
        intake.offer(fix())
        drain()
        session.stop()
        drain()
        // Raw fixes reach the live smoother, not a separate finish pass: neither before the start nor in the
        // pause, and also when fused builds the track.
        assertEquals(6, smoothInputs.last()["rawFixes"])
        assertNull(rawTrack)
    }

    @Test fun geoidModelIsAskedOnlyWhenNothingElseKnowsTheSeaLevel() {
        start()
        var asked = 0
        fun offer(fix: LocationFix, answer: Double?) { intake.offer(fix) { asked++; answer }; drain() }
        offer(fix(msl = null), null)
        assertNull(state.points.last().altitudeMeters)
        offer(fix(msl = null), 99.0)
        assertEquals(99.0, state.points.last().altitudeMeters!!, 1e-9)
        // Now the difference of 25 m is known.
        offer(fix(msl = null, alt = 130.0), 0.0)
        assertEquals(105.0, state.points.last().altitudeMeters!!, 1e-9)
        offer(fix(msl = null, alt = null), 0.0)
        assertNull(state.points.last().altitudeMeters)
        assertEquals(2, asked)
    }

    @Test fun rejectedFixesChangeOnlyTheSpeed() {
        start()
        repeat(3) { intake.offer(fix()) }
        intake.offer(fix(step = 0.0, speed = 0.1))
        // Poor accuracy of the fused source: the fix is not even chosen.
        val before = state.currentLocation
        intake.offer(fix(accuracy = 60f))
        assertEquals(before, state.currentLocation)
        drain()
        assertEquals(3, state.points.size)
        assertEquals(0.0, state.speedMps, 0.0)
        assertEquals("low_doppler_speed", decisions.last())
        assertEquals(4, decisions.size)
    }

    @Test fun fullDiskKeepsTheTrackOnTheScreen() {
        start()
        repeat(2) { intake.offer(fix()) }
        drain()
        session.withFile { session.writing { throw IOException("disk") } }
        repeat(2) { intake.offer(fix()) }
        drain()
        assertEquals(4, state.points.size)
        assertNotNull(state.error)
        session.stop()
        drain()
        // The user learns that something may be missing even though later writes succeeded.
        assertNotNull(state.error)
        assertEquals(4, read().records.size)
    }

    @Test fun continuedRecordingGoesOnFromItsLastPoint() {
        start()
        repeat(5) { intake.offer(fix()) }
        drain()
        session.stop()
        drain()
        // Smoothed when it was finished.
        val distance = read().totalDistanceMeters
        state = RecordingState()
        assertTrue(session.resumeLast())
        drain()
        assertNull(error)
        assertEquals(5, state.points.size)
        assertEquals(distance, state.distanceMeters, 0.01)
        assertEquals(0f, state.trackBearingDeg, 0.5f)
        repeat(4) { intake.offer(fix()) }
        drain()
        assertEquals(9, state.points.size)
        assertEquals(distance + 4 * 3.34, state.distanceMeters, 0.5)
    }

    private fun indoor(sport: WorkoutSport) { session.start(sport, indoor = true); drain() }
    private fun tick(next: SensorSnapshot = sensors) {
        time += 1_000
        sensors = next
        intake.tick(time, time)
        drain()
    }

    @Test fun treadmillCountsTheFootpodAndNotThePause() {
        indoor(WorkoutSport.RUN)
        assertFalse(state.gps)
        val run = SensorSnapshot(heartRate = 150, runSpeedMps = 3.0)
        repeat(11) { tick(run) }
        assertEquals(30.0, state.distanceMeters, 1e-9)
        assertEquals(3.0, state.speedMps, 0.0)
        session.pause()
        repeat(60) { tick() }
        session.resume()
        drain()
        tick(run.copy(wheelResumed = true))
        assertEquals(30.0, state.distanceMeters, 1e-9)
        tick(run)
        // The footpod fell silent.
        tick(SensorSnapshot(heartRate = 150))
        session.stop()
        drain()
        assertNull(state.error)
        // On again for the next one.
        assertTrue(state.gps)
        val file = read()
        assertTrue(file.indoor && file.crcValid && file.wasFinalized)
        assertEquals(14, file.records.size)
        assertTrue(file.records.none { it.hasPosition })
        assertEquals(33.0, file.totalDistanceMeters, 0.01)
        assertEquals(150, file.records.last().heartRate)
    }

    @Test fun trainerCountsTheWheelAndNothingWithoutIt() {
        indoor(WorkoutSport.BIKE)
        // A footpod says nothing about a ride.
        repeat(5) { tick(SensorSnapshot(power = 200, runSpeedMps = 3.0)) }
        assertEquals(5, state.points.size)
        assertEquals(0.0, state.distanceMeters, 0.0)
        repeat(4) { tick(SensorSnapshot(bikeSpeedMps = 8.0, bikeDistanceDeltaM = 8.4)) }
        assertEquals(33.6, state.distanceMeters, 1e-9)
        assertEquals(8.0, state.speedMps, 0.0)
    }

    @Test fun recordingWithoutGpsGoesOnWithoutIt() {
        indoor(WorkoutSport.RUN)
        assertTrue(saved!!.contains("\"indoor\":true"))
        repeat(5) { tick(SensorSnapshot(runSpeedMps = 3.0)) }
        session.stop()
        drain()
        state = RecordingState(currentLocation = geoPoint(1.0, 2.0))
        assertTrue(session.resumeLast())
        drain()
        assertNull(error)
        assertFalse(state.gps)
        assertEquals(geoPoint(1.0, 2.0), state.currentLocation)
        repeat(3) { tick() }
        assertEquals(12.0 + 6.0, state.distanceMeters, 0.01)
        assertEquals(8, state.points.size)
    }

    @Test fun ticksAddNothingWithGps() {
        start()
        repeat(3) { tick() }
        assertTrue(state.points.isEmpty())
        assertEquals(0, sensorReads)
    }

    @Test fun courseNeedsSpeed() {
        val last = FitRecord(0, 10.0, 20.0, null, 0.0, 3.0)
        fun at(speed: Double?, bearing: Float?, lat: Double) =
            TrackIntake.course(LocationFix("gps", lat, 20.0, 5f, 0, 0, 0, null, null, speed, bearing), last)
        assertEquals(45f, at(3.0, 45f, 10.0))
        assertNull(at(0.5, 45f, 10.0))
        assertNull(at(null, 45f, 10.0))
        assertEquals(0f, at(3.0, null, 10.0001)!!, 0.01f)
        // Too close to tell a direction.
        assertNull(at(3.0, null, 10.00001))
    }
}
