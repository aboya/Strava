package dev.stride.reader

import com.google.gson.JsonParser
import dev.stride.reader.athlete.activeMentionQuery
import dev.stride.reader.athlete.filterMentionMatches
import okhttp3.Request
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant

class PeopleTest {
    @Test fun likersKeepFollowStateAndDropInvalidRows() {
        val people = parseLikers("""{"is_owner":false,"kudosable":false,"athletes":[
            {"id":11,"name":"Тест Один","avatar_url":"https://example.org/1.jpg","location":"Город","is_following":true},
            {"id":"12","name":"Тест Два","avatar_url":"","location":"","is_private":true,"is_following":false},
            {"id":"x","name":"Нет"},{"id":13,"name":""},{"id":11,"name":"Повтор"}]}""")
        assertEquals(listOf("11", "12"), people.map { it.id })
        assertEquals(true, people[0].following)
        assertEquals("https://www.strava.com/athletes/12", people[1].url)
        assertNull(people[1].avatar)
        assertTrue(people[1].private)
        assertEquals(1, parseLikers("""{"athletes":[{"id":5,"name":"А"}],"reaction_count":1}""").size)
    }

    @Test fun likeSourcesUseObservedPaths() {
        assertEquals("/feed/activity/42/kudos", LikeSource.Activity("42").path)
        assertEquals("/comments/7/reactions", LikeSource.Reply("7").path)
        assertThrows(IllegalArgumentException::class.java) { LikeSource.Activity("../1") }
        assertThrows(IllegalArgumentException::class.java) { Person("1/2", "А", null) }
    }

    @Test fun commentMentionsTimeAndAuthor() {
        val comment = Comment.parse(JsonParser.parseString("""{"comment_id":9,
            "comment":"<a href=\"https://www.strava.com/athletes/3\" class=\"mention\">Тест Три</a> привет &amp; пока",
            "timestamp":"<time class=\"timeago\" datetime=\"2026-01-02T03:04:05Z\">January 2, 2026</time>",
            "athlete":{"id":4,"name":"Автор","avatar_url":"a"},
            "reactions_summary":{"reaction_count":2,"has_reacted":true}}"""))!!
        assertEquals("Тест Три привет & пока", comment.text)
        assertEquals(listOf(0..7), comment.mentions)
        assertEquals(Instant.parse("2026-01-02T03:04:05Z"), comment.posted)
        assertEquals("4", comment.athlete?.id)
        assertNull(comment.athlete?.following)
        val plain = Comment.parse(JsonParser.parseString("""{"comment_id":1,"comment":"<3 ok","athlete":{"name":"Б"}}"""))!!
        assertEquals("<3 ok", plain.text)
        assertNull(plain.athlete)
        assertNull(plain.posted)
    }

    @Test fun russianRelativeTime() {
        val now = Instant.parse("2026-12-13T12:00:00Z")
        assertEquals("только что", ago(now.minusSeconds(30), now))
        assertEquals("1 минуту назад", ago(now.minusSeconds(60), now))
        assertEquals("22 минуты назад", ago(now.minusSeconds(22 * 60), now))
        assertEquals("11 часов назад", ago(now.minusSeconds(11 * 3600), now))
        assertEquals("3 часа назад", ago(now.minusSeconds(3 * 3600), now))
        assertEquals("5 дней назад", ago(now.minusSeconds(5 * 86400), now))
        assertEquals("21 подписчик", quantity(21, "подписчик", "подписчика", "подписчиков"))
        assertEquals("112 подписчиков", quantity(112, "подписчик", "подписчика", "подписчиков"))
    }

    @Test fun athletePageAcceptsOnlyItsOwnCounters() {
        val page = parseAthletePage("""<html><head>
            <meta property="og:title" content="Тест Профиль | Strava">
            <meta property="og:image" content="https://dgalywyr863hv.cloudfront.net/pictures/athletes/77/1/large.jpg">
            </head><body>
            <a href="/athletes/1/follows?type=followers">Подписчики 999</a>
            <div class="profile-heading"><div class="location">Город</div></div>
            <a href="/athletes/77/follows?type=followers">Followers 1,234</a>
            <a href="/athletes/77/follows?type=following">Following 56</a>
            </body></html>""", "77")
        assertEquals(AthletePage("Тест Профиль", "https://dgalywyr863hv.cloudfront.net/pictures/athletes/77/1/large.jpg",
            "Город", null, 1234, 56), page)
        assertTrue(parseAthletePage("<html></html>", "77").empty)
    }

    @Test fun readRequestsCarryPageToken() {
        val actions = FeedActions.fromPage("""<html><head><meta name="csrf" content="synthetic"></head></html>""")!!
        val request = Request.Builder().url("$ORIGIN/feed/activity/1/kudos").apply { actions.read(this) }.build()
        assertEquals("GET", request.method)
        assertEquals("synthetic", request.header("X-CSRF-Token"))
        assertEquals("XMLHttpRequest", request.header("X-Requested-With"))
    }

