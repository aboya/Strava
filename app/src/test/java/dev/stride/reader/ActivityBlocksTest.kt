package dev.stride.reader

import com.google.gson.JsonParser
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ActivityBlocksTest {
    private val feed = FeedParser.parse("""
        <html><head><meta name="csrf" content="synthetic"></head>
        <script id="__NEXT_DATA__">{"props":{"pageProps":{"dashboardData":{
          "feedType":"following","feed":{"entries":[{"entity":"Activity","activity":{
            "id":12,"type":"Run","athlete":{"avatarUrl":"https://example.org/a.png"},
            "maharajAchievement":{"type":"challenge_completion","subtitle":"10 km","text":"Done"},
            "kudosAndComments":{"canKudo":true,"hasKudoed":false,"kudosCount":5,
              "commentsEnabled":true,"comments":[{"comment_id":55,"athlete":{"name":"A","avatar_url":"a"},
                "comment":"Bravo","reactions_summary":{"reaction_count":7,"has_reacted":false}}]}
          }}]}}}}}</script></html>
        """)!!
    private val item = feed.workouts.single()

    @Test fun socialMetadataAndConfirmedReactions() {
        assertEquals("https://example.org/a.png", item.avatar)
        assertEquals("10 km", item.challenge?.subtitle)
        assertEquals("a", item.thread.single().avatar)
        assertEquals("/feed/activity/12/kudo", SocialAction.Kudos.path(item))
        val kudos = SocialAction.Kudos.confirmed(item, """{"success":"true"}""")
        assertTrue(kudos.liked)
        assertEquals(6, kudos.kudos)
        assertThrows(IllegalArgumentException::class.java) { SocialAction.Kudos.path(kudos) }
        assertThrows(IllegalArgumentException::class.java) { SocialAction.Kudos.path(item.copy(mine = true)) }
        val react = SocialAction.React("55")
        assertEquals("/comments/55/reactions", react.path(item))
        val changed = react.confirmed(item, """{"success":"true"}""")
        assertEquals(8, changed.thread.single().likes)
        assertTrue(changed.thread.single().liked)
        assertThrows(IllegalArgumentException::class.java) { react.path(changed) }
        assertThrows(IllegalArgumentException::class.java) { SocialAction.React("18").path(item) }
        assertThrows(IllegalStateException::class.java) { react.confirmed(item, """{"success":false}""") }
    }

    @Test fun commentsUseJsonAndReadRichResponses() {
        val action = SocialAction.Write("Бег \"&\"\n🏃")
        assertEquals("/feed/activity/12/comment", action.path(item))
        val builder = Request.Builder().url(ORIGIN + action.path(item))
        feed.actions!!.prepare(builder, action)
        val post = builder.build()
        val out = Buffer()
        post.body!!.writeTo(out)
        assertEquals("POST", post.method)
        assertEquals(action.text, JsonParser.parseString(out.readUtf8()).asJsonObject["comment"].asString)
        val created = action.confirmed(item, """{"comment_id":99,"comment":[{"type":"text","text":"Хорошо"},
            {"type":"text","text":"!"}],"athlete":{"name":"Б"}}""")
        assertEquals(2, created.comments)
        assertEquals("Хорошо!", created.thread.last().text)
        assertEquals(created, created.withComment(created.thread.last()))
        assertThrows(IllegalArgumentException::class.java) { SocialAction.Write(" ").path(item) }
        assertThrows(IllegalArgumentException::class.java) { action.path(item.copy(commentsEnabled = false)) }
        assertThrows(IllegalArgumentException::class.java) { action.confirmed(item, "{}") }
    }

    @Test fun interpolatedBoundariesPausesAndPartialKilometers() {
        val result = parseProfile("""{
            "distance":[0,800,800,1200,1550],"time":[0,240,300,400,470],
            "resting":[false,false,true,false,false],"altitude":[10,50,50,30,20],
            "heartrate":[100,140,110,160,130],"grade_adjusted_distance":[0,900,900,1300,1640]
        }""")!!
        assertEquals(410.0, result.moving, .001)
        assertEquals(470.0, result.elapsed, .001)
        assertEquals(39, result.gain)
        assertEquals(2, result.splits.size)
        assertEquals(Split(1000.0, 290.0, 30, 143, climb = 39, descent = 9), result.splits.first())
        assertEquals(550.0, result.splits.last().meters, .001)
        assertEquals(-20, result.splits.last().elevation)
        assertEquals(0, result.splits.last().climb)
        assertEquals(19, result.splits.last().descent)
        assertEquals(120 / .55, result.splits.last().pace, .001)
        assertEquals(290.0, result.fastest!!, .001)
        assertEquals(143, result.pulse)
        assertEquals(160, result.maxPulse)
        val stats = summaryMetrics(item.copy(metrics = listOf(Metric("Калории", "80"))), result)
        assertEquals(listOf("1.55 км", "39 м", "6:50", "4:25 /км", "4:10 /км", "80 ккал"), stats.map { it.value })
    }

    @Test fun lapReportKeepsRecordedDistancesAndTimeWeightedPulse() {
        val data = parseLaps("""[
            {"distance":500,"moving_time":150,"elapsed_time":155,"avg_hr":120,"max_hr":130,"avg_grade":2},
            {"distance":1250,"moving_time":450,"elapsed_time":465,"avg_hr":160,"max_hr":175,"avg_grade":-2}
        ]""")!!
        assertTrue(data.byLap)
        assertEquals(1750.0, data.distance, .01)
        assertEquals(150, data.pulse)
        assertEquals(175, data.maxPulse)
        assertEquals(10, data.splits.first().elevation)
        assertEquals(-25, data.splits.last().elevation)
        assertEquals(620.0, data.elapsed, .01)
        assertEquals(300.0, data.fastest!!, .01)
        assertNull(parseLaps("[]"))
        assertTrue(WorkoutHtml.details("""<div class="activity-summary"><h1 class="activity-name">Test</h1></div>
            <script>{"showLaps":true}</script>""", item).showLaps)
    }

    @Test fun demoShowsBothChartsAndPartialSplit() {
        val demo = sampleProfile()!!
        assertFalse(demo.byLap)
        assertEquals(10, demo.splits.size)
        assertEquals(930.0, demo.splits.last().meters, .01)
        assertEquals("34:56", duration(demo.moving))
        assertEquals("3:31", duration(demo.averagePace))
        assertEquals(100, demo.heart.size)
        assertEquals(100, demo.pace.size)
    }

    @Test fun noHeartOrElevationAndClockFormatting() {
        val result = parseProfile("""{"distance":[0,1000,2000],"time":[0,400,720]}""")!!
        assertNull(result.pulse)
        assertNull(result.gain)
        assertNull(result.adjusted)
        assertEquals(2, result.splits.size)
        assertEquals(320.0, result.fastest!!, .001)
        assertEquals(100, result.pace.size)
        assertEquals("1:01:02", duration(3662.0))
        assertEquals(3662, clockSeconds("1:01:02"))
        assertEquals(299, clockSeconds("4:59"))
    }
}
