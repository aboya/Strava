package dev.stride.reader

import dev.stride.reader.activity.ActivityReportParser
import dev.stride.reader.activity.ReportAnswer
import dev.stride.reader.athlete.FollowState
import dev.stride.reader.challenge.ChallengesState
import dev.stride.reader.club.ClubPostState
import dev.stride.reader.club.ClubState
import dev.stride.reader.club.NewClubPost
import dev.stride.reader.settings.HideAddressState
import dev.stride.reader.settings.parseCoordinateSuggestion
import dev.stride.reader.workout.ReportState
import dev.stride.reader.workout.WorkoutEditState
import dev.stride.reader.workout.addMedia
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

// The state holders behind forms and buttons that change something on Strava.
class WriteStatesTest {
    private val post = ClubPost("7", "T", "1", "A", null, "", "B", emptyList(), 2, 0, false, canKudo = true)

    private class FakePosts(var refuse: Boolean = false) : ClubPostRequests {
        val calls = mutableListOf<String>()
        var photoSeen: Boolean? = null
        private fun call(name: String) {
            calls += name
            if (refuse) throw HttpFailure(403)
        }
        override suspend fun postDetail(clubId: String, post: ClubPost) = post.copy(comments = 1,
            thread = listOf(Comment("9", "B", null, "text", null, 0, false)))
        override suspend fun kudoPost(postId: String, clubId: String) = call("kudo")
        override suspend fun commentPost(postId: String, clubId: String, text: String): Comment {
            call("comment")
            return Comment("10", "A", null, text, null, 0, false)
        }
        override suspend fun deleteComment(commentId: String, clubId: String) = call("deleteComment")
        override suspend fun deletePost(postId: String, clubId: String) = call("delete")
        override suspend fun createPost(clubId: String, clubName: String, clubAvatar: String?, title: String, body: String,
                                        photo: File?, athleteId: String?) {
            photoSeen = photo?.isFile
            call("create")
        }
    }

    @Test fun openPostChangesTogetherWithTheList() = runBlocking {
        val api = FakePosts()
        val shown = mutableListOf<ClubPost>()
        lateinit var state: ClubPostState
        suspend fun step(act: ClubPostState.() -> Unit) = coroutineScope {
            val before = runCatching { state.post }.getOrDefault(post)
            state = ClubPostState("5", before, this, { shown += it }, api)
            state.act()
        }
        coroutineScope { state = ClubPostState("5", post, this, { shown += it }, api).also { it.load() } }
        assertEquals(1, state.post.thread.size)
        step { kudo(); kudo() }
        assertEquals(listOf("kudo"), api.calls)
        assertEquals(3, state.post.kudos)
        assertTrue(state.post.liked)
        var sent = false
        step { comment("hi") { sent = true } }
        assertTrue(sent)
        assertEquals(2, state.post.comments)
        step { deleteComment("9") }
        assertEquals(listOf("10"), state.post.thread.map { it.id })
        assertEquals(state.post, shown.last())
        var deleted: String? = null
        step { delete { deleted = it } }
        assertEquals("7", deleted)
    }

    @Test fun refusedPostChangeKeepsThePost() = runBlocking {
        val api = FakePosts(refuse = true)
        lateinit var state: ClubPostState
        var sent = false
        coroutineScope { state = ClubPostState("5", post, this, {}, api).apply { comment("hi") { sent = true } } }
        assertFalse(sent)
        assertFalse(state.busy)
        assertEquals(post, state.post)
        assertTrue(state.error.orEmpty().startsWith("Не удалось отправить комментарий"))
    }

    @Test fun pickedPhotoIsDeletedWhateverTheAnswer() = runBlocking {
        val club = ClubState(ClubSummary("5", "club", "Клуб", null), "1", ClubStateTest.FakeClub())
        for (refuse in listOf(false, true)) {
            val api = FakePosts(refuse)
            val file = File.createTempFile("post", ".jpg")
            var created = false
            lateinit var state: NewClubPost
            coroutineScope { state = NewClubPost(this, api).apply { publish(club, "T", "B", { file }) { created = true } } }
            assertEquals(true, api.photoSeen)
            assertFalse(file.exists())
            assertEquals(!refuse, created)
            assertEquals(refuse, state.error != null)
        }
    }

