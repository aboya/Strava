package dev.stride.reader

import com.google.gson.JsonDeserializer
import com.google.gson.JsonParseException
import com.google.gson.JsonSerializer
import java.lang.reflect.Modifier

// Screen arguments only. The website does not always return the sport on a detail page.
internal class WorkoutTarget(val id: String, val mine: Boolean, val sport: String, val sportCode: String?,
                             val athleteId: String?, val date: String) {
    fun resolve(store: FeedStore): Workout {
        val ref = Workout.ref(ActivityId(id).value, mine).copy(sport = sport, sportCode = sportCode,
            athleteId = athleteId, date = date)
        return store.workouts.current(store.find(ref) ?: ref) ?: ref
    }

    companion object {
        fun of(item: Workout) = item.id?.let {
            WorkoutTarget(it, item.mine, item.sport, item.sportCode, item.athleteId, item.date)
        }
    }
}

internal class SavedScreens(val schema: Int, val owner: String?, val selected: WorkoutTarget?, val outside: Boolean,
                            val mapFirst: Boolean, val layers: List<SavedLayer>) {
    companion object {
        private const val VERSION = 2
        private const val LIMIT = 100_000
        // Explicit allowlist. No class is loaded from a name supplied by saved state.
        private val types = listOf(ScreenRoute.Page::class.java, ScreenRoute.Detail::class.java,
            ScreenRoute.Discussion::class.java, ScreenRoute.Athlete::class.java, ScreenRoute.Club::class.java,
            ScreenRoute.Challenge::class.java, ScreenRoute.Likers::class.java, ScreenRoute.Album::class.java,
            ScreenRoute.SegmentMap::class.java, ScreenRoute.Segment::class.java, ScreenRoute.Comparison::class.java)
            .associateBy { it.simpleName }
        private val layout = layoutOf(SavedScreens::class.java, SavedLayer::class.java, WorkoutTarget::class.java,
            Person::class.java, SegmentEffort::class.java, ClubSummary::class.java, GalleryChallenge::class.java,
            *types.values.toTypedArray())
        private val schema = "$VERSION/$layout".hashCode()
        private val gson = storedGson.newBuilder()
            .registerTypeAdapter(ScreenRoute::class.java, JsonSerializer<ScreenRoute> { route, _, context ->
                context.serialize(route, route.javaClass).asJsonObject.apply { addProperty("type", route.javaClass.simpleName) }
            })
            .registerTypeAdapter(ScreenRoute::class.java, JsonDeserializer<ScreenRoute> { json, _, context ->
                val type = types[json.asJsonObject.field("type")] ?: throw JsonParseException("Unknown route")
                context.deserialize<ScreenRoute>(json, type)
            }).create()

        fun write(state: TimelineState): String? {
            if (state.demo || !state.pinned) return null
            val layers = state.layers.map { layer ->
                val route = ScreenRoute.of(layer) ?: return null
                SavedLayer(state.screens.entry(layer).id, route)
            }
            val selected = state.selected
            val target = selected?.let { WorkoutTarget.of(it) ?: return null }
            val text = gson.toJson(SavedScreens(schema, state.store.ownerId, target, state.outside != null,
                selected != null && state.mapFirst?.same(selected) == true, layers))
            return text.takeIf { it.length <= LIMIT }
        }

        fun read(text: String): SavedScreens? = try {
            gson.fromJson(text, SavedScreens::class.java)?.takeIf { it.schema == schema && it.layers.all { entry ->
                !entry.id.isNullOrBlank() && types.containsKey(entry.route.javaClass.simpleName)
            } }
        } catch (_: RuntimeException) {
            null
        }
    }
}

internal class SavedLayer(val id: String, val route: ScreenRoute)

internal sealed interface ScreenRoute {
    fun layer(store: FeedStore): Layer

