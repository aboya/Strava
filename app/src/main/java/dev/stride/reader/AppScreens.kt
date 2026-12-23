package dev.stride.reader

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.athlete.AthleteScreen
import dev.stride.reader.athlete.Discussion
import dev.stride.reader.athlete.LikersScreen
import dev.stride.reader.challenge.ChallengeLeaderboardScreen
import dev.stride.reader.challenge.ChallengesScreen
import dev.stride.reader.club.ClubDetailScreen
import dev.stride.reader.club.ClubState
import dev.stride.reader.club.ClubsScreen
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.library.SavedRoutesScreen
import dev.stride.reader.library.SavedSegmentsScreen
import dev.stride.reader.library.SegmentCollection
import dev.stride.reader.map.MapsScreen
import dev.stride.reader.record.TracksScreen
import dev.stride.reader.segment.LinkedSegmentScreen
import dev.stride.reader.settings.GearScreen
import dev.stride.reader.settings.StravaSettingsScreen
import dev.stride.reader.workout.ManualWorkoutScreen
import dev.stride.reader.workout.PhotoViewer
import dev.stride.reader.workout.WorkoutScreen

/**
 * A screen above the tabs. Everything the app has to know about one is in its class: how it looks, what is kept
 * of it when the process is killed and how the debug commands name it. A new screen is a class here and, unless it
 * is a [Page], its route in [ScreenRoute]; the compiler asks for the rest.
 */
internal sealed interface Layer {
    val label: String
    // The arguments only, the content is loaded again. Null: the open screens cannot be kept with this one.
    fun route(): ScreenRoute?
    @Composable fun Show(state: TimelineState)
    // Nothing is left to show after a workout was deleted.
    fun emptyWithout(workouts: WorkoutRepository) = false

    // A screen without arguments. The label also names it in the saved state.
    sealed class Page(override val label: String) : Layer {
        override fun route() = ScreenRoute.Page(label)
    }

    data object Maps : Page("maps") {
        @Composable override fun Show(state: TimelineState) = MapsScreen(state)
    }
    data object Tracks : Page("tracks") {
        @Composable override fun Show(state: TimelineState) = TracksScreen(state)
    }
    data object ManualWorkout : Page("manual-workout") {
        @Composable override fun Show(state: TimelineState) = ManualWorkoutScreen(state)
    }
    data object StravaSettings : Page("strava-settings") {
        @Composable override fun Show(state: TimelineState) = StravaSettingsScreen(state)
    }
    data object Gear : Page("gear") {
        @Composable override fun Show(state: TimelineState) = GearScreen(state)
    }
    data object Segments : Page("segments") {
        @Composable override fun Show(state: TimelineState) = SavedSegmentsScreen(state)
    }
    data object Routes : Page("routes") {
        @Composable override fun Show(state: TimelineState) = SavedRoutesScreen(state)
    }
    data object Challenges : Page("challenges") {
        @Composable override fun Show(state: TimelineState) =
            ChallengesScreen(state.store, state.nav::pop) { state.nav.layers += Challenge(it) }
    }
    data object Clubs : Page("clubs") {
        @Composable override fun Show(state: TimelineState) =
            ClubsScreen(state.store, state.nav::pop) { state.nav.layers += Club(ClubState(it, state.store.ownerId, state.account.clubs)) }
    }

    class SegmentMap(val collection: SegmentCollection, private val initial: SavedSegment? = null,
                     val segmentId: String? = initial?.id, val restored: Boolean = false) : Layer {
        val single get() = initial ?: segmentId?.let { id -> collection.rows.find { it.id == id } }
        val rows get() = if (segmentId == null) collection.rows else listOfNotNull(single)
        override val label get() = "segment-map(${collection.tab.path},$segmentId,rows=${rows.size})"
        override fun route() = ScreenRoute.SegmentMap(collection.tab.path, segmentId)
        @Composable override fun Show(state: TimelineState) = MapsScreen(state, this)
    }

    class Challenge(val challenge: GalleryChallenge) : Layer {
        override val label get() = "challenge(${challenge.id})"
        override fun route() = ScreenRoute.Challenge(challenge)
        @Composable override fun Show(state: TimelineState) =
            ChallengeLeaderboardScreen(challenge, state, state.nav::pop)
    }

    class Club(val club: ClubState) : Layer {
        override val label get() = "club(${club.clubId})"
        override fun route() = ScreenRoute.Club(club.summary)
        @Composable override fun Show(state: TimelineState) =
            ClubDetailScreen(club, state, state.nav::pop)
    }

