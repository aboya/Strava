package dev.stride.reader

import dev.stride.reader.upload.TrackUploadParser
import dev.stride.reader.upload.UploadFile
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TrackUploadParserTest {
    @Test
    fun trackUploadCsrfMultipartAndResponses() {
        val html = """
            <html><head>
              <meta name="csrf-param" content="authenticity_token" />
              <meta name="csrf-token" content="token-abc-123" />
            </head><body>
              <form action="/upload/files" method="POST">
                <input name="authenticity_token" type="hidden" value="form-fallback-token" />
              </form>
            </body></html>
        """.trimIndent()
        assertEquals("token-abc-123", TrackUploadParser.parseCsrfToken(html))

        val formOnlyHtml = """
            <html><body>
              <form action="/upload/files" method="POST">
                <input name="authenticity_token" type="hidden" value="form-fallback-token" />
              </form>
            </body></html>
        """.trimIndent()
        assertEquals("form-fallback-token", TrackUploadParser.parseCsrfToken(formOnlyHtml))

        val payload = byteArrayOf(0x0E, 0x10, 0x2E, 0x46, 0x49, 0x54)
        val body = TrackUploadParser.buildUploadBody("token-abc-123", UploadFile("1", "sample.fit", payload.size.toLong()) { payload.inputStream() })
        val buf = Buffer()
        body.writeTo(buf)
        val rawBody = buf.readUtf8()
        assertTrue(rawBody.contains("name=\"_method\""))
        assertTrue(rawBody.contains("name=\"authenticity_token\""))
        assertTrue(rawBody.contains("token-abc-123"))
        assertTrue(rawBody.contains("name=\"files[]\"; filename=\"sample.fit\""))
        assertTrue(rawBody.contains("Content-Type: application/octet-stream"))

        val initialJson = """[{"id":1001,"id_str":"1001","name":null,"progress":0,"workflow":"new","start_date":null,"error":null}]"""
        val initial = TrackUploadParser.parseUploadResponse(initialJson)
        assertEquals("1001", initial.uploadId)
        assertEquals("new", initial.workflow)
        assertEquals(0, initial.progress)
        assertNull(initial.activity)

        val successJson = """
            [{"id":1001,"id_str":"1001","workflow":"success","progress":100,
              "activity":{"id":9002,"id_str":"9002","name":"Morning Run","type":"Run","display_type":"Run",
              "activity_url":"https://www.strava.com/activities/9002"}}]
        """.trimIndent()
        val done = TrackUploadParser.parseProgressResponse(successJson)
        assertEquals("success", done.workflow)
        assertEquals(100, done.progress)
        assertNotNull(done.activity)
        assertEquals("9002", done.activity!!.activityId)
        assertEquals("Morning Run", done.activity!!.activityName)
        assertEquals("Run", done.activity!!.activityType)

        val dupJson = """
            [{"id":1001,"id_str":"1001","workflow":"error","progress":100,
              "error":"Duplicate of existing activity","duplicate_name":"Old Run",
              "duplicate_url":"https://www.strava.com/activities/123"}]
        """.trimIndent()
        val dup = TrackUploadParser.parseProgressResponse(dupJson)
        assertEquals("error", dup.workflow)
        assertEquals("Duplicate of existing activity (Old Run)", TrackUploadParser.formatFailure(dup))

        val emptyJson = """[{"id":1001,"id_str":"1001","workflow":"empty","progress":100}]"""
        val empty = TrackUploadParser.parseProgressResponse(emptyJson)
        assertEquals("Файл трека пустой", TrackUploadParser.formatFailure(empty))
    }
}
