package dev.stride.reader

import com.google.gson.JsonParser
import dev.stride.reader.athlete.ProfilePages
import dev.stride.reader.athlete.matchingName
import dev.stride.reader.workout.Graph
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.Request
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

class AthleteTest {
    @Test fun deleteRequiresPermissionAndMatchingConfirmation() {
        val message = Comment.parse(JsonParser.parseString("""{"comment_id":72,"comment":"Тест","deletable":true}"""))!!
        val other = message.copy(id = "73", deletable = false)
        val workout = Workout("1", "А", "Тест", "Бег", "", emptyList(), 3, 5, thread = listOf(other, message))
        val action = SocialAction.Delete("72")
        assertThrows(IllegalArgumentException::class.java) { SocialAction.Delete("73").path(workout) }
        assertThrows(IllegalArgumentException::class.java) { SocialAction.Delete("74").path(workout) }
        assertThrows(IllegalStateException::class.java) { action.confirmed(workout, """{"id":73}""") }
        val builder = Request.Builder().url(ORIGIN + action.path(workout))
        FeedActions.fromPage("""<meta name="csrf" content="synthetic">""")!!.prepare(builder, action)
        val request = builder.build()
        assertEquals("/feed/comment", request.url.encodedPath)
        assertEquals("DELETE", request.method)
        assertEquals("""{"id":72}""", Buffer().also { request.body!!.writeTo(it) }.readUtf8())
        val changed = action.confirmed(workout, """{"id":72}""")
        assertEquals(listOf(other), changed.thread)
        assertEquals(4, changed.comments)
        assertEquals(3, changed.kudos)
    }

    private val feed = """<div class="react-feed-component" data-react-props='{"appContext":{
      "athleteProfileId":"42","currentAthleteId":42,"preFetchedEntries":[
        {"entity":"Activity","activity":{"id":90,"athlete":{"athleteId":42,"athleteName":"А"}}},
        {"entity":"GroupActivity","rowData":{"activities":[
          {"athlete_id":7,"activity_id":91},{"athlete_id":42,"activity_id":92,"name":"Общий бег","type":"Run"}]},
          "kudosAndComments":{"92":{"kudosCount":5}}}
      ]}}'></div>""".replace("\n", "")

    private fun columns(span: Span, first: LocalDate, count: Int) = buildString {
        append("""<div class="athlete-graph"><ul class="y-axis"><li style="bottom: 12px">0</li><li style="bottom: 112px">10</li></ul>""")
        append("""<ul class="intervals">""")
        repeat(count) {
            val code = span.code(span.shift(first, it.toLong()))
            append("""<li id="interval-$code" class="interval"><div class="fill" style="height: 47px;"></div></li>""")
        }
        append("</ul></div>")
    }

    private val start = LocalDate.of(2025, 12, 8)
    private fun overview() = AthleteParser.overview("""
        <div class="profile-heading"><h1 class="athlete-name">Бегун</h1>
          <div data-react-class="AvatarWrapper" data-react-props='{"src":"avatar"}'></div></div>
        <div id="interval-date-range"><a href="#graph_date_range?interval=202550&amp;year_offset=1"></a></div>
        ${columns(Span.WEEK, start, 53)}
        <ul id="totals"><li>12 km</li></ul>
        <div data-react-class="MediaThumbnailList" data-react-props='{"items":[
           {"large":"https://dgtzuqphqg23d.cloudfront.net/example.jpg","activity_id_str":"98765432101",
             "activity":{"type":"Run","name":"Тренировка у реки","athlete_id":42}}],"hasMore":true}'></div>
        $feed
    """, "42")