    // Two screens of one kind: a segment without the activity it was ridden in.
    sealed interface LinkedSegment : Layer {
        val segmentId: String
        val sport: String
        val effort: SegmentEffort
        val mine: Boolean
        @Composable override fun Show(state: TimelineState) = LinkedSegmentScreen(this, state)
    }
    class ProfileSegment(override val segmentId: String, override val sport: String, override val effort: SegmentEffort,
                         override val mine: Boolean, val compare: Boolean) : LinkedSegment {
        override val label get() = if (compare) "comparison" else "segment"
        override fun route() = ScreenRoute.Segment(segmentId, sport, effort, mine, compare)
    }
    class Comparison(override val segmentId: String, override val sport: String, val attempts: List<SegmentEffort>,
                     val personalId: String?) : LinkedSegment {
        override val effort get() = attempts.first()
        override val mine get() = effort.id == personalId
        override val label get() = "comparison"
        override fun route() = ScreenRoute.Comparison(segmentId, sport, attempts, personalId)
    }

    // About one workout. [item] is the workout as it was opened, TimelineState.shown has it with later changes.
    sealed interface OfWorkout : Layer {
        val item: Workout
        override fun emptyWithout(workouts: WorkoutRepository) = workouts.current(item) == null
    }
    // mapFirst: opened from the map of a card, straight to the full-screen track.
    class Detail(override val item: Workout, val mapFirst: Boolean = false) : OfWorkout {
        override val label get() = "detail"
        override fun route() = WorkoutTarget.of(item)?.let { ScreenRoute.Detail(it, mapFirst) }
        @Composable override fun Show(state: TimelineState) {
            val current = state.shown(item)
            key(current.id) {
                WorkoutScreen(current, mapFirst, state.demo, state.demoChanges, state.social.pending != null,
                    { state.social.submit(current, SocialAction.Kudos) }, { state.nav.openLikers(current) },
                    { state.nav.openComments(current) }, { state.nav.close(this) }, state,
                    { page -> state.workouts.loaded(current, page) }) { saved, changes ->
                    if (state.demo) state.demoChanges = changes
                    state.workouts.edited(current, saved, changes)
                }
            }
        }
    }
    class Discussion(override val item: Workout) : OfWorkout {
        var error by mutableStateOf<String?>(null)
        override val label get() = "discussion"
        override fun route() = WorkoutTarget.of(item)?.let(ScreenRoute::Discussion)
        @Composable override fun Show(state: TimelineState) = DiscussionPage(this, state)
    }

    data class Likers(val source: LikeSource?, val reply: Boolean) : Layer {
        override val label get() = "likers(${source?.path})"
        override fun route() = when (source) {
            is LikeSource.Activity -> ScreenRoute.Likers(source.id, false)
            is LikeSource.Reply -> ScreenRoute.Likers(source.id, true)
            null -> null
        }
        @Composable override fun Show(state: TimelineState) =
            LikersScreen(if (reply) stringResource(R.string.comment_likes) else stringResource(R.string.likes), { state.social.people(source) },
                state.nav::pop, state.nav::openAthlete)
    }

    class Athlete(val person: Person) : Layer {
        var graph by mutableStateOf<Graph?>(null)
        // The workouts of the profile's photos, by photo address.
        var photoWorkouts by mutableStateOf(emptyMap<String, Workout>())
        override val label get() = "athlete(${person.id})"
        override fun route() = ScreenRoute.Athlete(person)
        @Composable override fun Show(state: TimelineState) = AthleteScreen(this, state)
    }

    class Photos(photos: List<Photo>, val start: Int, workouts: Map<String, Workout>,
                 val activityId: String? = workouts.values.firstOrNull()?.id, val athleteId: String? = null,
                 val link: Boolean = workouts.isNotEmpty()) : Layer {
        var photos by mutableStateOf(photos)
            private set
        var workouts by mutableStateOf(workouts)
            private set
        override val label get() = "photos(${start + 1}/${photos.size})"
        override fun route() = ScreenRoute.Album(activityId, athleteId, start, link)
        override fun emptyWithout(workouts: WorkoutRepository) =
            this.workouts.isNotEmpty() && this.workouts.values.all { workouts.current(it) == null }

        suspend fun reload(account: AccountSession) {
            if (athleteId != null) {
                val overview = account.athletes.athlete(Person(athleteId, "", null))
                workouts = overview.photoWorkouts
                photos = overview.photos
            } else {
                val item = account.activities.details(Workout.ref(requireNotNull(activityId))).workout
                if (link) workouts = item.photos.associate { it.url to item }
                photos = item.photos
            }
            check(photos.isNotEmpty())
        }

        @Composable override fun Show(state: TimelineState) {
            if (photos.isNotEmpty()) return PhotoViewer(this, state)
            val album = retain("album") { Section<Unit>() }
            LoadOnce("album.load", album.version) { album.load { reload(state.account) } }
            Overlay {
                TopBar(stringResource(R.string.photo), state.nav::pop)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (album.failed) RetryButton(stringResource(R.string.photo_load_failed), album.failure) { album.reload() }
                    else CircularProgressIndicator()
                }
            }
        }
    }
}

