package dev.stride.reader

import androidx.annotation.StringRes
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.feed.same
import kotlinx.coroutines.CoroutineScope
import java.time.LocalDate

/** The bottom bar in its order. A tab with a [feed] shows workouts of that feed. */
internal enum class Tab(@StringRes private val labelText: Int, val feed: FeedType? = null) {
    MINE(R.string.tab_mine, FeedType.MINE), FOLLOWING(R.string.tab_following, FeedType.FOLLOWING), FAVORITES(R.string.tab_favorites, FeedType.FOLLOWING),
    TRAINING(R.string.tab_workouts), CALENDAR(R.string.tab_calendar), RECORD(R.string.tab_record);

    val label get() = localized(labelText)
}

// The search and scroll position of a feed tab.
internal class FeedView {
    var query by mutableStateOf("")
    var searching by mutableStateOf(false)
    val list = LazyListState()
}

/** Which tab is chosen and which screens are open above it. Screens are described in AppScreens.kt. */
internal class Navigator(private val store: FeedStore, private val demo: Boolean, scope: CoroutineScope,
                         private val clubs: ClubRequests) {
    private val views = Tab.entries.filter { it.feed != null }.associateWith { FeedView() }
    private var lastFeed by mutableStateOf(Tab.MINE)
    private var chosen by mutableStateOf(Tab.MINE)
    var tab: Tab
        get() = chosen
        set(value) {
            chosen = value
            if (value.feed != null) lastFeed = value
        }
    // The feed on the screen, or the one shown before the training list, the calendar or the recorder.
    val feed get() = store[requireNotNull(lastFeed.feed)]
    val view get() = views.getValue(lastFeed)

    // The screen on top is the last one.
    val layers = mutableStateListOf<Layer>()
    val pinned get() = layers.isNotEmpty()
    val screens = Screens(scope)
    val places: List<Any> get() = listOf(FEED) + layers

    fun restore(saved: SavedScreens) {
        if (pinned || saved.owner == null || saved.owner != store.ownerId) return
        val restored = try {
            saved.layers.map { it to it.route.layer(store, clubs) }
        } catch (_: RuntimeException) {
            return
        }
        for ((item, layer) in restored) {
            screens.restore(layer, item.id)
            layers += layer
        }
    }

    fun openWorkout(item: Workout, mapFirst: Boolean = false) {
        if (store.workouts.current(item) != null) layers += Layer.Detail(item, mapFirst)
    }

    // From a notification, a profile, a map: often only the ID is known. A loaded card has more to show meanwhile.
    fun openLinkedWorkout(item: Workout) = openLinkedWorkout(item, openComments = false)

    fun openLinkedWorkout(item: Workout, openComments: Boolean) {
        val target = layers.asReversed().firstNotNullOfOrNull { layer -> (layer as? Layer.OfWorkout)?.item?.takeIf { it.same(item) } }
            ?: store.find(item) ?: item
        openWorkout(target)
        if (openComments) openComments(target)
    }

    // The activity may be missing from the loaded feeds. Then it opens from its calendar line, and the
    // activity page fills in the rest.
    fun openFromCalendar(entry: CalendarEntry, date: LocalDate) {
        val line = Workout(entry.id, localized(R.string.tab_you), entry.name, entry.sport, calendarDate(date), emptyList(), 0, 0, mine = true)
        openWorkout(store.find(line) ?: line)
    }

    fun openCreatedActivity(id: String, title: String, sport: String) =
        openLinkedWorkout(Workout.ref(id, mine = true, title = title).copy(author = localized(R.string.tab_you), sport = sport))

    fun openComments(item: Workout) {
        if (store.workouts.current(item) != null) layers += Layer.Discussion(item)
    }

    fun openPhotos(item: Workout, start: Int) {
        layers += Layer.Photos(item.photos, start, item.photos.associate { it.url to item })
    }

    fun openAthlete(person: Person) {
        if ((layers.lastOrNull() as? Layer.Athlete)?.person?.id != person.id) layers += Layer.Athlete(person)
    }

    fun openLikers(item: Workout, comment: Comment? = null) {
        val source = when {
            demo -> null
            comment != null -> LikeSource.Reply(comment.id)
            else -> LikeSource.Activity(item.id ?: return)
        }
        layers += Layer.Likers(source, comment != null)
    }

    fun pop() {
        if (layers.isNotEmpty()) layers.removeAt(layers.lastIndex)
    }

    // Closes this screen only, even when it is already gone or no longer on top.
    fun close(layer: Layer) {
        layers.remove(layer)
    }

    // After a deletion: screens with nothing left to show.
    fun closeEmpty() {
        layers.removeAll { it.emptyWithout(store.workouts) }
    }

    companion object {
        const val FEED = "feed"
    }
}
