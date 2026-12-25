package dev.stride.reader

import dev.stride.reader.record.CompassResult
import dev.stride.reader.record.CourseFix
import dev.stride.reader.record.FitFileHandle
import dev.stride.reader.record.FitFileRef
import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.LocationFix
import dev.stride.reader.record.PhoneAttitude
import dev.stride.reader.record.TrackLogWriter
import dev.stride.reader.record.WalkTrace
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.applyCorrections
import dev.stride.reader.record.compassCorrections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class CompassPathTest {
    private val lat0 = 10.0
    private val lon0 = 20.0
    private val mx = 111_195.0 * cos(lat0 * PI / 180)
    private val start = 1_700_000_000_000L
    private fun ms(second: Int) = start + second * 1000L
    private fun north(lat: Double) = (lat - lat0) * 111_195.0

    // 300 s due east at 1.3 m/s. From 140 s to 170 s fused bulges 12 m to the north, the reception is bad there.
    private fun bulge(t: Int) = if (t in 140..170) 12 * sin((t - 140) * PI / 30) else 0.0

    private val fused = (0..300).map { t ->
        val slope = bulge(t + 1) - bulge(t)
        val bearing = 90 - Math.toDegrees(kotlin.math.atan2(slope, 1.3))
        CourseFix(ms(t), lat0 + bulge(t) / 111_195.0, lon0 + t * 1.3 / mx, 1.3, bearing)
    }
    private val accuracy = (0..300).map { t -> ms(t) to if (t in 138..172) 30.0 else 9.0 }

    // The phone lies flat, its top turned by [yaw] degrees counter-clockwise from the north.
    private fun attitude(yaw: (Int) -> Double) = PhoneAttitude().apply {
        for (t in 0..300) for (i in 0 until 10) add(ms(t) + i * 100, 0.0, 0.0, sin(yaw(t) * PI / 360))
    }

    private fun run(sport: WorkoutSport = WorkoutSport.WALK, yaw: (Int) -> Double): CompassResult =
        compassCorrections(fused, accuracy, attitude(yaw), sport)

    @Test
    fun bulgeUnderBadReceptionIsStraightened() {
        val result = run { 35.0 }
        assertEquals(1, result.corrections.size)
        val c = result.corrections.single()
        assertTrue(c.fromMs <= ms(140) && c.toMs >= ms(170))
        assertTrue(c.path.all { abs(north(it.lat)) < 1.0 })
        val records = fused.map { FitRecord(it.timeMs + 400, it.lat, it.lon, null, 0.0, 1.3) }
        val corrected = applyCorrections(records, result.corrections)
        assertTrue(corrected.all { abs(north(it.lat)) < 1.0 })
        assertEquals(records.first(), corrected.first())
        assertEquals(records.last(), corrected.last())
    }

    @Test
    fun traceOnDiskGivesTheSameCorrectionAfterAKill() {
        val file = java.nio.file.Files.createTempFile("stride", ".walk").toFile()
        fun open(): WalkTrace {
            val raf = java.io.RandomAccessFile(file, "rw")
            return WalkTrace(FitFileHandle(FitFileRef(file.name, null, file, file.length(), 0L), raf.channel, raf)) { it() }
        }
        fun located(source: String, t: Int, accuracy: Float) = LocationFix(source, fused[t].lat, fused[t].lon, accuracy,
            ms(t), 0L, 0L, null, null, fused[t].speedMps, fused[t].bearingDeg?.toFloat())
        val yaw = 35 * PI / 180
        val matrix = floatArrayOf(cos(yaw).toFloat(), -sin(yaw).toFloat(), 0f, sin(yaw).toFloat(), cos(yaw).toFloat(), 0f, 0f, 0f, 1f)
        fun WalkTrace.record(seconds: IntRange) = seconds.forEach { t ->
            for (i in 0 until 10) attitude(ms(t) + i * 100, matrix)
            fix(located(TrackLogWriter.SOURCE_GMS_FUSED, t, 4f))
            fix(located(TrackLogWriter.SOURCE_GPS, t, accuracy[t].second.toFloat()))
        }
        try {
            // Killed in the middle of a write, nobody closed it.
            open().record(0..100)
            file.appendBytes(ByteArray(7))
            open().apply { record(101..300) }.close()
            assertEquals(0L, file.length() % WalkTrace.RECORD_BYTES)
            val c = file.inputStream().use { WalkTrace.corrections(it) }.corrections.single()
            assertTrue(c.path.all { abs(north(it.lat)) < 1.0 })
        } finally {
            file.delete()
        }
    }

    @Test
    fun distanceFollowsTheCorrectedLine() {
        var distance = 0.0
        val records = fused.mapIndexed { i, f ->
            if (i > 0) distance += GeoMath.distanceMeters(fused[i - 1].lat, fused[i - 1].lon, f.lat, f.lon)
            FitRecord(f.timeMs, f.lat, f.lon, null, distance, 1.3)
        }
        val corrected = applyCorrections(records, run { 35.0 }.corrections)
        assertTrue(records.last().distanceMeters > 393)
        assertEquals(390.0, corrected.last().distanceMeters, 0.5)
        assertTrue(corrected.zipWithNext().all { (a, b) -> b.distanceMeters > a.distanceMeters })
    }

    @Test
    fun phoneMovedInsideTheStretchIsNotTrusted() {
        val result = run { if (it < 155) 0.0 else 80.0 }
        assertEquals(emptyList<Any>(), result.corrections)
        assertEquals(mapOf("compass" to 1), result.refusals)
    }

    @Test
    fun onlyWalkIsCorrected() {
        for (sport in listOf(WorkoutSport.RUN, WorkoutSport.BIKE)) assertEquals(0, run(sport) { 35.0 }.corrections.size)
    }

    @Test
    fun goodReceptionIsLeftAlone() {
        val result = compassCorrections(fused, accuracy.map { it.first to 9.0 }, attitude { 35.0 }, WorkoutSport.WALK)
        assertEquals(0, result.stretches)
        assertEquals(0, result.corrections.size)
    }
}
