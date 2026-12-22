package dev.stride.reader

import android.content.Context
import android.net.Uri
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.record.TrackUploadState
import dev.stride.reader.record.UploadFile
import dev.stride.reader.record.UploadUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * A screen above the feed. One that keeps its own copies of workouts finds, changes and drops them here,
 * so a change by ID reaches every open screen. See TimelineState.replace.
 */
internal sealed interface Layer {
    fun find(item: Workout): Workout? = null
    fun change(item: Workout, change: (Workout) -> Workout) = Unit
    // True when nothing is left to show without the workout.
    fun drop(item: Workout) = false

    // The screen is about one workout.
    sealed interface OfWorkout : Layer {
        var workout: Workout
        override fun find(item: Workout) = workout.takeIf { it.same(item) }
        override fun change(item: Workout, change: (Workout) -> Workout) {
            if (workout.same(item)) workout = change(workout)
        }
        override fun drop(item: Workout) = workout.same(item)
    }

    data object Maps : Layer
    data object Tracks : Layer
    data object ManualWorkout : Layer
    data object StravaSettings : Layer
    data object Gear : Layer
    data object Segments : Layer
    data object Routes : Layer
    class SegmentMap(val collection: SegmentCollection, private val initial: SavedSegment? = null,
                     val segmentId: String? = initial?.id, val restored: Boolean = false) : Layer {
        val single get() = initial ?: segmentId?.let { id -> collection.rows.find { it.id == id } }
        val rows get() = if (segmentId == null) collection.rows else listOfNotNull(single)
    }
    data object Challenges : Layer
    class Challenge(val challenge: GalleryChallenge) : Layer
    data object Clubs : Layer
    class Club(val club: ClubState) : Layer {
        override fun find(item: Workout) = club.recent.page?.workouts?.find { it.same(item) }
        override fun change(item: Workout, change: (Workout) -> Workout) = club.recent.update { it.change(item, change) }
        override fun drop(item: Workout): Boolean {
            club.recent.update { it.without(item) }
            return false
        }
    }
    sealed interface LinkedSegment : Layer {
        val segmentId: String
        val sport: String
        val effort: SegmentEffort
        val mine: Boolean
    }
    class ProfileSegment(override val segmentId: String, override val sport: String, override val effort: SegmentEffort,
                         override val mine: Boolean, val compare: Boolean) : LinkedSegment
    class Comparison(override val segmentId: String, override val sport: String, val attempts: List<SegmentEffort>,
                     val personalId: String?) : LinkedSegment {
        override val effort get() = attempts.first()
        override val mine get() = effort.id == personalId
    }
    class Discussion(item: Workout) : OfWorkout {
        override var workout by mutableStateOf(item)
        var error by mutableStateOf<String?>(null)
    }
    // mapFirst: opened from the map of a card, straight to the full-screen track.
    class Detail(item: Workout, val fromLink: Boolean = false, val mapFirst: Boolean = false) : OfWorkout {
        override var workout by mutableStateOf(item)
    }
    data class Likers(val source: LikeSource?, val reply: Boolean) : Layer
    class Athlete(val person: Person) : Layer {
        var graph by mutableStateOf<Graph?>(null)
        // The workouts of the profile's photos, by photo address.
        var photoWorkouts by mutableStateOf(emptyMap<String, Workout>())