    private class FakeAddresses : AddressRequests {
        var items = 1
        var refuse = false
        val searches = mutableListOf<Triple<String, Double?, String>>()
        val created = mutableListOf<Pair<Int, String>>()
        override suspend fun loadHideAddress(path: String) = HideAddressData("t", listOf(RadiusOption(200, ""), RadiusOption(400, "")),
            List(items) { PrivateLocationItem("$it", "A$it", null, false, "/r/$it", "/d/$it", 200) }, "/c", false, 1.0, 2.0)
        override suspend fun searchLocations(query: String, nearLat: Double?, nearLng: Double?, refererPath: String): List<LocationSuggestion> {
            searches += Triple(query, nearLat, refererPath)
            return listOf(LocationSuggestion("P", "P", "", "", "", 3.0, 4.0))
        }
        override suspend fun createPrivateLocation(csrfToken: String, path: String, radiusMeters: Int, lat: Double, lng: Double, address: String) {
            if (refuse) throw HttpFailure(422)
            created += radiusMeters to address
            items++
        }
        override suspend fun deletePrivateLocation(csrfToken: String, deletePath: String) { items-- }
        override suspend fun regeneratePrivateLocation(csrfToken: String, regeneratePath: String) = Unit
    }

    @Test fun hiddenAddressIsFoundAddedAndDeleted() = runBlocking {
        val api = FakeAddresses()
        val counts = mutableListOf<Int>()
        lateinit var state: HideAddressState
        coroutineScope {
            state = HideAddressState(this, "/hide", { counts += it }, api)
            state.load()
            // 600 is not offered here, the first radius is.
            assertEquals(200, state.radius)
            state.type("home")
            state.find()
            assertEquals(listOf(Triple("home", 1.0, "/hide")), api.searches)
            state.choose(state.search.results.single())
            state.find()
            assertEquals(1, api.searches.size)
            state.add()
        }
        assertEquals(listOf(200 to "P"), api.created)
        assertEquals("Адрес добавлен", state.message)
        assertNull(state.chosen)
        assertEquals("", state.search.query)
        assertEquals(listOf(1, 2), counts)
        coroutineScope {
            state = HideAddressState(this, "/hide", { counts += it }, api).apply { load() }
            state.delete(requireNotNull(state.data).privateLocations.first())
        }
        assertEquals(1, counts.last())
    }

    @Test fun refusedAddressKeepsTheChoice() = runBlocking {
        val api = FakeAddresses().apply { refuse = true }
        lateinit var state: HideAddressState
        coroutineScope {
            state = HideAddressState(this, "/hide", {}, api).apply { load() }
            state.type("12.5, 30.25")
            state.find()
            // Coordinates need no request.
            assertTrue(api.searches.isEmpty())
            state.choose(state.search.results.single())
            state.add()
        }
        assertNotNull(state.chosen)
        assertTrue(state.error.orEmpty().contains("422"))
        assertNull(parseCoordinateSuggestion("95, 10"))
    }

    private val item = Workout.ref("42", mine = true)

    private class FakeEdits(val initial: Changes) : WorkoutEditRequests {
        val saved = mutableListOf<Changes>()
        var refuse = false
        override suspend fun editor(item: Workout) = EditForm(initial, listOf("only_me"), listOf("Run"), emptyList(), emptyList())
        override suspend fun save(item: Workout, form: EditForm, changes: Changes) {
            if (refuse) throw IOException()
            saved += changes
        }
    }
    private val changes = Changes("A", "", "", "only_me", null, emptySet(), "Run")
    private val old = "00000000-0000-0000-0000-000000000000"
    private val m1 = old.dropLast(1) + "1"
    private val m2 = old.dropLast(1) + "2"
    private fun media(id: String, local: String? = null) = EditMedia(id, 1, "", null, local)

    @Test fun sentFilesAreNotSentAgainAfterARefusedSave() = runBlocking {
        val api = FakeEdits(changes).apply { refuse = true }
        val state = WorkoutEditState(item, null, api)
        state.load()
        assertFalse(state.changed)
        state.draft = state.draft?.copy(name = "B", media = listOf(media(m1, "content://1"), media(m2, "content://2")))
        assertTrue(state.changed)
        val sent = mutableListOf<String>()
        assertNull(state.save { _, file ->
            if (file.id == m2 && m2 !in sent) { sent += m2; throw IOException() }
            sent += file.id
        })
        assertTrue(state.error.orEmpty().startsWith("Загрузка 2 из 2"))
        assertNull(state.save { _, file -> sent += file.id })
        assertTrue(state.error.orEmpty().startsWith("Strava не подтвердила"))
        api.refuse = false
        assertEquals("B", state.save { _, file -> sent += file.id }?.name)
        assertEquals(listOf(m1, m2, m2), sent)
        assertEquals(1, api.saved.size)
        assertFalse(state.saving)
    }

