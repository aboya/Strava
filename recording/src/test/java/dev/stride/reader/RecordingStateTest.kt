package dev.stride.reader

import android.Manifest
import dev.stride.reader.record.*
import org.junit.Assert.*
import org.junit.Test

class RecordingStateTest {
    @Test fun aStadiumNeedsGpsAndIsRememberedAfterTheRun() {
        val lane = StadiumLane(StadiumType.M200, 3)
        val file = FitFileRef("a.fit", null, null, 0, 0)
        val chosen = RecordingState(onStadium = true, stadium = lane)
        assertEquals(RecordMode.STADIUM, chosen.mode)
        assertEquals(lane, chosen.lane)
        assertEquals(RecordMode.RUN, chosen.copy(gps = false).mode)
        assertNull(chosen.copy(gps = false).lane)
        val running = chosen.begun(file, WorkoutSport.RUN, null, 0, lane = lane)
        assertEquals(RecordMode.STADIUM, running.mode)
        assertEquals(lane, running.ended(null, file, 0).lane)
        // Another recording goes on: it is not on a stadium.
        assertEquals(RecordMode.WALK, chosen.begun(file, WorkoutSport.WALK, null, 0).mode)
        assertEquals(lane, chosen.begun(file, WorkoutSport.WALK, null, 0).stadium)
    }

    private val file = FitFileRef("a.fit", null, null, 0, 0)
    private fun summary(vararg lat: Double) = FitSummary(WorkoutSport.BIKE, 0, lat.map { FitRecord(0, it, 20.0, null, 5.0, 4.0) },
        5.0, 0.0, 0.0, 0, wasFinalized = true, crcValid = true, timerMs = 9_000, timerEvents = emptyList())

    @Test fun newRecordingForgetsTheOldTrackButKeepsTheCursor() {
        val before = RecordingState(points = summary(1.0, 2.0).records, distanceMeters = 900.0, speedMps = 3.0,
            currentLocation = geoPoint(1.0, 1.0), trackBearingDeg = 70f, error = "x")
        val begun = before.begun(file, WorkoutSport.WALK, null, 0)
        assertEquals(RecordingState(RecordingPhase.RECORDING, WorkoutSport.WALK, currentLocation = geoPoint(1.0, 1.0),
            trackBearingDeg = 70f, currentFile = file, lastFile = file), begun)
    }

    @Test fun continuedRecordingShowsWhatItHad() {
        val begun = RecordingState(trackBearingDeg = 70f).begun(file, WorkoutSport.BIKE, summary(10.0, 10.1), 9_000)
        assertEquals(2, begun.points.size)
        assertEquals(geoPoint(10.1, 20.0), begun.currentLocation)
        assertEquals(0f, begun.trackBearingDeg, 0.01f)
        assertEquals(listOf(9_000L, 5.0, 4.0), listOf(begun.elapsedMs, begun.distanceMeters, begun.speedMps))
        // A file without points.
        val empty = RecordingState(trackBearingDeg = 70f).begun(file, WorkoutSport.BIKE, summary(), 0)
        assertEquals(0f, empty.trackBearingDeg)
        assertNull(empty.currentLocation)
    }

    @Test fun endedRecordingStaysOnTheScreenWithoutSensors() {
        val running = RecordingState(RecordingPhase.RECORDING, points = summary(1.0).records, elapsedMs = 8_000, distanceMeters = 5.0,
            heartRate = 150, cadence = 80, power = 200, temperatureC = 20, connectedSensors = setOf(SensorRole.STRYD), currentFile = file, lastFile = file)
        val ended = running.ended("bad", null, 9_000)
        assertEquals(RecordingState(points = running.points, elapsedMs = 9_000, distanceMeters = 5.0, lastFile = file, error = "bad"), ended)
        assertEquals(8_000L, running.ended(null, null, null).elapsedMs)
    }

    @Test fun previewMovesTheCursorOnlyBeforeTheStart() {
        val idle = RecordingState(trackBearingDeg = 10f)
        assertEquals(90f, idle.previewed(1.0, 2.0, 1f, 90f).trackBearingDeg)
        assertEquals(10f, idle.previewed(1.0, 2.0, 0.2f, 90f).trackBearingDeg)
        assertEquals(10f, idle.previewed(1.0, 2.0, 1f, null).trackBearingDeg)
        val running = idle.copy(phase = RecordingPhase.RECORDING)
        assertSame(running, running.previewed(1.0, 2.0, 1f, 90f))
    }

    @Test fun permissionsDependOnAndroidAndSensors() {
        fun missing(sdk: Int, sensors: Boolean, vararg granted: String) = missingPermissions(sdk, sensors) { it in granted }
        val fine = Manifest.permission.ACCESS_FINE_LOCATION
        val location = listOf(fine, Manifest.permission.ACCESS_COARSE_LOCATION)
        assertEquals(location + Manifest.permission.WRITE_EXTERNAL_STORAGE, missing(28, true))
        assertEquals(location, missing(30, true))
        assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), missing(31, true, fine))
        assertEquals(emptyList<String>(), missing(31, false, fine))
        assertEquals(listOf(Manifest.permission.BLUETOOTH_CONNECT), missingPermissions(31, true, gps = false) { false })
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), missing(36, false, fine))
        assertEquals(emptyList<String>(), missing(36, true, fine, Manifest.permission.POST_NOTIFICATIONS, Manifest.permission.BLUETOOTH_CONNECT))
    }

    @Test fun motionIsRememberedForAWhile() {
        val linear = MotionDetector(linear = true, available = true)
        assertEquals(false, linear.moving(100_000))
        assertNull(linear.ageMs(100_000))
        assertFalse(linear.linear(1.0f, 100_000))
        assertTrue(linear.linear(1.2f, 100_000))
        assertEquals(true, linear.moving(102_500))
        assertEquals(false, linear.moving(102_501))
        assertEquals(2_501L, linear.ageMs(102_501))
        // With a linear sensor the raw one only feeds the log.
        assertTrue(linear.raw(5f, 200_000))
        assertEquals(false, linear.moving(200_000))
        val raw = MotionDetector(linear = false, available = true)
        raw.raw(MotionDetector.deviationFromG(floatArrayOf(0f, 0f, 9.81f)), 100_000)
        assertEquals(false, raw.moving(100_000))
        raw.raw(MotionDetector.deviationFromG(floatArrayOf(3f, 4f, 12f)), 100_000)
        assertEquals(true, raw.moving(100_000))
        assertNull(MotionDetector(linear = false, available = false).moving(0))
    }
}
