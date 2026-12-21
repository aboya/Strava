package dev.stride.reader

import org.junit.Assert.*
import org.junit.Test

class NotificationsTest {
    @Test fun onlyAnotherAthletesAvatarHasItsOwnProfileAction() {
        val item = parseNotifications("""[
            {"category":"gave-kudos","text":"<strong>Alex</strong> liked <strong>Ride</strong>.",
             "icon":"https://phoots.strava.com/pictures/2/567/1/example.jpg",
             "actionable_link":"/activities/123"}
        ]""").single()
        assertEquals("567", item.avatarProfile("890")?.id)
        assertEquals("Alex", item.avatarProfile("890")?.name)
        assertNull(item.avatarProfile("567"))
        assertNull(item.avatarProfile(null))
        assertEquals("123", item.activityId)
    }

    @Test fun badgesAndUnknownImagesAreNotAthleteProfiles() {
        val items = parseNotifications("""[
            {"text":"Badge","icon":"https://phoots.strava.com/pictures/6/567/1/badge.jpg"},
            {"text":"Update","icon":"https://example.org/pictures/2/567/1/test.jpg"},
            {"text":"Ride","icon":"https://phoots.strava.com/pictures/2/unknown/1/test.jpg"},
            {"text":"No avatar"}
        ]""")
        assertTrue(items.all { it.avatarProfile("890") == null })
    }

    @Test fun keepsOrderAndConvertsMarkupAndDates() {
        val items = parseNotifications("""[
            {"id":1,"title":"New Kudos","text":"<strong>A &amp; B</strong> liked <strong>Ride</strong>.",
             "category":"gave-kudos","icon":"https://phoots.strava.com/test.jpg","read":false,
             "actionable_link":"/activities/123?source=example#comments","display_date":"Today at 9:05 AM"},
            {"id":2,"title":"Comment","read":true,"display_date":"Dec 1, 2026 at 3:08 PM",
             "actionable_link":"https://www.strava.com/activities/456"}
        ]""")
        assertEquals(listOf("123", "456"), items.map { it.activityId })
        assertTrue(items.first().unread)
        assertEquals("A & B liked Ride.", items.first().text)
        assertEquals("Сегодня · 09:05", items.first().date)
        assertFalse(items.last().unread)
        assertEquals("1 дек. 2026 · 15:08", items.last().date)
    }

    @Test fun preservesOtherMessagesWithoutOpeningExternalLinks() {
        val items = parseNotifications("""[
            null, {}, {"text":"Badge earned", "display_date":"вчера", "actionable_link":"https://example.org/activities/1"},
            {"title":"Challenge", "actionable_link":"/challenges/2"},
            {"title":"Update", "actionable_link":"/activities/12/edit"}
        ]""")
        assertEquals(3, items.size)
        assertEquals("вчера", items.first().date)
        assertTrue(items.all { it.activityId == null && !it.unread })
    }

    @Test fun emptyResponseIsDifferentFromUnrecognizedData() {
        assertTrue(parseNotifications("[]").isEmpty())
        assertThrows(IllegalArgumentException::class.java) { parseNotifications("""[{"other":1}]""") }
    }

    @Test fun commentMentionAndReactionNotificationsOpenComments() {
        val items = parseNotifications("""[
            {"category":"comment-mentioned","text":"<strong>User A</strong> mentioned you.",
             "icon":"https://phoots.strava.com/pictures/2/101/1/a.jpg",
             "actionable_link":"/activities/9001#comments","display_date":"Today at 9:05 AM"},
            {"category":"reaction-received","text":"<strong>User B</strong> liked your comment.",
             "icon":"https://phoots.strava.com/pictures/2/102/1/b.jpg",
             "actionable_link":"/activities/9001","display_date":"Today at 9:06 AM"},
            {"category":"comment-created","text":"<strong>User C</strong> commented.",
             "actionable_link":"/activities/9002#comments","display_date":"Today at 9:07 AM"},
            {"category":"gave-kudos","text":"<strong>User D</strong> gave kudos.",
             "actionable_link":"/activities/9003#kudos","display_date":"Today at 9:08 AM"},
            {"category":"activity-pushed","text":"Ready",
             "actionable_link":"/activities/9004","display_date":"Today at 9:09 AM"}
        ]""")
        assertEquals(listOf(true, true, true, false, false), items.map { it.opensComments })
        assertEquals("User A", items[0].avatarProfile("999")?.name)
        assertEquals("User B", items[1].avatarProfile("999")?.name)
    }
}
