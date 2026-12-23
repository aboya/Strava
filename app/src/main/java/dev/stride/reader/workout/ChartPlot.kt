package dev.stride.reader.workout

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.graphics.*
import dev.stride.reader.*
import dev.stride.reader.R
import java.util.Locale
import kotlin.math.*

internal val paceBlue = Color(0xFF679FE0)
internal val heartRed = Color(0xFFEF7474)
internal val powerViolet = Color(0xFFB792EE)

internal enum class Channel(@StringRes private val titleText: Int, @StringRes private val unitText: Int, val color: Color, val scale: Scale) {
    HEART(R.string.heart_rate, R.string.unit_bpm, heartRed, Scale.PULSE),
    PACE(R.string.pace, R.string.unit_per_km, paceBlue, Scale.PACE),
    POWER(R.string.power, R.string.tuesday_short, powerViolet, Scale.POWER);

    val title get() = localized(titleText)
    val unit get() = localized(unitText)
}

internal fun Profile.points(channel: Channel) = when (channel) {
    Channel.HEART -> heart
    Channel.PACE -> pace
    Channel.POWER -> power
}

// The shape behind a distance plot: the terrain or another measurement on its own scale.
internal enum class Backdrop(@StringRes private val titleText: Int, val channel: Channel?) {
    ALTITUDE(R.string.height, null),
    POWER(R.string.power, Channel.POWER),
    PACE(R.string.pace, Channel.PACE),
    HEART(R.string.heart_rate, Channel.HEART);

    val title get() = localized(titleText)
}

internal fun Effort.backdrop(backdrop: Backdrop): Double? = when (backdrop) {
    Backdrop.ALTITUDE -> null
    Backdrop.POWER -> power
    Backdrop.PACE -> pace
    Backdrop.HEART -> heart
}

internal fun mcpBackdrops(channel: Channel, efforts: List<Effort>): List<Backdrop> =
    Backdrop.entries.filter { backdrop ->
        backdrop.channel != null && backdrop.channel != channel && efforts.count { it.backdrop(backdrop) != null } > 1
    }

internal fun Profile.series(backdrop: Backdrop) = backdrop.channel?.let(::points) ?: altitude

// The cursor position as a share of the plot width. It belongs to one view of the chart: a switch
// of curve, axis or scale hides it. The object itself lives as long as the chart, so gesture
// handlers started once keep reaching it after any switch.
internal class ChartCursor(view: String = "", fraction: Double? = null) {
    var view = view
    private var mark by mutableStateOf(view to fraction)
    val marker get() = mark.second.takeIf { mark.first == view }

    fun pick(fraction: Double) {
        mark = view to fraction
    }

    companion object {
        val Saver = listSaver<ChartCursor, Any?>({ listOf(it.mark.first, it.mark.second) }) {
            ChartCursor(it[0] as String, it[1] as Double?)
        }
    }
}

// HIGH is the best sustained value: the fastest pace, the highest pulse or power.
internal enum class Curve { OFF, HIGH, LOW }

internal fun Profile.efforts(channel: Channel, curve: Curve, byDistance: Boolean = false): List<Effort> {
    val data = (if (byDistance) curves?.byDistance else curves) ?: return emptyList()
    return when (curve) {
        Curve.OFF -> emptyList()
        Curve.HIGH -> when (channel) {
            Channel.HEART -> data.heartHigh
            Channel.PACE -> data.pace
            Channel.POWER -> data.power
        }
        Curve.LOW -> if (channel == Channel.HEART) data.heartLow else emptyList()
    }
}

internal fun curveName(channel: Channel, curve: Curve, byDistance: Boolean = false) = when {
    curve == Curve.LOW -> localized(R.string.min_heart)
    channel == Channel.PACE -> localized(R.string.best_pace)
    channel == Channel.HEART -> localized(R.string.max_heart)
    else -> localized(R.string.max_power)
} + if (byDistance) localized(R.string.curve_on_distance) else localized(R.string.curve_for_time)

internal fun length(meters: Double) =
    if (meters < 999.5) localized(R.string.meters_value, meters.roundToInt()) else localized(R.string.km_value, String.format(Locale.ROOT, "%.2f", meters / 1000))

