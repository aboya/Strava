package dev.stride.reader

/*
 * Typed Strava ids for requests that change something or build a URL. An id is checked once, when it
 * is made, so an athlete id cannot reach an activity URL and no text reaches a path. Models keep their
 * ids as text, as the site and the feed cache give them; requests take these types.
 */

@JvmInline
internal value class ActivityId(val value: String) {
    init {
        require(StravaIds.valid(value)) { "Not a Strava activity id" }
    }
    override fun toString() = value
}

@JvmInline
internal value class AthleteId(val value: String) {
    init {
        require(StravaIds.valid(value)) { "Not a Strava athlete id" }
    }
    override fun toString() = value
}

@JvmInline
internal value class ClubId(val value: String) {
    init {
        require(StravaIds.valid(value)) { "Not a Strava club id" }
    }
    override fun toString() = value
}

@JvmInline
internal value class SegmentId(val value: String) {
    init {
        require(StravaIds.valid(value)) { "Not a Strava segment id" }
    }
    override fun toString() = value
}

// The activity id of a workout that has one; only placeholders lack it.
internal val Workout.activityId get() = ActivityId(requireNotNull(id) { "Workout without id" })
