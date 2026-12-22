package dev.stride.reader

import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StravaClientTest {
    private class MapCookies : SessionCookies {
        val stored = mutableListOf<String>()
        override fun get(url: String) = "_strava4_session=synthetic"
        override fun set(url: String, header: String) { stored += header }
    }

    private val seen = mutableListOf<Request>()
    private var answer: (Request) -> Pair<Int, String> = { 200 to "" }
    private val cookies = MapCookies()
    private val previous = StravaClient.cookies

    private fun page(token: String) = """<html><head><meta name="csrf-token" content="$token"></head><body></body></html>"""

    @Before fun setUp() {
        Csrf.forget()
        StravaClient.cookies = cookies
        StravaClient.testClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            synchronized(seen) { seen += request }
            val (code, body) = answer(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("synthetic")
                .header("Set-Cookie", "seen=1")
                .body(body.toResponseBody("text/html".toMediaType())).build()
        }.build()
    }

    @After fun tearDown() {
        StravaClient.testClient = null
        StravaClient.cookies = previous
        Csrf.forget()
    }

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
        StravaClient.request("$ORIGIN/clubs/7")
        assertEquals("first", Csrf.known?.token)
        assertEquals(listOf("seen=1"), cookies.stored)
        assertEquals("_strava4_session=synthetic", seen.single().header("Cookie"))
        answer = { 200 to """{"entries":[]}""" }
        StravaClient.request("$ORIGIN/frontend/athlete/notifications")
        assertEquals("first", Csrf.known?.token)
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
        ClubApi.kudoPost("5", "7")
        assertEquals(2, tokens)
        assertEquals(2, writes)
        val write = seen.last()
        assertEquals("POST", write.method)
        assertEquals("token2", write.header("X-CSRF-Token"))
        assertEquals("$ORIGIN/clubs/7/discussion", write.header("Referer"))
        assertEquals(ORIGIN, write.header("Origin"))

        // The token stays for the next write.
        ClubApi.kudoPost("6", "7")
        assertEquals(2, tokens)
    }

    @Test fun otherFailuresAreNotRepeated() = runBlocking {
        answer = { request -> if (request.url.encodedPath == "/dashboard") 200 to page("t") else 403 to "<h1>Forbidden</h1>" }
        val failure = assertThrows(HttpFailure::class.java) { runBlocking { ClubApi.kudoPost("5", "7") } }
        assertEquals(403, failure.status)
        assertEquals("Forbidden", failure.detail)
        assertEquals(2, seen.size)
    }

    @Test fun expiredSessionForgetsTheToken() = runBlocking {
        answer = { 200 to page("old") }
        StravaClient.request("$ORIGIN/clubs/7")
        answer = { 401 to "" }
        assertThrows(LoginRequired::class.java) { runBlocking { StravaClient.request("$ORIGIN/clubs/7") } }
        assertNull(Csrf.known)
    }

    @Test fun failureDetailDropsTokensAndMarkup() {
        val detail = StravaClient.failureDetail("<html><title>Oops</title><h1>Bad ${"a".repeat(50)}</h1></html>")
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
