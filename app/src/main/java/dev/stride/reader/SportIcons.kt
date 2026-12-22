package dev.stride.reader

internal fun sportIcon(sport: String) = when (Sport.of(sport)?.family) {
    SportFamily.RUN -> R.drawable.ic_run
    SportFamily.RIDE -> R.drawable.ic_ride
    SportFamily.WALK -> R.drawable.ic_walk
    SportFamily.SWIM -> R.drawable.ic_swim
    else -> R.drawable.ic_sport
}

internal val WeekSport.icon get() = when (this) {
    WeekSport.RUN -> R.drawable.ic_run
    WeekSport.RIDE -> R.drawable.ic_ride
    WeekSport.WALK -> R.drawable.ic_walk
}

internal val StreakIcon.drawable get() = when (this) {
    StreakIcon.RUN -> R.drawable.ic_streak_run
    StreakIcon.RIDE -> R.drawable.ic_ride
    StreakIcon.WALK -> R.drawable.ic_walk
    StreakIcon.SWIM -> R.drawable.ic_swim
    StreakIcon.OTHER -> R.drawable.ic_sport
}
