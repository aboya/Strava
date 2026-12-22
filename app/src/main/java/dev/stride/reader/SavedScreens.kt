package dev.stride.reader

import java.lang.reflect.Modifier

/**
 * The open screens as text in the saved state of the Activity. Android gives it back after it killed the process
 * in the background. Loaded data is not in it: a restored screen loads again.
 */
internal class SavedScreens(val schema: Int, val owner: String?, val selected: Workout?, val outside: Boolean,
                            val mapFirst: Boolean, val layers: List<SavedLayer>) {
    companion object {
        // The saved state of all windows together must stay below the binder limit of 1 MB.
        private const val LIMIT = 100_000

        // See FeedCache.schema: text written by another build of the app is not read.
        private val layout = layoutOf(SavedScreens::class.java, SavedLayer::class.java, Workout::class.java,
            Metric::class.java, Photo::class.java, Comment::class.java, Person::class.java, Challenge::class.java,
            Position::class.java, SegmentEffort::class.java, ClubSummary::class.java, GalleryChallenge::class.java,
            ActivityStats::class.java, Award::class.java, Highlight::class.java).hashCode()

        fun write(state: TimelineState): String? {
            if (state.demo || !state.pinned) return null
            // Everything above a screen that cannot be saved is lost with it.
            val layers = state.layers.map { SavedLayer.of(it, state.screens.entry(it).id) }
                .takeWhile { it != null }.filterNotNull()
            val selected = state.selected
            for (count in layers.size downTo 0) {
                val text = storedGson.toJson(SavedScreens(layout, state.store.ownerId, selected, state.outside != null,
                    selected != null && state.mapFirst?.same(selected) == true, layers.take(count)))
                if (text.length <= LIMIT) return text
            }
            return null
        }

        fun read(text: String): SavedScreens? = try {
            storedGson.fromJson(text, SavedScreens::class.java)?.takeIf { it.schema == layout }
        } catch (_: com.google.gson.JsonParseException) {
            null
        }
    }
}

// One class for all kinds: only the fields of the kind are filled.
internal class SavedLayer(
    val id: String, val kind: String,
    val workout: Workout? = null, val flag: Boolean = false, val mapFirst: Boolean = false,
    val person: Person? = null, val club: ClubSummary? = null, val challenge: GalleryChallenge? = null,
    val target: String? = null, val sport: String? = null, val efforts: List<SegmentEffort>? = null,
    val mine: Boolean = false,
    val photos: List<Photo>? = null, val start: Int = 0, val workouts: Map<String, Workout>? = null
) {
    fun layer(owner: String?): Layer? = when (kind) {
        "detail" -> workout?.let { Layer.Detail(it, flag, mapFirst) }
        "discussion" -> workout?.let { Layer.Discussion(it) }
        "athlete" -> person?.let { Layer.Athlete(it) }
        "club" -> club?.let { Layer.Club(ClubState(it, owner)) }
        "challenge" -> challenge?.let { Layer.Challenge(it) }
        "likers" -> target?.let { Layer.Likers(LikeSource.Activity(it), false) }
        "reply-likers" -> target?.let { Layer.Likers(LikeSource.Reply(it), true) }
        "photos" -> photos?.let { Layer.Photos(it, start, workouts.orEmpty()) }
        "segment" -> efforts()?.let { Layer.ProfileSegment(target.orEmpty(), sport.orEmpty(), it.first(), mine, flag) }
        "comparison" -> efforts()?.let { Layer.Comparison(target.orEmpty(), sport.orEmpty(), it, person?.id) }
        else -> plain[kind]
    }

    // The copy runs the constructor, which fills the fields that are not stored.
    private fun efforts() = efforts?.map { it.copy() }?.ifEmpty { null }

    companion object {
        private val plain = mapOf("maps" to Layer.Maps, "tracks" to Layer.Tracks, "manual" to Layer.ManualWorkout,
            "settings" to Layer.StravaSettings, "gear" to Layer.Gear, "segments" to Layer.Segments,
            "routes" to Layer.Routes, "challenges" to Layer.Challenges, "clubs" to Layer.Clubs)

        // Null for a screen that lives on the loaded data of the one below it.
        fun of(layer: Layer, id: String): SavedLayer? = when (layer) {
            is Layer.SegmentMap -> null
            is Layer.Detail -> SavedLayer(id, "detail", workout = layer.workout, flag = layer.fromLink,
                mapFirst = layer.mapFirst)
            is Layer.Discussion -> SavedLayer(id, "discussion", workout = layer.workout)
            is Layer.Athlete -> SavedLayer(id, "athlete", person = layer.person)
            is Layer.Club -> SavedLayer(id, "club", club = layer.club.summary)
            is Layer.Challenge -> SavedLayer(id, "challenge", challenge = layer.challenge)
            is Layer.Likers -> when (val source = layer.source) {
                is LikeSource.Activity -> SavedLayer(id, "likers", target = source.id)
                is LikeSource.Reply -> SavedLayer(id, "reply-likers", target = source.id)
                null -> null
            }
            is Layer.Photos -> SavedLayer(id, "photos", photos = layer.photos, start = layer.start,
                workouts = layer.workouts)
            is Layer.ProfileSegment -> SavedLayer(id, "segment", target = layer.segmentId, sport = layer.sport,
                efforts = listOf(layer.effort), mine = layer.mine, flag = layer.compare)
            is Layer.Comparison -> SavedLayer(id, "comparison", target = layer.segmentId, sport = layer.sport,
                efforts = layer.attempts, person = layer.personalId?.let { Person(it, "", null) })
            else -> plain.entries.firstOrNull { it.value === layer }?.let { SavedLayer(id, it.key) }
        }
    }
}

// Names and types of the stored fields. Gson fills objects without their constructors, so a field added to a
// class would come back null: a changed layout makes the old text unreadable instead.
internal fun layoutOf(vararg types: Class<*>) = types.joinToString(";") { type ->
    type.name + type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
        .sortedBy { it.name }.joinToString(",") { it.name + ":" + it.genericType }
}
