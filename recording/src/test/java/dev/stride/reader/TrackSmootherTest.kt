package dev.stride.reader

import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitWriter
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.RawTrack
import dev.stride.reader.record.TrackObservation
import dev.stride.reader.record.TrackSmoother
import dev.stride.reader.record.TurnTracker
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.smoothRecords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

class TrackSmootherTest {
    private val lat0 = 10.0
    private val lon0 = 20.0
    private val mx = 111_195.0 * cos(Math.toRadians(lat0))

    private fun at(east: Double, north: Double) = lat0 + north / 111_195.0 to lon0 + east / mx
    private fun east(lon: Double) = (lon - lon0) * mx
    private fun north(lat: Double) = (lat - lat0) * 111_195.0

    // 3.5 m/s north for 60 s, a right angle, then east for 60 s, with a sideways wobble of a few metres every ~20 m.
    private fun corner(wobble: Double, seed: Int = 1): List<Triple<Long, Double, Double>> {
        val random = Random(seed)
        return (0..120).map { s ->
            val (e, n) = if (s <= 60) 0.0 to s * 3.5 else (s - 60) * 3.5 to 210.0
            val side = wobble * sin(s.toDouble()) + random.nextDouble(-1.0, 1.0)
            val (we, wn) = if (s <= 60) e + side to n else e to n + side
            Triple(s * 1000L, we, wn)
        }
    }

    private fun records(points: List<Triple<Long, Double, Double>>): List<FitRecord> {
        var distance = 0.0
        return points.mapIndexed { i, (t, e, n) ->
            val (lat, lon) = at(e, n)
            if (i > 0) {
                val (pLat, pLon) = at(points[i - 1].second, points[i - 1].third)
                distance += GeoMath.distanceMeters(pLat, pLon, lat, lon)
            }
            FitRecord(t, lat, lon, 5.0, distance, 3.5, heartRate = 140)
        }
    }

    // Distance from a point to the true path: the north leg, then the east leg.
    private fun offPath(lat: Double, lon: Double): Double {
        val e = east(lon)
        val n = north(lat)
        val toNorthLeg = if (n <= 210.0) kotlin.math.abs(e) else kotlin.math.hypot(e, n - 210.0)
        val toEastLeg = if (e >= 0.0) kotlin.math.abs(n - 210.0) else kotlin.math.hypot(e, n - 210.0)
        return minOf(toNorthLeg, toEastLeg)
    }

    @Test
    fun smoothingRemovesWobbleAndKeepsTheCorner() {
        val raw = records(corner(wobble = 4.0))
        val smooth = smoothRecords(raw, WorkoutSport.RUN)
        val rawError = raw.map { offPath(it.lat, it.lon) }.average()
        val smoothError = smooth.map { offPath(it.lat, it.lon) }.average()
        assertTrue("$smoothError < $rawError", smoothError < rawError * 0.6)
        // The wobble adds length; the true path is 420 m.
        assertTrue(raw.last().distanceMeters > 440)
        assertEquals(420.0, smooth.last().distanceMeters, 12.0)
        // The corner itself stays within a few metres.
        val corner = smooth[60]
        assertTrue(kotlin.math.hypot(east(corner.lon), north(corner.lat) - 210.0) < 6.0)
        assertEquals(raw.map { it.timestampMs }, smooth.map { it.timestampMs })
        assertEquals(raw.map { it.heartRate }, smooth.map { it.heartRate })
        assertEquals(raw.map { it.altitudeMeters }, smooth.map { it.altitudeMeters })
    }

    @Test
    fun stretchesAroundAPauseAreSmoothedApart() {
        val before = corner(0.0).take(30)
        // 5 minutes of pause, then 100 m further on: no line through the gap pulls the ends.
        val after = corner(0.0).drop(30).map { (t, e, n) -> Triple(t + 300_000L, e, n + 100.0) }
        val raw = records(before + after).let { list ->
            // The filter adds no distance across a pause.
            val jump = list[30].distanceMeters - list[29].distanceMeters
            list.mapIndexed { i, r -> if (i >= 30) r.copy(distanceMeters = r.distanceMeters - jump) else r }
        }
        val smooth = smoothRecords(raw, WorkoutSport.RUN)
        assertEquals(raw[30].distanceMeters - raw[29].distanceMeters, smooth[30].distanceMeters - smooth[29].distanceMeters, 1e-9)
        assertTrue(offPath(smooth[29].lat, smooth[29].lon) < 2.0)
        assertEquals(100.0, north(smooth[30].lat) - north(smooth[29].lat), 6.0)
    }

