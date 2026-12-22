package dev.stride.reader

import dev.stride.reader.segment.AnalysisState
import dev.stride.reader.segment.BoardSelection
import dev.stride.reader.segment.ComparisonUnavailable
import dev.stride.reader.segment.SegmentBoard
import dev.stride.reader.segment.againstLeader
import dev.stride.reader.segment.bestForViewer
import dev.stride.reader.segment.personalResult
import dev.stride.reader.segment.withPersonalResult
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SegmentComparisonTest {
    @Test fun exportFollowsTheFirstVisibleAttemptAfterReorderingOrReplacing() {
        val one = SegmentEffort("1", 5.0, "40", range = 0..2)
        val two = SegmentEffort("2", 7.0, "40", date = "Feb 1, 2026", range = 3..5)
        val three = SegmentEffort("3", 9.0, "41")
        val page = ActivityPage(Workout("40", "", "", "", "", emptyList(), 0, 0), false,
            segments = listOf(one, two).map { ResultRow("", "", segment = Segment("8", "", "", null, "", "", null, it)) })
        val stream = """{"latlng":[[0,0],[1,1],[2,2],[3,3],[4,4],[5,5]],"time":[100,104,105,250,250.5,257]}"""
        val state = AnalysisState()
        fun first() = state.attempts(one, two).first()
        fun export() = effortTrack(stream, requireNotNull(page.exportEffort("8", first())))
        assertEquals(one, state.attempts(one, null).single())
        assertEquals(listOf(0, 1, 2), export().lines.single().map { it.index })
        state.order = listOf(two.copy(range = null), one)
        val track = export()
        assertEquals(listOf(3, 4, 5), track.lines.single().map { it.index })
        assertEquals(listOf("1970-01-01T00:00:00Z", "1970-01-01T00:00:00.500Z", "1970-01-01T00:00:07Z"),
            track.times!!.values.toList())
        state.order = listOf(three, one, two)
        assertEquals(three, first())
        assertNull(page.exportEffort("8", first()))
        assertNull(page.exportEffort("9", one))
        assertNull(page.exportEffort("8", one.copy(activityId = "41")))
        assertNull(page.exportEffort("8", one.copy(seconds = 7.0)))
    }

    private val rows = (1..7).map {
        SegmentEffort("$it", 300.0 + it, "10$it", person = Person("$it", "Runner $it", null), rank = it)
    }

    @Test fun topTenComparesTheSelectedEffortWithTheOverallLeader() = runBlocking {
        val selected = rows[3].copy(activityId = null)
        val layer = Layer.ProfileSegment("99", "Бег", selected, mine = true, compare = true)
        val pair = layer.againstLeader(SegmentPage(rows, true), "4") { error("Already on the board") }
        assertEquals(listOf(rows[3], rows.first()), pair.attempts)
        assertEquals("4", pair.personalId)
        assertEquals("99", pair.segmentId)
        val outside = layer.againstLeader(SegmentPage(rows.take(2), true), "4") { error("Own profile") }
        assertEquals(listOf(selected, rows.first()), outside.attempts)
    }

    @Test fun topTenKeepsProfilePhotoWhenLeaderboardOnlySuppliesActivityAndTime() = runBlocking {
        val owner = Person("4", "Runner", "https://example.org/avatar.png")
        val selected = rows[3].copy(activityId = null, person = owner)
        val layer = Layer.ProfileSegment("99", "Бег", selected, mine = true, compare = true)
        for (ranked in listOf(rows[3], rows[3].copy(person = null))) {
            val board = SegmentPage(listOf(rows.first(), ranked), true)
            val pair = layer.againstLeader(board, owner.id) { error("Own profile") }
            assertEquals(owner.avatar, pair.effort.person?.avatar)
            assertEquals(ranked.activityId, pair.effort.activityId)
            assertEquals(rows.first(), pair.attempts.last())
        }
    }

    @Test fun anotherProfileNeverSubstitutesItsOwnerForTheViewer() = runBlocking {
        val other = rows[1].copy(person = Person("2", "Other", "https://example.org/other.png"))
        val layer = Layer.ProfileSegment("99", "Бег", other, mine = false, compare = true)
        val board = SegmentPage(rows.take(3), true)
        val pair = layer.againstLeader(board, "7") { rows.last() }
        assertEquals(listOf(rows.last(), rows.first()), pair.attempts)
        assertEquals("7", pair.personalId)
        assertTrue(runCatching { layer.againstLeader(board, "7") { null } }.exceptionOrNull() is ComparisonUnavailable)
        assertTrue(runCatching { layer.againstLeader(board, "1") { null } }.exceptionOrNull() is ComparisonUnavailable)
        assertTrue(runCatching { layer.againstLeader(board.copy(rows = rows.drop(1)), "7") { null } }
            .exceptionOrNull() is ComparisonUnavailable)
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
        board.load(false) { SegmentPage.parse(json, 1400.0, BoardFilter.MEN, it) }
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
        val page = ActivityPage(row.workout("101", "Бег", false), false, segments = listOf(lap("1000000000000000001", 1)))
        assertEquals(1..6, page.matchSegment("1", row)?.effort?.range)
        assertNull(page.matchSegment("2", row))
        assertNull(page.matchSegment("1", row.copy(activityId = "102")))
        assertNull(page.matchSegment("1", row.copy(seconds = 400.0)))
        val laps = page.copy(segments = page.segments + lap("1000000000000000002", 10))
        assertNull(laps.matchSegment("1", row))
        assertEquals(10..15, laps.matchSegment("1", row.copy(id = "1000000000000000002"))?.effort?.range)
    }
}
