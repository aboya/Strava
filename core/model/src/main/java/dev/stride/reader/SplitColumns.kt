package dev.stride.reader

import java.util.Locale
import kotlin.math.roundToInt
import kotlin.math.sqrt

// Watts per heartbeat on flat ground and up a slope. The derivation and the calibration are in
// docs/power-heart-grade.md. Change the calibration there and here together.
object HeartCost {
    private const val G = 9.81

    // Minetti et al. 2002, treadmill running cost in J/(kg·m) above the flat cost 3.6, for grade i = rise / run.
    // Divided by i, so the flat limit needs no special case.
    private fun extraCostPerGrade(i: Double) = 19.5 + 46.3 * i - 43.3 * i * i - 30.4 * i * i * i + 155.4 * i * i * i * i

    // Share of the extra metabolic cost that becomes lifting work, g·sin(θ) per unit of extra cost.
    // About 0.50 on a gentle slope, 0.41 at 10 % and 0.25 at 45 %.
    fun climbEfficiency(grade: Double): Double {
        val i = grade.coerceIn(0.0, MAX_GRADE)
        return G / sqrt(1 + i * i) / extraCostPerGrade(i)
    }

    // 0 on flat ground, growing with the slope. Only its shape is taken from the treadmill data.
    fun loss(grade: Double) = 1 - climbEfficiency(grade) / climbEfficiency(0.0)

    const val MAX_GRADE = .45

    // The athlete's own efforts at one heart rate: 425 W on the flat, 391 W at 7.2 % and 389 W at 10.86 %.
    // Each point is the factor that brings the climb back to the flat value.
    val calibration = listOf(.072 to 425.0 / 391, .1086 to 425.0 / 389)

    // Piecewise linear in loss(grade) through (0, 1) and each calibration point. Past the last point the last
    // slope continues. A descent gets no correction.
    fun factor(grade: Double): Double {
        if (!grade.isFinite() || grade <= 0) return 1.0
        val x = loss(grade)
        var previous = 0.0 to 1.0
        var slope = 0.0
        for ((g, k) in calibration) {
            val point = loss(g) to k
            slope = (point.second - previous.second) / (point.first - previous.first)
            if (x <= point.first) return previous.second + slope * (x - previous.first)
            previous = point
        }
        return previous.second + slope * (x - previous.first)
    }

    fun perBeat(watts: Double?, pulse: Int?) = if (watts != null && pulse != null && pulse > 0) watts / pulse else null

    fun hill(watts: Double?, pulse: Int?, grade: Double?) =
        if (grade == null) null else perBeat(watts, pulse)?.times(factor(grade))
}

// A value that a column of the splits table can show. A tap on the header moves to the next available one.
enum class SplitValue(private val titleText: ModelText) {
    TIME(ModelText.TIME), PACE(ModelText.PACE), HEIGHT(ModelText.GAIN_AND_LOSS), HEART(ModelText.HEART_RATE), POWER(ModelText.POWER),
    PER_BEAT(ModelText.WATTS_PER_BEAT), HILL(ModelText.WATTS_PER_BEAT_ADJUSTED), TEMPERATURE(ModelText.TEMPERATURE),
    CADENCE(ModelText.CADENCE);

    val title get() = localized(titleText)

    // Cadence from the streams counts one leg. On foot the table shows steps per minute.
    fun number(split: Split, steps: Boolean = true): Double? = when (this) {
        TIME -> split.seconds
        PACE -> split.pace.takeIf { it > 0 }
        HEIGHT -> (split.climb ?: split.elevation)?.toDouble()
        HEART -> split.pulse?.toDouble()
        POWER -> split.power
        PER_BEAT -> HeartCost.perBeat(split.power, split.pulse)
        HILL -> HeartCost.hill(split.power, split.pulse, split.grade)
        TEMPERATURE -> split.temperature
        CADENCE -> split.cadence?.let { if (steps) it * 2 else it }
    }

    fun text(split: Split, steps: Boolean = true): String {
        if (this == HEIGHT) return when {
            split.climb != null || split.descent != null -> "${split.climb ?: "—"}/${split.descent ?: "—"}"
            else -> split.elevation?.toString() ?: "—"
        }
        val value = number(split, steps) ?: return "—"
        return when (this) {
            TIME, PACE -> duration(value)
            PER_BEAT, HILL -> String.format(Locale.ROOT, "%.2f", value)
            TEMPERATURE -> "${value.roundToInt()}°"
            else -> value.roundToInt().toString()
        }
    }

    fun available(rows: List<Split>) = when (this) {
        TIME, PACE -> true
        HEIGHT -> rows.any { it.climb != null || it.elevation != null }
        else -> rows.any { number(it) != null }
    }

    companion object {
        // Columns as before: two left of the bars, three right of them. Absent data hides a column.
        val defaults = listOf(TIME, PACE, HEIGHT, HEART, POWER)
        const val LEFT = 2

        fun columns(rows: List<Split>) = defaults.filter { it.available(rows) }

        fun next(current: SplitValue, rows: List<Split>): SplitValue {
            val order = entries.filter { it.available(rows) }
            return order[(order.indexOf(current) + 1).mod(order.size)]
        }
    }
}