internal fun span(seconds: Double): String {
    val s = seconds.roundToInt()
    return when {
        s < 60 -> localized(R.string.seconds_value, s)
        s < 3600 && s % 60 == 0 -> localized(R.string.minutes_value, s / 60)
        s % 3600 == 0 -> localized(R.string.hours_value, s / 3600)
        else -> duration(seconds)
    }
}

internal fun defaultChartView(views: Map<ChartView, List<ChartBar>>, hasLinePoints: Boolean): ChartView {
    val km = views[ChartView.KILOMETERS].orEmpty()
    if (km.size >= 2 || !hasLinePoints) return views.keys.first()
    val laps = views[ChartView.LAPS].orEmpty()
    return if (laps.size >= 2) ChartView.LAPS else ChartView.LINE
}

// About five round intervals of time.
internal fun timeStep(seconds: Double) = listOf(5, 10, 15, 30, 60, 120, 300, 600, 900, 1200, 1800, 3600, 7200, 10800, 21600)
    .firstOrNull { seconds / it <= 6 }?.toDouble() ?: 43200.0

internal fun clockMark(seconds: Double): String {
    val s = seconds.roundToInt()
    return when {
        s < 60 -> localized(R.string.seconds_value, s)
        s < 3600 -> localized(R.string.minutes_value, s / 60)
        s % 3600 == 0 -> localized(R.string.hours_value, s / 3600)
        else -> String.format(Locale.ROOT, "%d:%02d", s / 3600, s / 60 % 60)
    }
}

internal fun step(range: Double): Double {
    val power = 10.0.pow(floor(log10(range)))
    return power * when {
        range <= power * 1.25 -> 1.0
        range <= power * 2.5 -> 2.0
        range <= power * 6 -> 5.0
        else -> 10.0
    }
}

/** A mark on the X axis: its share of the plot width and its label. */
internal data class AxisMark(val at: Double, val text: String)

/**
 * The chart with its switches resolved: a plot over distance or moving time, or a curve of the best
 * windows over time or length. Positions along X are metres, seconds of a window or window length.
 */
