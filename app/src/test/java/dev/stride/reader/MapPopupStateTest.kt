package dev.stride.reader

import dev.stride.reader.feed.FeedStore
import dev.stride.reader.map.MapBrowser
import dev.stride.reader.map.MapPopupRequests
import dev.stride.reader.map.MapPopupState
import dev.stride.reader.map.MapViewState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class MapPopupStateTest {
    private val leader = SegmentEffort("11", 60.0, activityId = "21", person = Person("31", "L", null), rank = 1)
    private val mine = SegmentEffort("12", 70.0, activityId = "22", person = Person("32", "M", null))
    private fun segment(record: SegmentEffort? = null) = MapSegment(null, 5, 9, emptyList(), false, leader, "КОМ",
        400.0, 2.0, 8.0, record, "32", hasPersonalResult = true, sport = "Run")
    private val item = ExploreLine("7", "S", "Run", 400.0, 8.0, 2.0, "", emptyList(), segment = true)

    private class FakeMap(val segment: () -> MapSegment, val board: SegmentPage) : MapPopupRequests {
        var boards = 0
        override suspend fun mapSegment(id: String) = segment()
        override suspend fun mapBoard(item: ExploreLine, filter: BoardFilter, index: Int): SegmentPage {
            boards++
            assertEquals(BoardFilter.MINE, filter)
            return board
        }
        override suspend fun effortActivity(row: SegmentEffort) = row.activityId ?: throw IOException("no activity")
        override suspend fun effortGpx(segmentId: String, leader: SegmentEffort) = throw IOException("no streams")
    }

    private fun CoroutineScope.browser() =
        MapBrowser(FeedStore(this, null) { _, _ -> error("offline") }, MapViewState(mode = ExploreMode.SEGMENTS))
            .apply { select(listOf(item)) }

    @Test fun personalRecordComesFromThePersonalBoard() = runBlocking {
        val api = FakeMap({ segment() }, SegmentPage(listOf(mine), more = false))
        val browser = browser()
        val popup = MapPopupState(this, browser, item, null, api)
        assertTrue(popup.loadingSegment)
        popup.loadSegment()
        assertFalse(popup.loadingSegment)
        popup.loadRecord()
        assertEquals(mine, browser.details!!.record)
        // Known record: no second request.
        popup.loadRecord()
        assertEquals(1, api.boards)
    }

    @Test fun lateDetailsOfAnotherSelectionAreDropped() = runBlocking {
        lateinit var browser: MapBrowser
        val other = item.copy(id = "8")
        val api = FakeMap({ browser.select(listOf(other)); segment() }, SegmentPage(emptyList(), more = false))
        browser = browser()
        MapPopupState(this, browser, item, null, api).loadSegment()
        assertNull(browser.details)
    }

    @Test fun failedSegmentWaitsForRetry() = runBlocking {
        val api = FakeMap({ throw IOException("offline") }, SegmentPage(emptyList(), more = false))
        val popup = MapPopupState(this, browser(), item, null, api)
        popup.loadSegment()
        assertEquals(FailureKind.NETWORK, popup.segmentFailure!!.kind)
        assertFalse(popup.loadingSegment)
        val attempt = popup.attempt
        popup.retrySegment()
        assertEquals(attempt + 1, popup.attempt)
        assertNull(popup.segmentFailure)
    }

    @Test fun openingAndExportReportTheirReason() = runBlocking {
        val api = FakeMap({ segment(record = mine) }, SegmentPage(emptyList(), more = false))
        val browser = browser()
        var opened: Workout? = null
        val popup = coroutineScope {
            MapPopupState(this, browser, item, "32", api).also {
                it.loadSegment()
                it.open(mine) { workout -> opened = workout }
                assertTrue(it.busy)
                // A second tap while one runs does nothing.
                it.open(leader) { error("second open") }
            }
        }
        assertEquals("22", opened!!.id)
        assertTrue(opened!!.mine)
        assertFalse(popup.busy)
        // The card launches on its own scope, so each step gets a scope that waits for it.
        val exporter = coroutineScope { MapPopupState(this, browser, item, "32", api).also { it.export { _, _ -> "saved" } } }
        assertTrue(exporter.message.startsWith("Не удалось получить полный трек лидера с отметками времени ("))
        assertFalse(browser.exporting)
        assertSame(browser.details, exporter.details)
    }
}
