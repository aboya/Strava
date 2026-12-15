package dev.stride.reader

import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MapSegmentProbeTest {
    private val line = listOf(MapPoint(.432123, .5), MapPoint(.432124, .5))
    private val route = Route(listOf(line))
    private val item = ExploreLine("21", "private", "Run", 10.0, null, null, "", listOf(line), segment = true)

    @Test fun distinguishesMissingFeatureGeometryAndSportFilter() = runBlocking {
        val levels = segmentLevels("21", route, ExploreSport.RUN) { tile, observe ->
            if (tile.z == 7) throw HttpFailure(503)
            if (tile.z == 8) return@segmentLevels emptyList()
            observe("21")
            when (tile.z) {
                9 -> emptyList()
                10 -> listOf(item.copy(sport = "Ride"))
                else -> listOf(item)
            }
        }
        assertEquals(listOf("load_error", "not_in_tiles", "geometry_rejected", "sport_filter", "visible"),
            levels.take(5).map { it["status"] })
        assertEquals(listOf("http_503"), levels.first()["errors"])
        assertEquals(listOf(17, 18, 19), levels.last()["zoom"])
        val json = Gson().toJson(levels)
        assertFalse(json.contains("private"))
        assertFalse(json.contains("432123"))
    }

    @Test fun capsRequestsAndMarksIncompleteCoverage() = runBlocking {
        val long = Route(listOf((0..20).map { MapPoint(.5 + it / 65536.0, .5) }))
        val result = segmentLevels("21", long, ExploreSport.ALL) { _, _ -> emptyList() }.last()
        assertEquals(21, result["tiles"])
        assertEquals(10, result["checked"])
        assertEquals("not_in_sample", result["status"])
    }

    @Test fun rejectsUnknownFiltersBeforeLoading() {
        for (field in listOf("sports", "source")) {
            val args = mapOf("cmd" to "mapsegment", "id" to "21", field to "unknown")
            assertEquals(field, assertThrows(BadProbe::class.java) { runBlocking { probe(args::get) } }.field)
        }
    }
}