    @Test
    fun wheelDistanceIsKeptAndStandingStillAddsNone() {
        val raw = records(corner(3.0)).mapIndexed { i, r -> r.copy(distanceMeters = i * 4.0) }
        assertEquals(raw.map { it.distanceMeters }, smoothRecords(raw, WorkoutSport.BIKE).map { it.distanceMeters })
        val still = raw.mapIndexed { i, r -> if (i in 10..20) r.copy(distanceMeters = raw[9].distanceMeters) else r }
        val smooth = smoothRecords(still, WorkoutSport.RUN)
        assertTrue((11..20).all { smooth[it].distanceMeters == smooth[10].distanceMeters })
        assertEquals(still.first().distanceMeters, smooth.first().distanceMeters, 0.0)
    }

    // 12 m/s north, a right angle, then east. Fused goes on straight for 2 s after the bend and jumps back.
    private fun lateBend(speed: Double): Pair<List<FitRecord>, List<TrackObservation>> {
        val random = Random(3)
        fun path(s: Double) = if (s <= 30) 0.0 to s * speed else (s - 30) * speed to 30 * speed
        val fused = (0..60).map { s ->
            val (e, n) = if (s in 31..33) (s - 30) * speed * 0.3 to s * speed else path(s.toDouble())
            Triple(s * 1000L, e, n)
        }
        val gps = (0..60).map { s ->
            val (e, n) = path(s.toDouble())
            val (lat, lon) = at(e + random.nextDouble(-4.0, 4.0), n + random.nextDouble(-4.0, 4.0))
            TrackObservation(s * 1000L + 100, lat, lon, 12.0)
        }
        return records(fused).map { it.copy(speedMps = speed) } to gps
    }

    @Test
    fun rawPositionsPullAFastBendBackToTheRoad() {
        val (fused, gps) = lateBend(12.0)
        fun worst(track: List<FitRecord>) = track.maxOf { r ->
            val e = east(r.lon); val n = north(r.lat)
            minOf(if (n <= 360) kotlin.math.abs(e) else 1e9, if (e >= 0) kotlin.math.abs(n - 360) else 1e9)
        }
        assertTrue(worst(smoothRecords(fused, WorkoutSport.BIKE)) > 12)
        val blended = worst(smoothRecords(fused, WorkoutSport.BIKE, gps))
        assertTrue("$blended", blended < 9)
    }

