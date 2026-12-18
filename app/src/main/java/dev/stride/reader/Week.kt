package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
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

internal enum class StreakIcon(val drawable: Int) {
    RUN(R.drawable.ic_streak_run),
    RIDE(R.drawable.ic_ride),
    WALK(R.drawable.ic_walk),
    SWIM(R.drawable.ic_swim),
    OTHER(R.drawable.ic_sport);

    companion object {
        fun of(sport: String): StreakIcon = when (WeekSport.of(sport)) {
            WeekSport.RUN -> RUN
            WeekSport.RIDE -> RIDE
            WeekSport.WALK -> WALK
            null -> when (sport.lowercase().filter(Char::isLetter)) {
                "бег", "трейл" -> RUN
                "велосипед", "велотренажёр", "велотренажер" -> RIDE
                "ходьба", "поход" -> WALK
                "swim", "swimming", "плавание" -> SWIM
                else -> OTHER
            }
        }
    }
}

internal const val MINE_MIN_DAYS = 7L

internal fun mineCutoffSeconds(now: ZonedDateTime): Long =
    now.toLocalDate().minusDays(MINE_MIN_DAYS).atStartOfDay(now.zone).toEpochSecond()

internal data class StreakDay(
    val date: LocalDate,
    val icon: StreakIcon?,
    val count: Int,
    val isToday: Boolean,
    val isFuture: Boolean,
    val ids: List<String> = emptyList()
)

internal data class StreakSummary(val weeks: Int?, val active: Boolean, val label: String)

internal fun streakWeeksLabel(weeks: Int): String {
    val tail = weeks % 100
    return when {
        tail % 10 == 1 && tail != 11 -> "Неделя"
        tail % 10 in 2..4 && tail !in 12..14 -> "Недели"
        else -> "Недель"
    }
}

internal fun streakSummary(stats: AthleteStats?): StreakSummary {
    val raw = stats?.streakWeeks
    val active = raw != null && raw > 0 && !stats.expired
    val shown = when {
        raw == null -> null
        stats.expired -> 0
        else -> raw
    }
    return StreakSummary(shown, active, streakWeeksLabel(shown ?: 0))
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

    fun streakDays(rows: List<TrainingStat>): List<StreakDay> {
        val today = now.toLocalDate()
        val sunday = monday.plusDays(6)
        val byDay = rows.distinctBy { it.id }.mapNotNull { row ->
            val time = row.instant(now.zone) ?: return@mapNotNull null
            val date = time.atZone(now.zone).toLocalDate()
            if (date < monday || date > sunday) null else date to (row to time)
        }.groupBy({ it.first }, { it.second })
        return (0L..6L).map { offset ->
            val date = monday.plusDays(offset)
            val entries = byDay[date].orEmpty()
            val primary = entries.maxWithOrNull(
                compareBy<Pair<TrainingStat, Instant>> { it.first.seconds ?: 0L }.thenBy { it.second }
            )?.first
            val ids = entries.sortedByDescending { it.second }.map { it.first.id }
            StreakDay(date, primary?.let { StreakIcon.of(it.sport) }, entries.size, date == today, date.isAfter(today), ids)
        }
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