/** What is kept of an open screen. The class name is stored: see [ScreenRoute.types] and proguard-rules.pro. */
internal sealed interface ScreenRoute {
    fun layer(store: FeedStore, clubs: ClubRequests): Layer

    class Page(val key: String) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = pages.first { it.label == key }
    }
    class Detail(val target: WorkoutTarget, val mapFirst: Boolean) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = Layer.Detail(target.resolve(store), mapFirst)
    }
    class Discussion(val target: WorkoutTarget) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = Layer.Discussion(target.resolve(store))
    }
    class Athlete(val person: Person) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = Layer.Athlete(person)
    }
    class Club(val summary: ClubSummary) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = Layer.Club(ClubState(summary, store.ownerId, clubs))
    }
    class Challenge(val challenge: GalleryChallenge) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = Layer.Challenge(challenge)
    }
    class Likers(val target: String, val reply: Boolean) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) =
            Layer.Likers(if (reply) LikeSource.Reply(target) else LikeSource.Activity(target), reply)
    }
    class Album(val activityId: String?, val athleteId: String?, val start: Int, val link: Boolean) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = Layer.Photos(emptyList(), start, emptyMap(), activityId, athleteId, link)
    }
    class SegmentMap(val tab: String, val segmentId: String?) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = Layer.SegmentMap(
            SegmentCollection(SegmentTab.entries.first { it.path == tab }), segmentId = segmentId, restored = true)
    }
    // The effort picks are bounded by the comparison limit. Rebuild transient dates via copy().
    class Segment(val id: String, val sport: String, val effort: SegmentEffort, val mine: Boolean,
                  val compare: Boolean) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = Layer.ProfileSegment(id, sport, effort.copy(), mine, compare)
    }
    class Comparison(val id: String, val sport: String, val attempts: List<SegmentEffort>,
                     val personalId: String?) : ScreenRoute {
        override fun layer(store: FeedStore, clubs: ClubRequests) = Layer.Comparison(id, sport, attempts.map { it.copy() }, personalId)
    }

    companion object {
        val pages get() = listOf(Layer.Maps, Layer.Tracks, Layer.ManualWorkout, Layer.StravaSettings, Layer.Gear,
            Layer.Segments, Layer.Routes, Layer.Challenges, Layer.Clubs)
        // Explicit allowlist. No class is loaded from a name supplied by saved state. OpenScreensTest checks that
        // neither list misses a screen.
        val types: List<Class<out ScreenRoute>> = listOf(Page::class.java, Detail::class.java, Discussion::class.java,
            Athlete::class.java, Club::class.java, Challenge::class.java, Likers::class.java, Album::class.java,
            SegmentMap::class.java, Segment::class.java, Comparison::class.java)
    }
}

@Composable
private fun DiscussionPage(layer: Layer.Discussion, state: TimelineState) {
    val account = LocalAccount.current
    val item = state.shown(layer.item)
    val id = item.id
    val page = retain("page") { Section<Unit>() }
    LoadOnce("page", page.version) {
        if (state.demo || id == null) return@LoadOnce
        // The workout below may be loading the same page right now.
        if (page.version == 0 && state.pages.loading(id)) return@LoadOnce
        val opened = state.shown(layer.item)
        val version = state.workouts.version(opened)
        page.load {
            val details = account.activities.details(opened)
            if (state.workouts.version(opened) == version) state.workouts.loaded(opened, details.workout)
        }
    }
    val busy = id != null && state.pages.loading(id)
    val error = if (item.thread.isEmpty()) {
        page.failure?.message ?: stringResource(R.string.comments_load_failed).takeIf { id != null && state.pages.failed(id) && !busy }
    } else null
    Discussion(item, state.demo, state.social.pending != null, layer.error, busy || page.loading, error, { page.reload() },
        { state.social.people(if (state.demo) null else LikeSource.Activity(requireNotNull(item.id))) },
        state.nav::pop, { state.social.submit(item, SocialAction.Kudos) }, { state.nav.openLikers(item, it) },
        state.nav::openAthlete) { state.social.submit(item, it) }
}