internal class ChartPlot(
    val profile: Profile, val channel: Channel, val curve: Curve, val byDistance: Boolean, val clocked: Boolean,
    val logarithmic: Boolean, val bars: List<ChartBar>, val behind: Backdrop?
) {
    val byTime = curve != Curve.OFF
    val points = profile.points(channel)
    val efforts = profile.efforts(channel, curve, byDistance)
    val average = if (byTime) null else when (channel) {
        Channel.HEART -> profile.pulse?.toDouble()
        Channel.PACE -> profile.averagePace
        Channel.POWER -> profile.averagePower?.toDouble()
    }
    val axis = chartAxis(when {
        byTime -> efforts.map { it.value }
        bars.isNotEmpty() -> bars.mapNotNull { it.value }
        else -> points.map { it.value }
    }, average, channel.scale)

    // Distance plots can also run along moving time.
    private val timeline = profile.movingClock()
    private val total = timeline?.last()?.value ?: 0.0
    private val moments = timeline?.map { Point(it.value, it.meters) }.orEmpty()
    private val distance = profile.distance
    private val shortest = efforts.firstOrNull()?.along() ?: 1.0
    private val longest = efforts.lastOrNull()?.along() ?: 1.0
    val scalable get() = byTime && longest > shortest

    private val behindPoints = when {
        behind == null -> emptyList()
        byTime -> efforts.mapNotNull { e -> e.backdrop(behind)?.let { Point(e.along(), it) } }
        else -> profile.series(behind)
    }
    val heights = behindPoints.map { Point(it.meters, shape(it.value)) }
    private val base = heights.minOfOrNull { it.value } ?: 0.0
    private val peak = heights.maxOfOrNull { it.value } ?: 0.0

    private fun Effort.along() = if (byDistance) meters else seconds

    // Speed rather than pace keeps slow stretches from flattening the rest of the shape.
    fun shape(v: Double) = if (behind == Backdrop.PACE) 1000 / v else v

    /** Height of a backdrop value between the lowest and the highest one. */
    fun relief(height: Double) = if (peak == base) .5 else (height - base) / (peak - base)

    /** The line of the chart when it has no bars. */
    val series get() = if (byTime) efforts.map { Point(it.along(), it.value) } else points

    fun label(value: Double) = if (channel == Channel.PACE) duration(value) else value.roundToInt().toString()

    /** Share of the plot width: distance or moving time run linearly, effort windows by choice. */
    fun fraction(at: Double) = when {
        byTime && longest <= shortest -> 0.0
        byTime && logarithmic -> ln(at / shortest) / ln(longest / shortest)
        byTime -> (at - shortest) / (longest - shortest)
        clocked -> (timeline?.interpolate(at) ?: 0.0) / total
        else -> at / distance
    }

    /** The position under a share of the plot width, the inverse of [fraction]. */
    fun position(share: Double) = when {
        byTime && logarithmic -> exp(ln(shortest) + share * (ln(longest) - ln(shortest)))
        byTime -> shortest + share * (longest - shortest)
        clocked -> moments.interpolate(share * total)
        else -> share * distance
    }

    fun effortAt(at: Double) = if (byTime) efforts.effortAt(at, byDistance, logarithmic) else null

    fun valueAt(at: Double) = when {
        byTime -> effortAt(at)?.value
        bars.isNotEmpty() -> bars.barAt(at)
        else -> points.interpolate(at)
    }

    /** Moving time at a distance from the start. */
    fun timeAt(meters: Double) = timeline?.interpolate(meters) ?: 0.0

    fun backdropAt(at: Double): Double? = when {
        byTime -> heights.takeIf { it.isNotEmpty() && at in it.first().meters..it.last().meters }
            ?.interpolate(at, logarithmic)?.let { if (behind == Backdrop.PACE) 1000 / it else it }
        behind == Backdrop.ALTITUDE -> profile.heightAt(at)
        else -> behindPoints.interpolate(at)
    }

    /** Marks of a logarithmic axis. One at the very end stays: a 5 km run often records a few metres less. */
    fun windowMarks(): List<AxisMark> {
        val marks = if (byDistance) listOf(100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000, 100000, 200000)
            else listOf(5, 15, 30, 60, 120, 300, 600, 1200, 1800, 3600, 7200, 10800, 18000, 36000)
        return marks.filter { it > shortest * 1.05 && it <= longest * 1.01 }.map { mark ->
            AxisMark(fraction(mark.toDouble()), when {
                !byDistance -> span(mark.toDouble())
                mark < 1000 -> localized(R.string.meters_value, mark)
                else -> localized(R.string.km_value, mark / 1000)
            })
        }
    }

    /** Round steps from the start of a linear axis: metres, or seconds of moving time. */
    fun linearMarks(): List<AxisMark> {
        val (start, end) = when {
            byTime -> shortest to longest
            clocked -> 0.0 to total
            else -> 0.0 to distance
        }
        val seconds = clocked || byTime && !byDistance
        val interval = if (seconds) timeStep(end) else step(end / 5)
        return (1..12).map { it * interval }.takeWhile { it < end * .97 }.filter { it > start }.map { mark ->
            AxisMark((mark - start) / (end - start), when {
                seconds -> clockMark(mark)
                mark < 999.5 -> localized(R.string.meters_value, mark.roundToInt())
                else -> localized(R.string.km_value, (mark / 1000).toString().removeSuffix(".0"))
            })
        }
    }

    /** The value label at a position: the value, where it is, and the backdrop there. */
    fun callout(at: Double): List<String> = listOfNotNull(
        "${valueAt(at)?.let(::label) ?: "—"} ${channel.unit}",
        if (byTime) effortAt(at)?.let { "${span(it.seconds)} · ${length(it.meters)}" } ?: "—"
        else {
            val km = localized(R.string.km_value, String.format(Locale.ROOT, "%.2f", at / 1000))
            if (clocked) "${duration(timeAt(at))} · $km" else km
        },
        behind?.let { backdropText(it, backdropAt(at)) }
    )

    private fun backdropText(behind: Backdrop, back: Double?) = when {
        back == null -> "—"
        behind == Backdrop.ALTITUDE && profile.byLap -> localized(R.string.height_from_start, String.format(Locale.ROOT, "%+.0f", back))
        behind == Backdrop.ALTITUDE -> localized(R.string.meters_value, back.roundToInt())
        behind == Backdrop.PACE -> localized(R.string.pace_value, duration(back))
        behind == Backdrop.HEART -> localized(R.string.beats_value, back.roundToInt())
        else -> "${back.roundToInt()} ${behind.channel?.unit}"
    }
}

/** Moving time along the distance, when the activity has it. */
internal fun Profile.movingClock() = clock.takeIf { it.size > 1 && it.last().value > 0 }
