package dev.stride.reader

import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.round

internal fun probeClock(value: String?): LocalTime {
    if (value == null || !value.matches(Regex("""\d\d:\d\d:\d\d"""))) throw BadProbe("time")
    return runCatching { LocalTime.parse(value) }.getOrNull() ?: throw BadProbe("time")
}

// Resolve the player's wall clock on the phone, including activities crossing midnight.
internal fun replaySecond(reference: FlybyTrack, clock: LocalTime, zone: ZoneId = ZoneId.systemDefault()): Double {
    val start = Instant.ofEpochSecond(reference.start.toLong()).atZone(zone)
    val today = start.with(clock)
    val second = (if (today < start) today.plusDays(1) else today).toEpochSecond().toDouble()
    if (second > reference.end) throw BadProbe("outside_replay")
    return second
}

internal fun flybyReport(reference: FlybyTrack, participant: FlybyTrack, clock: LocalTime,
                         zone: ZoneId = ZoneId.systemDefault()): Map<String, Any?> {
    val second = replaySecond(reference, clock, zone)
    val gaps = FlybyGaps(reference, participant)
    val leader = reference === participant
    fun ahead(t: Double) = when {
        participant.at(t) == null || reference.at(t) == null -> null
        leader -> 0
        else -> gaps.ahead(t)
    }
    val gap = ahead(second)
    val status = when {
        gap != null -> "ok"
        reference.at(second) == null -> "reference_missing"
        participant.at(second) == null -> "participant_missing"
        gaps.passageCount(second) > 1 -> "ambiguous"
        else -> "no_confirmed_passage"
    }
    fun relative(t: Double) = round((t - second) * 10000) / 10000
    fun trackInfo(track: FlybyTrack) = mapOf("start" to relative(track.start), "end" to relative(track.end),
        "samples" to track.times.size, "segments" to track.route.segments.size,
        "nearbySamples" to track.times.filter { it in second - 60..second + 60 }.map(::relative))
    val r = reference.at(second)
    val p = participant.at(second)
    val meters = if (r == null || p == null) null else
        hypot(r.x - p.x, r.y - p.y) * 40_075_017 * cos(Math.toRadians(r.latitude))
    val intervals = participant.matches.asSequence().zipWithNext().filter { (a, b) ->
        minOf(a.time, b.time) <= second + 60 && maxOf(a.time, b.time) >= second - 60
    }.map { (a, b) ->
        var reason: String? = null
        val length = sharedMeters(reference, participant, a, b) { reason = it }
        mapOf("reference" to listOf(relative(a.reference), relative(b.reference)),
            "participant" to listOf(relative(a.time), relative(b.time)), "meters" to length, "rejected" to reason)
    }.toList()
    return mapOf("status" to status, "aheadSeconds" to gap, "separationMeters" to meters,
        "reference" to trackInfo(reference), "participant" to trackInfo(participant),
        "matches" to participant.matches.size, "intervals" to intervals,
        "nearbyAheadSeconds" to (-10..10).associateWith { ahead(second + it) })
}