    @Test fun overviewKeepsOnlyTheProfileAthleteAndSplitsTheYear() {
        val page = overview()
        assertTrue(page.mine)
        assertEquals("avatar", page.info.avatar)
        assertEquals(1, page.photos.size)
        assertTrue(page.morePhotos)
        val graph = page.graph!!
        assertEquals(listOf("90", "92"), graph.workouts.map { it.id })
        assertEquals("42", graph.workouts.first().athleteId)
        assertEquals(5, graph.workouts.last().kudos)
        val photoWorkout = page.photoWorkouts.getValue(page.photos.single().url)
        assertEquals("98765432101", photoWorkout.id)
        assertEquals("Бег", photoWorkout.sport)
        assertEquals("42", photoWorkout.athleteId)
        assertEquals(5, page.periods(Span.WEEK).size)
        assertEquals(24, graph.visible.size)
        assertEquals(4.7, graph.visible.first().value, 0.001)
        val older = graph.copy(choice = page.select(graph.choice, LocalDate.of(2026, 6, 1)))
        assertEquals(26, older.visible.size)
        assertEquals(graph.visible.first().date, older.visible.last().date.plusWeeks(1))
        assertEquals(202601, Span.WEEK.code(LocalDate.of(2025, 12, 29)))
        assertEquals(LocalDate.of(2025, 12, 29), Span.WEEK.date(202601))
    }

    private fun fragment(key: String, html: String): String {
        val escaped = html.replace("\"", "\\\"").replace("'", "\\'").replace("</", "<\\/")
        return """jQuery('#$key').html("$escaped\n");"""
    }

    @Test fun intervalCanReplaceCardsWithoutResendingGraph() {
        val previous = overview().graph!!
        val partial = fragment("totals", "<li>8 km</li>") + "\n" + fragment("interval-rides", feed)
        val choice = previous.choice.copy(date = start.plusWeeks(38))
        assertTrue(choice.path(previous.choice).startsWith("/interval?"))
        val result = AthleteParser.interval(partial, "42", previous, choice)
        assertEquals(previous.bars, result.bars)
        assertEquals(listOf("8 km"), result.totals)
        assertEquals(2, result.workouts.size)
        val monthly = choice.copy(span = Span.MONTH, date = LocalDate.of(2026, 8, 1))
        assertTrue(monthly.path(choice).startsWith("/interval_type?interval=202608&interval_type=month"))
        val full = partial + "\n" + fragment("interval-graph-columns", columns(Span.MONTH, start.withDayOfMonth(1), 13))
        val graph = AthleteParser.interval(full, "42", result, monthly)
        assertEquals(6, graph.visible.size)
        assertEquals(7, graph.visible.first().date.monthValue)
        assertTrue(monthly.copy(offset = 1).path(monthly).startsWith("/graph_date_range?"))
        assertThrows(IllegalArgumentException::class.java) { AthleteParser.interval(full, "41", result, monthly) }
    }

    @Test fun weeksAndMonthsCrossYearAndHalfBoundaries() {
        val page = overview()
        val monthly = IntervalChoice(LocalDate.of(2026, 1, 1), 0, Span.MONTH)
        val week = page.switchSpan(monthly, Span.WEEK)
        assertEquals(202601, week.code)
        assertEquals(Half(2026, true), week.half)
        val june = monthly.copy(date = LocalDate.of(2026, 6, 1))
        assertEquals(Half(2026, true), page.switchSpan(june, Span.WEEK).half)
        val firstOfYear = monthly.copy(date = LocalDate.of(2026, 1, 1))
        assertEquals(firstOfYear, page.switchSpan(page.switchSpan(firstOfYear, Span.WEEK), Span.MONTH))
        assertEquals(LocalDate.of(2025, 12, 22), Span.WEEK.previousYear(Span.WEEK.date(202653), 1))
        assertEquals(LocalDate.of(2026, 6, 1), page.periods(Span.MONTH).first { it.half == Half(2026, true) }.end)
    }

    @Test fun scaleFollowsVisibleBarsEvenWhenAnotherHalfHasAnOutlier() {
        val page = overview()
        val graph = page.graph!!
        val data = graph.copy(bars = graph.bars.map {
            it.copy(value = if (it.date.monthValue == 4) 950.0 else 31.7)
        })
        assertTrue(data.plot().limit in 31.7..34.9)
        assertEquals("0 км", data.plot().ticks.last())
        val april = data.copy(choice = page.select(data.choice, LocalDate.of(2026, 4, 2)))
        assertEquals(950.0, april.plot().limit, 0.01)
        assertEquals(listOf("0 км"), graph.copy(bars = emptyList()).plot().ticks)
    }

