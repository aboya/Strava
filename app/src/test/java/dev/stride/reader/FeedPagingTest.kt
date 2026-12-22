package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.feed.FeedCache
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files
import java.time.Instant

class FeedPagingTest {
    private fun entry(id: Int, updated: Long, rank: String, entity: String = "Activity") =
        """{"entity":"$entity","activity":{"id":$id},"cursorData":{"updated_at":$updated,"rank":$rank}}"""

    private fun page(vararg entries: String) =
        requireNotNull(FeedParser.parse("""{"entries":[${entries.joinToString()}],"pagination":{"hasMore":true}}""",
            FeedType.FOLLOWING, "17"))

    // Shape of flows_comments_feed_likes_photos, numbers changed: a club entry carries the smallest
    // updated_at, and JSON pages send ranks as doubles.
    @Test fun cursorTakesTheSmallestValuesOfAllEntries() {
        val first = page(entry(1, 900, "5000"), entry(0, 100, "4900", "Club"), entry(2, 800, "4800"), entry(3, 850, "4700"))
        assertEquals(Cursor("17", 100, 4700), first.next)
        assertEquals(3, first.workouts.size)
        val second = page(entry(4, 700, "4600.0"), entry(5, 650, "4500.0"))
        assertEquals(Position(650, 4500), second.workouts.last().position)
        assertEquals(Cursor("17", 100, 4500), first.append(second).next)
        assertEquals("$DASHBOARD/feed?feed_type=following&athlete_id=17&before=100&cursor=4500",
            ActivityApi.feedUrl(FeedType.FOLLOWING, first.append(second).next))
    }

    @Test fun onlyAnEmptyPageEndsTheFeed() {
        val first = page(entry(1, 900, "5000"))
        val clubs = page(entry(0, 50, "4000", "Club"))
        assertTrue(clubs.workouts.isEmpty())
        val moved = first.append(clubs)
        assertEquals(Cursor("17", 50, 4000), moved.next)
        assertNull(moved.append(page()).next)
        // The same page again moves nothing and would loop.
        assertNull(first.append(page(entry(1, 900, "5000"))).next)
    }

    @Test fun refreshKeepsOlderEntriesAndTakesNewVersions() {
        val loaded = page(entry(1, 900, "5000"), entry(2, 800, "4800"), entry(3, 700, "4600"))
            .append(page(entry(4, 600, "4400"), entry(5, 500, "4200")))
        val renamed = """{"entity":"Activity","activity":{"id":2,"activityName":"Новое"},
            "cursorData":{"updated_at":950,"rank":4800}}"""
        // Entry 1 was deleted, entry 6 is new, entry 2 changed its name.
        val fresh = page(entry(6, 990, "5100"), renamed, entry(3, 700, "4600"))
        val merged = loaded.refresh(fresh)
        assertEquals(listOf("6", "2", "3", "4", "5"), merged.workouts.map { it.id })
        assertEquals("Новое", merged.workouts[1].title)
        assertEquals(Cursor("17", 500, 4200), merged.next)
    }

    // my_activity pages carry no rank: the order falls back to updated_at.
    @Test fun refreshOfTheOwnFeedWithoutRanks() {
        val loaded = page(entry(1, 900, "null"), entry(2, 800, "null"))
            .append(page(entry(3, 700, "null"), entry(4, 600, "null")))
        assertEquals(Cursor("17", 600, null), loaded.next)
        val merged = loaded.refresh(page(entry(5, 950, "null"), entry(1, 900, "null"), entry(2, 800, "null")))
        assertEquals(listOf("5", "1", "2", "3", "4"), merged.workouts.map { it.id })
        assertEquals(Cursor("17", 600, null), merged.next)
    }

    @Test fun refreshWithoutOverlapReplaces() {
        val loaded = page(entry(1, 900, "5000"), entry(2, 800, "4800"))
        val fresh = page(entry(8, 990, "9100"), entry(7, 980, "9000"))
        assertEquals(fresh, loaded.refresh(fresh))
        val other = requireNotNull(FeedParser.parse("""{"entries":[${entry(1, 900, "5000")}]}""", FeedType.FOLLOWING, "18"))
        assertEquals(other, loaded.refresh(other))
    }

    @Test fun trimMovesTheCursorToTheKeptEntries() {
        val loaded = page(entry(1, 900, "5000"), entry(2, 100, "4800"), entry(3, 850, "4600"))
        assertEquals(Cursor("17", 900, 5000), loaded.trim(1).next)
        assertEquals(listOf("1", "3"), loaded.trim(10, since = 500).workouts.map { it.id })
        assertSame(loaded, loaded.trim(10))
    }

    @Test fun cacheKeepsEverythingTheCardsShow() {
        val dir = Files.createTempDirectory("feed").toFile()
        try {
            val cache = FeedCache(dir)
            val now = System.currentTimeMillis() / 1000
            val comment = Comment("5", "Ада", null, "@Бо привет", Instant.ofEpochSecond(now), 2, true,
                Person("9", "Ада", null), listOf(0..2))
            val workout = Workout("1", "Ада", "Утро", "Бег", "Сегодня", listOf(Metric("Дистанция", "5 км")), 3, 1,
                photos = listOf(Photo("https://example.org/p.jpg", 4, 3, video = true)), thread = listOf(comment),
                position = Position(now, 5000))
            val feed = Feed(listOf(workout), Cursor("17", now, 5000), athlete = "17",
                athleteStats = AthleteStats(9, false, 250))
            cache.write(FeedType.FOLLOWING, feed, 1234L + System.currentTimeMillis())
            val snapshot = requireNotNull(cache.read(FeedType.FOLLOWING))
            assertEquals(listOf(workout), snapshot.workouts)
            assertEquals(feed.next, snapshot.next)
            assertEquals("17", snapshot.athlete)
            assertEquals(feed.athleteStats, snapshot.athleteStats)
            assertNull(cache.read(FeedType.MINE))
            cache.clear()
            assertNull(cache.read(FeedType.FOLLOWING))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun cacheDropsMonthOldEntriesAndFiles() {
        val dir = Files.createTempDirectory("feed").toFile()
        try {
            val cache = FeedCache(dir)
            val now = System.currentTimeMillis()
            val month = FeedCache.KEEP / 1000
            val feed = page(entry(1, now / 1000, "5000"), entry(2, now / 1000 - month - 60, "4000"))
            cache.write(FeedType.FOLLOWING, feed, now)
            assertEquals(listOf("1"), cache.read(FeedType.FOLLOWING)!!.workouts.map { it.id })
            cache.write(FeedType.FOLLOWING, feed, now - FeedCache.KEEP - 1)
            assertNull(cache.read(FeedType.FOLLOWING))
            java.io.File(dir, "feed-following.json").writeText("""{"schema":1,"savedAt":$now,"workouts":[]}""")
            assertNull(cache.read(FeedType.FOLLOWING))
        } finally {
            dir.deleteRecursively()
        }
    }
}
