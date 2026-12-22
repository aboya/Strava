package dev.stride.reader

import com.google.gson.JsonParser
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.library.SegmentCollection
import dev.stride.reader.map.MapBrowser
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LibraryTest {
    private val starred = """<table class="starred-segments striped"><tbody><tr>
        <td></td><td>Run</td><td><a href="/segments/7">A &amp; B</a></td><td></td>
        <td>1.23<abbr> km</abbr></td><td>55<abbr> m</abbr></td><td>4.5%</td>
        <td>3:00</td><td>3:20</td><td>3:50</td><td></td>
        </tr></tbody></table><div class="pagination"><a rel="next" href="?page=2">2</a></div>"""

    @Test fun starredColumnsAndPagination() {
        val page = parseSegmentList(starred, SegmentTab.STARRED)
        assertTrue(page.more)
        assertEquals(SavedSegment("7", "A & B", "Run", "1.23 км", "55 м", "4.5%", "3:50"), page.rows.single())
    }

    @Test fun createdAndHiddenHaveNoDistanceOrRecord() {
        for (tab in listOf(SegmentTab.CREATED, SegmentTab.HIDDEN)) {
            val page = parseSegmentList("""<table class="my-segments"><tr>
                <td>Ride</td><td><a href="/segments/8">Hill</a></td><td>3</td>
                <td>20<abbr> m</abbr></td><td>-5%</td><td><a href="/other">Other</a></td>
                </tr></table>""", tab)
            assertFalse(page.more)
            assertEquals(SavedSegment("8", "Hill", "Ride", "", "20 м", "-5%", ""), page.rows.single())
        }
        assertTrue(parseSegmentList("<table class='my-segments'></table>", SegmentTab.CREATED).rows.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { parseSegmentList("unavailable", SegmentTab.HIDDEN) }
    }

    @Test fun allPagesOfOneTabAreCombinedAndDeduplicated() = runBlocking {
        val first = parseSegmentList(starred, SegmentTab.STARRED)
        val rows = loadSegmentList(SegmentTab.STARRED) { tab, page ->
            assertEquals(SegmentTab.STARRED, tab)
            if (page == 1) first else SegmentListPage(first.rows + first.rows.single().copy(id = "9"), false)
        }
        assertEquals(listOf("7", "9"), rows.map { it.id })
        assertThrows(IllegalStateException::class.java) {
            runBlocking { loadSegmentList(SegmentTab.STARRED) { _, _ -> first } }
        }
        Unit
    }

    @Test fun mapShowsOnlyTheSelectedTabAndReusesSegmentDetails() = runBlocking {
        val row = parseSegmentList(starred, SegmentTab.STARRED).rows.single()
        val group = SegmentCollection(SegmentTab.STARRED)
        group.rows = listOf(row, row.copy(id = "8"))
        val course = Route(listOf(listOf(MapPoint(.5, .5), MapPoint(.51, .51))))
        val details = MapSegment(course, 3, 5, emptyList(), true, null, "", 1000.0, 3.0, 30.0, null, null, false)
        val errors = mutableListOf<String>()
        loadSegmentTracks(group.rows, { entry, data, error ->
            if (data != null) group.tracks[entry.id] = data
            if (error != null) errors += error
        }) { if (it == "8") throw HttpFailure(404) else details }
        assertEquals(listOf("HTTP 404"), errors)
        val map = Layer.SegmentMap(group)
        val browser = MapBrowser(FeedStore(this, null) { _, _ -> error("offline") })
        browser.library = map
        val lines = browser.savedLines.orEmpty()
        assertEquals("7", lines.single().id)
        assertTrue(lines.single().segment)
        assertEquals(course.segments, lines.single().lines)
        assertTrue(course.intersects(Camera(.5, .5, 12.0), .001))
        assertFalse(course.intersects(Camera(.3, .3, 12.0), .001))
        browser.select(lines)
        assertSame(details, browser.details)
        browser.position.value = course.fitSelection(380.0, 400.0)
        browser.select()
        assertNull(browser.position.value)
        browser.library = Layer.SegmentMap(SegmentCollection(SegmentTab.HIDDEN))
        assertTrue(browser.savedLines!!.isEmpty())
        assertEquals(listOf(row), Layer.SegmentMap(group, row).rows)
    }

    @Test fun queryAndSportUseTheSameRequestAndDoNotLeakAcrossFilters() {
        val request = JsonParser.parseString(routeProbeFilter("run", "d0b1").body("100")).asJsonObject
        assertEquals("100", request["after"].asString)
        val filters = request.getAsJsonObject("searchArgs")
        assertEquals("б", filters["query"].asString)
        assertEquals(listOf("Run"), filters.getAsJsonArray("routeTypes").map { it.asString })
        val all = JsonParser.parseString(RouteFilter().body("0")).asJsonObject.getAsJsonObject("searchArgs")
        assertEquals(31, all.getAsJsonArray("routeTypes").size())
        assertTrue(all["distanceMax"].isJsonNull)
        assertThrows(BadProbe::class.java) { routeProbeFilter("unknown", null) }
        assertThrows(BadProbe::class.java) { routeProbeFilter(null, "q") }
    }

    @Test fun routesKeepLargeIdsNullableMetricsAndOnlySupportedPreviews() {
        val page = parseSavedRoutes("""{"me":{"searchRoutes":{"nodes":[
            {"id":"9876543210987654321","title":"Test","routeType":"Run","length":3000.0,
             "elevationGain":50,"estimatedTime":{"expectedTime":800},"isStarred":true,
             "themedMapImages":[{"lightUrl":"https://d3o5xota0a1fcr.cloudfront.net/test"}]},
            {"id":"2","title":"Other","routeType":"Ride","estimatedTime":null,
             "themedMapImages":[{"lightUrl":"https://example.org/test"}]}],
            "pageInfo":{"hasNextPage":true,"endCursor":"345"}}}}""")
        assertEquals("345", page.next)
        assertEquals("9876543210987654321", page.rows.first().id)
        assertEquals(800.0, page.rows.first().seconds!!, 0.0)
        assertNotNull(page.rows.first().preview)
        assertNull(page.rows.last().seconds)
        assertNull(page.rows.last().preview)
        val end = parseSavedRoutes("""{"me":{"searchRoutes":{"nodes":[],"pageInfo":{"hasNextPage":false}}}}""")
        assertTrue(end.rows.isEmpty())
        assertNull(end.next)
    }
}
