package dev.stride.reader

import dev.stride.reader.settings.FavoriteSports
import dev.stride.reader.training.CalendarState
import dev.stride.reader.training.TrainingResults
import dev.stride.reader.training.TrainingState
import dev.stride.reader.training.journalNote
import dev.stride.reader.workout.FaceLayout
import dev.stride.reader.workout.faceLayout
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.*
import org.junit.Test
import java.time.YearMonth

class TrainingTest {
    @Test fun rawValuesSurviveDisplayRoundingAndInvalidNeighbors() {
        val data = TrainingPage.parse("""{"page":1,"perPage":5,"total":8,"models":[null,42,
            {"id":"bad"},{"id":"4","start_date_local_raw":"9223372036854775807"},
            {"id":"9","sport_type":"NewKind","activity_type_display_name":"Бег","distance_raw":1234,
             "moving_time_raw":610,"elevation_gain_raw":17.4,"selected_tag_type":"1"}]}""", 1)
        assertEquals(4, data.skipped.size)
        assertEquals(2, data.next)
        val card = data.rows.single().copy(metrics = listOf(Metric("Distance", "0.77 mi")))
        assertEquals("9", data.stats.single().id)
        assertEquals(true, card.race)
        assertEquals("NewKind", card.sportCode)
        assertNull(card.kind)
        assertEquals(610, card.stats.movingSeconds)
        assertEquals(17.4, card.stats.elevationGainMeters!!, 0.001)
        assertEquals(1234.0, card.stats.distanceMeters!!, 0.001)
        val page = ActivityStats.of(listOf(Metric(MetricLabel.DISTANCE, "1.23 км")))
        assertEquals(1234.0, card.stats.mergePage(page).distanceMeters!!, 0.001)
        // After a crop the page is right, and the old raw values do not come back.
        val cropped = card.stats.mergePage(ActivityStats(distanceMeters = 900.0, elevationGainMeters = 9.0))
        assertEquals(900.0, cropped.distanceMeters!!, 0.001)
        assertEquals(9.0, cropped.elevationGainMeters!!, 0.001)
        assertFalse(cropped.rawDistance || cropped.rawElevation)
        // A fresh raw row wins over an older one.
        assertEquals(905.0, card.stats.mergePage(ActivityStats(905.0, rawDistance = true)).distanceMeters!!, 0.001)
    }

    // 2026-12-01 00:10, 2026-11-30 23:50 and 08:00 of the same day by the athlete's clock.
    private val december = """{"page":1,"perPage":3,"total":3,"models":[
        {"id":1,"sport_type":"Run","start_date_local_raw":1796083800,"distance_raw":10000,"moving_time_raw":3000,"elevation_gain_raw":54.6},
        {"id":2,"sport_type":"Ride","start_date_local_raw":1796082600,"distance_raw":30000,"moving_time_raw":3600,"elevation_gain_raw":0},
        {"id":3,"sport_type":"Yoga","start_date_local_raw":1796025600,"moving_time_raw":1800}]}"""

    @Test fun journalStartsAMonthOnceAndOnlyByDate() {
        val results = TrainingResults(TrainingFilter())
        results.append(TrainingPage.parse(december, 1))
        assertEquals(listOf("2026-12-01", "2026-11-30", "2026-11-30"), results.rows.map { results.date(it).toString() })
        assertEquals(listOf("2026-12", "2026-11", "null"), results.rows.indices.map { results.monthStart(it).toString() })
        val longest = TrainingResults(TrainingFilter(order = TrainingOrder.DISTANCE))
        longest.append(TrainingPage.parse(december, 1))
        assertTrue(longest.rows.indices.all { longest.monthStart(it) == null })
    }

    @Test fun journalNoteFollowsTheSport() {
        val rows = TrainingPage.parse(december, 1).rows
        assertEquals("5:00 /км · ↑ 55 м", journalNote(rows[0]))
        assertEquals("30.0 км/ч", journalNote(rows[1]))
        assertEquals(rows[2].sport, journalNote(rows[2]))
    }

