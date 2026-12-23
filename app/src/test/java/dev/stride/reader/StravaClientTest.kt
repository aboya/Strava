package dev.stride.reader

import dev.stride.reader.activity.ActivityFacts
import dev.stride.reader.activity.ActivityRecord
import dev.stride.reader.activity.ActivityTable
import dev.stride.reader.activity.MemoryActivityTable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class StravaClientTest {
    private class MapCookies : SessionCookies {
        // Parallel requests store cookies from several threads.
        val stored: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
        override var epoch = 0
        override var account = 0
        override fun get(url: String) = "_strava4_session=synthetic"
        override fun set(url: String, header: String) { stored += header }
    }

    private val seen = mutableListOf<Request>()
    private var answer: (Request) -> Pair<Int, String> = { 200 to "" }
    private var location: (Request) -> String? = { null }
    private val cookies = MapCookies()

    private fun page(token: String) = """<html><head><meta name="csrf-token" content="$token"></head><body></body></html>"""

    private val signIn = SignIn()
    private var table: ActivityTable = MemoryActivityTable()
    private val http = OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        synchronized(seen) { seen += request }
        val (code, body) = answer(request)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("synthetic")
            .header("Set-Cookie", "seen=1").apply { location(request)?.let { header("Location", it) } }
            .body(body.toResponseBody("text/html".toMediaType())).build()
    }.build()
    private val account by lazy { AccountSession(cookies, signIn, table, http = http) }

    @Test fun profilesSetTheHeadersOfTheWebsite() {
        val request = Request.Builder().url(ORIGIN).desktop(english = true).xhr(JS_ACCEPT)
            .from("$ORIGIN/clubs/1", origin = true).csrf("t").postJson("{}").build()
        assertEquals(RecaptchaMinter.DESKTOP_UA, request.header("User-Agent"))
        assertEquals("en-US", request.header("Accept-Language"))
        assertEquals(JS_ACCEPT, request.header("Accept"))
        assertEquals("XMLHttpRequest", request.header("X-Requested-With"))
        assertEquals("$ORIGIN/clubs/1", request.header("Referer"))
        assertEquals(ORIGIN, request.header("Origin"))
        assertEquals("t", request.header("X-CSRF-Token"))
        assertEquals("application/json", request.body!!.contentType().toString().substringBefore(';'))
        assertNull(Request.Builder().url(ORIGIN).from(ORIGIN).build().header("Origin"))
    }

    @Test fun anyHtmlPageRefreshesTheSessionToken() = runBlocking {
        answer = { 200 to page("first") }
        account.client.request("$ORIGIN/clubs/7")
        assertEquals("first", account.client.csrf.known?.token)
        assertEquals(listOf("seen=1"), cookies.stored)
        assertEquals("_strava4_session=synthetic", seen.single().header("Cookie"))
        answer = { 200 to """{"entries":[]}""" }
        account.client.request("$ORIGIN/frontend/athlete/notifications")
        assertEquals("first", account.client.csrf.known?.token)
    }

    @Test fun writesFetchTheDashboardTokenOnceAndRepeatAfterStaleToken() = runBlocking {
        var tokens = 0
        var writes = 0
        answer = { request ->
            when (request.url.encodedPath) {
                "/dashboard" -> 200 to page("token${++tokens}")
                else -> {
                    writes++
                    if (request.header("X-CSRF-Token") == "token1") 422 to "stale" else 200 to ""
                }
            }
        }
        account.clubs.kudoPost("5", "7")
        assertEquals(2, tokens)
        assertEquals(2, writes)
        val write = seen.last()
        assertEquals("POST", write.method)
        assertEquals("token2", write.header("X-CSRF-Token"))
        assertEquals("$ORIGIN/clubs/7/discussion", write.header("Referer"))
        assertEquals(ORIGIN, write.header("Origin"))

        // The token stays for the next write.
        account.clubs.kudoPost("6", "7")
        assertEquals(2, tokens)
    }

    @Test fun otherFailuresAreNotRepeated() = runBlocking {
        answer = { request -> if (request.url.encodedPath == "/dashboard") 200 to page("t") else 403 to "<h1>Forbidden</h1>" }
        val failure = assertThrows(HttpFailure::class.java) { runBlocking { account.clubs.kudoPost("5", "7") } }
        assertEquals(403, failure.status)
        assertEquals("Forbidden", failure.detail)
        assertEquals(2, seen.size)
    }

    @Test fun expiredSessionForgetsTheToken() = runBlocking {
        answer = { 200 to page("old") }
        account.client.request("$ORIGIN/clubs/7")
        answer = { 401 to "" }
        assertThrows(LoginRequired::class.java) { runBlocking { account.client.request("$ORIGIN/clubs/7") } }
        assertNull(account.client.csrf.known)
    }

    @Test fun refusedSessionIsReportedOnceForTheScreens() = runBlocking {
        answer = { 401 to "" }
        assertThrows(LoginRequired::class.java) { runBlocking { account.client.request("$ORIGIN/clubs/7") } }
        assertEquals(1, account.expired.value)
        // A renewed session is nobody's business.
        signIn.provider = { cookies.epoch++; answer = { 200 to page("new") }; true }
        account.client.request("$ORIGIN/clubs/7")
        assertEquals(1, account.expired.value)
        assertEquals("new", account.client.csrf.known?.token)
    }

    @Test fun tokenOfAnOlderSignInIsNotUsed() = runBlocking {
        answer = { 200 to page("old") }
        account.client.request("$ORIGIN/clubs/7")
        cookies.epoch++
        assertNull(account.client.csrf.known)
        answer = { 200 to page("fresh") }
        assertEquals("fresh", account.client.csrf.actions().token)
    }

    @Test fun accountsShareNothingInMemory() = runBlocking {
        account.avatars["5"] = "https://example.com/a.jpg"
        account.facts.record(listOf(ActivityFacts("42", true)))
        val next = AccountSession(cookies, signIn)
        assertNull(next.avatars["5"])
        assertNull(next.facts.get("42"))
        assertNull(next.feeds.ownerId)
    }

    private class CountingTable : ActivityTable {
        val table = MemoryActivityTable()
        var writes = 0
        override fun read(ids: Collection<Long>) = table.read(ids)
        override fun write(rows: List<ActivityRecord>) { writes++; table.write(rows) }
        override fun clear() = table.clear()
    }

    private val item = Workout.ref("42", mine = true)
    private val initial = Changes("Бег", "", "", "only_me", null, emptySet(), "Run")
    private val form = EditForm(initial, listOf("only_me"), listOf("Run"), listOf(Tag("Race", setOf("Run"))),
        listOf("_method" to "patch"))
    private val race = initial.copy(tags = setOf("Race"))

    @Test fun savedActivityRecordsTheRaceOnce() = runBlocking {
        val table = CountingTable()
        this@StravaClientTest.table = table
        answer = { 302 to "" }
        location = { "/activities/42" }
        account.activities.save(item, form, race)
        assertEquals(1, table.writes)
        assertEquals(setOf("42"), account.facts.races(listOf("42")))
        val write = seen.single()
        assertEquals("POST", write.method)
        assertEquals("$ORIGIN/activities/42/edit", write.header("Referer"))
        assertEquals(ORIGIN, write.header("Origin"))
        assertEquals(listOf("seen=1"), cookies.stored)
    }

    @Test fun refusedEditLeavesTheFactsAlone() {
        val table = CountingTable()
        this@StravaClientTest.table = table
        fun save() = runBlocking { account.activities.save(item, form, race) }
        // The form again, with an error in it.
        answer = { 200 to "<form></form>" }
        assertThrows(FormRejected::class.java) { save() }
        answer = { 302 to "" }
        for (target in listOf("https://example.com/activities/42", "/activities/43", "/activities/42/edit")) {
            location = { target }
            val failure = assertThrows(FormRejected::class.java) { save() }
            assertEquals(FailureKind.REJECTED, Failure.of(failure).kind)
        }
        location = { "/login" }
        assertThrows(LoginRequired::class.java) { save() }
        assertEquals(0, table.writes)
    }

    @Test fun redirectThatPreservesPostDoesNotConfirmSave() = runBlocking {
        val table = CountingTable()
        this@StravaClientTest.table = table
        location = { "/activities/42" }
        for (code in listOf(301, 303, 307, 308)) {
            answer = { code to "" }
            try {
                account.activities.save(item, form, race)
                fail("accepted $code")
            } catch (_: FormRejected) { }
        }
        assertEquals(4, seen.size)
        assertEquals(0, table.writes)
    }

    @Test fun pageCannotReassertACachedRaceFlag() = runBlocking {
        val table = CountingTable()
        this@StravaClientTest.table = table
        account.facts.record(listOf(ActivityFacts("42", true)))
        answer = { 200 to """<div class="activity-summary"><div class="activity-name">A</div></div>""" }
        assertNull(account.activities.details(item.copy(race = false)).reportedRace)
        assertEquals(true, account.facts.get("42")?.race)
        answer = { 200 to """<div class="activity-summary"><div class="activity-name">A</div></div>
            <script>pageView.activity().set({workout_type: 0})</script>""" }
        account.activities.details(item.copy(race = true))
        assertEquals(false, account.facts.get("42")?.race)
    }

    @Test fun plainRequestsRefuseRedirects() {
        answer = { 302 to "" }
        location = { "/clubs/8" }
        assertEquals(302, assertThrows(HttpFailure::class.java) {
            runBlocking { account.client.request("$ORIGIN/clubs/7") }
        }.status)
    }

    @Test fun parallelRequestsShareOneSignIn() = runBlocking {
        var logins = 0
        signIn.provider = { logins++; cookies.epoch++; true }
        answer = { if (cookies.epoch == 0) 401 to "" else 200 to "ok" }
        val bodies = List(4) { async(Dispatchers.IO) { account.client.request("$ORIGIN/clubs/7") } }.awaitAll()
        assertEquals(List(4) { "ok" }, bodies)
        assertEquals(1, logins)
    }

    @Test fun failedSignInIsNotRepeatedForTheSameSession() {
        var logins = 0
        signIn.provider = { logins++; false }
        answer = { 401 to "" }
        repeat(3) {
            assertThrows(LoginRequired::class.java) { runBlocking { account.client.request("$ORIGIN/clubs/7") } }
        }
        assertEquals(1, logins)
    }

    @Test fun answersOfThePreviousAccountAreDropped() {
        answer = { cookies.account++; 200 to "old" }
        assertThrows(StaleSession::class.java) { runBlocking { account.client.request("$ORIGIN/clubs/7") } }
        assertTrue(cookies.stored.isEmpty())
    }

    @Test fun failureDetailDropsTokensAndMarkup() {
        val detail = account.client.failureDetail("<html><title>Oops</title><h1>Bad ${"a".repeat(50)}</h1></html>")
        assertEquals("Oops | Bad …", detail)
    }

    @Test fun idsAreCheckedInOnePlace() {
        assertTrue(StravaIds.valid("18616189645"))
        assertTrue(!StravaIds.valid("0123") && !StravaIds.valid("1/2") && !StravaIds.valid(null))
        assertThrows(IllegalArgumentException::class.java) { StravaIds.check("1", "x") }
    }

    @Test fun weightedLruEvictsByWeight() {
        val lru = WeightedLru<String>(10) { it.length.toLong() }
        lru["a"] = "1234"
        lru["b"] = "1234"
        assertEquals("1234", lru["a"])
        lru["c"] = "1234"
        assertNull(lru["b"])
        assertEquals(8, lru.total)
        lru["big"] = "x".repeat(20)
        assertEquals(1, lru.size())
        assertEquals(20, lru.total)
    }
}
