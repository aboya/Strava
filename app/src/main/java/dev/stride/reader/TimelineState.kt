package dev.stride.reader

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.record.TrackUploadException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal sealed interface Layer {
    data object Maps : Layer
    data object Tracks : Layer
    data object ManualWorkout : Layer
    data object StravaSettings : Layer
    data object Gear : Layer
    data object Segments : Layer
    data object Routes : Layer
    class SegmentMap(val collection: SegmentCollection, val single: SavedSegment? = null) : Layer {
        val rows get() = single?.let { listOf(it) } ?: collection.rows
    }
    data object Challenges : Layer
    class Challenge(val challenge: GalleryChallenge) : Layer
    data object Clubs : Layer
    class Club(val club: ClubSummary) : Layer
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
    class Discussion(item: Workout) : Layer {
        var workout by mutableStateOf(item)
        var error by mutableStateOf<String?>(null)
    }
    // mapFirst: opened from the map of a card, straight to the full-screen track.
    class Detail(item: Workout, val fromLink: Boolean = false, val mapFirst: Boolean = false) : Layer {
        var workout by mutableStateOf(item)
    }
    data class Likers(val source: LikeSource?, val reply: Boolean) : Layer
    class Athlete(val person: Person) : Layer {
        var graph by mutableStateOf<Graph?>(null)
    }
    data class Photos(val photos: List<Photo>, val start: Int, val workouts: Map<String, Workout>) : Layer
}

