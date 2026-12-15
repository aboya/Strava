package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import org.junit.Assert.*
import org.junit.Test

class WorkoutTest {
    private val item = Workout("42", "Автор", "Утро", "Бег", "Сегодня", emptyList(), 1, 0, mine = true)
    private fun page(type: String, rank: String = "null") = """
        <script id="__NEXT_DATA__">{"props":{"pageProps":{"dashboardData":{
          "currentAthlete":{"id":17},"feedType":"$type","feed":{"entries":[
            {"entity":"Activity","activity":{"id":31,"ownedByCurrentAthlete":false}},
            {"entity":"Activity","activity":{"id":42,"ownedByCurrentAthlete":true,
                "description":"В парке","mapAndPhotos":{"activityMap":{"url":"https://example.org/route"}}},
             "cursorData":{"updated_at":100,"rank":$rank}}
          ],"pagination":{"hasMore":true}}
        }}}}</script>
    """

    @Test fun tabsHaveIndependentFeedsAndPaging() {
        val mine = FeedParser.parse(page("my_activity"), FeedType.MINE)!!
        assertEquals("42", mine.workouts.single().id)
        assertEquals("В парке", mine.workouts.single().description)
        assertEquals("https://example.org/route", mine.workouts.single().mapUrl)
        assertNull(FeedParser.parse(page("my_activity"), FeedType.FOLLOWING))
        assertNull(FeedParser.parse(page("following"), FeedType.MINE))
        val following = FeedParser.parse(page("following", "123"))!!
        assertEquals(2, following.workouts.size)
        assertEquals("$DASHBOARD?feed_type=my_activity", ActivityApi.feedUrl(FeedType.MINE, null))
        assertEquals(DASHBOARD, ActivityApi.feedUrl(FeedType.FOLLOWING, null))
        assertEquals("$DASHBOARD/feed?feed_type=my_activity&athlete_id=17&before=100",
            ActivityApi.feedUrl(FeedType.MINE, mine.next))
        assertEquals("$DASHBOARD/feed?feed_type=following&athlete_id=17&before=100&cursor=123",
            ActivityApi.feedUrl(FeedType.FOLLOWING, following.next))
        assertNull(following.append(following).next)
        assertEquals(2, following.append(following).workouts.size)
        val more = FeedParser.parse("""{"entries":[{"entity":"Activity",
            "activity":{"id":25,"ownedByCurrentAthlete":true},"cursorData":{"updated_at":10,"rank":10}}],
            "pagination":{"hasMore":true}}""", FeedType.MINE, "17")!!
        assertEquals(Cursor("17", 10, 10), mine.append(more).next)
    }

    @Test fun profilesUseDistanceAndSkipMissingSamples() {
        val curves = parseProfile("""{"distance":[0,10,20,30],"altitude":[3,null,5,4],"heartrate":null}""")
        val points = curves!!.altitude
        assertEquals(3, points.size)
        assertEquals(20.0, points[1].meters, 0.0)
        assertEquals(5.0, points[1].value, 0.0)
        assertNull(parseProfile("""{"distance":[0,0],"altitude":[2,2]}"""))
    }

    @Test fun detailsRequireBothOwnershipAndTheMatchingEditLink() {
        val html = """
            <div class="activity-summary"><h1 class="activity-name">Бег &amp; ходьба</h1></div>
            <div class="activity-description-container"><div class="content"><p>Первый</p><p>Второй</p></div></div>
            <div class="activity-stats">
              <ul class="inline-stats"><li><strong>10 <abbr>km</abbr></strong><div class="label">Distance</div></li></ul>
              <div class="more-stats"><div class="spans5">Calories</div><div class="spans3">100</div></div>
            </div><a href="/activities/42/edit">Edit</a>
        """
        val result = WorkoutHtml.details(html, item)
        assertEquals("Бег & ходьба", result.workout.title)
        assertEquals("Первый\nВторой", result.workout.description)
        assertEquals(listOf(Metric("Дистанция", "10 км"), Metric("Калории", "100")), result.workout.metrics)
        assertTrue(result.editable)
        assertFalse(WorkoutHtml.details(html, item.copy(mine = false)).editable)
        assertFalse(WorkoutHtml.details(html, item.copy(id = "43")).editable)
        assertThrows(IllegalArgumentException::class.java) { WorkoutHtml.details("<html>login</html>", item) }
    }

