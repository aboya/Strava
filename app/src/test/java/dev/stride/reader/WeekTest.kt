package dev.stride.reader

import dev.stride.reader.feed.FeedCache
import dev.stride.reader.feed.loadFeedSince
import dev.stride.reader.feed.smoothScrollStep
import dev.stride.reader.feed.weekDistance
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.ZonedDateTime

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

    @Test fun streakDaysAssignPrimarySportAndFlagsAcrossCurrentWeek() {
        val friday = WeekWindow(ZonedDateTime.parse("2026-12-18T14:55:00+02:00"))
        val mon = friday.start.epochSecond + 3600
        val tueShort = mon + 86400
        val tueLong = tueShort + 7200
        val thu = mon + 3 * 86400
        val fri = mon + 4 * 86400
        val prevSun = friday.start.epochSecond - 60
        val rows = listOf(
            TrainingStat("0", "Run", prevSun, prevSun, 3000L, 10000.0, false),
            TrainingStat("1", "TrailRun", mon, mon, 3600L, 10000.0, false),
            TrainingStat("1", "TrailRun", mon, mon, 3600L, 10000.0, false),
            TrainingStat("2", "Ride", tueShort, tueShort, 600L, 3000.0, false),
            TrainingStat("3", "Run", tueLong, tueLong, 3200L, 10000.0, false),
            TrainingStat("4", "Swim", thu, thu, 1800L, 1500.0, false),
            TrainingStat("5", "Yoga", fri, fri, 1200L, 0.0, false)
        )
        val days = friday.streakDays(rows)
        assertEquals(7, days.size)
        assertEquals(listOf(14, 15, 16, 17, 18, 19, 20), days.map { it.date.dayOfMonth })
        assertEquals(
            listOf(StreakIcon.RUN, StreakIcon.RUN, null, StreakIcon.SWIM, StreakIcon.OTHER, null, null),
            days.map { it.icon }
        )
        assertEquals(listOf(1, 2, 0, 1, 1, 0, 0), days.map { it.count })
        assertEquals(listOf(listOf("1"), listOf("3", "2"), emptyList(), listOf("4"), listOf("5"), emptyList(), emptyList()),
            days.map { it.ids })
        assertEquals(listOf(false, false, false, false, true, false, false), days.map { it.isToday })
        assertEquals(listOf(false, false, false, false, false, true, true), days.map { it.isFuture })
    }

    @Test fun mineFeedPrefetchesPagesUntilSevenDaysAreCovered() = runBlocking {
        val now = ZonedDateTime.parse("2026-12-18T15:00:00+02:00")
        val cutoff = mineCutoffSeconds(now)
        assertEquals(ZonedDateTime.parse("2026-12-11T00:00:00+02:00").toEpochSecond(), cutoff)
        fun item(id: String, updated: Long) = Workout(id, "Вы", "Пробежка", "Бег", "", emptyList(), 0, 0,
            mine = true, position = Position(updated, null))
        val page1 = Feed(listOf(item("5", cutoff + 5 * 86400), item("4", cutoff + 3 * 86400)),
            Cursor("17", cutoff + 3 * 86400, null), athlete = "17")
        val page2 = Feed(listOf(item("3", cutoff + 86400), item("2", cutoff - 100)),
            Cursor("17", cutoff - 100, null), athlete = "17")
        assertFalse(page1.coversSince(cutoff))
        var calls = 0
        val (full, extra) = loadFeedSince(FeedType.MINE, page1, cutoff) { _, cursor ->
            calls++
            assertEquals(page1.next, cursor)
            page2
        }
        assertEquals(1, calls)
        assertEquals(1, extra)
        assertTrue(full.coversSince(cutoff))
        assertEquals(listOf("5", "4", "3", "2"), full.workouts.map { it.id })
        // A club entry with an old cursor does not hide newer workouts on the page.
        val withOldClub = Feed(listOf(item("9", cutoff + 3600)), Cursor("17", cutoff - 5000, null), athlete = "17")
        assertFalse(withOldClub.coversSince(cutoff))
    }

    @Test fun smoothScrollStepFollowsSingleCurveAndLandsExactly() {
        val total = 5000f
        var remaining = total
        var prev = 0f
        val steps = 30
        for (i in 1..steps) {
            val u = i.toFloat() / steps
            val progress = u * u * (3f - 2f * u)
            val delta = smoothScrollStep(remaining, prev, progress)
            remaining -= delta
            prev = progress
            assertEquals(total * (1f - progress), remaining, 0.05f)
        }
        assertEquals(0f, remaining, 0.001f)
    }

    @Test fun streakSummaryFormatsRussianPluralAndExpiredState() {
        assertEquals(StreakSummary(726, true, "Недель"), streakSummary(AthleteStats(726, false, 1000)))
        assertEquals(StreakSummary(1, true, "Неделя"), streakSummary(AthleteStats(1, false, 1)))
        assertEquals(StreakSummary(2, true, "Недели"), streakSummary(AthleteStats(2, false, 2)))
        assertEquals(StreakSummary(11, true, "Недель"), streakSummary(AthleteStats(11, false, 11)))
        assertEquals(StreakSummary(21, true, "Неделя"), streakSummary(AthleteStats(21, false, 21)))
        assertEquals(StreakSummary(0, false, "Недель"), streakSummary(AthleteStats(5, true, 10)))
        assertEquals(StreakSummary(0, false, "Недель"), streakSummary(AthleteStats(0, false, 0)))
        assertEquals(StreakSummary(null, false, "Недель"), streakSummary(null))
    }
}
