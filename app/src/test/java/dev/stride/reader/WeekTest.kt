package dev.stride.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.ZonedDateTime
import java.nio.file.Files

class WeekTest {
    @Test fun distanceShowsCompleteHundredths() {
        assertEquals("12.34 км", weekDistance(12349.9))
        assertEquals("0.04 км", weekDistance(40.0))
    }

    private val week = WeekWindow(ZonedDateTime.parse("2026-03-30T10:00:00+03:00[Europe/Kyiv]"))
    private fun row(id: Int, sport: String = "Run", start: Long = week.start.epochSecond) =
        TrainingStat(id.toString(), sport, start, start, 70L, 123.456, false)

    @Test fun mondayAndComparisonUseLocalTimeAcrossDst() {
        assertEquals("2026-03-29T21:00:00Z", week.start.toString())
        assertEquals("2026-03-22T22:00:00Z", week.previous.toString())
        assertEquals("2026-03-23T08:00:00Z", week.previousEnd.toString())
        val rows = listOf(row(1), row(1), row(2, start = week.start.epochSecond - 1),
            row(3, start = week.previous.epochSecond), row(4, start = week.previousEnd.epochSecond),
            row(5, start = week.previousEnd.epochSecond + 1), row(6, start = week.now.toEpochSecond() + 1))
        assertEquals(WeekTotals(1, 70, 123.456), week.totals(rows, emptySet()))
        assertEquals(WeekTotals(2, 140, 246.912), week.totals(rows, emptySet(), last = true))
    }

    @Test fun filtersAreAUnionAndEmptyIncludesOtherSports() {
        val sports = listOf("Run", "TrackRun", "TrailRun", "VirtualRun", "Ride", "MountainBikeRide",
            "GravelRide", "VirtualRide", "EBikeRide", "Walk", "Hike", "Stroll", "Swim", "Yoga")
        val rows = sports.mapIndexed { i, sport -> row(i, sport) }
        fun count(vararg types: WeekSport) = week.totals(rows, types.toSet()).count
        assertEquals(14, count())
        assertEquals(4, count(WeekSport.RUN))
        assertEquals(5, count(WeekSport.RIDE))
        assertEquals(3, count(WeekSport.WALK))
        assertEquals(7, count(WeekSport.RUN, WeekSport.WALK))
        assertEquals(12, count(*WeekSport.entries.toTypedArray()))
    }

    @Test fun useAbsoluteStartAndRawValuesAcrossYearBoundary() {
        val stats = TrainingPage.parse("""{"page":1,"perPage":20,"total":2,"models":[
            {"id":1,"sport_type":"TrackRun","start_time":"2024-12-29T22:00:00+0000",
             "start_date_local_raw":123,"distance_raw":1555.55,"moving_time_raw":601,"elapsed_time_raw":638},
            {"id":2,"sport_type":"Ride","start_time":"2024-12-29T23:59:59+02:00"}
        ]}""", 1).stats
        val window = WeekWindow(ZonedDateTime.parse("2025-01-01T10:00:00+02:00"))
        assertEquals(WeekTotals(1, 601, 1555.55), window.totals(stats, emptySet()))
        assertEquals(window.start, stats.first().instant(window.now.zone))
    }

    @Test fun historyStopsAtBoundaryDeduplicatesAndSurvivesCache() = runBlocking {
        val calls = mutableListOf<Int>()
        val history = weekHistory(week) { _, _, page ->
            calls += page
            val stats = if (page == 1) listOf(row(1), row(2)) else listOf(row(2), row(3, start = 1))
            TrainingPage(emptyList(), 50, page + 1, stats = stats)
        }
        assertEquals(listOf(1, 2), calls)
        assertEquals(listOf("1", "2"), history.rows.map { it.id })
        assertTrue(history.covers(week))
        assertFalse(history.covers(WeekWindow(week.now.plusWeeks(1))))
        val dir = Files.createTempDirectory("weekly").toFile()
        try {
            val cache = FeedCache(dir)
            cache.write(FeedType.MINE, Feed(emptyList(), athlete = "7"), System.currentTimeMillis(), history)
            assertEquals(history, cache.read(FeedType.MINE)?.week)
            cache.clear()
            assertNull(cache.read(FeedType.MINE))
        } finally {
            dir.deleteRecursively()
        }
    }
}