    @Test fun postedCommentResponseIsConfirmed() {
        val item = Workout("5", "А", "Пробежка", "Бег", "", emptyList(), 0, 0, commentsEnabled = true)
        assertEquals("/feed/activity/5/comment", SocialAction.Write("test").path(item))
        val result = SocialAction.Write("test").confirmed(item, """{"comment_id":77,
            "comment":[{"type":"raw_token","text":"test"}],"deletable":true,
            "timestamp":"<time class=\"timeago\" datetime=\"2026-12-13T14:44:02Z\">December 13, 2026</time>",
            "athlete":{"id":9,"id_str":"9","name":"Тест","avatar_url":"","is_following":true}}""")
        assertEquals(1, result.comments)
        assertEquals("test", result.thread.single().text)
        assertEquals("9", result.thread.single().athlete?.id)
        val request = Request.Builder().url("$ORIGIN/feed/activity/5/comment").apply {
            FeedActions.fromPage("""<html><head><meta name="csrf" content="synthetic"></head></html>""")!!
                .prepare(this, SocialAction.Write(" test "))
        }.build()
        assertEquals("POST", request.method)
        assertEquals("application/json, text/plain, */*", request.header("Accept"))
        val buffer = okio.Buffer().also { request.body!!.writeTo(it) }
        assertEquals("""{"comment":"test"}""", buffer.readUtf8())
    }

    @Test fun photosAcceptOnlyPublicPictureHosts() {
        val photo = Photo.parse(JsonParser.parseString("""{"media_type":1,
            "large":"https://dgtzuqphqg23d.cloudfront.net/x-2048x1365.jpg",
            "dimensions":{"large":{"width":2048,"height":1365}}}"""))!!
        assertEquals(2048, photo.width)
        assertFalse(photo.video)
        assertTrue(Photo.parse(JsonParser.parseString("""{"media_type":2,
            "large":"https://d35tn3x5zm6xrc.cloudfront.net/v/thumbnails/v_1080x1920.jpg"}"""))!!.video)
        assertNull(Photo.parse(JsonParser.parseString("""{"large":"https://example.org/x.jpg"}""")))
        assertNull(Photo.parse(JsonParser.parseString("""{"large":"https://dgtzuqphqg23d.cloudfront.net:8443/x.jpg"}""")))
        assertNull(Photo.parse(JsonParser.parseString("""{"large":"http://dgtzuqphqg23d.cloudfront.net/x.jpg"}""")))
    }

    @Test fun mentionQueryAndFilterKeepAllMatchesForScrolling() {
        assertNull(activeMentionQuery("привет"))
        assertNull(activeMentionQuery("mail@example.com"))
        assertNull(activeMentionQuery("@Иван\nпривет"))
        assertEquals("", activeMentionQuery("@"))
        assertEquals("ив", activeMentionQuery("Привет, @ив"))

        val people = (1..12).map { MentionEntity("athletes/$it", "Участник $it", null, "") }
        assertTrue(filterMentionMatches(people, null).isEmpty())
        assertEquals(12, filterMentionMatches(people, "").size)
        assertEquals(listOf("athletes/1", "athletes/10", "athletes/11", "athletes/12"),
            filterMentionMatches(people, "участник 1").map { it.id })
    }

    @Test fun followActionStatesAndApiResponsesAreParsed() {
        val followingPage = parseAthletePage("""<html><body>
            <div class="profile-heading">
              <div class="follow-action" data-athlete-id="77" data-requires-approval="false">
                <button class="primary button fixed-small unfollow" data-follow="555123" data-state="unfollow">Following</button>
              </div>
            </div></body></html>""", "77")
        assertEquals(FollowStatus.Following("555123"), followingPage.follow)
        assertFalse(followingPage.requiresApproval)

        val requestToFollowPage = parseAthletePage("""<html><body>
            <div class="profile-heading">
              <div class="follow-action" data-athlete-id="77" data-requires-approval="true">
                <button class="primary button follow" data-athlete-id="77" data-state="follow_with_approval">Request to Follow</button>
              </div>
            </div></body></html>""", "77")
        assertEquals(FollowStatus.NotFollowing, requestToFollowPage.follow)
        assertTrue(requestToFollowPage.requiresApproval)

        val overview = AthleteParser.overview("""<html><head><meta name="csrf-token" content="tok123"></head><body>
            <div class="profile-heading"><h1 class="athlete-name">Тест</h1>
              <div class="follow-action" data-athlete-id="77" data-requires-approval="false">
                <button class="follow" data-state="follow">Follow</button>
              </div>
            </div>
            <script>var x = {"currentAthleteId": 99};</script>
            </body></html>""", "77")
        assertFalse(overview.mine)
        assertEquals("99", overview.viewerId)
        assertEquals("tok123", overview.csrf)
        assertEquals(FollowStatus.NotFollowing, overview.info.follow)

        val body = JsonParser.parseString(AthleteApi.followRequestBody(AthleteId("77"), AthleteId("99"))).asJsonObject
        assertEquals(77L, body.getAsJsonObject("follow")["following_id"].asLong)
        assertEquals(99L, body.getAsJsonObject("follow")["follower_id"].asLong)
        assertEquals(FollowStatus.Following("888"), AthleteApi.parseFollowResponse("""{"follow_id":888,"approved":true}"""))
        assertEquals(FollowStatus.Requested("889"), AthleteApi.parseFollowResponse("""{"follow_id":"889","approved":false}"""))
    }
}
