package dev.stride.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClubsTest {
    @Test
    fun parsesMyClubsFromSearchPage() {
        val html = """
            <ul class="grid clubs">
              <li>
                <div class="avatar avatar-club" title="Sample Cycling Club">
                  <a class="avatar-content" data-club-id="101" href="/clubs/sample-cycling">
                    <img class="avatar-img" src="https://example.com/101.jpg"/>
                  </a>
                </div>
              </li>
              <li>
                <div class="avatar avatar-club" title="Runners Club">
                  <a class="avatar-content" data-club-id="202" href="/clubs/202">
                    <img class="avatar-img" src="https://example.com/202.jpg"/>
                  </a>
                </div>
              </li>
            </ul>
        """.trimIndent()
        val clubs = ClubParser.myClubs(html)
        assertEquals(2, clubs.size)
        assertEquals("101", clubs[0].id)
        assertEquals("sample-cycling", clubs[0].slug)
        assertEquals("Sample Cycling Club", clubs[0].name)
        assertTrue(clubs[0].joined)
        assertEquals("https://example.com/101.jpg", clubs[0].avatarUrl)
    }

    @Test
    fun parsesClubSearchAndPagination() {
        val html = """
            <ul class="list-clubs">
              <li class="row">
                <div class="spans9">
                  <img class="club-image" src="https://example.com/club1.jpg"/>
                  <div class="club-details">
                    <a class="club-name-link" data-club-id="555" href="https://www.strava.com/clubs/test-club">Test Club</a>
                    <div class="location">Limassol, Cyprus</div>
                    <a class="alt button" data-club-id="555" data-method="create" href="/clubs/555/members">Join</a>
                  </div>
                </div>
                <div class="spans2">120 members</div>
                <div class="spans2">Cycling</div>
                <div class="spans3">Local community</div>
              </li>
            </ul>
            <ul class="pagination"><li class="next_page"><a href="/clubs/search?page=2&amp;text=test">→</a></li></ul>
        """.trimIndent()
        val page = ClubParser.search(html)
        assertEquals(1, page.clubs.size)
        val club = page.clubs.first()
        assertEquals("555", club.id)
        assertEquals("test-club", club.slug)
        assertEquals("Test Club", club.name)
        assertEquals("Limassol, Cyprus", club.location)
        assertEquals("120 members", club.membersText)
        assertEquals("Cycling", club.sport)
        assertTrue(club.canJoin)
        assertFalse(club.joined)
        assertEquals(2, page.nextPage)
    }

    @Test
    fun parsesClubDetailAndLeaderboardAndPosts() {
        val detailHtml = """
            <div class="page container">
              <div class="cover-photo"><img class="cover-photo-image" src="https://example.com/cover.jpg"/></div>
              <div class="avatar avatar-club"><img class="avatar-img" src="https://example.com/avatar.jpg"/></div>
              <h1>Example Club</h1>
              <div class="club-meta">
                <div class="location"><span class="app-icon-wrapper"><span class="app-icon icon-ride" title="Cycling">Cycling</span></span> Limassol</div>
              </div>
              <div class="club-description"><p>Line one<br/>Line two</p><p>Second paragraph</p></div>
              <div class="members">42 members <a data-method="delete" href="/clubs/777/members/999">Leave</a></div>
            </div>
        """.trimIndent()
        val detail = ClubParser.detail(detailHtml, "777", "example")
        assertEquals("777", detail.id)
        assertEquals("Example Club", detail.name)
        assertEquals("https://example.com/cover.jpg", detail.coverUrl)
        assertEquals("https://example.com/avatar.jpg", detail.avatarUrl)
        assertEquals("Cycling", detail.sport)
        assertEquals("Limassol", detail.location)
        assertTrue(detail.joined)
        assertEquals("999", detail.athleteId)
        assertEquals("Line one\nLine two\n\nSecond paragraph", detail.description)

        val lbJson = """
            {"data":[
              {"rank":1,"athlete_id":11,"athlete_id_str":"11","athlete_firstname":"Alex","athlete_lastname":"R","distance":52000.0,"best_activities_distance":31000.0,"elev_gain":640.0,"num_activities":3,"moving_time":7200,"velocity":7.2},
              {"rank":2,"athlete_id":22,"athlete_id_str":"22","athlete_firstname":"Sam","athlete_lastname":"K","distance":25000.0,"best_activities_distance":25000.0,"elev_gain":900.0,"num_activities":1,"moving_time":4000,"velocity":6.2}
            ]}
        """.trimIndent()
        val lb = ClubParser.leaderboard(lbJson)
        assertEquals(2, lb.size)
        assertEquals("Alex R", lb[0].name)
        assertEquals(52000.0, lb[0].distanceMeters, 0.1)
        assertEquals(900.0, lb[1].elevGainMeters, 0.1)

        val postsHtml = """
            <div class="content react-feed-component" data-react-props='{"appContext":{"preFetchedEntries":[{"entity":"Post","cursorData":{"updated_at":1700000000,"rank":1700000000.0},"body":"Hello club!","timeAndLocation":{"displayDateAtTime":"May 1, 2026"},"post":{"entity_id_str":"888","originator_id_str":"11","originator_name":"Alex R","kudos_count":4,"num_comments":2,"announcement":true}}]}}'></div>
        """.trimIndent()
        val posts = ClubParser.posts(postsHtml, "777")
        assertEquals(1, posts.posts.size)
        assertEquals("Hello club!", posts.posts[0].body)
        assertEquals(4, posts.posts[0].kudos)
        assertTrue(posts.posts[0].announcement)
        assertNotNull(posts.next)
        assertNull(ClubParser.mapSearch("{}"))
    }

    @Test
    fun parsesMentionsAdminStatusAndPostDetail() {
        assertTrue(Photo.allowed("https://dgalywyr863hv.cloudfront.net/pictures/clubs/767987/17386170/2/large.jpg"))
        assertTrue(Photo.allowed("https://d3nn82uaxijpm6.cloudfront.net/assets/clubs/cover_default_580.png"))
        assertTrue(ClubParser.adminStatus("""{"userCanManageClub":true}"""))
        assertFalse(ClubParser.adminStatus("""{"userCanManageClub":false}"""))

        val mentions = ClubParser.mentions(
            """[{"id":"athletes/506038","display":"Ian R","profile":"https://example.com/a.jpg","location":"UK"}]"""
        )
        assertEquals(1, mentions.size)
        assertEquals("athletes/506038", mentions[0].id)
        assertEquals("Ian R", mentions[0].display)

        val base = ClubPost("55", "", "1", "Author", null, "", "Old", emptyList(), 0, 0, false)
        val detailHtml = """
            <script id="__NEXT_DATA__" type="application/json">
              {"props":{"pageProps":{"post":{"title":"Topic","body":"Updated","kudos":{"count":3,"hasKudoed":true},"commentCount":1,"commentsEnabled":true,"permissions":{"canDelete":true},"comments":[{"id":"123","text":"Hi","athlete":{"id":"9","name":"Bob"},"permissions":{"canDelete":true}}]}}}}
            </script>
        """.trimIndent()
        val parsed = ClubParser.postDetail(detailHtml, base)
        assertEquals("Topic", parsed.title)
        assertEquals("Updated", parsed.body)
        assertEquals(3, parsed.kudos)
        assertTrue(parsed.liked)
        assertTrue(parsed.deletable)
        assertEquals(1, parsed.thread.size)
        assertEquals("123", parsed.thread[0].id)
        assertTrue(parsed.thread[0].deletable)
    }
}
