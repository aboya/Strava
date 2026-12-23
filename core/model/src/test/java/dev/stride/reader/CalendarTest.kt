package dev.stride.reader

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.YearMonth

class CalendarTest {
    // Shape of flows_navigation record 546, names and ids changed, most days left out.
    private fun page(months: String) = """
        <script>
          var trainingCalendar = {"months":{$months},"weeks":{"percentage_by_week":{}}};
          var calendarSummaryStats = 1;
        </script>"""

    private fun month(key: String, year: Int, days: String) =
        """"$key":{"year":$year,"month":"$key","totals":{"activity_count":1},"days":{"values_by_day":{$days}}}"""

    @Test fun daysListTheirActivities() {
        val html = page(month("Jan", 2025, """"1":{"hours":0,"distance":"0 km","activities":0},
            "10":{"hours":1,"distance":"8.8 km","activities":[{"id":101,"name":"Вечер","type":"Ride"},
              {"id":"102","name":"","type":"Yoga"}]}""") + "," +
            month("Feb", 2025, """"28":{"activities":[{"id":"../login","name":"x","type":"Run"},{"id":103,"name":"Утро","type":"Run"}]}"""))
        val year = requireNotNull(CalendarParser.parse(html, 2025))
        assertEquals(listOf(LocalDate.of(2025, 1, 10), LocalDate.of(2025, 2, 28)), year.days.keys.toList())
        assertEquals(listOf(CalendarEntry("101", "Вечер", "Велосипед"), CalendarEntry("102", "Yoga", "Yoga")),
            year.days[LocalDate.of(2025, 1, 10)])
        assertEquals(listOf(CalendarEntry("103", "Утро", "Бег")), year.days[LocalDate.of(2025, 2, 28)])
    }

    @Test fun unknownMonthKeysFollowTheirOrder() {
        val html = page(month("янв", 2026, "") + "," + month("фев", 2026, """"29":{"activities":[{"id":1,"name":"a","type":"Run"}]}""") +
            "," + month("мар", 2026, """"3":{"activities":[{"id":2,"name":"b","type":"Run"}]}"""))
        // 2026 has no 29 February: that day is dropped, the rest stays.
        assertEquals(listOf(LocalDate.of(2026, 3, 3)), CalendarParser.parse(html, 2026)!!.days.keys.toList())
    }

    @Test fun yearTotalsCountDaysStreaksAndRaces() {
        fun entry(id: Int) = CalendarEntry("$id", "x", "Бег")
        val year = CalendarYear(2026, mapOf(
            LocalDate.of(2026, 3, 2) to listOf(entry(5)),
            LocalDate.of(2026, 1, 31) to listOf(entry(1), entry(2)),
            LocalDate.of(2026, 2, 1) to listOf(entry(3)),
            LocalDate.of(2026, 2, 2) to listOf(entry(4)),
            LocalDate.of(2026, 2, 3) to emptyList(),
            LocalDate.of(2026, 2, 4) to listOf(entry(6)))).marked(setOf("2", "4"))
        assertEquals(5, year.activeDays)
        // The streak crosses the end of January and stops at the empty day.
        assertEquals(3, year.longestStreak)
        assertEquals(2, year.races)
        assertEquals(3, year.month(YearMonth.of(2026, 2)).values.sumOf { it.size })
        assertEquals(0, CalendarYear(2026, emptyMap()).longestStreak)
    }

    @Test fun otherPagesAreRejected() {
        assertNull(CalendarParser.parse("<html>login</html>", 2025))
        assertNull(CalendarParser.parse("<script>var trainingCalendar = null;</script>", 2025))
        assertTrue(CalendarParser.parse(page(""), 2025)!!.days.isEmpty())
    }

