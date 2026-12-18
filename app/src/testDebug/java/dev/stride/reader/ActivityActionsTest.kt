package dev.stride.reader

import dev.stride.reader.activity.ActivityActionParser
import org.junit.Assert.*
import org.junit.Test

class ActivityActionsTest {
    @Test
    fun parsesCsrfAndTruncateTokens() {
        val html = """
            <html>
              <head><meta name="csrf-token" content="meta_tok_123" /></head>
              <body>
                <form action="/activities/21389072693/truncate" method="post">
                  <input name="authenticity_token" type="hidden" value="form_tok_456" />
                </form>
              </body>
            </html>
        """.trimIndent()
        assertEquals("meta_tok_123", ActivityActionParser.parseCsrfToken(html))
        assertEquals("form_tok_456", ActivityActionParser.parseTruncateToken(html))
    }

    @Test
    fun buildsAndParsesMapVisibility() {
        val body = ActivityActionParser.buildStreamPrivacyBody(listOf(0..3, 203..207), 208)
        assertEquals("""{"sub_streams":[[0,3],[203,207]],"length":208}""", body)

        val streamsJson = """
            {
              "latlng": [[44.95, 34.10], [44.951, 34.101], [44.952, 34.102], [44.953, 34.103]],
              "distance": [0.0, 120.5, 245.0, 360.2],
              "privacy": [2, 0, 0, 2]
            }
        """.trimIndent()
        val parsed = ActivityActionParser.parseMapVisibility("csrf_abc", streamsJson)
        assertEquals(4, parsed.length)
        assertEquals(listOf(2, 0, 0, 2), parsed.privacy)
        assertNotNull(parsed.route)
    }

    @Test
    fun parsesEditorStreamsWithSpeedAltitudeAndHeartRate() {
        val streamsJson = """
            {
              "latlng": [[44.95, 34.10], [44.951, 34.101]],
              "time": [0, 10],
              "distance": [0.0, 30.0],
              "velocity_smooth": [0.0, 3.0],
              "altitude": [100.5, 102.0],
              "heartrate": [135, 148]
            }
        """.trimIndent()
        val parsed = ActivityActionParser.parseEditorStreams(streamsJson)
        assertEquals(2, parsed.points.size)
        assertEquals(listOf(0, 10), parsed.time)
        assertEquals(10.8, parsed.speedKmh[1], 0.01)
        assertEquals(102.0, parsed.altitude[1] ?: 0.0, 0.01)
        assertEquals(148, parsed.heartrate[1])
    }

    @Test
    fun buildsAndParsesSegmentCreationPayloads() {
        val html = """
            <html><body>
              <script id="__NEXT_DATA__" type="application/json">
                {"props":{"pageProps":{"startIndex":2,"endIndex":150,"id":"21389072693"}}}
              </script>
            </body></html>
        """.trimIndent()
        assertEquals(2 to 150, ActivityActionParser.parseNewSegmentRange(html))

        val checkBody = ActivityActionParser.buildCheckSegmentsBody("21389072693", 2, 150)
        assertTrue(checkBody.contains(""""identifier":"21389072693""""))
        assertTrue(checkBody.contains(""""startIndex":2"""))
        assertTrue(checkBody.contains(""""endIndex":150"""))

        val checkOk = ActivityActionParser.parseCheckSegmentsResponse("""{"checkSegments":[{"reason":null,"similarSegments":null}]}""")
        assertNull(checkOk.reason)
        assertFalse(checkOk.hasSimilar)

        val createBody = ActivityActionParser.buildCreateSegmentBody("21389072693", "Test Seg", 2, 150, "2925142")
        assertTrue(createBody.contains(""""name":"Test Seg""""))
        assertTrue(createBody.contains(""""restrictedToAthleteId":"2925142""""))

        val segId = ActivityActionParser.parseCreateSegmentResponse("""{"createSegments":{"segmentIds":["42652797"]}}""")
        assertEquals("42652797", segId)
        assertEquals("2925142", ActivityActionParser.parseCurrentAthleteId("""{"currentAthlete":{"id":2925142,"id_str":"2925142"}}"""))
        assertFalse(ActivityActionParser.parseTruncateStatus("""{"truncating":false}"""))
        assertTrue(ActivityActionParser.parseTruncateStatus("""{"truncating":true}"""))
    }
}
