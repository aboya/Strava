package dev.stride.reader

import com.google.gson.JsonParser
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ActivityBlocksTest {
    private val page = """
        <html><head><meta name="csrf" content="synthetic"></head>
        <script id="__NEXT_DATA__">{"props":{"pageProps":{"dashboardData":{
          "feedType":"following","feed":{"entries":[{"entity":"Activity","activity":{
            "id":12,"type":"Run","athlete":{"avatarUrl":"https://example.org/a.png"},
            "maharajAchievement":{"type":"challenge_completion","subtitle":"10 km","text":"Done"},
            "kudosAndComments":{"canKudo":true,"hasKudoed":false,"kudosCount":5,
              "commentsEnabled":true,"comments":[{"comment_id":55,"athlete":{"name":"A","avatar_url":"a"},
                "comment":"Bravo","reactions_summary":{"reaction_count":7,"has_reacted":false}}]}
          }}]}}}}}</script></html>
        """
    private val feed = FeedParser.parse(page)!!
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
        FeedActions.fromPage(page)!!.prepare(builder, action)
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

    @Test fun feedAchievementsAndHighlights() {
        fun entry(id: Int, awards: String, highlight: String) = """{"entity":"Activity","cursorData":{"updated_at":$id},
            "activity":{"id":$id,"type":"Run","segAndBestEffortAchievements":$awards,"maharajAchievement":$highlight}}"""
        val shown = listOf("icon-at-pr-3", "icon-at-kom-5", "icon-at-pr-1", "icon-at-kom-1", "icon-at-pr-2", "icon-other")
        val sprites = (shown.map { it to "null" } + ("icon-at-pr-1" to "true"))
            .joinToString(",") { (sprite, hidden) -> """{"sprite":"$sprite","hidden":$hidden}""" }
        val page = FeedParser.parse("""{"athleteId":"7","entries":[
            ${entry(3, "[$sprites]", """{"type":"segment_effort_top_ten","text":"A became <b>5th</b> &amp; more",
                "image":"//example.org/assets/svg/icon-segment-effort-05-abc.svg"}""")},
            ${entry(2, "[]", """{"type":"local_legend","text":"Legend","subtitle":"90 days","image":"//example.org/icon-local-legends-x.svg"}""")},
            ${entry(1, "[]", """{"type":"challenge_completion","text":"Done","image":"https://example.org/c.png"}""")}]}""")!!
        val (ranked, legend, challenge) = page.workouts
        assertEquals(listOf(Award(AwardKind.MEDAL, 3), Award(AwardKind.TROPHY, 5), Award(AwardKind.MEDAL, 1),
            Award(AwardKind.CROWN), Award(AwardKind.MEDAL, 2), Award(AwardKind.BADGE)), ranked.awards)
        assertEquals(Highlight(Award(AwardKind.TROPHY, 5), "A became 5th & more", ""), ranked.highlight)
        assertEquals(listOf(Award(AwardKind.CROWN), Award(AwardKind.TROPHY), Award(AwardKind.MEDAL, 1)),
            ranked.awards.summary(ranked.highlight))
        assertEquals(Highlight(Award(AwardKind.LEGEND), "Legend", "90 days"), legend.highlight)
        assertEquals(listOf(Award(AwardKind.LEGEND)), legend.awards.summary(legend.highlight))
        assertNull(challenge.highlight)
        assertEquals("Done", challenge.challenge?.text)
        assertTrue(challenge.awards.isEmpty())
        assertEquals(Award(AwardKind.CROWN), Highlight.parse(JsonParser.parseString(
            """{"type":"all","text":"CR","image":"//x/icon-segment-effort-01.svg"}""").asJsonObject)?.award)
        assertEquals(Award(AwardKind.MEDAL, 1), Highlight.parse(JsonParser.parseString(
            """{"type":"all_time_best_effort","text":"Longest","image":"//x/icon-best-effort-01-f.svg"}""").asJsonObject)?.award)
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

    @Test fun deviceLapsUseRecordedLengthsTimesAndContiguousSensorIntervals() {
        val profile = parseProfile("""{"distance":[0,200,400,700,1100,1600],"time":[0,50,110,180,260,400],
            "altitude":[10,20,10,30,20,30],"heartrate":[0,130,150,120,200,150],
            "watts":[0,200,300,120,900,300],"resting":[false,false,false,false,true,false]}""",
            keepStreams = true)!!
        val laps = parseLaps("""[
            {"start_index":0,"end_index":2,"distance":401,"moving_time":109,"avg_hr":141,"avg_watts":251},
            {"start_index":3,"end_index":5,"distance":1199,"moving_time":211,"avg_hr":null,"avg_watts":null}
        ]""", profile.streams)!!
        assertEquals(listOf(1000.0, 600.0), profile.splits.map { it.meters })
        assertEquals(listOf(401.0, 1199.0), laps.splits.map { it.meters })
        assertEquals(listOf(109.0, 211.0), laps.splits.map { it.seconds })
        assertEquals(listOf(141, 140), laps.splits.map { it.pulse })
        assertEquals(listOf(251.0, 240.0), laps.splits.map { it.power })
        assertEquals(listOf(9, 26), laps.splits.map { it.climb })
        assertEquals(listOf(8, 8), laps.splits.map { it.descent })
        assertEquals(profile.gain, laps.splits.sumOf { it.climb!! })
    }

    @Test fun recoveryLapDoesNotHideTheOtherLapsOrBecomeFastest() {
        val laps = parseLaps("""[
            {"distance":1000,"moving_time":250,"avg_watts":300},
            {"distance":0,"moving_time":0,"elapsed_time":60,"avg_watts":0},
            {"distance":500,"moving_time":120,"avg_watts":null}
        ]""")!!
        assertEquals(3, laps.splits.size)
        assertEquals(60.0, laps.splits[1].seconds, .01)
        assertEquals(370.0, laps.moving, .01)
        assertEquals(240.0, laps.fastest!!, .01)
        assertEquals(0.0, laps.splits[1].power!!, .01)
        assertNull(laps.splits.last().power)
        assertNull(laps.splits.last().climb)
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