    // Shape of the kudos block on the activity pages in flows_navigation, values changed.
    @Test fun activityPageGivesCountersAndOwner() {
        val props = """{&quot;kudosCount&quot;:4,&quot;canKudo&quot;:false,&quot;commentsCount&quot;:2,
            &quot;ownedByCurrentAthlete&quot;:true,&quot;commentsEnabled&quot;:true,&quot;ownerName&quot;:&quot;Ада&quot;,
            &quot;ownerAvatarUrl&quot;:&quot;https://dgalywyr863hv.cloudfront.net/a.jpg&quot;,&quot;comments&quot;:[]}"""
        val html = """<div class="activity-summary"><h1 class="activity-name">Утро</h1></div>
            <div data-react-class='ADPKudosAndComments' data-react-props='$props'></div>"""
        val stub = Workout("7", "Вы", "?", "Бег", "", emptyList(), 0, 0, mine = true)
        val page = WorkoutHtml.details(html, stub).workout
        assertEquals(4, page.kudos)
        assertEquals(2, page.comments)
        assertTrue(page.commentsEnabled)
        assertEquals("Ада", page.author)
        assertEquals("https://dgalywyr863hv.cloudfront.net/a.jpg", page.avatar)
        // Without the block the entry keeps what it had.
        assertEquals(stub.copy(title = "Утро"), WorkoutHtml.details(html.substringBefore("<div data"), stub).workout)
    }

    @Test fun activityPageParsesCommentsAndCanKudoFromSocialProps() {
        val props = """{&quot;kudosCount&quot;:5,&quot;canKudo&quot;:true,&quot;commentsCount&quot;:2,
            &quot;ownedByCurrentAthlete&quot;:false,&quot;commentsEnabled&quot;:true,
            &quot;comments&quot;:[
              {&quot;comment_id&quot;:101,&quot;comment&quot;:&quot;Первый&quot;,&quot;deletable&quot;:true,
               &quot;timestamp&quot;:&quot;2026-12-20T10:00:00Z&quot;,
               &quot;athlete&quot;:{&quot;id&quot;:11,&quot;name&quot;:&quot;Аня&quot;},
               &quot;reactions_summary&quot;:{&quot;reaction_count&quot;:1,&quot;has_reacted&quot;:true}},
              {&quot;comment_id&quot;:102,&quot;comment&quot;:&quot;&lt;a class=\&quot;mention\&quot;&gt;@Аня&lt;/a&gt; привет&quot;,
               &quot;deletable&quot;:false,&quot;athlete&quot;:{&quot;id&quot;:12,&quot;name&quot;:&quot;Боря&quot;}}
            ]}"""
        val html = """<div class="activity-summary"><h1 class="activity-name">Вечер</h1></div>
            <div data-react-class='ADPKudosAndComments' data-react-props='$props'></div>"""
        val stub = Workout("77", "", "Тренировка", "", "", emptyList(), 0, 0)
        val parsed = WorkoutHtml.details(html, stub).workout
        assertEquals(5, parsed.kudos)
        assertTrue(parsed.canLike)
        assertEquals(2, parsed.comments)
        assertTrue(parsed.commentsEnabled)
        assertEquals(2, parsed.thread.size)
        assertEquals("Первый", parsed.thread[0].text)
        assertTrue(parsed.thread[0].liked)
        assertEquals(1, parsed.thread[0].likes)
        assertEquals("@Аня привет", parsed.thread[1].text)
        assertEquals(listOf(0..3), parsed.thread[1].mentions)

        // When commentsCount drops to 0 and comments array is empty, stale thread entries are cleared.
        val clearedProps = """{&quot;kudosCount&quot;:5,&quot;canKudo&quot;:false,&quot;commentsCount&quot;:0,
            &quot;ownedByCurrentAthlete&quot;:false,&quot;commentsEnabled&quot;:true,&quot;comments&quot;:[]}"""
        val clearedHtml = """<div class="activity-summary"><h1 class="activity-name">Вечер</h1></div>
            <div data-react-class='ADPKudosAndComments' data-react-props='$clearedProps'></div>"""
        val cleared = WorkoutHtml.details(clearedHtml, parsed).workout
        assertEquals(0, cleared.comments)
        assertTrue(cleared.thread.isEmpty())
    }
}