    @Test fun calendarHalfCombinesOverlappingRollingYearsAndKeepsTheSelectedCards() {
        val page = overview()
        val previous = page.graph!!
        val choice = page.select(previous.choice, LocalDate.of(2025, 12, 22))
        val partial = previous.copy(choice = choice)
        val missing = requireNotNull(page.missingWindow(partial))
        assertEquals(1, missing.offset)
        val prior = Graph(missing, (0..52).map { Bar(start.minusWeeks(it.toLong()), 7.5) },
            emptyList(), emptyList())
        val full = partial.withBarsFrom(prior)
        assertNull(page.missingWindow(full))
        assertEquals(26, full.visible.size)
        assertEquals(1, full.visible.count { it.date == start })
        assertEquals(previous.workouts, full.workouts)
        assertEquals(choice, full.choice)
    }

    @Test fun tabsParseOnlyTheirOwnSections() {
        val people = AthleteTabs.people("""<div id="athlete-followers-list"><ul class="list-athletes">
            <li data-athlete-id="7"><div data-react-class="AvatarWrapper" data-react-props='{"src":"face"}'></div>
            <div class="text-callout"><a>Имя</a></div><div class="location">Город</div></li></ul>
            <div class="next_page"><a href="#">2</a></div></div>""")
        assertTrue(people.more)
        assertEquals(Person("7", "Имя", "face", "Город"), people.items.single())
        val trophy = AthleteTabs.trophies("""<div id="trophy-case"><ul class="list-trophies">
            <li><a class="trophy-link"><img src="icon"></a><h6>Старт</h6><time>Май</time></li></ul></div>""")
        assertEquals(Trophy("Старт", "icon", "Май", ""), trophy.single())
        val segment = AthleteTabs.segments("""<div class="tab-content"><table class="my-segments">
            <tr><td><img src="icon-segment-effort-03-test.png"></td><td>Run</td><td>Участок</td><td>1 km</td>
            <td>5 m</td><td>3:00</td><td>Май</td></tr></table></div>""").items.single()
        assertEquals(3, segment.rank)
        assertEquals("Бег", segment.sport)
    }

    @Test fun profileSegmentsLinkToTheExactEffortWithOrWithoutAnExtraColumn() {
        val profile = Person("7", "Runner", null)
        val rows = AthleteTabs.segments("""<div class="tab-content"><table class="my-segments">
            <tr><td><img src="icon-segment-effort-01-test.png"></td><td>Run</td>
            <td colspan="2"><a href="/segments/41">Sprint</a></td><td>0.15 km</td><td>3 m</td>
            <td><a href="/segment_efforts/1000000000000000001">32 <abbr>s</abbr></a></td><td>May 3, 2025</td></tr>
            <tr><td><img src="icon-segment-effort-10-test.png"></td><td>Ride</td>
            <td><a href="/segments/42">Hill</a></td><td></td><td>12 km</td><td>350 m</td>
            <td><a href="https://www.strava.com/segment_efforts/81?source=test">1:02:03</a></td><td>May 4, 2025</td></tr>
            </table></div>""").items
        assertEquals("41", rows.first().segmentId)
        assertTrue(rows.first().resultRow().crown)
        assertEquals(SegmentEffort("1000000000000000001", 32.0, date = "May 3, 2025", person = profile, rank = 1),
            rows.first().effort(profile))
        val hill = rows.last()
        assertEquals("42", hill.segmentId)
        assertEquals("81", hill.effortId)
        assertEquals("12 km    1:02:03    ↑ 350 m", hill.resultRow().values)
        assertEquals("May 4, 2025", hill.date)
        assertEquals(10, hill.resultRow().rank)
        assertFalse(hill.resultRow().crown)
        assertEquals(3723.0, requireNotNull(hill.effort(profile)).seconds, 0.0)
    }