    class Page(val key: String) : ScreenRoute {
        override fun layer(store: FeedStore) = plain.getValue(key)
    }
    class Detail(val target: WorkoutTarget, val fromLink: Boolean, val mapFirst: Boolean) : ScreenRoute {
        override fun layer(store: FeedStore) = Layer.Detail(target.resolve(store), fromLink, mapFirst)
    }
    class Discussion(val target: WorkoutTarget) : ScreenRoute {
        override fun layer(store: FeedStore) = Layer.Discussion(target.resolve(store))
    }
    class Athlete(val person: Person) : ScreenRoute {
        override fun layer(store: FeedStore) = Layer.Athlete(person)
    }
    class Club(val summary: ClubSummary) : ScreenRoute {
        override fun layer(store: FeedStore) = Layer.Club(ClubState(summary, store.ownerId))
    }
    class Challenge(val challenge: GalleryChallenge) : ScreenRoute {
        override fun layer(store: FeedStore) = Layer.Challenge(challenge)
    }
    class Likers(val target: String, val reply: Boolean) : ScreenRoute {
        override fun layer(store: FeedStore) =
            Layer.Likers(if (reply) LikeSource.Reply(target) else LikeSource.Activity(target), reply)
    }
    class Album(val activityId: String?, val athleteId: String?, val start: Int, val link: Boolean) : ScreenRoute {
        override fun layer(store: FeedStore) = Layer.Photos(emptyList(), start, emptyMap(), activityId, athleteId, link)
    }
    class SegmentMap(val tab: String, val segmentId: String?) : ScreenRoute {
        override fun layer(store: FeedStore) = Layer.SegmentMap(
            SegmentCollection(SegmentTab.entries.first { it.path == tab }), segmentId = segmentId, restored = true)
    }
    // The effort picks are bounded by the comparison limit. Rebuild transient dates via copy().
    class Segment(val id: String, val sport: String, val effort: SegmentEffort, val mine: Boolean,
                  val compare: Boolean) : ScreenRoute {
        override fun layer(store: FeedStore) = Layer.ProfileSegment(id, sport, effort.copy(), mine, compare)
    }
    class Comparison(val id: String, val sport: String, val attempts: List<SegmentEffort>,
                     val personalId: String?) : ScreenRoute {
        override fun layer(store: FeedStore) = Layer.Comparison(id, sport, attempts.map { it.copy() }, personalId)
    }

    companion object {
        private val plain = mapOf("maps" to Layer.Maps, "tracks" to Layer.Tracks, "manual" to Layer.ManualWorkout,
            "settings" to Layer.StravaSettings, "gear" to Layer.Gear, "segments" to Layer.Segments,
            "routes" to Layer.Routes, "challenges" to Layer.Challenges, "clubs" to Layer.Clubs)

        fun of(layer: Layer): ScreenRoute? = when (layer) {
            Layer.Maps, Layer.Tracks, Layer.ManualWorkout, Layer.StravaSettings, Layer.Gear,
            Layer.Segments, Layer.Routes, Layer.Challenges, Layer.Clubs -> Page(plain.entries.first { it.value === layer }.key)
            is Layer.SegmentMap -> SegmentMap(layer.collection.tab.path, layer.segmentId)
            is Layer.Detail -> WorkoutTarget.of(layer.workout)?.let { Detail(it, layer.fromLink, layer.mapFirst) }
            is Layer.Discussion -> WorkoutTarget.of(layer.workout)?.let(::Discussion)
            is Layer.Athlete -> Athlete(layer.person)
            is Layer.Club -> Club(layer.club.summary)
            is Layer.Challenge -> Challenge(layer.challenge)
            is Layer.Likers -> when (val source = layer.source) {
                is LikeSource.Activity -> Likers(source.id, false)
                is LikeSource.Reply -> Likers(source.id, true)
                null -> null
            }
            is Layer.Photos -> Album(layer.activityId, layer.athleteId, layer.start, layer.link)
            is Layer.ProfileSegment -> Segment(layer.segmentId, layer.sport, layer.effort, layer.mine, layer.compare)
            is Layer.Comparison -> Comparison(layer.segmentId, layer.sport, layer.attempts, layer.personalId)
        }
    }
}

// Names and types of the stored fields. Gson fills objects without their constructors, so a field added to a
// class would come back null: a changed layout makes the old text unreadable instead.
internal fun layoutOf(vararg types: Class<*>) = types.joinToString(";") { type ->
    type.name + type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
        .sortedBy { it.name }.joinToString(",") { it.name + ":" + it.genericType }
}