        override fun find(item: Workout) = graph?.workouts?.find { it.same(item) } ?: photoWorkouts.values.find { it.same(item) }
        override fun change(item: Workout, change: (Workout) -> Workout) {
            graph = graph?.let { it.copy(workouts = it.workouts.change(item, change)) }
            photoWorkouts = photoWorkouts.mapValues { (_, workout) -> if (workout.same(item)) change(workout) else workout }
        }
        override fun drop(item: Workout): Boolean {
            graph = graph?.let { it.copy(workouts = it.workouts.without(item)) }
            photoWorkouts = photoWorkouts.filterValues { !it.same(item) }
            return false
        }
    }
    class Photos(photos: List<Photo>, val start: Int, workouts: Map<String, Workout>,
                 val activityId: String? = workouts.values.firstOrNull()?.id, val athleteId: String? = null,
                 val link: Boolean = workouts.isNotEmpty()) : Layer {
        var photos by mutableStateOf(photos)
            private set
        suspend fun reload() {
            if (athleteId != null) {
                val overview = AthleteApi.athlete(Person(athleteId, "", null))
                workouts = overview.photoWorkouts
                photos = overview.photos
            } else {
                val item = ActivityApi.details(Workout.ref(requireNotNull(activityId))).workout
                if (link) workouts = item.photos.associate { it.url to item }
                photos = item.photos
            }
            check(photos.isNotEmpty())
        }
        var workouts by mutableStateOf(workouts)
            private set
        override fun find(item: Workout) = workouts.values.find { it.same(item) }

        override fun change(item: Workout, change: (Workout) -> Workout) {
            workouts = workouts.mapValues { (_, workout) -> if (workout.same(item)) change(workout) else workout }
        }
        override fun drop(item: Workout): Boolean {
            val before = workouts
            workouts = before.filterValues { !it.same(item) }
            return before.isNotEmpty() && workouts.isEmpty()
        }
    }
}

internal fun List<Workout>.change(item: Workout, change: (Workout) -> Workout) =
    if (none { it.same(item) }) this else map { if (it.same(item)) change(it) else it }

internal fun List<Workout>.without(item: Workout) = if (none { it.same(item) }) this else filterNot { it.same(item) }

internal fun Feed.change(item: Workout, change: (Workout) -> Workout) = copy(workouts = workouts.change(item, change))

internal fun Feed.without(item: Workout) = copy(workouts = workouts.without(item))

/**
 * The card in the list after its activity page loaded. [opened] is the card as it was when the page was
 * asked for; a kudo or comment made since then stays, everything else comes from the page when it has it.
 */
internal fun Workout.withPage(opened: Workout, page: Workout): Workout {
    val liked = liked || page.liked
    val localThreadChanged = thread != opened.thread
    return copy(
        mine = page.mine,
        author = page.author.ifBlank { author },
        title = page.title.ifBlank { title },
        description = page.description.ifBlank { description },
        gear = page.gear.ifBlank { gear },
        device = page.device.ifBlank { device },
        mapUrl = page.mapUrl ?: mapUrl,
        photos = if (page.mine) page.photos else photos,
        metrics = page.metrics.ifEmpty { metrics },
        numbers = if (page.numbers == null && numbers == null) null else stats.mergePage(page.stats),
        athleteId = page.athleteId ?: athleteId,
        avatar = page.avatar ?: avatar,
        race = page.race ?: race,
        liked = liked,
        canLike = if (liked) false else page.canLike,
        kudos = if (this.liked && !opened.liked) maxOf(kudos, page.kudos) else page.kudos,
        commentsEnabled = page.commentsEnabled,
        comments = if (localThreadChanged) comments else page.comments,
        thread = if (localThreadChanged) thread else page.thread
    )
}

