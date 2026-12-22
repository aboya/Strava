package dev.stride.reader

// Groups decide icons, the streams to ask for and which summary a workout shows.
internal enum class SportFamily { RUN, RIDE, WALK, SWIM, OTHER }

/**
 * Strava activity types. [code] is the wire name, [label] the one name the app shows for it.
 * Every code-to-label map in the app comes from here; screens compare [Workout.kind], never labels.
 */
internal enum class Sport(val code: String, val label: String, val family: SportFamily) {
    RUN("Run", "Бег", SportFamily.RUN),
    TRAIL_RUN("TrailRun", "Трейл", SportFamily.RUN),
    VIRTUAL_RUN("VirtualRun", "Виртуальный бег", SportFamily.RUN),
    RIDE("Ride", "Велосипед", SportFamily.RIDE),
    VIRTUAL_RIDE("VirtualRide", "Велотренажёр", SportFamily.RIDE),
    MOUNTAIN_BIKE_RIDE("MountainBikeRide", "Горный велосипед", SportFamily.RIDE),
    GRAVEL_RIDE("GravelRide", "Гравийник", SportFamily.RIDE),
    E_BIKE_RIDE("EBikeRide", "Электровелосипед", SportFamily.RIDE),
    E_MOUNTAIN_BIKE_RIDE("EMountainBikeRide", "Электро-МТБ", SportFamily.RIDE),
    HANDCYCLE("Handcycle", "Хэндбайк", SportFamily.RIDE),
    VELOMOBILE("Velomobile", "Веломобиль", SportFamily.RIDE),
    WALK("Walk", "Ходьба", SportFamily.WALK),
    HIKE("Hike", "Поход", SportFamily.WALK),
    SWIM("Swim", "Плавание", SportFamily.SWIM),
    WORKOUT("Workout", "Тренировка", SportFamily.OTHER),
    KAYAK("Kayak", "Каяк", SportFamily.OTHER),
    GOLF("Golf", "Гольф", SportFamily.OTHER),
    SAIL("Sail", "Парусный спорт", SportFamily.OTHER),
    CANOE("Canoe", "Каноэ", SportFamily.OTHER),
    ALPINE_SKI("AlpineSki", "Горные лыжи", SportFamily.OTHER),
    BACKCOUNTRY_SKI("BackcountrySki", "Скитур", SportFamily.OTHER),
    ICE_SKATE("IceSkate", "Коньки", SportFamily.OTHER),
    INLINE_SKATE("InlineSkate", "Ролики", SportFamily.OTHER),
    KITESURF("Kitesurf", "Кайтсёрфинг", SportFamily.OTHER),
    NORDIC_SKI("NordicSki", "Лыжи", SportFamily.OTHER),
    ROCK_CLIMBING("RockClimbing", "Скалолазание", SportFamily.OTHER),
    ROLLER_SKI("RollerSki", "Лыжероллеры", SportFamily.OTHER),
    ROWING("Rowing", "Гребля", SportFamily.OTHER),
    SKATEBOARD("Skateboard", "Скейтборд", SportFamily.OTHER),
    SNOWSHOE("Snowshoe", "Снегоступы", SportFamily.OTHER),
    STAND_UP_PADDLE("StandUpPaddle", "Сапборд", SportFamily.OTHER),
    SURFING("Surfing", "Сёрфинг", SportFamily.OTHER),
    WINDSURF("Windsurf", "Виндсёрфинг", SportFamily.OTHER),
    WHEELCHAIR("Wheelchair", "Кресло-коляска", SportFamily.OTHER);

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
        fun label(code: String?, fallback: String = "Тренировка"): String =
            fromCode(code)?.label ?: code?.takeIf { it.isNotBlank() } ?: fallback
    }
}

internal val Workout.kind: Sport? get() = if (sportCode != null) Sport.fromCode(sportCode) else Sport.of(sport)

internal fun sportIcon(sport: String) = when (Sport.of(sport)?.family) {
    SportFamily.RUN -> R.drawable.ic_run
    SportFamily.RIDE -> R.drawable.ic_ride
    SportFamily.WALK -> R.drawable.ic_walk
    SportFamily.SWIM -> R.drawable.ic_swim
    else -> R.drawable.ic_sport
}
