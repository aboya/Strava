package dev.stride.reader.map

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.club.sorted
import dev.stride.reader.workout.Channel
import dev.stride.reader.workout.heightAt
import dev.stride.reader.workout.points
import java.util.Locale
import kotlin.math.*

// Where the athlete was after this many metres. The original distance stream shares indices with
// the route points, so privacy gaps stay gaps and give no position.
private class RoutePlaces(route: Route, meters: (Int) -> Double?) {
    private val lines = route.segments.map { line ->
        var last = Double.NEGATIVE_INFINITY
        line.mapNotNull { point ->
            meters(point.index)?.takeIf { it >= last }?.let { last = it; it to point }
        }
    }.filter { it.isNotEmpty() }

    fun at(distance: Double): MapPoint? {
        val line = lines.firstOrNull { distance in it.first().first..it.last().first } ?: return null
        val index = line.binarySearchBy(distance) { it.first }
        if (index >= 0) return line[index].second
        val (m0, a) = line[-index - 2]
        val (m1, b) = line[-index - 1]
        val f = (distance - m0) / (m1 - m0)
        return MapPoint(a.x + (b.x - a.x) * f, a.y + (b.y - a.y) * f)
    }
}

// Charts under the full-screen map, in the order of their buttons: bolt, heart, speedometer, mountains.
private enum class Track(val color: Color) {
    POWER(Channel.POWER.color), HEART(Channel.HEART.color), PACE(Channel.PACE.color), HEIGHT(Color(0xFF8CC47C));

    // Rides read better as speed. The same button then shows km/h.
    fun label(onFoot: Boolean) = when (this) {
        PACE -> if (onFoot) localized(R.string.channel_pace) else localized(R.string.channel_speed)
        HEART -> localized(R.string.channel_heart)
        POWER -> localized(R.string.channel_power)
        HEIGHT -> localized(R.string.channel_height)
    }
}

private fun Profile.points(track: Track) = when (track) {
    Track.HEART -> heart
    Track.PACE -> pace
    Track.POWER -> power
    Track.HEIGHT -> altitude
}

private fun Profile.tracks() = Track.entries.filter { points(it).size > 1 }

// Climb from the start to each height sample. The ±1 m dead band matches the total in parseProfile.
internal fun climbed(heights: List<Point>): List<Point> {
    var held: Double? = null
    var total = 0.0
    return heights.map { point ->
        val level = (held ?: point.value).coerceIn(point.value - 1, point.value + 1)
        total += max(0.0, level - (held ?: level))
        held = level
        Point(point.meters, total)
    }
}

private val panelInk = Color(0xFF15202A)

// The full-screen map. Side buttons open charts under it. A tap or drag on any chart moves a cursor
// over every open chart and a ball along the route. [panels] lie over the map and end where the charts begin.
@Composable
internal fun RouteTracks(route: Route?, source: MapTiles?, profile: Profile?, onFoot: Boolean,
                         highlight: Route? = null, focusRoute: Route? = null, focusAreas: List<MapInsets> = emptyList(),
                         controlsTop: Dp = 0.dp, panels: @Composable BoxScope.() -> Unit = {}) {
    val tracks = profile?.tracks().orEmpty()
    var shown by remember { mutableStateOf(emptySet<Track>()) }
    var at by remember { mutableDoubleStateOf(0.0) }
    val open = tracks.filter { it in shown }
    // The panel keeps its last charts while it slides away.
    var kept by remember { mutableStateOf(emptyList<Track>()) }
    if (open.isNotEmpty() && open != kept) kept = open
    val places = remember(route, profile) {
        val streams = profile?.streams
        if (route != null && streams != null) RoutePlaces(route, streams::meters) else null
    }
    val cursor = when {
        open.isEmpty() || route == null || profile == null -> null
        places != null -> places.at(at)
        // Laps carry no stream indices. The share of the drawn length is the nearest estimate.
        else -> route.at(at / profile.distance)
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxWidth().weight(1f)) {
            RouteMap(route, source, null, Modifier.fillMaxSize(), cursor = cursor, rotatable = true,
                highlight = highlight, focusRoute = focusRoute, focusAreas = focusAreas, controlsTop = controlsTop) {
                for (track in tracks) {
                    val on = track in shown
                    val name = track.label(onFoot)
                    MapButton(if (on) stringResource(R.string.hide_chart, name) else stringResource(R.string.show_chart, name),
                        if (on) track.color else null, onClick = { shown = if (on) shown - track else shown + track }) {
                        TrackIcon(track, if (on) panelInk else track.color)
                    }
                }
                if (tracks.isNotEmpty()) Spacer(Modifier.height(6.dp))
            }
            panels()
        }
        if (profile != null) {
            AnimatedVisibility(open.isNotEmpty(), enter = expandVertically() + fadeIn(),
                exit = shrinkVertically() + fadeOut()) {
                TrackPanel(profile, kept, onFoot, at) { at = it }
            }
        }
    }
}

