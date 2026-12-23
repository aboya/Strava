package dev.stride.reader

// Groups decide icons, the streams to ask for and which summary a workout shows.
enum class SportFamily { RUN, RIDE, WALK, SWIM, OTHER }

/**
 * Strava activity types. [code] is the wire name, [label] the one name the app shows for it.
 * Every code-to-label map in the app comes from here; screens compare [Workout.kind], never labels.
 */
enum class Sport(val code: String, private val labelText: ModelText, val family: SportFamily) {
    RUN("Run", ModelText.RUN, SportFamily.RUN),
    TRAIL_RUN("TrailRun", ModelText.TRAIL, SportFamily.RUN),
    VIRTUAL_RUN("VirtualRun", ModelText.VIRTUAL_RUN, SportFamily.RUN),
    RIDE("Ride", ModelText.RIDE, SportFamily.RIDE),
    VIRTUAL_RIDE("VirtualRide", ModelText.VIRTUAL_RIDE, SportFamily.RIDE),
    MOUNTAIN_BIKE_RIDE("MountainBikeRide", ModelText.MOUNTAIN_BIKE_RIDE, SportFamily.RIDE),
    GRAVEL_RIDE("GravelRide", ModelText.GRAVEL_RIDE, SportFamily.RIDE),
    E_BIKE_RIDE("EBikeRide", ModelText.E_BIKE, SportFamily.RIDE),
    E_MOUNTAIN_BIKE_RIDE("EMountainBikeRide", ModelText.E_MOUNTAIN_BIKE, SportFamily.RIDE),
    HANDCYCLE("Handcycle", ModelText.HANDCYCLE, SportFamily.RIDE),
    VELOMOBILE("Velomobile", ModelText.VELOMOBILE, SportFamily.RIDE),
    WALK("Walk", ModelText.WALK, SportFamily.WALK),
    HIKE("Hike", ModelText.HIKE, SportFamily.WALK),
    SWIM("Swim", ModelText.SWIM, SportFamily.SWIM),
    WORKOUT("Workout", ModelText.WORKOUT, SportFamily.OTHER),
    KAYAK("Kayak", ModelText.KAYAK, SportFamily.OTHER),
    GOLF("Golf", ModelText.GOLF, SportFamily.OTHER),
    SAIL("Sail", ModelText.SAIL, SportFamily.OTHER),
    CANOE("Canoe", ModelText.CANOE, SportFamily.OTHER),
    ALPINE_SKI("AlpineSki", ModelText.ALPINE_SKI, SportFamily.OTHER),
    BACKCOUNTRY_SKI("BackcountrySki", ModelText.BACKCOUNTRY_SKI, SportFamily.OTHER),
    ICE_SKATE("IceSkate", ModelText.ICE_SKATE, SportFamily.OTHER),
    INLINE_SKATE("InlineSkate", ModelText.INLINE_SKATE, SportFamily.OTHER),
    KITESURF("Kitesurf", ModelText.KITESURF, SportFamily.OTHER),
    NORDIC_SKI("NordicSki", ModelText.NORDIC_SKI, SportFamily.OTHER),
    ROCK_CLIMBING("RockClimbing", ModelText.ROCK_CLIMBING, SportFamily.OTHER),
    ROLLER_SKI("RollerSki", ModelText.ROLLER_SKI, SportFamily.OTHER),
    ROWING("Rowing", ModelText.ROWING, SportFamily.OTHER),
    SKATEBOARD("Skateboard", ModelText.SKATEBOARD, SportFamily.OTHER),
    SNOWSHOE("Snowshoe", ModelText.SNOWSHOE, SportFamily.OTHER),
    STAND_UP_PADDLE("StandUpPaddle", ModelText.STAND_UP_PADDLE, SportFamily.OTHER),
    SURFING("Surfing", ModelText.SURFING, SportFamily.OTHER),
    WINDSURF("Windsurf", ModelText.WINDSURF, SportFamily.OTHER),
    WHEELCHAIR("Wheelchair", ModelText.WHEELCHAIR, SportFamily.OTHER);

    val label get() = localized(labelText)

    val running get() = family == SportFamily.RUN
    val riding get() = family == SportFamily.RIDE
    // Runs, rides and their virtual kinds have best efforts on the website.
    val hasEfforts get() = this in setOf(RUN, TRAIL_RUN, VIRTUAL_RUN, RIDE, VIRTUAL_RIDE)
    // Foot workouts show pace and grade adjusted pace in the summary.
    val onFoot get() = family == SportFamily.RUN || family == SportFamily.WALK

    companion object {
        private val byCode = entries.associateBy { it.code }
        private val byLabel = entries.associateBy { it.label }

        // Code to label, in the order above.
        val labels: Map<String, String> = entries.associate { it.code to it.label }
        // The choice offered before the website sends its own list.
        val common: Map<String, String> = listOf(RUN, RIDE, WALK, SWIM, HIKE, TRAIL_RUN, VIRTUAL_RIDE, WORKOUT)
            .associateTo(LinkedHashMap()) { it.code to it.label }

        fun fromCode(code: String?): Sport? = code?.let(byCode::get)

        // A workout keeps the label. Old caches may hold the code or a label from before this list.
        fun of(text: String?): Sport? = text?.trim()?.let { byLabel[it] ?: byCode[it] }

        // The label for a code, the code itself when Strava sends a type not listed here.
        fun label(code: String?, fallback: String = localized(ModelText.WORKOUT)): String =
            fromCode(code)?.label ?: code?.takeIf { it.isNotBlank() } ?: fallback
    }
}

val Workout.kind: Sport? get() = if (sportCode != null) Sport.fromCode(sportCode) else Sport.of(sport)