    @Test fun favoriteSportsShortenListsButKeepTheChosenValue() {
        var stored = setOf("Run", "Swim")
        val sports = FavoriteSports(stored) { stored = it }
        val options = listOf("Run", "Ride", "Swim", "Walk")
        assertEquals(listOf("Run", "Swim"), sports.of(options, "Run"))
        assertEquals(listOf("Run", "Swim", "Walk"), sports.of(options, "Walk", null))
        // Nothing in common with the list: it would be empty.
        assertEquals(listOf("Golf"), sports.of(listOf("Golf")))
        sports.save(emptySet())
        assertEquals(options, sports.of(options))
        assertTrue(stored.isEmpty())
    }

    @Test fun calendarOpensAMonthFromTheYearAndGoesHome() {
        val calendar = CalendarState(offline = true)
        assertFalse(calendar.monthOpen)
        calendar.open(YearMonth.of(2025, 12))
        assertTrue(calendar.monthOpen)
        calendar.move(1)
        assertEquals(YearMonth.of(2026, 1), calendar.month)
        // The year view then shows the year of that month.
        calendar.closeMonth()
        assertEquals(2026, calendar.month.year)
        assertFalse(calendar.monthOpen)
        calendar.open(YearMonth.of(2020, 5))
        calendar.home()
        assertFalse(calendar.monthOpen)
        assertEquals(YearMonth.now(), calendar.month)
    }

    @Test fun serverSearchKeepsTheSameFiltersAcrossPages() {
        val filter = TrainingFilter("  Лес + море & #1 ", "Run", linkedSetOf("1", "16"),
            privateOnly = true, indoor = true, gear = TrainingGear(GearKind.SHOE, "42"), order = TrainingOrder.ELEVATION)
        val url = filter.url("example", 2).toHttpUrl()
        assertEquals("/athlete/training_activities", url.encodedPath)
        assertEquals("Лес + море & #1", url.queryParameter("keywords"))
        assertEquals("Run", url.queryParameter("sport_type"))
        assertEquals("1,16", url.queryParameter("tags"))
        assertEquals("true", url.queryParameter("trainer"))
        assertEquals("true", url.queryParameter("private_activities"))
        assertEquals("42", url.queryParameter("gear"))
        assertEquals("elev_gain DESC", url.queryParameter("order"))
        assertEquals("20", url.queryParameter("per_page"))
        assertEquals(filter.url("example", 1), url.toString().replace("&page=2&", "&page=1&"))
    }

    @Test fun everySortButtonChangesDirectionWithoutClearingFilters() {
        assertEquals(listOf("Дата", "Время", "Дистанция", "Набор"), TrainingOrder.entries.map { it.label })
        val filter = TrainingFilter(keywords = "test", tags = setOf("1"))
        for (order in TrainingOrder.entries) {
            val first = filter.sortedBy(order)
            val second = first.sortedBy(order)
            assertNotEquals(first.ascending, second.ascending)
            for (choice in listOf(first, second)) {
                val url = choice.url("example", 1).toHttpUrl()
                assertEquals(order.field + if (choice.ascending) " ASC" else " DESC", url.queryParameter("order"))
                assertEquals("test", url.queryParameter("keywords"))
                assertEquals("1", url.queryParameter("tags"))
            }
        }
    }

    @Test fun competitionIsCalledRaceAndRespectsSportRestrictions() {
        val options = TrainingOptions(allowed = mapOf("1" to setOf("Run")))
        assertEquals("1" to "Гонка", options.tags("").entries.first().toPair())
        assertEquals("Гонка", options.tags("Run")["1"])
        assertFalse("1" in options.tags("Tennis"))
        assertFalse("Соревнование" in trainingTags.values)
        assertFalse("15" in trainingTags)
    }