// All charts at once, for a recording without a map to put their buttons on.
@Composable
internal fun TrackCharts(profile: Profile, onFoot: Boolean) {
    var at by remember(profile) { mutableDoubleStateOf(0.0) }
    TrackPanel(profile, profile.tracks(), onFoot, at) { at = it }
}

@Composable
private fun TrackPanel(profile: Profile, tracks: List<Track>, onFoot: Boolean, at: Double, seek: (Double) -> Unit) {
    val total = profile.distance
    // The bottom margin keeps the panel clear of the system gesture bar.
    Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface).animateContentSize()
        .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 16.dp)) {
        for (track in tracks) key(track) {
            TrackGraph(profile, track, onFoot, at, seek)
            Spacer(Modifier.height(6.dp))
        }
        // The height chart has its own label. Laps give height from the start, not above sea level.
        val height = profile.heightAt(at)?.takeIf { !profile.byLap && Track.HEIGHT !in tracks }
        Text(buildString {
            append(stringResource(R.string.km_of_km, String.format(Locale.ROOT, "%.2f", at / 1000), String.format(Locale.ROOT, "%.2f", total / 1000)))
            if (height != null) append(stringResource(R.string.height_note, height.roundToInt()))
        }, Modifier.fillMaxWidth(), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
            lineHeight = 15.sp, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

// A compact chart over the whole distance. The plot is inset so the cursor stays reachable at both ends.
@Composable
private fun TrackGraph(profile: Profile, track: Track, onFoot: Boolean, at: Double, seek: (Double) -> Unit) {
    val speed = track == Track.PACE && !onFoot
    val raw = profile.points(track)
    val points = remember(raw, speed) {
        if (speed) raw.filter { it.value > 0 }.map { Point(it.meters, 3600 / it.value) } else raw
    }
    val gain = remember(raw, track) { if (track == Track.HEIGHT) climbed(raw) else emptyList() }
    // Stops make pace spike. Its range skips the outer 2 % so the shape stays readable.
    val (low, high) = remember(points) {
        val sorted = points.map { it.value }.sorted()
        val trim = if (track == Track.PACE) .02 else 0.0
        val a = sorted[(sorted.size * trim).toInt()]
        val b = sorted[(sorted.size * (1 - trim)).toInt().coerceAtMost(sorted.lastIndex)]
        val pad = max((b - a) * .12, 1.0)
        (a - pad) to (b + pad)
    }
    val total = profile.distance
    val color = track.color
    val value = points.interpolate(at)
    val reading = when {
        value == null -> "—"
        speed -> stringResource(R.string.speed_value, String.format(Locale.ROOT, "%.1f", value))
        track == Track.PACE -> stringResource(R.string.pace_value, duration(value))
        track == Track.HEART -> stringResource(R.string.heart_value, value.roundToInt())
        track == Track.POWER -> stringResource(R.string.power_value, value.roundToInt())
        else -> {
            val climb = gain.interpolate(at)?.roundToInt() ?: 0
            if (profile.byLap) stringResource(R.string.relative_height_climb, String.format(Locale.ROOT, "%+d", value.roundToInt()), climb)
            else stringResource(R.string.height_climb, value.roundToInt(), climb)
        }
    }
    val inset = 10.dp
    Box(Modifier.fillMaxWidth().height(56.dp).background(Color.White.copy(alpha = .05f), RoundedCornerShape(10.dp))
        .semantics { contentDescription = "${track.label(onFoot)}: $reading" }
        .pointerInput(total) {
            fun place(x: Float) = seek(((x - inset.toPx()) / (size.width - 2 * inset.toPx())).coerceIn(0f, 1f) * total)
            detectTapGestures { place(it.x) }
        }.pointerInput(total) {
            fun place(x: Float) = seek(((x - inset.toPx()) / (size.width - 2 * inset.toPx())).coerceIn(0f, 1f) * total)
            detectHorizontalDragGestures { change, _ ->
                change.consume()
                place(change.position.x)
            }
        }) {
        Canvas(Modifier.matchParentSize()) {
            val left = inset.toPx()
            val right = size.width - inset.toPx()
            val top = 6.dp.toPx()
            val bottom = size.height - 4.dp.toPx()
            fun x(meters: Double) = left + (right - left) * (meters / total).toFloat()
            // A faster pace is a lower number, so it is drawn upside down.
            fun y(v: Double): Float {
                val f = ((v - low) / (high - low)).toFloat().coerceIn(0f, 1f)
                return bottom - (bottom - top) * if (track == Track.PACE && !speed) 1 - f else f
            }
            val line = Path()
            points.forEachIndexed { i, p -> if (i == 0) line.moveTo(x(p.meters), y(p.value)) else line.lineTo(x(p.meters), y(p.value)) }
            val area = Path().apply {
                addPath(line)
                lineTo(x(points.last().meters), bottom)
                lineTo(x(points.first().meters), bottom)
                close()
            }
            drawPath(area, Brush.verticalGradient(listOf(color.copy(alpha = .45f), color.copy(alpha = .06f)), top, bottom))
            drawPath(line, color, style = Stroke(1.6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            val cursorX = x(at)
            drawLine(Color.White.copy(alpha = .85f), Offset(cursorX, 0f), Offset(cursorX, size.height), 1.4.dp.toPx())
            if (value != null) {
                val center = Offset(cursorX, y(value))
                drawCircle(color.copy(alpha = .35f), 6.dp.toPx(), center)
                drawCircle(Color.White, 3.dp.toPx(), center)
            }
        }
        Row(Modifier.align(Alignment.TopStart).padding(start = 6.dp, top = 5.dp)
            .background(Color.Black.copy(alpha = .55f), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 1.dp), verticalAlignment = Alignment.CenterVertically) {
            TrackIcon(track, color, Modifier.size(12.dp))
            Text(reading, Modifier.padding(start = 4.dp), color = color, fontSize = 12.sp, lineHeight = 15.sp,
                fontWeight = FontWeight.Bold, maxLines = 1, softWrap = false)
        }
    }
}

// Bolt for power, heart for pulse, speedometer for pace, mountains for height and climb.
@Composable
private fun TrackIcon(track: Track, ink: Color, modifier: Modifier = Modifier.size(22.dp)) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        fun shape(vararg corners: Pair<Float, Float>) = Path().apply {
            corners.forEachIndexed { i, (px, py) -> if (i == 0) moveTo(w * px, h * py) else lineTo(w * px, h * py) }
            close()
        }
        when (track) {
            Track.POWER -> drawPath(shape(.62f to .04f, .18f to .58f, .48f to .58f, .38f to .96f, .82f to .4f, .52f to .4f), ink)
            Track.HEART -> drawPath(Path().apply {
                moveTo(w * .5f, h * .88f)
                cubicTo(w * .14f, h * .62f, w * .02f, h * .42f, w * .1f, h * .26f)
                cubicTo(w * .2f, h * .08f, w * .44f, h * .1f, w * .5f, h * .28f)
                cubicTo(w * .56f, h * .1f, w * .8f, h * .08f, w * .9f, h * .26f)
                cubicTo(w * .98f, h * .42f, w * .86f, h * .62f, w * .5f, h * .88f)
                close()
            }, ink)
            Track.PACE -> {
                val stroke = max(1.4f, w * .1f)
                val radius = w * .4f
                val center = Offset(w * .5f, h * .56f)
                drawArc(ink, 150f, 240f, false, Offset(center.x - radius, center.y - radius), Size(radius * 2, radius * 2),
                    style = Stroke(stroke, cap = StrokeCap.Round))
                val angle = Math.toRadians(-50.0)
                drawLine(ink, center, Offset(center.x + radius * .72f * cos(angle).toFloat(),
                    center.y + radius * .72f * sin(angle).toFloat()), stroke, StrokeCap.Round)
                drawCircle(ink, stroke * 1.1f, center)
            }
            Track.HEIGHT -> {
                drawPath(shape(.02f to .86f, .38f to .18f, .74f to .86f), ink)
                drawPath(shape(.46f to .86f, .7f to .44f, .98f to .86f), ink)
            }
        }
    }
}
