package dev.stride.reader

import com.google.gson.JsonObject
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.max

data class MatchedEffort(
    val activityId: String,
    val name: String,
    val startEpoch: Long,
    val movingTime: Double,
    val averageSpeed: Double,
    val trendSpeed: Double? = null,
    val relativeEffort: Int? = null
) {
    val start: LocalDateTime = LocalDateTime.ofEpochSecond(startEpoch, 0, ZoneOffset.UTC)
    val paceSeconds: Double get() = 1000.0 / averageSpeed
    val paceText: String get() = duration(paceSeconds) + " /km"
    val timeText: String get() = duration(movingTime)

    fun toSegmentEffort(): SegmentEffort = SegmentEffort(
        id = activityId,
        seconds = movingTime,
        activityId = activityId,
        date = start.format(DateTimeFormatter.ISO_LOCAL_DATE_TIME),
        pace = paceText
    )

    fun workout(sport: String, author: String, avatar: String?, athleteId: String?) = Workout(
        id = activityId,
        author = author.ifBlank { localized(ModelText.YOU) },
        title = name.ifBlank { localized(ModelText.WORKOUT) },
        sport = sport,
        date = start.format(DateTimeFormatter.ofPattern("d MMM yyyy", java.util.Locale.forLanguageTag("ru"))),
        metrics = emptyList(),
        kudos = 0,
        comments = 0,
        mine = true,
        avatar = avatar,
        athleteId = athleteId
    )
}

data class MatchedRuns(
    val count: Int,
    val averageSpeed: Double,
    val minSpeed: Double,
    val maxSpeed: Double,
    val trendDirection: Int,
    val trendSpeeds: List<Double>,
    val currentTrendIndex: Int,
    val efforts: List<MatchedEffort>
) {
    fun current(activityId: String?): MatchedEffort? =
        efforts.firstOrNull { it.activityId == activityId } ?: efforts.firstOrNull()

    fun fastest(): MatchedEffort? = efforts.maxByOrNull { it.averageSpeed }

    companion object {
        private val numericId = StravaIds.pattern

        // Strava embeds matched runs inside pageView...similarActivitiesData({...}).
        // Returns null when the page has similarActivitiesData(null) or fewer than 2 efforts.
        fun parse(scripts: List<String>): MatchedRuns? {
            return parseObject(callArgument(scripts, ".similarActivitiesData(").asObj ?: return null)
        }

        internal fun parseObject(root: JsonObject): MatchedRuns? {
            val effortsArray = root.array("efforts") ?: return null
            val efforts = effortsArray.mapNotNull { el ->
                val e = el.asObj ?: return@mapNotNull null
                val id = e.text("activity_id").takeIf(numericId::matches) ?: return@mapNotNull null
                val speed = e.number("average_speed")?.takeIf { it > 0 } ?: return@mapNotNull null
                val moving = e.number("moving_time")?.takeIf { it > 0 } ?: return@mapNotNull null
                val epoch = e.text("start_date_local").toLongOrNull() ?: return@mapNotNull null
                val trend = e.number("trend_speed")?.takeIf { it > 0 }
                val re = e.obj("activity_values")?.obj("values")?.number("relative_effort")?.toInt()?.takeIf { it > 0 }
                MatchedEffort(id, e.text("activity_name"), epoch, moving, speed, trend, re)
            }.sortedByDescending { it.startEpoch }
            if (efforts.size < 2) return null
            val summary = root.obj("summary")
            val trend = root.obj("trend")
            val count = summary?.text("effort_count")?.toIntOrNull()?.coerceAtLeast(efforts.size) ?: efforts.size
            val minSpeed = summary?.number("min_average_speed")?.takeIf { it > 0 } ?: efforts.minOf { it.averageSpeed }
            val maxSpeed = summary?.number("max_average_speed")?.takeIf { it > 0 } ?: efforts.maxOf { it.averageSpeed }
            val avgSpeed = summary?.number("average_speed")?.takeIf { it > 0 } ?: efforts.map { it.averageSpeed }.average()
            val direction = trend?.text("direction")?.toIntOrNull() ?: 0
            val speeds = trend.array("speeds")
                ?.mapNotNull { it.asText?.toDoubleOrNull()?.takeIf { v -> v.isFinite() && v > 0 } }
                .orEmpty()
            val currentIdx = trend?.text("current_activity_index")?.toIntOrNull()?.coerceIn(0, max(0, speeds.lastIndex))
                ?: max(0, speeds.lastIndex)
            return MatchedRuns(count, avgSpeed, minSpeed, maxSpeed, direction, speeds, currentIdx, efforts)
        }
    }
}

fun sampleMatchedRuns(currentId: String?): MatchedRuns {
    val id = currentId?.takeIf { it.matches(StravaIds.pattern) } ?: "1001"
    val base = LocalDateTime.of(2026, 12, 18, 9, 0).toEpochSecond(ZoneOffset.UTC)
    val day = 86_400L
    val entries = listOf(
        MatchedEffort(id, "Утренняя пробежка", base, 3837.0, 1000.0 / 329.0, 1000.0 / 338.0, 13),
        MatchedEffort("1002", "Утренняя пробежка", base - 7 * day, 3982.0, 1000.0 / 341.0, 1000.0 / 346.0, 15),
        MatchedEffort("1003", "Утренняя пробежка", base - 28 * day, 3971.0, 1000.0 / 340.0, 1000.0 / 352.0, 13),
        MatchedEffort("1004", "Утренняя пробежка", base - 35 * day, 4173.0, 1000.0 / 357.0, 1000.0 / 356.0, 15),
        MatchedEffort("1005", "Утренняя пробежка", base - 56 * day, 4169.0, 1000.0 / 358.0, 1000.0 / 357.0, 13),
        MatchedEffort("1006", "Утренняя пробежка", base - 63 * day, 4171.0, 1000.0 / 358.0, 1000.0 / 355.0, 13),
        MatchedEffort("1007", "Утренняя пробежка", base - 120 * day, 4210.0, 1000.0 / 361.0, 1000.0 / 358.0, 14)
    )
    return MatchedRuns(
        count = entries.size,
        averageSpeed = entries.map { it.averageSpeed }.average(),
        minSpeed = entries.minOf { it.averageSpeed },
        maxSpeed = entries.maxOf { it.averageSpeed },
        trendDirection = 1,
        trendSpeeds = entries.reversed().mapNotNull { it.trendSpeed },
        currentTrendIndex = entries.lastIndex,
        efforts = entries
    )
}