    @Test fun gearAndTagChoicesFollowTheSport() {
        val options = TrainingOptions.parse("""
            <select id="sport_type"><option value="">All</option><option value="Run">Run</option>
                <option value="Ride">Ride</option><option value="Yoga">Yoga</option></select>
            <select id="gear_shoe"><option value="42">A &amp; B</option></select>
            <select id="gear_bike"><option value="23">Road</option></select>
            <div class="tag-filter-option" data-sport-types='["Run"]'><input value="0"></div>
        """)
        assertEquals("Бег", options.sports["Run"])
        assertEquals("Yoga", options.sports["Yoga"])
        val shoes = TrainingGear(GearKind.SHOE, "42")
        assertEquals(mapOf(shoes to "A & B"), options.gear("Run"))
        assertEquals(mapOf(TrainingGear(GearKind.BIKE, "23") to "Road"), options.gear("Ride"))
        assertFalse("0" in options.tags("Ride"))
        assertTrue("0" in options.tags("Run"))
        val filter = TrainingFilter(keywords = "test", sport = "Run", tags = setOf("0", "1"), gear = shoes,
            indoor = true, order = TrainingOrder.TIME, ascending = true)
        val ride = filter.withSport("Ride", options)
        assertNull(ride.gear)
        assertEquals(setOf("1"), ride.tags)
        assertTrue(ride.filtered)
        assertEquals(TrainingFilter(keywords = "test", order = TrainingOrder.TIME, ascending = true), ride.reset())
        assertFalse(ride.reset().filtered)
    }

    @Test fun selectingBikeInInventoryExcludesRunsAndOtherBikesEvenIfServerIgnoresGear() {
        val options = TrainingOptions(shoes = mapOf("42" to "Shoes"), bikes = mapOf("42" to "Bike"))
        assertEquals(2, options.gear("").size)
        val bike = options.gear("").entries.single { it.value == "Bike" }.key
        val filter = TrainingFilter().withGear(bike, options)
        val url = filter.url("example", 1).toHttpUrl()
        assertEquals("Ride", url.queryParameter("sport_type"))
        assertEquals("42", url.queryParameter("gear"))
        val results = TrainingResults(filter)
        val first = """{"page":1,"perPage":2,"total":4,"models":[
            {"id":1,"sport_type":"Run","athlete_gear_id":42,"bike_id":null},
            {"id":2,"sport_type":"Ride","athlete_gear_id":42,"bike_id":33}]}"""
        results.append(TrainingPage.parse(first, 1, filter))
        assertTrue(results.rows.isEmpty())
        assertNull(results.total)
        assertEquals(2, results.next)
        results.append(TrainingPage.parse("""{"page":2,"perPage":2,"total":4,"models":[
            {"id":3,"sport_type":"Ride","bike_id":42,"athlete_gear_id":null},
            {"id":4,"sport_type":"Ride","bike_id":"42","athlete_gear_id":56}]}""", 2, filter))
        assertEquals(listOf("3", "4"), results.rows.map { it.id })
        assertNull(results.next)
        assertEquals(2, results.total)
        assertEquals("", filter.withGear(null, options).effectiveSport)
        assertNull(filter.withSport("Run", options).gear)
        val shoeFilter = filter.withGear(TrainingGear(GearKind.SHOE, "42"), options)
        assertEquals("Run", shoeFilter.effectiveSport)
        assertEquals("1", TrainingPage.parse(first, 1, shoeFilter).rows.single().id)
    }