// What is open above the feed and the social actions on it. The feed itself lives in FeedStore.
internal class TimelineState(
    val store: FeedStore, val demo: Boolean, private val scope: CoroutineScope,
    private val send: suspend (Workout, FeedActions?, SocialAction) -> Workout = { item, actions, action ->
        Workouts.submit(item, requireNotNull(actions), action)
    }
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
        replace(opened) { existing ->
            val liked = existing.liked || page.liked
            val canLike = if (liked) false else page.canLike
            val kudos = if (existing.liked && !opened.liked) maxOf(existing.kudos, page.kudos) else page.kudos
            val localThreadChanged = existing.thread != opened.thread
            existing.copy(
                mine = page.mine,
                author = page.author.ifBlank { existing.author },
                title = page.title,
                description = page.description.ifBlank { existing.description },
                gear = page.gear.ifBlank { existing.gear },
                device = page.device.ifBlank { existing.device },
                mapUrl = page.mapUrl ?: existing.mapUrl,
                photos = if (page.mine) page.photos else existing.photos,
                metrics = page.metrics.ifEmpty { existing.metrics },
                athleteId = page.athleteId ?: existing.athleteId,
                avatar = page.avatar ?: existing.avatar,
                race = page.race ?: existing.race,
                liked = liked,
                canLike = canLike,
                kudos = kudos,
                commentsEnabled = page.commentsEnabled,
                comments = if (localThreadChanged) existing.comments else page.comments,
                thread = if (localThreadChanged) existing.thread else page.thread
            )
        }
    }

    fun captionSaved(photo: Photo, value: String) {
        captions[requireNotNull(photo.mediaId)] = value
        val id = photo.activityId ?: return
        val item = Workout(id, "", "", "", "", emptyList(), 0, 0)
        replace(item) { workout ->
            workout.copy(photos = workout.photos.map {
                if (it.mediaId == photo.mediaId) it.copy(caption = value) else it
            })
        }
    }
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
        try {
            val list = Workouts.notifications(store.actions)
            notificationsChecked = true
            hasUnreadNotifications = list.any { it.unread }
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
        }
    }
    val discussion get() = layers.filterIsInstance<Layer.Discussion>().lastOrNull()?.workout
    var pending by mutableStateOf<Workout?>(null)
        private set
    var demoChanges by mutableStateOf<Changes?>(null)
    var trackUploadStatus by mutableStateOf<String?>(null)
    // Discussion, likers and profiles stack above the feed or the open workout.
    val layers = mutableStateListOf<Layer>()
    val pinned get() = selected != null || layers.isNotEmpty()

    fun openComments(item: Workout) {
        layers += Layer.Discussion(item)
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
        val loaded = store.tabs.flatMap { it.feed?.workouts.orEmpty() }
        val known = loaded.firstOrNull { it.id == id }
        outside = if (known == null) id else null
        mapFirst = null
        selected = known ?: Workout(id, "Вы", title, sport, "", emptyList(), 0, 0, mine = true)
    }

    fun uploadTrackUri(appContext: Context, uri: Uri, expired: () -> Unit) {
        if (trackUploadStatus != null) return
        trackUploadStatus = "Чтение файла…"
        scope.launch {
            try {
                val (fileName, bytes) = withContext(Dispatchers.IO) {
                    val name = runCatching {
                        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                            ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
                    }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() } ?: "track.fit"
                    val data = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: throw TrackUploadException("Не удалось открыть выбранный файл")
                    if (data.isEmpty()) throw TrackUploadException("Выбранный файл пустой")
                    name to data
                }
                trackUploadStatus = "Загрузка $fileName…"
                val result = ActivityApi.uploadFitTrack(fileName, bytes) { progress, _ ->
                    trackUploadStatus = "Загрузка $fileName ($progress%)…"
                }
                trackUploadStatus = null
                store.refreshInBackground(store[FeedType.MINE], expired, forceWeek = true)
                val label = result.activityName?.takeIf { it.isNotBlank() } ?: "#${result.activityId}"
                val action = snackbar.showSnackbar(
                    message = "Тренировка загружена: $label",
                    actionLabel = "Открыть",
                    duration = SnackbarDuration.Short
                )
                if (action == SnackbarResult.ActionPerformed) {
                    openCreatedActivity(
                        result.activityId,
                        label,
                        result.activityType?.let { FeedParser.sports[it] ?: it } ?: "Тренировка"
                    )
                }
            } catch (cancelled: CancellationException) {
                trackUploadStatus = null
                throw cancelled
            } catch (_: LoginRequired) {
                trackUploadStatus = null
                expired()
            } catch (err: Exception) {
                trackUploadStatus = null
                val msg = when (err) {
                    is HttpFailure -> "Ошибка сервера (${err.status})"
                    is TrackUploadException -> err.message ?: "Ошибка загрузки трека"
                    else -> err.message ?: "Не удалось загрузить файл"
                }
                snackbar.showSnackbar(msg)
            }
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
        val known = layers.filterIsInstance<Layer.Athlete>().asReversed()
            .firstNotNullOfOrNull { it.graph?.workouts?.find { workout -> workout.same(item) } }
            ?: store.tabs.firstNotNullOfOrNull { it.feed?.workouts?.find { workout -> workout.same(item) } }
        val target = known ?: item
        layers += Layer.Detail(target, fromLink = known == null)
        if (openComments) layers += Layer.Discussion(target)
    }

    suspend fun people(source: LikeSource?): List<Person> =
        if (source == null) demoPeople else Workouts.likers(source, store.actions)

    fun pop() {
        if (layers.isNotEmpty()) layers.removeAt(layers.lastIndex)
    }

    // The newest copy of a workout replaces the loaded ones everywhere it is shown.
    fun replace(item: Workout, change: (Workout) -> Workout) {
        store.update(item, change)
        training.results.replace(item, change)
        selected?.takeIf { it.same(item) }?.let { selected = change(it) }
        for (layer in layers) when (layer) {
            is Layer.Discussion -> if (layer.workout.same(item)) layer.workout = change(layer.workout)
            is Layer.Detail -> if (layer.workout.same(item)) layer.workout = change(layer.workout)
            is Layer.Athlete -> layer.graph?.let { graph ->
                if (graph.workouts.any { it.same(item) }) layer.graph = graph.copy(
                    workouts = graph.workouts.map { if (it.same(item)) change(it) else it })
            }
            else -> Unit
        }
    }

    fun remove(item: Workout) {
        store.remove(item)
        training.results.remove(item)
        if (selected?.same(item) == true) selected = null
        layers.removeAll { it is Layer.Detail && it.workout.same(item) }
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
        val actions = store.actions
        scope.launch {
            try {
                send(item, actions, SocialAction.Kudos)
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
        val actions = store.actions
        scope.launch {
            try {
                val result = when {
                    !demo -> send(item, actions, action)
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
}
