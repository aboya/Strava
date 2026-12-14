package dev.stride.reader

import com.google.gson.JsonParser
import org.junit.Assert.*
import org.junit.Test

class MediaTest {
    private val cdn = "https://d35tn3x5zm6xrc.cloudfront.net/sample"
    private val video = """{"media_type":2,"large":"$cdn/poster.jpg","thumbnail":"$cdn/small.jpg",
        "video":"$cdn/playlist.m3u8","activity_id_str":"12"}"""
    private val photo = """{"media_type":1,"large":"$cdn/photo.jpg","video":null}"""
    private val media = """<div data-react-class="MediaThumbnailList"
        data-react-props='{"items":[$photo,$video,$photo,null]}'></div>"""
    private val summary = """<div class="activity-summary"><h1 class="activity-name">Test</h1></div>"""
    private val workout = Workout("12", "A", "Test", "Run", "", emptyList(), 0, 0)

    @Test fun feedProfileAndActivityKeepTheSameVideosAndPhotoOrder() {
        val feed = FeedParser.workout(JsonParser.parseString(
            """{"mapAndPhotos":{"photoList":[$photo,$video]}}""").asJsonObject)
        val profile = AthleteParser.overview(
            """<div class="profile-heading"><h1 class="athlete-name">A</h1></div>$media""", "8")
        val details = WorkoutHtml.details(summary + media, workout).workout
        assertEquals(2, feed.photos.size)
        assertFalse(feed.photos.first().video)
        val clip = feed.photos.last()
        assertTrue(clip.video)
        assertEquals("$cdn/poster.jpg", clip.url)
        assertEquals("$cdn/small.jpg", clip.thumbnail)
        assertEquals("$cdn/playlist.m3u8", clip.videoUrl)
        assertEquals(feed.photos, profile.photos)
        assertEquals("12", profile.photoWorkouts[clip.url]?.id)
        assertEquals(feed.photos, details.photos)
    }

    @Test fun missingOrBrokenActivityGalleryPreservesFeedPhotos() {
        val fromFeed = workout.copy(photos = listOf(Photo.parse(JsonParser.parseString(video))!!))
        assertEquals(fromFeed.photos, WorkoutHtml.details(summary, fromFeed).workout.photos)
        val broken = """<div data-react-class="MediaThumbnailList" data-react-props='{"items":42}'></div>"""
        assertEquals(fromFeed.photos, WorkoutHtml.details(summary + broken, fromFeed).workout.photos)
        assertTrue(WorkoutHtml.details(summary, workout).workout.photos.isEmpty())
    }

    @Test fun missingOrUntrustedVideoLinksLeaveOnlyThePoster() {
        for (link in listOf("", "http://d35tn3x5zm6xrc.cloudfront.net/a.m3u8", "https://example.org/a.m3u8")) {
            val clip = Photo.parse(JsonParser.parseString(video.replace("$cdn/playlist.m3u8", link)))!!
            assertTrue(clip.video)
            assertNull(clip.videoUrl)
        }
    }
}