    @Test fun parsePagesDetectDuplicatesAndStopAtTotal() {
        val model = """{"id_str":"12345678901234567","name":"Тест","sport_type":"Run",
            "start_date_local_raw":3600,"distance_raw":1550.0,"moving_time_raw":601,"elevation_gain_raw":2.2}"""
        fun page(i: Int) = TrainingPage.parse("""{"page":$i,"perPage":1,"total":3,"models":[$model]}""", i)
        val first = page(1)
        val workout = first.rows.single()
        assertEquals("12345678901234567", workout.id)
        assertEquals("1 января 1970 · 01:00", workout.date)
        assertEquals("1.55 км", workout.stat("Дистанция"))
        assertEquals("10:01", workout.stat("В движении"))
        assertEquals("2 м", workout.stat("Набор высоты"))
        assertEquals(2, first.next)
        assertNull(page(3).next)
        val state = TrainingState()
        val previous = state.results
        previous.append(first)
        previous.append(page(2))
        assertEquals(1, previous.rows.size)
        assertNull(previous.next)
        state.apply(TrainingFilter(keywords = "test"))
        assertNotEquals(previous.searchId, state.results.searchId)
        assertTrue(state.results.rows.isEmpty())
        assertEquals(1, state.results.next)
        assertNull(TrainingPage.parse("""{"page":1,"perPage":20,"total":0,"models":[]}""", 1).next)
    }

    @Test fun companionsComeOnlyFromTheGroup() {
        val page = WorkoutHtml.details("""
            <div class="activity-summary"><h1 class="activity-name">Старт</h1></div>
            <div class="avatar" title="Автор"></div>
            <div class="other-athletes"><ul>
                <li><div class="avatar" title="Аня"><img src="https://example.org/a.jpg"></div></li>
                <li><div class="avatar"><img alt="Олег" src="/placeholder"></div></li>
            </ul></div><script>pageView.mbr([[1,2],[3,4]])</script>
        """, Workout("1", "Автор", "", "Бег", "", emptyList(), 0, 0))
        assertEquals(listOf(CompanionAthlete("Аня", "https://example.org/a.jpg"),
            CompanionAthlete("Олег", null)), page.companions)
        assertTrue(page.hasRoute)
    }

    @Test fun groupProfilesUseExplicitIdsThenOnlyTheStravaAthletePhotoPath() {
        val cdn = "https://dgalywyr863hv.cloudfront.net/pictures/athletes/123/456/1/medium.jpg"
        val page = WorkoutHtml.details("""
            <div class="activity-summary"><h1 class="activity-name">Бег</h1></div>
            <ul class="other-athletes">
              <li><div class="avatar" title="А"><img src="$cdn"></div></li>
              <li><a href="/athletes/78"><div class="avatar" title="Б"><img src="$cdn"></div></a></li>
              <li data-athlete-id="91"><div class="avatar" title="В"></div></li>
              <li><div class="avatar" title="Г"><img src="https://example.org/pictures/athletes/99/p.jpg"></div></li>
              <li><div class="avatar" title="Д"><img src="https://dgalywyr863hv.cloudfront.net/pictures/athletes/0/p.jpg"></div></li>
            </ul>
        """, Workout("1", "Автор", "", "Бег", "", emptyList(), 0, 0))
        assertEquals(listOf("123","78","91",null,null), page.companions.map { it.id })
    }

    @Test fun groupAthletesParseActivityTitlesAndLinks() {
        val list = WorkoutHtml.parseGroupAthletes(
            """
            {"athletes":[
              {"id":101,"id_str":"101","name":"Участник Один","avatar_url":"https://example.org/1.jpg",
               "location":"Город","is_private":false,"is_following":true,
               "activity_link":"<a href=\"/activities/5001\">Утренний темп</a>",
               "activity_id":5001,"activity_id_str":"5001"},
              {"id_str":"102","name":"Участник Два","avatar_url":"",
               "location":"","is_private":true,"is_following":false,
               "activity_link":"<a href=\"/activities/5002?ref=1\">Вечерний круг</a>"},
              {"id":"bad","name":"Пропуск"}
            ]}
            """.trimIndent()
        )
        assertEquals(2, list.size)
        assertEquals("101", list[0].id)
        assertEquals("5001", list[0].activityId)
        assertEquals("Утренний темп", list[0].activityTitle)
        assertEquals("Город", list[0].location)
        assertEquals(true, list[0].following)
        assertFalse(list[0].isPrivate)

        assertEquals("102", list[1].id)
        assertNull(list[1].avatar)
        assertEquals("5002", list[1].activityId)
        assertEquals("Вечерний круг", list[1].activityTitle)
        assertEquals(false, list[1].following)
        assertTrue(list[1].isPrivate)
    }

