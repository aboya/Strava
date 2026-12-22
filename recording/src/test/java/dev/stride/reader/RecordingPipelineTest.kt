package dev.stride.reader

import dev.stride.reader.record.LocationFix
import dev.stride.reader.record.RecordingPipeline
import dev.stride.reader.record.SensorSnapshot
import dev.stride.reader.record.TrackLogWriter
import dev.stride.reader.record.WorkoutSport
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RecordingPipelineTest {
    private fun fix(source: String, second: Int, lat: Double = 0.0, alt: Double? = 124.0, msl: Double? = null, age: Long = 0) =
        LocationFix(source, lat, 0.0, 5f, wallMs = 1_000_000L + second * 1000L, monoMs = 50_000L + second * 1000L,
            ageMs = age, altitudeMeters = alt, mslAltitudeMeters = msl, speedMps = 3.0, bearingDeg = null)

    @Test fun fixesAreStampedWithTheirOwnTime() {
        assertEquals(120L, LocationFix.ageMs(deliveryMonoNs = 5_120_000_000L, fixMonoNs = 5_000_000_000L))
        assertEquals(10_000L, LocationFix.ageMs(60_000_000_000L, 1L))
        assertEquals(0L, LocationFix.ageMs(5_000_000_000L, 0L))
        assertEquals(0L, LocationFix.clampAge(-5))
        val late = fix(TrackLogWriter.SOURCE_GPS, 10, age = 120)
        assertEquals(1_009_880L, RecordingPipeline(true).sample(late).timestampMs)
    }

    @Test fun seaLevelNeedsTheGeoidOffsetOnAndroid14() {
        val pipeline = RecordingPipeline(mslSupported = true)
        val fused = fix(TrackLogWriter.SOURCE_GMS_FUSED, 1)
        assertNull(pipeline.sample(fused).altitudeMeters)
        assertTrue(pipeline.needsGeoid(pipeline.sample(fused), fused))
        // A raw fix with both altitudes gives the offset; later fused fixes use it.
        pipeline.select(fix(TrackLogWriter.SOURCE_GPS, 2, alt = 124.0, msl = 100.0))
        assertEquals(100.0, pipeline.sample(fused).altitudeMeters!!, 1e-9)
        assertEquals(24.0, pipeline.seaLevel.geoidSeparationM!!, 1e-9)

        val old = RecordingPipeline(mslSupported = false)
        assertEquals(124.0, old.sample(fused).altitudeMeters!!, 1e-9)
        assertFalse(old.needsGeoid(old.sample(fused), fused))
        assertTrue(RecordingPipeline.mslSupported(0) && RecordingPipeline.mslSupported(34) && !RecordingPipeline.mslSupported(33))
    }

    @Test fun fusedWinsAndRawGpsFillsItsSilence() {
        val pipeline = RecordingPipeline(true)
        assertTrue(pipeline.select(fix(TrackLogWriter.SOURCE_GPS, 0)).taken)
        val fused = pipeline.select(fix(TrackLogWriter.SOURCE_GMS_FUSED, 1))
        assertTrue(fused.taken && fused.switched(TrackLogWriter.SOURCE_GMS_FUSED))
        assertEquals(TrackLogWriter.SOURCE_GPS, fused.previous)
        assertFalse(pipeline.select(fix(TrackLogWriter.SOURCE_GPS, 2)).taken)
        // Fused silent for more than 2.5 s.
        assertTrue(pipeline.select(fix(TrackLogWriter.SOURCE_GPS, 5)).taken)
        // A forced source leaves the selector alone.
        val forced = RecordingPipeline(true)
        assertFalse(forced.select(fix(TrackLogWriter.SOURCE_GPS, 0)) { it != TrackLogWriter.SOURCE_GPS }.taken)
        assertNull(forced.selector.current)
    }

    @Test fun serviceStepsAndReplayGiveTheSameTrack() {
        val fixes = (0 until 40).map { i ->
            fix(if (i in 10..14) TrackLogWriter.SOURCE_GPS else TrackLogWriter.SOURCE_GMS_FUSED, i, lat = i * 0.00003)
        }
        fun run(): List<Pair<Double, Double>> {
            val pipeline = RecordingPipeline(false)
            for (fix in fixes) {
                if (!pipeline.select(fix).taken) continue
                pipeline.offer(pipeline.sample(fix), WorkoutSport.RUN, SensorSnapshot(), true, 1_000L)
            }
            return pipeline.filter.currentPoints().map { it.lat to it.lon }
        }
        val first = run()
        assertTrue(first.size > 10)
        assertEquals(first, run())
    }
}
