package dev.stride.reader

import dev.stride.reader.feed.FeedCache
import dev.stride.reader.feed.FeedStore
import okhttp3.Cookie
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CookieStoreTest {
    private val tiles = "https://content-a.strava.com/tile"

    @Test fun domainPathAndExpiryDecideWhereACookieGoes() {
        var now = System.currentTimeMillis()
        val store = CookieStore(now = { now })
        store.set(ORIGIN, "$SESSION_COOKIE=a; Domain=.strava.com; Path=/; Secure")
        store.set(ORIGIN, "local=b; Path=/clubs; Max-Age=60")
        assertEquals("$SESSION_COOKIE=a", store.get(tiles))
        assertEquals("local=b; $SESSION_COOKIE=a", store.get("$ORIGIN/clubs/1"))
        assertNull(store.get("https://dgalywyr863hv.cloudfront.net/picture.jpg"))
        now += 120_000
        assertEquals("$SESSION_COOKIE=a", store.get("$ORIGIN/clubs/1"))
        store.set(ORIGIN, "$SESSION_COOKIE=; Domain=.strava.com; Path=/; Max-Age=0")
        assertNull(store.get(ORIGIN))
    }

    @Test fun importNeedsASessionAndGivesWayToTheFirstRealCookie() {
        val store = CookieStore()
        assertFalse(store.import(mapOf(ORIGIN to "sp=1", tiles to null)))
        assertEquals(0, store.account)
        assertTrue(store.import(mapOf(ORIGIN to "sp=1; $SESSION_COOKIE=a=b", tiles to "$SESSION_COOKIE=a=b; sig=2")))
        assertEquals(1, store.account)
        assertEquals("sp=1; $SESSION_COOKIE=a=b; sig=2", store.get(tiles))
        store.set(ORIGIN, "$SESSION_COOKIE=c; Path=/; HttpOnly")
        assertEquals("sp=1; sig=2; $SESSION_COOKIE=c", store.get(ORIGIN))
        assertEquals("sp=1; sig=2", store.get(tiles))
    }

    @Test fun savedStoreComesBackWhole() {
        var changes = 0
        val store = CookieStore(changed = { changes++ })
        store.import(mapOf(ORIGIN to "$SESSION_COOKIE=a; sp=1"))
        store.set(ORIGIN, "host=1; Path=/clubs")
        assertEquals(2, changes)
        val copy = CookieStore(load = store::encode)
        assertEquals(store.get("$ORIGIN/clubs/2"), copy.get("$ORIGIN/clubs/2"))
        assertEquals(store.encode(), copy.encode())
        copy.set(ORIGIN, "sp=2; Domain=strava.com; Path=/")
        assertEquals("$SESSION_COOKIE=a; sp=2", copy.get(ORIGIN))
    }

    @Test fun onlyASnapshotBoundToTheCurrentLoginCanBeRestored() = kotlinx.coroutines.runBlocking {
        val dir = java.nio.file.Files.createTempDirectory("feed-owner").toFile()
        val cache = FeedCache(dir)
        try {
            val store = CookieStore()
            store.bindOwner("42")
            val restored = CookieStore(load = store::encode)
            val feeds = FeedStore(this, cache, session = restored)
            cache.write(FeedType.FOLLOWING, Feed(emptyList(), athlete = "42"), System.currentTimeMillis())
            cache.write(FeedType.MINE, Feed(emptyList(), athlete = "43"), System.currentTimeMillis())
            assertTrue(feeds.restore(FeedType.FOLLOWING))
            assertFalse(feeds.restore(FeedType.MINE))
            assertEquals("42", feeds.ownerId)
            restored.replace(emptyList(), sameAccount = true)
            assertEquals("42", restored.owner)
            restored.clear()
            assertNull(restored.owner)
            assertFalse(FeedStore(this, cache, session = restored).restore(FeedType.FOLLOWING))
            org.junit.Assert.assertThrows(StaleSession::class.java) {
                restored.replace(emptyList(), sameAccount = true, expectedAccount = 0)
            }
        } finally {
            cache.clear()
            dir.delete()
        }
        Unit
    }

    @Test fun signOutAndANewLoginStartANewAccount() {
        val store = CookieStore()
        val fresh = listOf(Cookie.parse(ORIGIN.toHttpUrl(), "$SESSION_COOKIE=n; Path=/")!!)
        store.replace(fresh, sameAccount = true)
        assertEquals(1 to 0, store.epoch to store.account)
        store.replace(fresh, sameAccount = false)
        store.clear()
        assertEquals(3 to 2, store.epoch to store.account)
        assertNull(store.get(ORIGIN))
    }
}
