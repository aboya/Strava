package dev.stride.reader

import dev.stride.reader.record.GpsSample
import dev.stride.reader.record.SensorSnapshot
import dev.stride.reader.record.TrackFilter
import dev.stride.reader.record.WorkoutSport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackFilterTest {
    @Test
    fun trackFilterAccuracyDistanceSpeedAndSpline() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L

        // Accuracy > 25m is rejected
        val badAcc = filter.offer(
            GpsSample(t0, 55.75, 37.61, 140.0, 30f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertNull(badAcc.first)

        // First valid fix accepted (12m accuracy under trees is acceptable)
        val first = filter.offer(
            GpsSample(t0, 55.7500, 37.6100, 140.0, 12f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(heartRate = 150, power = 300, runSpeedMps = 3.5),
            accelMoving = true
        )
        assertNotNull(first.first)
        assertEquals(3.5, first.first!!.speedMps, 0.01)

        // < 1.5m jitter rejected
        val tooClose = filter.offer(
            GpsSample(t0 + 1_000, 55.750005, 37.6100, 140.0, 5f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertNull(tooClose.first)

        // Stationary low-speed rejected
        val stationary = filter.offer(
            GpsSample(t0 + 5_000, 55.75003, 37.6100, 140.0, 5f, 0.2, 0f),
            WorkoutSport.WALK,
            SensorSnapshot(),
            accelMoving = false
        )
        assertNull(stationary.first)

        // 1-second running fix with 950ms clock jitter & ~3.3m move is accepted
        val oneSec = filter.offer(
            GpsSample(t0 + 950, 55.75003, 37.6100, 140.0, 5f, 3.3, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(heartRate = 152),
            accelMoving = true
        )
        assertNotNull(oneSec.first)

        // Smooth road cycling (accelMoving = false) at 6 m/s is still recorded every second
        val smoothBike = filter.offer(
            GpsSample(t0 + 2_000, 55.750085, 37.6100, 140.0, 5f, 6.0, 0f),
            WorkoutSport.BIKE,
            SensorSnapshot(heartRate = 140),
            accelMoving = false
        )
        assertNotNull(smoothBike.first)

        // Feed > 30s of points to trigger spline correction
        var splineUpdatesCount = 0
        for (sec in 3..39 step 2) {
            val lat = 55.75010 + sec * 0.00004
            val lon = 37.6100 + (if (sec % 4 == 0) 0.00002 else 0.0)
            val (_, updates) = filter.offer(
                GpsSample(t0 + sec * 1_000L, lat, lon, 140.0, 4f, 4.0, 0f),
                WorkoutSport.RUN,
                SensorSnapshot(runSpeedMps = 4.2),
                accelMoving = true
            )
            splineUpdatesCount += updates.size
        }
        assertTrue("Expected spline updates after 30s", splineUpdatesCount > 0)
    }

    @Test
    fun walkStationaryHairballAndWarmupSpikeRejected() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L

        assertNotNull(
            filter.offer(
                GpsSample(t0, 55.75000, 37.61000, 140.0, 8f, 0.85, 0f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )

        // Warm-up jump 7.5m in 1s while GPS speed is only 0.86 m/s must be rejected
        assertNull(
            filter.offer(
                GpsSample(t0 + 1_000L, 55.750068, 37.61000, 140.0, 8f, 0.86, 0f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )

        // Walk forward steadily for 6 seconds at ~1.4 m/s
        var walkCount = 0
        for (sec in 2..7) {
            val lat = 55.75000 + sec * 0.000013 // ~1.44 m/s
            val res = filter.offer(
                GpsSample(t0 + sec * 1_000L, lat, 37.61000, 140.0, 6f, 1.44, 0f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
            if (res != null) walkCount++
        }
        assertTrue("Expected clean walk points", walkCount >= 2)
        val countBeforeStop = filter.currentPoints().size
        val lastPt = filter.currentPoints().last()

        // Stand still for 30s with phone in hand (accelMoving = true) while GPS drifts slowly
        assertNull(
            filter.offer(
                GpsSample(lastPt.timestampMs + 10_000L, lastPt.lat + 0.000025, lastPt.lon, 140.0, 8f, 0.21, 240f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )
        assertNull(
            filter.offer(
                GpsSample(lastPt.timestampMs + 20_000L, lastPt.lat + 0.000032, lastPt.lon + 0.00002, 140.0, 9f, 0.18, 250f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )
        // Single noisy Doppler spike while standing still without sustained movement
        assertNull(
            filter.offer(
                GpsSample(lastPt.timestampMs + 30_000L, lastPt.lat + 0.000020, lastPt.lon - 0.00002, 140.0, 9f, 1.53, 250f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
        )
        assertEquals(countBeforeStop, filter.currentPoints().size)

        // Resume walking steadily: should resume recording within a few seconds
        var resumedCount = 0
        for (sec in 1..5) {
            val res = filter.offer(
                GpsSample(lastPt.timestampMs + (30 + sec) * 1_000L, lastPt.lat + sec * 0.000014, lastPt.lon, 140.0, 6f, 1.5, 0f),
                WorkoutSport.WALK,
                SensorSnapshot(),
                accelMoving = true
            ).first
            if (res != null) resumedCount++
        }
        assertTrue("Expected walk recording to resume after standing still", resumedCount >= 1)
    }

    @Test
    fun sportSpeedPriority() {
        val filterBike = TrackFilter()
        val speedBike = filterBike.resolveSpeed(
            WorkoutSport.BIKE,
            gpsDeltaM = 12.0,
            dtSeconds = 2.0,
            rawGpsSpeed = 6.0,
            sensors = SensorSnapshot(bikeSpeedMps = 8.2, bikeDistanceDeltaM = 16.4)
        )
        assertEquals(8.2, speedBike, 0.01)

        val filterRun = TrackFilter()
        val speedRun = filterRun.resolveSpeed(
            WorkoutSport.RUN,
            gpsDeltaM = 12.0,
            dtSeconds = 3.0,
            rawGpsSpeed = 4.0,
            sensors = SensorSnapshot(runSpeedMps = 4.5, bikeDistanceDeltaM = 99.0)
        )
        assertEquals(4.5, speedRun, 0.01)
    }

    @Test
    fun filterTraceCapturesDecisionsAndSplineUpdates() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L

        val badAcc = filter.offerWithTrace(
            GpsSample(t0, 55.75, 37.61, 140.0, 35f, 3.0, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertEquals("REJECTED", badAcc.decision)
        assertEquals("bad_accuracy", badAcc.reason)
        assertNull(badAcc.accepted)

        val first = filter.offerWithTrace(
            GpsSample(t0, 55.7500, 37.6100, 140.0, 6f, 3.2, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(heartRate = 145),
            accelMoving = true
        )
        assertEquals("ACCEPTED_FIRST", first.decision)
        assertEquals("first_fix", first.reason)
        assertNotNull(first.accepted)

        val tooSoon = filter.offerWithTrace(
            GpsSample(t0 + 200L, 55.75005, 37.6100, 140.0, 5f, 3.2, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true,
            pollIntervalMs = 1_000L
        )
        assertEquals("REJECTED", tooSoon.decision)
        assertEquals("min_gap", tooSoon.reason)

        val spike = filter.offerWithTrace(
            GpsSample(t0 + 1_000L, 55.7520, 37.6100, 140.0, 5f, 3.2, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(),
            accelMoving = true
        )
        assertEquals("REJECTED", spike.decision)
        assertEquals("max_sport_speed", spike.reason)

        val stationaryAccel = filter.offerWithTrace(
            GpsSample(t0 + 2_000L, 55.75004, 37.6100, 140.0, 5f, 0.9, 0f),
            WorkoutSport.WALK,
            SensorSnapshot(),
            accelMoving = false
        )
        assertEquals("REJECTED", stationaryAccel.decision)
        assertEquals("accel_stationary", stationaryAccel.reason)

        val ok = filter.offerWithTrace(
            GpsSample(t0 + 3_000L, 55.75010, 37.6100, 140.0, 4f, 3.6, 0f),
            WorkoutSport.RUN,
            SensorSnapshot(heartRate = 152),
            accelMoving = true
        )
        assertEquals("ACCEPTED", ok.decision)
        assertEquals("accepted", ok.reason)
        assertNotNull(ok.accepted)
        assertTrue((ok.gpsDeltaM ?: 0.0) > 3.0)
    }

    @Test
    fun fusedFixesAreRecordedAsIsWithoutSplineRewrites() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L
        var splineUpdates = 0
        for (sec in 0..45) {
            // Slight zigzag that the EMA and spline would pull towards the centre line
            val lat = 10.0 + sec * 0.00003
            val lon = 20.0 + if (sec % 2 == 0) 0.00002 else 0.0
            val trace = filter.offerWithTrace(
                GpsSample(t0 + sec * 1_000L, lat, lon, 30.0, 3f, 3.3, 0f, source = "gms_fused"),
                WorkoutSport.RUN,
                SensorSnapshot(),
                accelMoving = true
            )
            splineUpdates += trace.splineUpdates.size
            assertNotNull(trace.accepted)
            assertEquals(lat, trace.accepted!!.lat, 1e-12)
            assertEquals(lon, trace.accepted!!.lon, 1e-12)
        }
        assertEquals(0, splineUpdates)

        // Raw GPS after fused is smoothed again, and the spline only touches the raw tail
        val last = filter.currentPoints().last()
        var rawSpline = 0
        for (sec in 1..12) {
            val trace = filter.offerWithTrace(
                GpsSample(last.timestampMs + sec * 1_000L, last.lat + sec * 0.00003, last.lon, 30.0, 8f, 3.3, 0f),
                WorkoutSport.RUN,
                SensorSnapshot(),
                accelMoving = true
            )
            rawSpline += trace.splineAdjustments.size
            trace.splineAdjustments.forEach { assertTrue(it.index > filter.currentPoints().size - 13) }
        }
        assertTrue(rawSpline > 0)
    }

    @Test
    fun outlierAnchorIsReplacedAfterThreeConsistentFixes() {
        val filter = TrackFilter()
        val t0 = 1_700_000_000_000L
        // Cold-start fix 50 m off the road
        assertNotNull(
            filter.offerWithTrace(
                GpsSample(t0, 10.00045, 20.0, 30.0, 15f, 3.0, 0f), WorkoutSport.RUN, SensorSnapshot(), accelMoving = true
            ).accepted
        )
        val reasons = (1..4).map { sec ->
            filter.offerWithTrace(
                GpsSample(t0 + sec * 1_000L, 10.0 + sec * 0.00003, 20.0, 30.0, 5f, 3.3, 0f),
                WorkoutSport.RUN,
                SensorSnapshot(),
                accelMoving = true
            ).reason
        }
        assertEquals(listOf("max_sport_speed", "max_sport_speed", "reanchor", "accepted"), reasons)
        // The jump is counted at running speed, not as the 40 m teleport
        assertTrue(filter.totalDistanceMeters() < 15.0)
    }
}
