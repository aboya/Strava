package dev.stride.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class FailureTest {
    @Test fun kindsKeepTheReasonWithoutSiteText() {
        assertEquals("Требуется вход", Failure.of(LoginRequired()).message)
        assertEquals("HTTP 422", Failure.of(HttpFailure(422, "secret page text")).message)
        assertEquals(mapOf("kind" to "http", "status" to 422, "parser" to null, "reason" to null),
            Failure.of(HttpFailure(422, "secret page text")).report())
        assertEquals("Ошибка сети", Failure.of(java.net.SocketTimeoutException()).message)
        assertEquals("Strava изменила страницу (feed)", Failure.of(MarkupError("feed", "no entries")).message)
        assertEquals("Неизвестный формат данных", Failure.of(IllegalStateException("x")).message)
        assertEquals("IllegalStateException", Failure.of(IllegalStateException("x")).reason)
    }

    @Test fun markupNamesTheParser() {
        val error = assertThrows(MarkupError::class.java) { markup("club") { error("broken") } }
        assertEquals("club", error.parser)
        assertEquals("IllegalStateException", error.reason)
        // An inner, more precise name wins.
        val inner = assertThrows(MarkupError::class.java) { markup("feed") { throw MarkupError("feed.entry") } }
        assertEquals("feed.entry", inner.parser)
    }

    private fun dashboard(entries: String) = """
        <html><head><meta name="csrf" content="synthetic"></head>
        <script id="__NEXT_DATA__">{"props":{"pageProps":{"dashboardData":{
          "feedType":"following","feed":{"entries":[$entries]}}}}}</script></html>
    """

    @Test fun skippedRowsAreCountedNotLost() {
        val issues = MarkupIssues()
        val rows = listOf("1", "x", "3").mapNotNull { issues.row("feed.entry") { it.toInt() } }
        assertEquals(listOf(1, 3), rows)
        assertEquals(listOf(MarkupIssue("feed.entry", "NumberFormatException")), issues.items)
        assertEquals(mapOf("feed.entry: NumberFormatException" to 1), issues.items.report())

        val good = """{"entity":"Activity","cursorData":{"updated_at":100,"rank":5},"activity":{"id":12,"type":"Run"}}"""
        val feed = FeedParser.read(dashboard(good)).copy(skipped = issues.items)
        assertEquals(listOf("12"), feed.workouts.map { it.id })
        // Appending keeps the count of both pages.
        assertEquals(2, feed.append(feed.copy(workouts = emptyList())).skipped.size)
        assertEquals("\nНе удалось разобрать записей: 1", skippedNote(feed.skipped))
        assertEquals("", skippedNote(emptyList()))
    }

    @Test fun feedNamesWhatIsMissing() {
        assertEquals("no dashboardData", assertThrows(MarkupError::class.java) { FeedParser.read("<html></html>") }.reason)
        assertEquals("feedType", assertThrows(MarkupError::class.java) {
            FeedParser.read(dashboard(""), FeedType.MINE)
        }.reason)
        assertNull(FeedParser.parse("<html></html>"))
        assertEquals(0, FeedParser.read(dashboard("")).workouts.size)
    }
}