// What is open above the feed and the social actions on it. The feed itself lives in FeedStore.
internal class TimelineState(
    val store: FeedStore, val demo: Boolean, private val scope: CoroutineScope,
    private val send: suspend (Workout, SocialAction) -> Workout = SocialApi::submit
) {
    val snackbar = SnackbarHostState()
    val captions = mutableStateMapOf<String, String>()
    private val liking = mutableSetOf<Any>()
    private val detailLoadCounts = mutableMapOf<String, Int>()
    val detailLoading = mutableStateMapOf<String, Boolean>()
    val detailFailed = mutableStateMapOf<String, Boolean>()

    fun setDetailLoading(id: String, loading: Boolean, failed: Boolean = false) {
        val next = ((detailLoadCounts[id] ?: 0) + if (loading) 1 else -1).coerceAtLeast(0)
        if (next == 0) detailLoadCounts.remove(id) else detailLoadCounts[id] = next
        detailLoading[id] = next > 0
        if (loading) detailFailed[id] = false else if (next == 0) detailFailed[id] = failed
    }

    fun applyPageDetails(opened: Workout, page: Workout) {
        replace(opened) { existing -> existing.withPage(opened, page) }
    }

    // [saved] is the workout as the editor left it.
    fun edited(item: Workout, saved: Workout, changes: Changes) {
        workouts.edited(item)
        saved.id?.let { store.edited(it, changes) }
        replace(item) {
            it.copy(title = saved.title, description = saved.description, sport = saved.sport, gear = saved.gear,
                sportCode = changes.sport, photos = saved.photos, race = saved.race)
        }
    }

    fun captionSaved(photo: Photo, value: String) {
        captions[requireNotNull(photo.mediaId)] = value
        val id = photo.activityId ?: return
        val ref = Workout.ref(id)
        val item = selected?.takeIf { it.same(ref) } ?: store.find(ref)
            ?: layers.asReversed().firstNotNullOfOrNull { it.find(ref) }
            ?: training.results.rows.find { it.same(ref) } ?: return
        replace(item) { workout ->
            workout.copy(photos = workout.photos.map {
                if (it.mediaId == photo.mediaId) it.copy(caption = value) else it
            })
        }
    }
    val workouts get() = store.workouts
    val training = TrainingState()
    val favorites = FeedView()
    var favoritesOpen by mutableStateOf(false)
    var recordOpen by mutableStateOf(false)
    val view get() = if (favoritesOpen) favorites else store.tab.view
    var selected by mutableStateOf<Workout?>(null)
    // The selected workout was opened from its map, straight to the full-screen map.
    var mapFirst by mutableStateOf<Workout?>(null)
    var hasUnreadNotifications by mutableStateOf(false)
    private var notificationsChecked = false

    suspend fun checkNotifications(expired: () -> Unit) {
        if (demo || notificationsChecked) return
        notificationsChecked = true
        refreshNotifications(expired)
    }

    suspend fun refreshNotifications(expired: () -> Unit) {
        if (demo) return
        guarded(expired) {
            val list = SocialApi.notifications()
            notificationsChecked = true
            hasUnreadNotifications = list.any { it.unread }
        }
    }
    val discussion get() = layers.filterIsInstance<Layer.Discussion>().lastOrNull()?.workout
    var pending by mutableStateOf<Workout?>(null)
        private set
    var demoChanges by mutableStateOf<Changes?>(null)
    val uploads = TrackUploadState()
    val trackUploadStatus get() = uploads.current?.let { "Загрузка ${it.name} (${it.progress}%)…" }
    // Discussion, likers and profiles stack above the feed or the open workout.
    val layers = mutableStateListOf<Layer>()
    val pinned get() = selected != null || layers.isNotEmpty()
    val screens = Screens(scope)

    // Everything open, the screen on top is the last one. See Screens.
    val places: List<Any> get() = listOfNotNull(FEED, selected?.let { "workout:${it.id}" }) + layers

    fun restore(saved: SavedScreens) {
        if (pinned || saved.owner == null || saved.owner != store.ownerId) return
        val routes = try {
            saved.layers.map { it to it.route.layer(store) }.also { selected = saved.selected?.resolve(store) }
        } catch (_: RuntimeException) {
            return
        }
        outside = selected?.id?.takeIf { saved.outside }
        mapFirst = selected?.takeIf { saved.mapFirst }
        for ((item, layer) in routes) {
            screens.restore(layer, item.id)
            layers += layer
        }
    }

    fun openComments(item: Workout) {
        workouts.current(item)?.let { layers += Layer.Discussion(it) }
    }

    fun openAthlete(person: Person) {
        if ((layers.lastOrNull() as? Layer.Athlete)?.person?.id != person.id) layers += Layer.Athlete(person)
    }

    fun author(item: Workout): Person? {
        val id = item.athleteId ?: store.ownerId?.takeIf { item.mine }
        return id?.let { Person(it, item.author, item.avatar) }
    }

    fun openLikers(item: Workout, comment: Comment? = null) {
        val source = when {
            demo -> null
            comment != null -> LikeSource.Reply(comment.id)
            else -> LikeSource.Activity(item.id ?: return)
        }
        layers += Layer.Likers(source, comment != null)
    }

    // An activity from the calendar may be missing from the loaded feeds. Then it opens from its
    // calendar line, and the activity page fills in the rest. See outside.
    fun openFromCalendar(entry: CalendarEntry, date: java.time.LocalDate) {
        val loaded = store.tabs.flatMap { it.feed?.workouts.orEmpty() }
        val known = loaded.firstOrNull { entry.id.isNotEmpty() && it.id == entry.id }
            ?: loaded.firstOrNull { demo && it.mine && it.title == entry.name }
        if (known == null && (demo || entry.id.isEmpty())) return
        outside = if (known == null) entry.id else null
        mapFirst = null
        selected = known ?: Workout(entry.id, "Вы", entry.name, entry.sport, calendarDate(date), emptyList(), 0, 0, mine = true)
    }

    fun openCreatedActivity(id: String, title: String, sport: String) {
        val known = store.find(Workout.ref(id))
        val activity = known ?: Workout.ref(id, mine = true, title = title).copy(author = "Вы", sport = sport)
        // The upload can finish while Tracks or another detail is still open.
        if (pinned) {
            openLinkedWorkout(activity)
            return
        }
        outside = if (known == null) id else null
        mapFirst = null
        selected = activity
    }

    fun uploadTrackUri(appContext: Context, uri: Uri, expired: () -> Unit) {
        scope.launch { upload(UploadFile.picked(appContext, uri), expired) }
    }

    fun uploadTrack(file: UploadFile, expired: () -> Unit) {
        scope.launch { upload(file, expired) }
    }

    private suspend fun upload(file: UploadFile, expired: () -> Unit, retry: UploadUiState.Failed? = null) {
        val result = try {
            uploads.upload(file, retry) {
                store.refreshInBackground(store[FeedType.MINE], expired, forceWeek = true)
            } ?: return
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
            return
        } catch (_: Exception) {
            val failed = uploads[file.key] as? UploadUiState.Failed ?: return
            val action = if (failed.canCheckAgain) "Проверить ещё раз" else null
            if (snackbar.showSnackbar(failed.message, actionLabel = action, duration = SnackbarDuration.Long)
                == SnackbarResult.ActionPerformed && failed.canCheckAgain) {
                scope.launch { upload(file, expired, failed) }
            }
            return
        }
        val label = result.activityName?.takeIf { it.isNotBlank() } ?: "#${result.activityId}"
        if (snackbar.showSnackbar("Тренировка загружена: $label", actionLabel = "Открыть",
                duration = SnackbarDuration.Short) == SnackbarResult.ActionPerformed) {
            openCreatedActivity(result.activityId, label, Sport.labels[result.activityType] ?: "Тренировка")
        }
    }

    // Id of an open activity that no feed has. Its counters come from its page.
    var outside: String? = null
        private set

    fun openPhotos(item: Workout, start: Int) {
        layers += Layer.Photos(item.photos, start, item.photos.associate { it.url to item })
    }

    fun openLinkedWorkout(item: Workout) = openLinkedWorkout(item, openComments = false)

    fun openLinkedWorkout(item: Workout, openComments: Boolean) {
        val known = layers.asReversed().firstNotNullOfOrNull { it.find(item) } ?: store.find(item)
        val target = workouts.current(known ?: item) ?: return
        layers += Layer.Detail(target, fromLink = known == null)
        if (openComments) layers += Layer.Discussion(target)
    }

    suspend fun people(source: LikeSource?): List<Person> =
        if (source == null) demoPeople else SocialApi.likers(source)

    fun pop() {
        if (layers.isNotEmpty()) layers.removeAt(layers.lastIndex)
    }

    // Closes this screen only, even when it is already gone or no longer on top.
    fun close(layer: Layer) {
        layers.remove(layer)
    }

    // The newest copy of a workout replaces the loaded ones everywhere it is shown.
    fun replace(item: Workout, change: (Workout) -> Workout) {
        val shared = workouts.change(item, change) ?: return
        // Materialize the shared result for cached lists. A mutation, e.g. +1 kudo, runs only once.
        val project: (Workout) -> Workout = { if (item.id == null) shared else workouts.current(it) ?: it }
        store.update(item, project)
        training.results.replace(item, project)
        selected?.takeIf { it.same(item) }?.let { selected = project(it) }
        layers.forEach { it.change(item, project) }
    }

    // The workout is deleted: no list keeps it and the screens about it close.
    fun remove(item: Workout) {
        workouts.remove(item)
        store.remove(item)
        training.results.remove(item)
        if (selected?.same(item) == true) {
            selected = null
            mapFirst = null
        }
        layers.removeAll { it.drop(item) }
    }

    private fun submitKudos(item: Workout) {
        if (!item.canLike || item.mine || item.liked) return
        val key: Any = item.id ?: item
        if (!liking.add(key)) return
        replace(item) {
            if (it.liked) it else it.copy(kudos = it.kudos + 1, liked = true, canLike = false)
        }
        if (demo) {
            liking.remove(key)
            return
        }
        scope.launch {
            try {
                send(item, SocialAction.Kudos)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                replace(item) {
                    if (!it.liked) it else it.copy(kudos = (it.kudos - 1).coerceAtLeast(0), liked = false, canLike = true)
                }
                Debug.log("Kudos ${item.id}: ${Debug.failure(failure)}")
                val message = socialError(failure)
                val thread = (layers.lastOrNull() as? Layer.Discussion)?.takeIf { it.workout.same(item) }
                if (thread != null && thread in layers) thread.error = message else scope.launch { snackbar.showSnackbar(message) }
            } finally {
                liking.remove(key)
            }
        }
    }

    private fun socialError(failure: Exception) = when (failure) {
        is LoginRequired -> "Сессия истекла. Войдите снова."
        is HttpFailure -> "Strava отклонила запрос (HTTP ${failure.status}). Обновите ленту перед повтором."
        else -> "Нет подтверждения от Strava. Обновите ленту перед повтором."
    }

    fun submit(item: Workout, action: SocialAction) {
        if (action == SocialAction.Kudos) {
            submitKudos(item)
            return
        }
        if (pending != null) return
        pending = item
        val thread = (layers.lastOrNull() as? Layer.Discussion)?.takeIf { it.workout.same(item) }
        thread?.error = null
        scope.launch {
            try {
                val result = when {
                    !demo -> send(item, action)
                    action is SocialAction.Write -> item.withComment(Comment(System.nanoTime().toString(),
                        "Вы", null, action.text.trim(), java.time.Instant.now(), 0, false, demoPeople.last(), deletable = true))
                    action is SocialAction.Delete -> action.removeFrom(item)
                    else -> action.confirmed(item, """{"success":true}""")
                }
                replace(item) {
                    when (action) {
                        SocialAction.Kudos -> it.copy(kudos = result.kudos, liked = result.liked, canLike = result.canLike)
                        is SocialAction.Delete -> if (it.thread.none { message -> message.id == action.id }) it else
                            it.copy(thread = it.thread.filterNot { message -> message.id == action.id }, comments = result.comments)
                        else -> it.copy(thread = result.thread, comments = result.comments)
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                Debug.log("${action.javaClass.simpleName} ${item.id}: ${Debug.failure(failure)}")
                val message = socialError(failure)
                if (thread != null && thread in layers) thread.error = message else scope.launch { snackbar.showSnackbar(message) }
            } finally {
                pending = null
            }
        }
    }

    companion object {
        const val FEED = "feed"
    }
}
