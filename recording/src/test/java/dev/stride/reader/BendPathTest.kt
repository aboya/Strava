package dev.stride.reader

import dev.stride.reader.record.CompassResult
import dev.stride.reader.record.FitFileHandle
import dev.stride.reader.record.FitFileRef
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.GyroTurns
import dev.stride.reader.record.LocationFix
import dev.stride.reader.record.TrackLogWriter
import dev.stride.reader.record.TrackObservation
import dev.stride.reader.record.TurnTrack
import dev.stride.reader.record.WalkTrace
import dev.stride.reader.record.applyCorrections
import dev.stride.reader.record.bendCorrections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class BendPathTest {
    private val lat0 = 10.0
    private val lon0 = 20.0
    private val mx = 111_195.0 * cos(lat0 * PI / 180)
    private val start = 1_700_000_000_000L
    // Fixes come some way into a second, the file keeps the second.
    private fun ms(second: Int) = start + second * 1000L + 700

    // 600 s at 4 m/s to the east, at 300 s a right angle to the north within three seconds.
    private fun course(t: Double) = PI / 2 * ((t - 300) / 3).coerceIn(0.0, 1.0)
    private val truth = buildList {
        var x = 0.0
        var y = 0.0
        for (i in 0..6000) {
            if (i % 10 == 0) add(x to y)
            x += 0.4 * cos(course(i / 10.0))
            y += 0.4 * sin(course(i / 10.0))
        }
    }

    // Fused runs on past the bend to the east and comes back within 14 seconds.
    private fun carried(t: Int) = if (t in 300..314) 10 * sin((t - 300) * PI / 14) else 0.0
    private fun fix(t: Int, east: Double, sigma: Double) =
        TrackObservation(ms(t), lat0 + truth[t].second / 111_195.0, lon0 + (truth[t].first + east) / mx, sigma)
    private val fused = (0..600).map { fix(it, carried(it), 0.0) }
    private fun raw(bad: Double) = (0..600).map { fix(it, 0.0, if (it in 285..330) bad else 6.0) }

    // The gyroscope drifts by 3 degrees a second. [moved] is a turn of the phone itself.
    private fun turns(until: Int = 600, moved: (Double) -> Double = { 0.0 }) = TurnTrack.of((0..until * 5).map {
        val t = it / 5.0
        start + it * 200L to course(t) + 3 * PI / 180 * t + moved(t)
    })

    private fun miss(lat: Double, lon: Double, t: Int) =
        hypot((lon - lon0) * mx - truth[t].first, (lat - lat0) * 111_195.0 - truth[t].second)
    private fun worst(result: CompassResult): Double {
        val records = fused.map { FitRecord(it.timeMs / 1000 * 1000, it.lat, it.lon, null, 0.0, 4.0) }
        return applyCorrections(records, result.corrections).withIndex().maxOf { (t, r) -> miss(r.lat, r.lon, t) }
    }

    @Test
    fun bendUnderBadReceptionFollowsTheGyroscope() {
        val result = bendCorrections(fused, raw(25.0), turns())
        assertEquals(1, result.corrections.size)
        assertTrue("${worst(result)}", worst(result) < 6)
        val c = result.corrections.single()
        assertTrue(c.fromMs > ms(270) && c.toMs < ms(340))
        // Between two points an uneven clock would bend the path.
        assertTrue(c.path.all { it.timeMs % 1000 == 0L })
    }

    @Test
    fun everythingElseIsLeftAlone() {
        fun refused(result: CompassResult) = result.refusals.keys.also { assertEquals(0, result.corrections.size) }
        assertEquals(setOf("good_gps"), refused(bendCorrections(fused, raw(9.0), turns())))
        assertEquals(setOf("no_gps"), refused(bendCorrections(fused, raw(150.0), turns())))
        assertEquals(setOf("no_sensor"), refused(bendCorrections(fused, raw(25.0), turns(until = 305))))
        // Taken out of the pocket.
        assertTrue("phone_moved" in refused(bendCorrections(fused, raw(25.0), turns { if (it > 306) 2.5 else 0.0 })))
        // A straight road: nothing to correct.
        val road = (0..600).map { TrackObservation(ms(it), lat0, lon0 + it * 4 / mx, 25.0) }
        assertEquals(0, bendCorrections(road, road, TurnTrack.of((0..3000).map { start + it * 200L to it * 0.01 })).stretches)
    }

    @Test
    fun traceOnDiskGivesTheSameCorrection() {
        val file = java.nio.file.Files.createTempFile("stride", ".walk").toFile()
        try {
            val raf = java.io.RandomAccessFile(file, "rw")
            val trace = WalkTrace(FitFileHandle(FitFileRef(file.name, null, file, 0L, 0L), raf.channel, raf)) { it() }
            fun located(source: String, o: TrackObservation) = LocationFix(source, o.lat, o.lon, o.sigmaM.toFloat(), o.timeMs,
                0L, 0L, null, null, 4.0, null)
            val gps = raw(25.0)
            for (t in 0..600) {
                for (i in 0 until 5) trace.turn(start + t * 1000L + i * 200, course(t + i / 5.0) + 3 * PI / 180 * (t + i / 5.0))
                trace.fix(located(TrackLogWriter.SOURCE_GMS_FUSED, fused[t]))
                trace.fix(located(TrackLogWriter.SOURCE_GPS, gps[t]))
            }
            trace.close()
            val read = file.inputStream().use { WalkTrace.corrections(it) }
            assertEquals(1, read.corrections.size)
            assertTrue(worst(read) < 6)
        } finally {
            file.delete()
        }
    }

    // The phone lies on its side and swings with the steps, the runner turns by a right angle.
    @Test
    fun turnIsAboutTheVerticalInAnyPosition() {
        val gyro = GyroTurns()
        var last = 0.0
        for (i in 0..2000) {
            val t = i / 200.0
            val swing = 0.5 * sin(2 * PI * 1.4 * t)
            val rate = 0.5 * 2 * PI * 1.4 * cos(2 * PI * 1.4 * t)
            // The vertical in the phone's axes when it swings about its own x.
            val up = doubleArrayOf(0.0, cos(swing), -sin(swing))
            val turn = if (t in 4.0..6.0) PI / 4 else 0.0
            gyro.acceleration(up[0] * 9.81, up[1] * 9.81, up[2] * 9.81)
            last = gyro.rotation(1 + i * 5_000_000L, rate, up[1] * turn, up[2] * turn) ?: 0.0
        }
        assertTrue("$last", abs(last - PI / 2) < 0.05)
    }
}
