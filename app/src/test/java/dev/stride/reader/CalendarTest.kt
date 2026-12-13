package dev.stride.reader

import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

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
}