    private val form = """
        <form action="/activities/42" method="post">
          <input name="_method" value="patch"><input name="authenticity_token" value="synthetic">
          <input name="activity[name]" value="Вечер">
          <textarea name="activity[private_note]">Личное &amp; важное</textarea>
          <div data-react-class="ActivityDescriptionEdit" data-react-props='{"entityId":42,"activityDescription":"Текст"}'></div>
          <div data-react-class="VisibilitySetting" data-react-props='{"selectedValue":"only_me",
            "options":[{"value":"only_me"},{"value":"followers_only"}]}'></div>
          <div data-react-class="ActivityTagInput" data-react-props='{"trainerOption":{"selected":false},"tagOptions":[
            {"gqlString":"Race","selected":true,"sportTypes":["Run"]}]}'></div>
          <div data-react-class="PerceivedExertionInput" data-react-props='{"perceivedExertion":null}'></div>
          <input type="hidden" name="activity[stats_visibility][pace]" value="0">
          <input type="checkbox" name="activity[stats_visibility][pace]" value="1" checked>
          <input type="checkbox" name="activity[hide_from_home]" value="1">
          <select name="activity[sport_type]"><option selected value="Run">Run</option></select>
          <select name="activity[athlete_gear_id]"><option selected value="9">Shoes</option></select>
          <select name="activity[selected_polyline_style]"><option selected value="blue">Blue</option></select>
          <input type="submit" name="commit" value="Save">
        </form>
    """

    @Test fun changingAndClearingShoesUsesOneValueFromTheLiveForm() {
        val options = form.replace("<select name=\"activity[athlete_gear_id]\">", """
            <select disabled name="activity[athlete_gear_id]">
            <option value=""></option>
            <option value="10">Road &amp; Track</option>
            <option value="11" disabled>Retired</option>
        """)
        val editor = WorkoutHtml.edit(options, "42")
        assertEquals("9", editor.initial.shoeId)
        assertEquals("Road & Track", editor.shoes["10"])
        fun fields(id: String, sport: String = "Run", edit: EditForm = editor): List<String> {
            val body = edit.body(edit.initial.copy(shoeId = id, sport = sport, tags = emptySet()))
            return (0 until body.size).filter { body.name(it) == "activity[athlete_gear_id]" }.map { body.value(it) }
        }
        assertEquals(listOf("10"), fields("10"))
        assertEquals(listOf(""), fields(""))
        assertThrows(IllegalArgumentException::class.java) { fields("11") }
        assertThrows(IllegalArgumentException::class.java) { fields("99") }
        val mixed = WorkoutHtml.edit(options.replace("Run</option>", "Run</option><option value='Ride'>Ride</option>"), "42")
        assertTrue(fields("10", "Ride", mixed).isEmpty())
    }

    @Test fun editingPreservesOtherFieldsAndDoesNotPublishPrivateNotes() {
        val editor = WorkoutHtml.edit(form, "42")
        val initial = editor.initial
        assertEquals("Личное & важное", initial.note)
        assertEquals("Текст", initial.description)
        val body = editor.body(initial.copy(name = "В лесу", visibility = "followers_only"))
        fun fields(key: String) = (0 until body.size).filter { body.name(it) == key }.map { body.value(it) }
        assertEquals("patch", fields("_method").single())
        assertEquals("В лесу", fields("activity[name]").single())
        assertEquals("Текст", fields("activity[description]").single())
        assertEquals(initial.note, fields("activity[private_note]").single())
        assertEquals("followers_only", fields("activity[visibility]").single())
        assertEquals(listOf("", "Race"), fields("activity[tags][]"))
        assertEquals(listOf("0", "1"), fields("activity[stats_visibility][pace]"))
        assertTrue(fields("activity[hide_from_home]").isEmpty())
        assertEquals("9", fields("activity[athlete_gear_id]").single())
        assertEquals("blue", fields("activity[selected_polyline_style]").single())
        assertThrows(IllegalArgumentException::class.java) { editor.body(initial.copy(name = "  ")) }
        assertThrows(IllegalArgumentException::class.java) { editor.body(initial.copy(visibility = "everyone")) }
        assertThrows(IllegalArgumentException::class.java) { WorkoutHtml.edit(form, "99") }
        assertThrows(IllegalArgumentException::class.java) { WorkoutHtml.edit(form.replace("synthetic", ""), "42") }
    }
}
