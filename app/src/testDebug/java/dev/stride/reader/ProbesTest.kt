package dev.stride.reader

import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset

class ProbesTest {
    @Test fun layoutKeepsSlotsUntilAllMeasurementsArrive() {
        val item = Workout("7", "private", "private", "Бег", "", listOf(Metric("Дистанция", "5 км")), 0, 0,
            gear = "private", description = "private")
        val data = layoutReport(Details(item, false, hasRoute = true), Measurements(sampleProfile()))
        assertEquals(3, (data["initialCells"] as List<*>).size)
        assertEquals(data["initialCells"], data["loadedCells"])
        assertEquals(260, data["routeDp"])
        assertEquals(false, data["beforeMeasurements"])
        assertEquals(false, data["waitingForResults"])
        assertEquals(true, data["afterMeasurementsAndResults"])
        assertFalse(Gson().toJson(data).contains("private"))
    }

    @Test fun weeklyFiltersRejectUnknownGroups() {
        val request = mapOf("cmd" to "week", "sports" to "run,unknown")
        val error = assertThrows(BadProbe::class.java) { runBlocking { probe(request::get) } }
        assertEquals("sports", error.field)
    }

    @Test fun invalidRequestsFailBeforeLoadingData() {
        fun check(field: String, vararg args: Pair<String, String>) {
            val request = mapOf("cmd" to "flyby", "id" to "1", *args)
            val error = assertThrows(BadProbe::class.java) { runBlocking { probe(request::get) } }
            assertEquals(field, error.field)
        }
        check("id", "id" to "1/2")
        check("peer", "time" to "01:02:03")
        check("time", "peer" to "2", "time" to "24:00:00")
        check("offset", "offset" to "-1")
        check("cmd", "cmd" to "unknown")
    }

    @Test fun activityReportOnlyContainsDiagnosticFields() {
        val w = Workout("1", "private", "private", "Run", "", listOf(Metric("distance", "2 km")), 3, 5,
            description = "private", avatar = "private", gear = "private", device = "private")
        val data = activityReport(Details(w, true, streams = StreamHeaders("private")))
        assertEquals(3, data["kudos"])
        assertEquals(true, data["hasDevice"])
        assertEquals(w.metrics, data["metrics"])
        assertFalse(Gson().toJson(data).contains("private"))
    }

    @Test fun streamPagesPreserveSampleAlignmentAndExcludeUnknownFields() {
        val input = """{"time":[${(0..201).joinToString()}],"latlng":[[1,2]],"watts":[4,null,"private",8]}"""
        val first = streamPage(input, 0)["samples"] as Map<*, *>
        assertEquals(200, (first["time"] as List<*>).size)
        assertFalse(first.containsKey("latlng"))
        assertEquals("[4,null,null,8]", Gson().toJson(first["watts"]))
        val second = streamPage(input, 200)["samples"] as Map<*, *>
        assertEquals("[200,201]", Gson().toJson(second["time"]))
    }

    private fun track(lag: Int, reverse: Boolean = false): FlybyTrack {
        val stamps = listOf(86390.0, 86400.0, 86410.0, 86420.0)
        val points = stamps.indices.map { i ->
            MapPoint(.5 + (if (reverse) -i else i) * .000001, .5, i)
        }
        val times = stamps.map { it + lag }
        return FlybyTrack(Route(listOf(points)), times, stamps.zip(times, ::FlybyMatch))
    }

    @Test fun reportsSameTimeAheadAcrossMidnightAndZeroForLeader() {
        val main = track(0)
        val clock = probeClock("00:00:05")
        val result = flybyReport(main, track(2), clock, ZoneOffset.UTC)
        assertEquals("ok", result["status"])
        assertEquals(-2, result["aheadSeconds"])
        assertEquals(-2, (result["nearbyAheadSeconds"] as Map<*, *>)[0])
        assertEquals(0, flybyReport(main, main, clock, ZoneOffset.UTC)["aheadSeconds"])
        assertThrows(BadProbe::class.java) { flybyReport(main, main, probeClock("01:00:00"), ZoneOffset.UTC) }
    }

    @Test fun missingComparisonDoesNotImplyARecordingPause() {
        val main = track(0)
        val peer = track(2)
        val stamps = listOf(0.0, 30.0, 60.0, 90.0)
        val reference = FlybyTrack(main.route, stamps)
        val participant = FlybyTrack(peer.route, stamps, listOf(FlybyMatch(0.0, 0.0), FlybyMatch(90.0, 90.0)))
        val data = flybyReport(reference, participant, probeClock("00:00:45"), ZoneOffset.UTC)
        val interval = (data["intervals"] as List<*>).single() as Map<*, *>
        assertEquals("missing_match", interval["rejected"])
    }

    @Test fun missingGapIncludesTheReasonForRejectingIntervals() {
        val result = flybyReport(track(0), track(0, true), probeClock("00:00:03"), ZoneOffset.UTC)
        assertEquals("no_confirmed_passage", result["status"])
        assertNull(result["aheadSeconds"])
        val rows = result["intervals"] as List<*>
        assertEquals("direction", (rows.first() as Map<*, *>)["rejected"])
    }
}
