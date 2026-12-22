package dev.stride.reader

import dev.stride.reader.feed.Favorites
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.feed.FeedTab
import dev.stride.reader.feed.filteredWorkouts
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class FavoritesTest {
    private val first = Workout("1", "Алекс", "Парк", "Бег", "", emptyList(), 0, 0, athleteId = "15")
    private val second = first.copy(id = "2", athleteId = "16")
    private val mine = first.copy(id = "3", athleteId = null, mine = true)
    private val feed = Feed(listOf(first, second, mine, first.copy(id = "4", athleteId = null)), athlete = "17")

    @Test fun favoritesUseIdsAndSurviveReopening() {
        var saved = emptySet<String>()
        val favorites = Favorites(saved, "17") { saved = it }
        assertTrue(feed.filteredWorkouts("", favorites.ids).isEmpty())
        favorites.toggle("15")
        val restored = Favorites(saved, "17") { saved = it }
        assertEquals(listOf(first), feed.filteredWorkouts("", restored.ids))
        restored.toggle("15")
        assertTrue(saved.isEmpty())
        assertEquals(feed.workouts, feed.filteredWorkouts("", null))
    }

    @Test fun ownerIsExcludedEvenIfPreviouslyMarked() {
        val favorites = Favorites(setOf("15", "17"), "17") { fail("Unexpected change") }
        favorites.toggle("17")
        assertEquals(setOf("15"), favorites.ids)
        assertEquals(listOf(first), feed.filteredWorkouts("", favorites.ids))
    }

    @Test fun favoritesAndSearchFilterNewPagesInOrder() {
        val later = first.copy(id = "5", author = "Новое имя", title = "Лес")
        val more = feed.append(Feed(listOf(first, later)))
        val ids = setOf("15", "17")
        assertEquals(listOf(first, later), more.filteredWorkouts(" беГ  ", ids))
        assertEquals(listOf(later), more.filteredWorkouts("лес", ids))
        assertEquals(listOf(later), more.filteredWorkouts("новое", ids))
    }

    @Test fun pagesWithoutFavoritesAdvanceUntilMatchOrEnd() {
        val tab = FeedTab(FeedType.FOLLOWING, WorkoutRepository())
        val ids = setOf("15")
        tab.feed = Feed(listOf(second), Cursor("17", 300, 30))
        for (page in 2 downTo 1) {
            assertTrue(tab.canLoadMore)
            assertTrue(tab.feed!!.filteredWorkouts("", ids).isEmpty())
            tab.feed = tab.feed!!.append(Feed(listOf(second.copy(id = "page$page")), Cursor("17", page * 100L, page * 10L)))
        }
        assertTrue(tab.canLoadMore)
        tab.feed = tab.feed!!.append(Feed(listOf(first)))
        assertEquals(listOf(first), tab.feed!!.filteredWorkouts("", ids))
        assertFalse(tab.canLoadMore)
    }

    private fun dashboard(streak: String, count: String) = requireNotNull(FeedParser.parse(
        """<script id="__NEXT_DATA__">{"props":{"pageProps":{"dashboardData":{
            "feedType":"following","currentAthlete":{"id":17,"activeStreak":$streak},
            "activityCount":$count,"feed":{"entries":[]}
        }}}}</script>"""))

    @Test fun dashboardStatsOnlyBelongToTheirOwner() = runBlocking {
        val data = dashboard("""{"length":12,"validActivityCount":25,"streakStatus":"Ongoing"}""", "80")
        val store = FeedStore.sample(this, data.append(Feed(listOf(first))))
        assertEquals(AthleteStats(12, false, 80), store.statsFor("17"))
        assertNull(store.statsFor("15"))
        assertNull(dashboard("null", "null").athleteStats)
        assertEquals(AthleteStats(null, false, 0), dashboard("null", "0").athleteStats)
        assertEquals(AthleteStats(2, true, null),
            dashboard("""{"length":2,"streakStatus":"Expired"}""", "-1").athleteStats)
    }
}
