package dev.stride.reader

import com.google.gson.JsonParser
import dev.stride.reader.library.writeLegacyDownload
import dev.stride.reader.segment.SegmentStars
import dev.stride.reader.workout.points
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import okhttp3.FormBody
import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class MediaAndStarsTest {
    private val first = "11111111-1111-4111-8111-111111111111"
    private val second = "22222222-2222-4222-8222-222222222222"

    @Test fun captionsUnescapeOnceAndOnlyOwnerCanWrite() {
        fun parse(viewer: Int, editable: Boolean) = requireNotNull(Photo.parse(JsonParser.parseString("""
            {"large":"https://sport-image.strava.com/x","photo_id":"$first","owner_id":7,"viewing_athlete_id":$viewer,
             "editable":$editable,"media_type":2,"caption_escaped":"A &amp; B &lt;3 &amp;amp;","activity_id_str":"5"}
        """)))
        val mine = parse(7, true)
        assertEquals("A & B <3 &amp;", mine.caption)
        assertEquals("/media/2/$first/add_caption", mine.captionPath())
        assertEquals("/media/1/$first/add_caption", mine.copy(video = false).captionPath())
        val text = "a\"\nб"
        assertEquals(text, JsonParser.parseString(captionBody(text)).asJsonObject["caption"].asString)
        assertEquals("", JsonParser.parseString(captionBody("")).asJsonObject["caption"].asString)
        assertFalse(parse(7, false).editable)
        assertThrows(IllegalArgumentException::class.java) { parse(8, true).captionPath() }
    }

    @Test fun editingPreservesPrimaryAndRemovesOnlySelectedFiles() {
        val data = JsonParser.parseString("""{"athleteId":5,"activityId":7,"defaultPhotoId":"$second","media":[
            {"unique_id":"$first","athlete_id":5,"media_type":1,"caption":"one & two"},
            {"unique_id":"$second","athlete_id":5,"media_type":2,"caption":null}]}""").asJsonObject
        val form = MediaForm.parse(data, "7", "5")
        fun fields(items: List<EditMedia>): Map<String,String> {
            val body = FormBody.Builder().also { form.append(it, items) }.build()
            return (0 until body.size).associate { body.name(it) to body.value(it) }
        }
        val original = fields(form.entries)
        assertEquals(second, original["default_photo_id"])
        assertEquals("1", original["photos[$second][rank]"])
        assertEquals("2", original["photos[$second][media_type]"])
        assertEquals("one & two", original["photos[$first][caption]"])
        val removed = fields(form.entries.drop(1))
        assertEquals("0", removed["photos[$second][rank]"])
        assertTrue(removed.keys.none { first in it })
        assertEquals(first, fields(form.entries.take(1))["default_photo_id"])
        assertEquals(mapOf("default_photo_id" to ""), fields(emptyList()))
        assertThrows(IllegalArgumentException::class.java) { MediaForm.parse(data, "8", "5") }
        assertThrows(IllegalArgumentException::class.java) { MediaForm.parse(data, "7", "6") }
    }

    @Test fun retrySendsOnlyUnfinishedFiles() = runBlocking {
        val uploads = MediaUploads()
        val entries = listOf(EditMedia(first, 1, local = "image"), EditMedia(second, 2, local = "video"))
        val calls = mutableListOf<Int>()
        try {
            uploads.prepare(entries) { item, index, total ->
                calls.add(item.type)
                assertEquals(2, total)
                if (index == 2) throw HttpFailure(500)
            }
            fail()
        } catch (_: HttpFailure) {
            // Retry the same draft.
        }
        uploads.prepare(entries) { item, index, total ->
            assertEquals(1, total)
            assertEquals(1, index)
            calls.add(item.type)
        }
        uploads.prepare(entries) { _, _, _ -> fail() }
        assertEquals(listOf(1, 2, 2), calls)
    }

    @Test fun uploadUsesOnlyTheExpectedDestinationAndMediaKind() {
        val metadata = JsonParser.parseString(EditMedia(first, 2, takenAt = 123).metadata(5)).asJsonObject
        assertEquals(2, metadata["media_type"].asInt)
        assertEquals(first, metadata["uuid"].asString)
        assertTrue(metadata["location"].isJsonNull)
        val host = "strava-photo-uploads-prod.s3-accelerate.amazonaws.com"
        val body = """{"uri":"https://$host/example","method":"PUT","header":{"Host":"$host","Content-Type":"image/jpeg"}}"""
        assertEquals(host, UploadTarget.parse(body, 1).url.host)
        assertThrows(IllegalArgumentException::class.java) { UploadTarget.parse(body, 2) }
        assertThrows(IllegalArgumentException::class.java) { UploadTarget.parse(body.replace(host, "example.org"), 1) }
        assertThrows(IllegalArgumentException::class.java) { UploadTarget.parse(body.replace("https:", "http:"), 1) }
    }

    // A photo used to go out at 2048 px and q94 whatever the metadata response allowed.
    @Test fun photoStaysWithinTheMetadataLimit() {
        val host = "strava-photo-uploads-prod.s3-accelerate.amazonaws.com"
        fun target(limit: String) = UploadTarget.parse(
            """{"uri":"https://$host/x.jpg","method":"PUT","max_size":$limit,"header":{"Host":"$host","Content-Type":"image/jpeg"}}""", 1)
        assertEquals(1600, target("1600").photoEdge)
        assertEquals(1600 * 1024L, target("1600").photoBytes)
        assertEquals(1200, target("1200").photoEdge)
        assertEquals(1600, target("4000").photoEdge)
        // Missing or nonsense values fall back to the value the site sends.
        assertEquals(1600, target("\"x\"").photoEdge)
        assertEquals(1600, target("10").photoEdge)
        assertTrue(jpegQualities().zipWithNext().all { (a, b) -> a > b })
        assertTrue(jpegQualities().first() < 94)
    }

    @Test fun starChangesAreSharedAndFailureRollsBack() = runBlocking {
        val ack = CompletableDeferred<Unit>()
        var requests = 0
        var errors = 0
        val stars = SegmentStars(this, { setOf("7") }, { id, star ->
            requests++
            assertEquals("7", id)
            if (star) throw HttpFailure(403)
            ack.await()
        }, { errors++ })
        stars.ensureLoaded()
        yield()
        assertEquals(true, stars.value("7", false))
        stars.toggle("7", false)
        stars.toggle("7", true)
        assertTrue(stars.busy("7"))
        assertEquals(false, stars.value("7", true))
        ack.complete(Unit)
        yield()
        assertEquals(1, requests)
        assertEquals(1, stars.revision)
        val row = SavedSegment("7", "Hill", "Run", "", "", "", "")
        assertTrue(stars.retained(listOf(row)).isEmpty())
        assertFalse(stars.missingAdditions(emptyList()))
        stars.toggle("7", true)
        yield()
        assertEquals(false, stars.value("7", null))
        assertEquals(1, stars.revision)
        assertEquals(1, errors)
        assertFalse(stars.busy("7"))
    }

    @Test fun starWireFormat() {
        assertEquals(setOf("7", "8"), starredIds("""{"me":{"starredSegmentIds":["7","8"]}}"""))
        assertEquals("""{"segmentId":7,"star":false}""", starBody("7", false))
        assertThrows(IllegalArgumentException::class.java) { starBody("bad", true) }
    }

    @Test fun preservesOriginalRouteGpxAndRejectsBadResponses() {
        val xml = """<gpx xmlns="http://www.topografix.com/GPX/1/1"><trk><name>A &amp; Б</name><trkseg>
            <trkpt lat="1" lon="2"><ele>47</ele></trkpt><trkpt lat="2" lon="3"/></trkseg></trk></gpx>"""
        val gpx = RouteGpx(xml)
        assertEquals(2, gpx.points)
        val directory = Files.createTempDirectory("route-test").toFile()
        try {
            val file = writeLegacyDownload(directory, "Test") { it.write(gpx.xml) }
            assertEquals(xml, file.readText())
            file.delete()
        } finally {
            directory.delete()
        }
        assertThrows(IllegalArgumentException::class.java) { RouteGpx("<html/>") }
        assertThrows(IllegalArgumentException::class.java) { RouteGpx("<gpx/>") }
        assertThrows(IllegalArgumentException::class.java) { RouteGpx(xml.replace("lat=\"1\"", "lat=\"91\"")) }
        assertThrows(IllegalArgumentException::class.java) { RouteGpx("<!DOCTYPE gpx>$xml") }
    }
}