    @Test fun mapyUsesOutdoorRetinaTilesAndKeepsKeyOutOfUrlsAndOsm() {
        val tile = MapTile(5, 12, 17)
        val mapy = TileSource("test-only").request(tile)
        assertEquals("https://api.mapy.com/v1/maptiles/outdoor/256@2x/5/12/17", mapy.url.toString())
        assertEquals("test-only", mapy.header("X-Mapy-Api-Key"))
        assertNull(mapy.header("Cookie"))
        val osm = TileSource().request(tile)
        assertEquals("https://tile.openstreetmap.org/5/12/17.png", osm.url.toString())
        assertNull(osm.header("X-Mapy-Api-Key"))
    }

    @Test fun overlapUsesTotalIncludingTheThreeShown() {
        assertEquals(FaceLayout(3, 36f, null), faceLayout(3, 132f, 36f))
        assertEquals(FaceLayout(4, 32f, null), faceLayout(4, 132f, 36f))
        assertEquals(FaceLayout(6, 18f, null), faceLayout(6, 120f, 30f))
        assertEquals(6, faceLayout(6, 119f, 30f).count)
        assertEquals(3, faceLayout(24, 132f, 36f).shown)
        assertEquals(24, faceLayout(24, 132f, 36f).count)
    }

    @Test fun trackBreaksAtHiddenAndMissingPoints() {
        val route = Route.parse("""{"latlng":[[0,0],[1,1],[2,2],[3,3],[4,4],null,[5,5],[6,6]],
            "privacy":[0,0,1,0,0,0,0,0]}""")!!
        assertEquals(listOf(2,2,2), route.segments.map { it.size })
        assertEquals(MapPoint(.5, .5), route.segments.first().first())
        assertNull(Route.parse("""{"latlng":[[0,0],[0,1]],"privacy":[0]}"""))
        assertNull(Route.parse("""{"latlng":[[0,0],[0,1]],"privacy":[1,1]}"""))
        assertNull(Route.parse("""{"latlng":[[0,0],null,[1,1]]}"""))
    }

    @Test fun cameraFitsAcrossDateLineAndZoomsAroundFingers() {
        val route = Route.parse("""{"latlng":[[0,179.9],[0,-179.9]]}""")!!
        val camera = route.fit(400.0, 300.0)
        assertTrue(camera.zoom > 10)
        val moved = camera.move(50.0, 60.0, 5.0, 8.0, 2.0)
        assertEquals(camera.x + 50 / camera.scale, moved.x + 55 / moved.scale, 1e-10)
        assertEquals(camera.y + 60 / camera.scale, moved.y + 68 / moved.scale, 1e-10)
        val boxes = camera.tiles(800, 600, 2f)
        assertTrue(boxes.any { it.tile.x == 0 })
        assertTrue(boxes.any { it.tile.x == (1 shl it.tile.z) - 1 })
    }

    @Test fun plainDescriptionStripsHtmlTagsAndPreservesLineBreaks() {
        assertEquals("Simple text", plainDescription("Simple text"))
        assertEquals("First\nSecond", plainDescription("<p>First</p><p>Second</p>"))
        assertEquals("Line 1\nLine 2 & more", plainDescription("<p>Line 1<br>Line 2 &amp; more</p>"))
        val page = TrainingPage.parse("""{"page":1,"perPage":1,"total":1,"models":[
            {"id":1,"name":"Run","sport_type":"Run","description":"<p>Morning &amp; easy</p><p>Done</p>"}]}""", 1)
        assertEquals("Morning & easy\nDone", page.rows.single().description)
    }
}
