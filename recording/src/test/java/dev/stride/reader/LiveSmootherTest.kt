package dev.stride.reader

import dev.stride.reader.record.FitRecord
import dev.stride.reader.record.GeoMath
import dev.stride.reader.record.LiveSmoother
import dev.stride.reader.record.WorkoutSport
import dev.stride.reader.record.smoothRecords
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random
import kotlin.math.cos

/**
 * The live fixed-lag smoother is driven exactly as a recording drives it: raw points fed one at a time.
 * Its finalized output must converge to the stop-time [smoothRecords] pass, so finish smoothing can be dropped.
 */
class LiveSmootherTest {
    private val lat0 = 34.99
    private val lon0 = 34.00
    private val mPerDegLon = 111_195.0 * cos(Math.toRadians(lat0))

    // A noisy 1 Hz run: straight, a right turn, a U-turn and back. Noise ~4 m, deterministic.
    private fun syntheticRun(seed: Long = 7): List<FitRecord> {
        val rnd = Random(seed)
        val legs = listOf(
            Triple(90.0, 120, 3.0),   // east, 120 s at 3 m/s
            Triple(0.0, 60, 3.0),     // north
            Triple(180.0, 90, 3.2),   // south (past the start line)
            Triple(270.0, 110, 3.0)   // west back
        )
        var x = 0.0; var y = 0.0; var t = 1_000_000L; var dist = 0.0
        var px = 0.0; var py = 0.0; var first = true
        val out = mutableListOf<FitRecord>()
        for ((bearing, secs, speed) in legs) {
            val rad = Math.toRadians(bearing)
            for (s in 0 until secs) {
                x += speed * Math.sin(rad)
                y += speed * Math.cos(rad)
                val nx = x + rnd.nextGaussian() * 4.0
                val ny = y + rnd.nextGaussian() * 4.0
                if (!first) dist += Math.hypot(nx - px, ny - py)
                first = false; px = nx; py = ny
                out.add(
                    FitRecord(
                        timestampMs = t,
                        lat = lat0 + ny / 111_195.0,
                        lon = lon0 + nx / mPerDegLon,
                        altitudeMeters = null,
                        distanceMeters = dist,
                        speedMps = speed
                    )
                )
                t += 1_000L
            }
        }
        return out
    }

    private fun meters(a: FitRecord, b: FitRecord) = GeoMath.distanceMeters(a.lat, a.lon, b.lat, b.lon)

    @Test fun finalizedTrackConvergesToStopTimePass() {
        val track = syntheticRun()
        val full = smoothRecords(track, WorkoutSport.RUN)

        val live = LiveSmoother(WorkoutSport.RUN)
        val finalized = arrayOfNulls<FitRecord>(track.size)
        var globalIndex = 0
        for (r in track) {
            live.add(r).finalized.forEach { (i, rec) -> finalized[i] = rec; globalIndex = i }
        }
        live.finish().finalized.forEach { (i, rec) -> finalized[i] = rec }

        // Every point is finalized exactly once, in order.
        assertEquals(track.size, live.finalizedCount)
        assertTrue("some points never finalized", finalized.all { it != null })

        val posDiffs = full.indices.map { meters(full[it], finalized[it]!!) }.sorted()
        val distDiffs = full.indices.map { Math.abs(full[it].distanceMeters - finalized[it]!!.distanceMeters) }.sorted()
        val p95 = posDiffs[(posDiffs.size * 0.95).toInt()]
        val maxPos = posDiffs.last()
        val maxDist = distDiffs.last()
        val totalLive = finalized.last()!!.distanceMeters
        val totalFull = full.last().distanceMeters
        println("LiveSmoother convergence: p95 pos ${"%.2f".format(p95)} m, max pos ${"%.2f".format(maxPos)} m, " +
            "max dist ${"%.2f".format(maxDist)} m, total live ${"%.1f".format(totalLive)} vs full ${"%.1f".format(totalFull)}")

        // The fixed lag sees a little less future than the full pass; the gap is well under GPS noise.
        assertTrue("p95 position diff too large: $p95", p95 < 1.5)
        assertTrue("max position diff too large: $maxPos", maxPos < 4.0)
        assertTrue("total distance diff too large", Math.abs(totalLive - totalFull) < 0.005 * totalFull)
    }

    @Test fun finalizationLagsByTheConfiguredDelay() {
        val track = syntheticRun()
        val live = LiveSmoother(WorkoutSport.RUN, lagMs = 10_000L)
        // Feed up to a point; everything finalized must be at least lag behind the newest.
        for ((n, r) in track.withIndex()) {
            val res = live.add(r)
            res.finalized.forEach { (i, _) ->
                assertTrue("finalized a point younger than the lag",
                    track[i].timestampMs <= r.timestampMs - 10_000L)
            }
            // The shown distance is always available and non-negative.
            assertTrue(res.distanceMeters >= 0.0)
            if (n > 20) assertTrue("nothing finalized well into the run", live.finalizedCount > 0)
        }
        // The tail is still unfinalized until finish.
        assertTrue(live.finalizedCount < track.size)
        live.finish()
        assertEquals(track.size, live.finalizedCount)
    }

    @Test fun distancesAreMonotonicAsFinalized() {
        val track = syntheticRun(seed = 3)
        val live = LiveSmoother(WorkoutSport.RUN)
        val finalized = arrayOfNulls<FitRecord>(track.size)
        for (r in track) live.add(r).finalized.forEach { (i, rec) -> finalized[i] = rec }
        live.finish().finalized.forEach { (i, rec) -> finalized[i] = rec }
        var prev = -1.0
        for (rec in finalized) {
            val d = rec!!.distanceMeters
            assertTrue("distance went backwards", d >= prev - 1e-6)
            prev = d
        }
    }
}
