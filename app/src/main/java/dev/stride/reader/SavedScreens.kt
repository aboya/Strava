package dev.stride.reader

import com.google.gson.JsonDeserializer
import com.google.gson.JsonParseException
import com.google.gson.JsonSerializer
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.feed.storedGson
import java.lang.reflect.Modifier

// Screen arguments only. The website does not always return the sport on a detail page.
internal class WorkoutTarget(val id: String, val mine: Boolean, val sport: String, val sportCode: String?,
                             val athleteId: String?, val date: String) {
    fun resolve(store: FeedStore): Workout {
        val ref = Workout.ref(ActivityId(id).value, mine).copy(sport = sport, sportCode = sportCode,
            athleteId = athleteId, date = date)
        return store.find(ref) ?: ref
    }

    companion object {
        fun of(item: Workout) = item.id?.let {
            WorkoutTarget(it, item.mine, item.sport, item.sportCode, item.athleteId, item.date)
        }
    }
}

internal class SavedScreens(val schema: Int, val owner: String?, val layers: List<SavedLayer>) {
    companion object {
        private const val VERSION = 3
        private const val LIMIT = 100_000
        private val types = ScreenRoute.types.associateBy { it.simpleName }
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
            if (state.demo || !state.nav.pinned) return null
            val layers = state.nav.layers.map { SavedLayer(state.nav.screens.entry(it).id, it.route() ?: return null) }
            val text = gson.toJson(SavedScreens(schema, state.store.ownerId, layers))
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

// Names and types of the stored fields. Gson fills objects without their constructors, so a field added to a
// class would come back null: a changed layout makes the old text unreadable instead.
internal fun layoutOf(vararg types: Class<*>) = types.joinToString(";") { type ->
    type.name + type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
        .sortedBy { it.name }.joinToString(",") { it.name + ":" + it.genericType }
}
