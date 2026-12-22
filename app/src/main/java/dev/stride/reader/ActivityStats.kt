package dev.stride.reader

import kotlin.math.abs

// Labels of the summary cells. Parsers name metrics with them and the stats below read them back,
// so a label is spelled in one place.
internal object MetricLabel {
    const val DISTANCE = "Дистанция"
    const val PACE = "Темп"
    const val TIME = "Время"
    const val ELEVATION = "Набор высоты"
    const val SPEED = "Скорость"
    const val MOVING = "В движении"
    const val ELAPSED = "Общее время"
    const val CALORIES = "Калории"
    const val HEART = "Пульс"
    const val CADENCE = "Каденс"
    const val POWER = "Мощность"
    const val GAP = "GAP"

    // English labels of the website.
    val site = mapOf(
        "Distance" to DISTANCE, "Pace" to PACE, "Time" to TIME,
        "Elevation" to ELEVATION, "Elev Gain" to ELEVATION,
        "Speed" to SPEED, "Moving Time" to MOVING,
        "Elapsed Time" to ELAPSED, "Calories" to CALORIES,
        "Heart Rate" to HEART, "Cadence" to CADENCE, "Power" to POWER
    )
}

internal const val METERS_PER_MILE = 1609.344

private val units = mapOf("km/h" to "км/ч", "mi/h" to "ми/ч", "km" to "км", "mi" to "ми", "ft" to "фт", "m" to "м",
    "bpm" to "уд/мин")
private val unit = Regex("""(?<!\p{L})(?:km/h|mi/h|km|mi|ft|m|bpm)(?!\p{L})""")

// Units of the website in Russian, the same for the feed, the lists and the activity page.
internal fun siteUnits(value: String) = value.replace(unit) { units.getValue(it.value) }

/**
 * The numbers behind the summary cells, read once from their text. Calculations use these,
 * not the labels: a changed label or unit gives null here instead of a wrong number.
 */
data class ActivityStats(
    val distanceMeters: Double? = null,
    val movingSeconds: Int? = null,
    val elapsedSeconds: Int? = null,
    val elevationGainMeters: Double? = null,
    val calories: Int? = null,
    val rawDistance: Boolean = false,
    val rawElevation: Boolean = false
) {
    // A formatted distance/elevation on the page has less precision than a raw training row. A larger
    // difference than the rounding means that the workout changed, for example after a crop.
    internal fun mergePage(page: ActivityStats): ActivityStats {
        fun same(raw: Double?, shown: Double?, step: Double) = shown == null || raw != null && abs(raw - shown) <= step
        val keepDistance = rawDistance && !page.rawDistance && same(distanceMeters, page.distanceMeters, METERS_PER_MILE / 100)
        val keepElevation = rawElevation && !page.rawElevation && same(elevationGainMeters, page.elevationGainMeters, 1.0)
        return ActivityStats(
            distanceMeters = if (keepDistance) distanceMeters else page.distanceMeters ?: distanceMeters,
            movingSeconds = page.movingSeconds ?: movingSeconds,
            elapsedSeconds = page.elapsedSeconds ?: elapsedSeconds,
            elevationGainMeters = if (keepElevation) elevationGainMeters else page.elevationGainMeters ?: elevationGainMeters,
            calories = page.calories ?: calories,
            rawDistance = keepDistance || page.rawDistance,
            rawElevation = keepElevation || page.rawElevation
        )
    }

    companion object {
        private val number = Regex("""^\s*([0-9]+(?:[  ,][0-9]{3})*(?:[.,][0-9]+)?)\s*(\p{L}*)""")

        // "10.2 км", "850 м", "6,2 mi", "1,234 ft". A comma before three digits groups thousands.
        internal fun meters(text: String?): Double? {
            val match = number.find(text ?: return null) ?: return null
            val raw = match.groupValues[1].replace(" ", "").replace(" ", "")
            val value = (if (Regex(",[0-9]{3}(?![0-9])").containsMatchIn(raw)) raw.replace(",", "")
                else raw.replace(',', '.')).toDoubleOrNull() ?: return null
            return when (match.groupValues[2].lowercase()) {
                "км", "km" -> value * 1000
                "м", "m", "" -> value
                "mi", "ми" -> value * METERS_PER_MILE
                "ft", "фт" -> value * 0.3048
                else -> null
            }
        }

        fun of(metrics: List<Metric>, elapsed: Int? = null): ActivityStats {
            fun value(label: String) = metrics.firstOrNull { it.label == label }?.value
            return ActivityStats(
                distanceMeters = meters(value(MetricLabel.DISTANCE)),
                movingSeconds = clockSeconds(value(MetricLabel.MOVING)),
                elapsedSeconds = clockSeconds(value(MetricLabel.ELAPSED)) ?: elapsed,
                elevationGainMeters = meters(value(MetricLabel.ELEVATION)),
                calories = value(MetricLabel.CALORIES)?.filter(Char::isDigit)?.toIntOrNull()
            )
        }
    }
}

internal val Workout.stats get() = numbers ?: ActivityStats.of(metrics, elapsedSeconds)
