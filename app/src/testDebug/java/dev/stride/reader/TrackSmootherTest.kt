package dev.stride.reader

import dev.stride.reader.record.FitReader
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.FitWriter
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.TrackObservation
import dev.stride.reader.record.TrackSmoother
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
    fun rideKeepsItsDistanceAndStandingStillAddsNone() {
        val raw = records(corner(3.0)).mapIndexed { i, r -> r.copy(distanceMeters = i * 4.0) }
        assertEquals(raw.map { it.distanceMeters }, smoothRecords(raw, WorkoutSport.BIKE).map { it.distanceMeters })
        val still = raw.mapIndexed { i, r -> if (i in 10..20) r.copy(distanceMeters = raw[9].distanceMeters) else r }
        val smooth = smoothRecords(still, WorkoutSport.RUN)
        assertTrue((11..20).all { smooth[it].distanceMeters == smooth[10].distanceMeters })
        assertEquals(still.first().distanceMeters, smooth.first().distanceMeters, 0.0)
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
