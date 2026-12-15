package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import java.time.DayOfWeek
import java.time.Instant
import java.time.ZoneOffset
import java.time.ZonedDateTime
import java.time.temporal.TemporalAdjusters
import java.util.UUID

internal enum class WeekSport(val label: String, val icon: Int) {
    RUN("Бег", R.drawable.ic_run), RIDE("Вело", R.drawable.ic_ride), WALK("Ходьба", R.drawable.ic_walk);

    companion object {
        fun of(sport: String): WeekSport? = when (val key = sport.lowercase().filter(Char::isLetter)) {
            "walk", "walking", "hike", "hiking", "stroll", "nordicwalking", "rucking" -> WALK
            "handcycle", "velomobile", "cycling", "mountainbike", "mtb" -> RIDE
            else -> when {
                key.endsWith("run") || key == "running" -> RUN
                key.endsWith("ride") -> RIDE
                else -> null
            }
        }
    }
}

internal data class WeekTotals(val count: Int, val seconds: Long, val meters: Double) {
    operator fun minus(other: WeekTotals) =
        WeekTotals(count - other.count, seconds - other.seconds, meters - other.meters)
}

internal class WeekWindow(val now: ZonedDateTime) {
    val monday = now.toLocalDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
    val start = monday.atStartOfDay(now.zone).toInstant()
    val previous = monday.minusWeeks(1).atStartOfDay(now.zone).toInstant()
    val previousEnd = now.minusWeeks(1).toInstant()

    fun totals(rows: List<TrainingStat>, sports: Set<WeekSport>, last: Boolean = false): WeekTotals {
        val from = if (last) previous else start
        val through = if (last) previousEnd else now.toInstant()
        val selected = rows.distinctBy { it.id }.filter {
            val time = it.instant(now.zone) ?: error("Missing start")
            time >= from && time <= through && (sports.isEmpty() || WeekSport.of(it.sport) in sports)
        }
        return WeekTotals(selected.size, selected.sumOf { it.seconds ?: 0L }, selected.sumOf { it.meters ?: 0.0 })
    }
}

internal data class WeekHistory(val checked: Long, val since: Long, val rows: List<TrainingStat>) {
    fun covers(window: WeekWindow) = since <= window.previous.epochSecond && checked >= window.start.toEpochMilli()
}

internal typealias TrainingLoader = suspend (TrainingFilter, String, Int) -> TrainingPage

// The site pages by local start time. Stop only when even the westernmost offset is before
// the requested instant. A repeated page is an error, never a successful partial total.
internal suspend fun trainingSince(
    cutoffLocal: Long, filter: TrainingFilter = TrainingFilter(), load: TrainingLoader = ActivityApi::training
): List<TrainingStat> {
    val search = UUID.randomUUID().toString()
    val rows = linkedMapOf<String, TrainingStat>()
    var page = 1
    while (true) {
        val result = load(filter, search, page)
        val before = rows.size
        for (row in result.stats) rows.putIfAbsent(row.id, row)
        if (result.next == null || result.stats.any { (it.local ?: Long.MAX_VALUE) < cutoffLocal }) break
        check(rows.size > before) { "Repeated training page" }
        page = result.next
    }
    return rows.values.toList()
}

internal suspend fun weekHistory(window: WeekWindow, load: TrainingLoader = ActivityApi::training): WeekHistory {
    val rows = trainingSince(window.previous.epochSecond + ZoneOffset.MIN.totalSeconds, load = load)
    return WeekHistory(window.now.toInstant().toEpochMilli(), window.previous.epochSecond,
        rows.filter { (it.instant(window.now.zone) ?: error("Missing start")) >= window.previous })
}