    @Test fun recentTrophiesAreAvailableBeforeTheFullCollection() {
        val html = """<div id="trophy-case-summary"><ul class="list-trophies">
            <li><a class="trophy-link"><img src="logo" alt="Марафон"></a><time>Май</time></li></ul></div>"""
        val profile = AthleteParser.overview(html, "1")
        assertEquals(Trophy("Марафон", "logo", "Май", ""), profile.recentTrophies.single())
        assertThrows(IllegalArgumentException::class.java) { AthleteTabs.trophies(html) }
    }

    @Test fun bestEffortsLinkOnlyToTheProfileOwnersActivity() {
        val stats = AthleteTabs.stats("""<div class="hidden"><table>
            <tr><th><button class="selected" title="Run"></button></th></tr>
            <tr><th>Best Efforts</th></tr>
            <tr><td>5K</td><td><a href="/activities/92345678901/best-efforts">23:00</a></td>
                <td><a href="/activities/42/best-efforts">25:00</a></td></tr>
            <tr><td>10K</td><td></td><td><a href="/activities/41/best-efforts">50:00</a></td></tr>
            <tr><td>15K</td><td><a href="https://example.org/activities/10/best-efforts">1:05</a></td></tr>
            </table></div>""").single().sections.single()
        assertEquals("Лучшие результаты", stats.title)
        assertEquals(listOf("92345678901", null, null), stats.rows.map { it.activityId })
        assertEquals("23:00", stats.rows.first().value)
    }

    @Test fun focusingSearchDuringAPageLoadsTheRestOnce() = runBlocking {
        val requests = mutableListOf<Int>()
        val pending = CompletableDeferred<Unit>()
        val people = listOf(Person("1", "Иван", null), Person("2", "Анна", null), Person("3", "Ирина Иванова", null))
        val pages = ProfilePages(this, Person::id) { n ->
            requests += n
            if (n == 2) pending.await()
            AthleteList(people.subList((n - 2).coerceAtLeast(0), n), n < 3)
        }
        pages.next()
        yield()
        assertEquals(listOf(people.first()), pages.items)
        pages.next()
        yield()
        pages.next(all = true)
        pages.next(all = true)
        pending.complete(Unit)
        yield()
        assertFalse(pages.loading)
        assertFalse(pages.more)
        assertEquals(listOf(people[0], people[2]), pages.items.matchingName(" иВА "))
        assertEquals(people, pages.items.matchingName(""))
        pages.next()
        pages.next(all = true)
        yield()
        assertEquals(listOf(1, 2, 3), requests)
    }

    @Test fun failedSearchResumesAtTheMissingPageAndStopsIfTheServerRepeatsIt() = runBlocking {
        val requests = mutableListOf<Int>()
        val pages = ProfilePages<Int>(this, { it }) { n ->
            requests += n
            if (requests.size == 2) throw java.io.IOException()
            AthleteList(listOf(n.coerceAtMost(3)), true)
        }
        pages.next(all = true)
        yield()
        assertNotNull(pages.failure)
        assertEquals(listOf(1), pages.items)
        pages.next()
        yield()
        assertNull(pages.failure)
        assertEquals(listOf(1, 2, 2, 3, 4), requests)
        assertEquals(listOf(1, 2, 3), pages.items)
        assertFalse(pages.more)
    }

    @Test fun statsUseViewedAthleteAndYearOptions() {
        val stats = AthleteTabs.stats("""<div class="hidden sport-1"><table><tr><th>
            <button class="selected" title="Swim"></button></th></tr>
            <tr><th><div class="selection">2025</div><ul><li data-value="2025">2025</li>
            <li data-value="2024">2024</li></ul></th></tr>
            <tr><td>Distance</td><td>11 km</td><td>99 km</td></tr></table></div>""", year = 2024).single()
        assertEquals("2024", stats.sections.single().title)
        assertEquals("Плавание", stats.sport)
        assertEquals(listOf(2025, 2024), stats.sections.single().years)
        assertEquals(StatRow("Дистанция", "11 km"), stats.sections.single().rows.single())
    }
}