    @Test
    fun writerUsesTheExactTimesOfRecords() {
        val file = Files.createTempFile("stride_smooth", ".fit").toFile()
        try {
            val start = 1_700_000_000_000L
            val (fused, gps) = lateBend(12.0)
            // 0.9 s that the file does not keep.
            val records = fused.map { it.copy(timestampMs = start + it.timestampMs + 900) }
            val raw = gps.map { it.copy(timeMs = start + it.timeMs + 900) }
            RandomAccessFile(file, "rw").use { raf ->
                val writer = FitWriter(raf.channel, WorkoutSport.BIKE, start)
                records.forEach { writer.appendRecord(it) }
                writer.flushHeaderAndCrc()
            }
            val saved = RandomAccessFile(file, "r").use { FitReader.read(it.channel) }
            RandomAccessFile(file, "rw").use { raf ->
                val writer = FitWriter(raf.channel, WorkoutSport.BIKE, start, saved, resumedAtMs = null)
                writer.smoothTrack(RawTrack(records.map { it.timestampMs }, raw))
                writer.finalizeFile(start + 62_000)
            }
            val result = RandomAccessFile(file, "r").use { FitReader.read(it.channel) }
            assertEquals(saved.records.map { it.timestampMs }, result.records.map { it.timestampMs })
            smoothRecords(records, WorkoutSport.BIKE, raw).zip(result.records).forEach { (a, b) ->
                assertTrue(GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon) < 0.1)
            }
        } finally {
            file.delete()
        }
    }

    // A quick bend left and back right at 12 m/s that both sources round off, and the phone's true turns.
    private class Bend(val fused: List<FitRecord>, val gps: List<TrackObservation>, val path: List<Pair<Double, Double>>)

    private fun courseAt(ms: Long) = when {
        ms < 30_000 -> 90.0
        ms < 32_000 -> 90.0 + 90 * (ms - 30_000) / 2000.0
        ms < 35_000 -> 180.0
        ms < 37_000 -> 180.0 - 90 * (ms - 35_000) / 2000.0
        else -> 90.0
    }

    private fun roundedBend(): Bend {
        val fine = mutableListOf(0.0 to 0.0)
        for (ms in 100L..67_000L step 100) {
            val c = Math.toRadians(courseAt(ms - 50))
            fine += fine.last().first + 1.2 * cos(c) to fine.last().second + 1.2 * sin(c)
        }
        // Averaged over 8 s, as a filter with inertia would.
        fun rounded(s: Int) = (maxOf(s * 10 - 40, 0)..minOf(s * 10 + 40, fine.lastIndex)).map { fine[it] }
            .let { near -> near.sumOf { it.first } / near.size to near.sumOf { it.second } / near.size }
        val points = (5..60).map { s -> Triple(s * 1000L, rounded(s).first, rounded(s).second) }
        return Bend(records(points).map { it.copy(speedMps = 12.0) },
            points.map { (t, e, n) -> at(e, n).let { TrackObservation(t + 100, it.first, it.second, 12.0) } }, fine)
    }

    // Upright phone in a pocket that turns with the course, plus what a hand adds.
    private fun turns(hand: (Long) -> Double = { 0.0 }) = TurnTracker().apply {
        for (ms in 0L..67_000L step 20) {
            val half = Math.toRadians(courseAt(ms) + hand(ms)) / 2
            add(ms, 0.0, 0.0, sin(half), cos(half))
        }
    }.track()

    private fun worst(track: List<FitRecord>, path: List<Pair<Double, Double>>) = track.maxOf { r ->
        path.minOf { kotlin.math.hypot(it.first - east(r.lon), it.second - north(r.lat)) }
    }

    @Test
    fun turnsOfThePhoneRestoreAQuickBend() {
        val bend = roundedBend()
        val without = worst(smoothRecords(bend.fused, WorkoutSport.BIKE, bend.gps), bend.path)
        val with = worst(smoothRecords(bend.fused, WorkoutSport.BIKE, bend.gps, turns()), bend.path)
        assertTrue("$with of $without", with < without * 0.6)
    }

    @Test
    fun aPhoneTurnedByHandDoesNotBendTheTrack() {
        val bend = roundedBend()
        val without = smoothRecords(bend.fused, WorkoutSport.BIKE, bend.gps)
        for (angle in listOf(90.0, -150.0)) {
            val hand = turns { ms -> angle * ((ms - 48_000) / 1000.0).coerceIn(0.0, 1.0) }
            smoothRecords(bend.fused, WorkoutSport.BIKE, bend.gps, hand).zip(without).filter { it.second.timestampMs > 42_000 }
                .forEach { (a, b) -> assertTrue("$angle", GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon) < 8) }
        }
    }

    @Test
    fun rideWithoutAWheelSensorTakesTheDistanceOfTheSmoothedPath() {
        val raw = records(corner(4.0))
        val smooth = smoothRecords(raw, WorkoutSport.BIKE)
        assertTrue(raw.last().distanceMeters > 440)
        assertEquals(420.0, smooth.last().distanceMeters, 15.0)
        assertEquals(smooth.zipWithNext { a, b -> GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon) }.sum(),
            smooth.last().distanceMeters, 0.01)
        // A wheel that shows 3 % more than GPS, and one that was silent at first.
        val wheel = raw.map { it.copy(distanceMeters = it.distanceMeters * 1.03) }
        assertEquals(wheel.map { it.distanceMeters }, smoothRecords(wheel, WorkoutSport.BIKE).map { it.distanceMeters })
        val late = raw.mapIndexed { i, r -> if (i < 60) r else
            r.copy(distanceMeters = raw[59].distanceMeters + (r.distanceMeters - raw[59].distanceMeters) * 1.03) }
        assertEquals(late.last().distanceMeters, smoothRecords(late, WorkoutSport.BIKE).last().distanceMeters, 1e-6)
    }

    @Test
    fun turnsCountOnlyAboutTheVertical() {
        // Lying at 60° and rolled over its long axis while the bike turns 90° left.
        val tracker = TurnTracker()
        for (i in 0..100) {
            val yaw = Math.toRadians(90.0 * i / 100) / 2
            val tilt = Math.toRadians(60.0) / 2
            // yaw · tilt about x
            tracker.add(i * 20L, cos(yaw) * sin(tilt), sin(yaw) * sin(tilt), sin(yaw) * cos(tilt), cos(yaw) * cos(tilt))
        }
        assertEquals(Math.PI / 2, tracker.track().between(0, 2000)!!, 1e-3)
        // The same with the other sign of the quaternion, as sensors may switch.
        val flipping = TurnTracker()
        for (i in 0..100) {
            val half = Math.toRadians(90.0 * i / 100) / 2
            val sign = if (i % 2 == 0) 1 else -1
            flipping.add(i * 20L, 0.0, 0.0, sign * sin(half), sign * cos(half))
        }
        assertEquals(Math.PI / 2, flipping.track().between(0, 2000)!!, 1e-3)
        assertEquals(null, flipping.track().between(0, 9000))
    }

    @Test
    fun rawPositionsDoNotTouchASlowTrack() {
        val (fused, gps) = lateBend(3.5)
        smoothRecords(fused, WorkoutSport.RUN).zip(smoothRecords(fused, WorkoutSport.RUN, gps, turns())).forEach { (a, b) ->
            assertEquals(a.lat, b.lat, 1e-9)
            assertEquals(a.lon, b.lon, 1e-9)
        }
    }

    @Test
    fun aLongJumpDoesNotLoseTheTrack() {
        // 5 s of fixes 60 m aside, then the true path again: everything after must be followed.
        val points = (0..60).map { s ->
            val (lat, lon) = at(if (s in 25..29) 60.0 else 0.0, s * 10.0)
            TrackObservation(s * 1000L, lat, lon, 5.0)
        }
        val smooth = TrackSmoother(1.0).smooth(points, points.map { it.timeMs })
        assertTrue(smooth.drop(45).all { kotlin.math.abs(east(it.lon)) < 5.0 })
    }

    @Test
    fun outliersAreGated() {
        val points = (0..60).map { s -> TrackObservation(s * 1000L, at(0.0, s * 3.0).first, at(0.0, s * 3.0).second, 4.0) }
            .toMutableList()
        val (jLat, jLon) = at(80.0, 90.0)
        points[30] = points[30].copy(lat = jLat, lon = jLon)
        val smooth = TrackSmoother().smooth(points, points.map { it.timeMs })
        assertTrue(smooth.all { kotlin.math.abs(east(it.lon)) < 1.0 })
    }

    @Test
    fun writerSmoothsOnlyWhatTheResumedRunAdded() {
        val file = Files.createTempFile("stride_smooth", ".fit").toFile()
        try {
            val raw = records(corner(4.0))
            RandomAccessFile(file, "rw").use { raf ->
                val writer = FitWriter(raf.channel, WorkoutSport.RUN, 0L)
                raw.take(60).forEach { writer.appendRecord(it) }
                writer.smoothTrack()
                writer.finalizeFile(60_000L)
            }
            val first = RandomAccessFile(file, "r").use { FitReader.read(it.channel) }
            RandomAccessFile(file, "rw").use { raf ->
                val writer = FitWriter(raf.channel, WorkoutSport.RUN, 0L, resumeFrom = first)
                raw.drop(60).forEach { writer.appendRecord(it.copy(distanceMeters = it.distanceMeters)) }
                writer.smoothTrack()
                writer.finalizeFile(121_000L)
            }
            val second = RandomAccessFile(file, "r").use { FitReader.read(it.channel) }
            assertTrue(second.crcValid)
            assertEquals(121, second.records.size)
            // Smoothed once at the first stop, untouched at the second.
            first.records.zip(second.records.take(60)).forEach { (a, b) ->
                assertEquals(a.lat, b.lat, 1e-6)
                assertEquals(a.lon, b.lon, 1e-6)
            }
            assertTrue(second.records.drop(60).map { offPath(it.lat, it.lon) }.average() <
                raw.drop(60).map { offPath(it.lat, it.lon) }.average())
            assertEquals(second.records.last().distanceMeters, second.totalDistanceMeters, 0.5)
        } finally {
            file.delete()
        }
    }
}
