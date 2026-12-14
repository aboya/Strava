package dev.stride.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SegmentComparisonTest {
    private val rows = (1..7).map {
        SegmentEffort("$it", 300.0 + it, "10$it", person = Person("$it", "Runner $it", null), rank = it)
    }

    @Test fun popupAndFilteredBoardUsePersonalBestOutsideTheFirstTen() = runBlocking {
        val html = """<script id="__NEXT_DATA__">{"props":{"pageProps":{
          "segmentId":"1","viewingAthlete":{"id":"55"},"athleteEffortCount":4,
          "athletePrEffort":{"id":"88","activity":{"id":"89"},"timing":{"elapsedTime":417}},
          "topSegmentEfforts":[{"leaderboardType":"Kom","leaderboardEffort":{
            "segmentEffortId":"1","activity":{"id":"101"},"timing":{"elapsedTime":336}}}]
        }}}</script>"""
        val details = MapSegment.parse(html, "1")
        val mine = requireNotNull(details.record)
        assertEquals("6:57", mine.time)
        assertEquals("89", mine.activityId)
        assertEquals("55", details.viewer)
        val pair = withPersonalResult(mine, listOfNotNull(details.leader))
        assertEquals(listOf("89", "101"), pair.map { it.activityId })
        val board = SegmentBoard()
        val json = """{"filter":{"filterType":"all"},"athletePrRank":73,"genderFilter":"male",
          "totalCount":100,"leaderboard":[{"effortId":1,"athleteId":1,"activityId":101,"rank":1,"elapsedTime":336}]}"""
        board.load(false, { fail() }) { SegmentPage.parse(json, 1400.0, BoardFilter.MEN, it) }
        assertEquals(1, board.rows.size)
        val result = board.personalResult(BoardFilter.MEN, details.viewer, mine)
        assertEquals(73, result?.rank)
        assertEquals("89", result?.activityId)
        assertEquals("89", withPersonalResult(result, board.rows).first().activityId)
    }

    @Test fun otherGenderDoesNotInheritOverallPersonalRecord() {
        val board = SegmentBoard()
        board.rows = rows.take(2)
        assertNull(board.personalResult(BoardFilter.WOMEN, "7", rows.last()))
        assertNull(board.personalResult(BoardFilter.ALL, "7", null))
        assertEquals(rows.last(), board.personalResult(BoardFilter.ALL, "7", rows.last()))
        assertEquals(rows.first(), board.personalResult(BoardFilter.WOMEN, "1", null))
    }

    @Test fun selectionUsesBoardOrderAndAllowsFiveOpponentsPlusSelf() {
        val selection = BoardSelection()
        rows.take(6).reversed().forEach(selection::toggle)
        val selected = selection.ordered(rows)
        assertEquals(listOf(2, 3, 4, 5, 6), selected.map { it.rank })
        assertEquals("102", selected.first().activityId)
        assertEquals(listOf(7, 2, 3, 4, 5, 6), withPersonalResult(rows.last(), selected).map { it.rank })
        selection.toggle(rows[2])
        selection.toggle(rows.first())
        assertEquals(listOf(1, 2, 4, 5, 6), selection.ordered(rows).map { it.rank })
        selection.clear()
        assertTrue(selection.ordered(rows).isEmpty())
    }

    @Test fun selectingYourOwnRowDoesNotDuplicateTheSameAttempt() {
        val mine = rows[1]
        assertTrue(withPersonalResult(mine, listOf(mine)).isEmpty())
        assertTrue(withPersonalResult(null, rows).isEmpty())
        assertEquals(listOf(mine, rows.first()), withPersonalResult(mine, rows.take(2)))
    }

    @Test fun rankWithoutTimeUsesOnlyConfirmedPersonalResults() {
        val html = """<script id="__NEXT_DATA__">{"props":{"pageProps":{
          "segmentId":"1","viewingAthlete":{"id":"55"},"initialLeaderboard":{
            "leaderboard":[],"genderFilter":"overall","athletePrRank":73}
        }}}</script>"""
        val details = MapSegment.parse(html, "1")
        assertTrue(details.hasPersonalResult)
        assertNull(details.record)
        val mine = rows.take(2).map { it.copy(person = Person("55", "Test", null), rank = null) }.reversed()
        val result = SegmentPage(mine, false)
        assertEquals(mine.last(), result.bestForViewer(details.viewer))
        assertNull(result.bestForViewer("66"))
        assertNull(result.copy(more = true).bestForViewer(details.viewer))
    }

    @Test fun matchesRoundedEffortOnlyWithinSameWorkoutAndSegmentWithoutAmbiguousLaps() {
        val row = rows.first().copy(id = "1000000000000000000")
        fun lap(id: String, start: Int): ResultRow {
            val effort = row.copy(id = id, range = start..start + 5)
            return ResultRow("Test", "", segment = sampleSegments().first().segment!!.copy(effort = effort))
        }
        val page = Details(row.workout("101", "Бег", false), false, segments = listOf(lap("1000000000000000001", 1)))
        assertEquals(1..6, page.matchSegment("1", row)?.effort?.range)
        assertNull(page.matchSegment("2", row))
        assertNull(page.matchSegment("1", row.copy(activityId = "102")))
        assertNull(page.matchSegment("1", row.copy(seconds = 400.0)))
        val laps = page.copy(segments = page.segments + lap("1000000000000000002", 10))
        assertNull(laps.matchSegment("1", row))
        assertEquals(10..15, laps.matchSegment("1", row.copy(id = "1000000000000000002"))?.effort?.range)
    }
}