    @Test fun demoEditSendsNothing() = runBlocking {
        val api = FakeEdits(changes)
        val state = WorkoutEditState(item, { EditForm(changes, emptyList(), emptyList(), emptyList(), emptyList()) }, api)
        state.load()
        state.draft = changes.copy(name = "B")
        assertEquals("B", state.save { _, _ -> error("sent") }?.name)
        assertTrue(api.saved.isEmpty())
    }

    @Test fun addedMediaKeepsTheOldOnes() = runBlocking {
        val api = FakeEdits(changes.copy(media = listOf(media(old))))
        assertFalse(api.addMedia(item, { emptyList() }) { _, _, _, _ -> error("sent") })
        assertTrue(api.saved.isEmpty())
        assertTrue(api.addMedia(item, { listOf(media(m1, "content://1")) }) { _, file, index, total ->
            assertEquals(Triple(m1, 1, 1), Triple(file.id, index, total))
        })
        assertEquals(listOf(old, m1), api.saved.single().media.map { it.id })
    }

    @Test fun reportAsksStepByStepAndSendsAllAnswers() = runBlocking {
        var answers = emptyList<ReportAnswer>()
        val api = object : ReportRequests {
            override suspend fun reportQuestions(activityId: ActivityId, csrfToken: String?) = ActivityReportParser.demoPrompt()
            override suspend fun createAbuseReport(activityId: ActivityId, responses: List<ReportAnswer>, csrfToken: String?) {
                answers = responses
            }
        }
        val state = ReportState("42", "t", false, api)
        assertFalse(state.send())
        state.load()
        assertFalse(state.back())
        val nested = state.question?.choices?.firstOrNull { it.nextQuestion != null }
        if (nested != null) {
            state.choose(nested)
            state.next()
            assertEquals(2, state.step)
            assertTrue(state.back())
            state.next()
        }
        while (true) {
            state.choose(requireNotNull(state.question).choices.first())
            if (state.hasNext) state.next() else break
        }
        assertTrue(state.send())
        assertEquals(state.step, answers.size)
    }

    @Test fun followButtonWaitsForTheAnswer() = runBlocking {
        val person = Person("5", "A", null)
        val messages = mutableListOf<String>()
        lateinit var state: FollowState
        coroutineScope {
            state = FollowState(person, false, this, { messages += it }) { _, viewer, _ -> FollowStatus.Requested(viewer.value) }
            state.change("1")
            assertFalse(state.busy)
            state.loaded(FollowStatus.NotFollowing)
            state.change("1")
            assertTrue(state.busy)
        }
        assertEquals(FollowStatus.Requested("1"), state.status)
        state.loaded(FollowStatus.NotFollowing)
        assertEquals(FollowStatus.Requested("1"), state.status)
        coroutineScope {
            state = FollowState(person, false, this, { messages += it }) { _, _, _ -> throw HttpFailure(500) }
            state.loaded(FollowStatus.NotFollowing)
            state.change("1")
        }
        assertEquals(FollowStatus.NotFollowing, state.status)
        assertEquals(1, messages.size)
    }

    @Test fun galleryChangesOnlyTheConfirmedCard() = runBlocking {
        val card = GalleryChallenge(1, "", "", "", "", "", false)
        var refuse = false
        val api = object : ChallengeGalleryRequests {
            override suspend fun challenges(sport: ChallengeSport) = listOf(card, card.copy(id = 2))
            override suspend fun toggle(card: GalleryChallenge) { if (refuse) throw IOException() }
        }
        val messages = mutableListOf<String>()
        lateinit var state: ChallengesState
        coroutineScope {
            state = ChallengesState(this, { messages += it }, api).apply { load() }
            state.toggle(card)
        }
        assertEquals(listOf(true, false), state.cards.value?.map { it.joined })
        refuse = true
        coroutineScope {
            state = ChallengesState(this, { messages += it }, api).apply { load() }
            state.toggle(card)
        }
        assertEquals(listOf(false, false), state.cards.value?.map { it.joined })
        assertEquals(1, messages.size)
    }
}
