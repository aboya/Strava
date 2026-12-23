package dev.stride.reader.workout

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import kotlin.math.*

// The plot area inside the canvas: value labels stand to the left of it.
private val PLOT_LEFT = 39.dp
private val PLOT_RIGHT = 8.dp

@Composable
internal fun Graph(profile: Profile, channel: Channel, device: List<Split>) {
    val points = profile.points(channel)
    if (points.isEmpty()) return
    val modes = listOf(Curve.OFF) + listOf(Curve.HIGH, Curve.LOW).filter { profile.efforts(channel, it).size > 1 }
    var chosen by rememberSaveable(channel) { mutableStateOf(Curve.OFF) }
    val curve = chosen.takeIf { it in modes } ?: Curve.OFF
    val byTime = curve != Curve.OFF
    // Curves can also run along distance: the best window of each length.
    val lengths = byTime && profile.efforts(channel, curve, true).size > 1
    var alongDistance by rememberSaveable(channel) { mutableStateOf(false) }
    val byDistance = lengths && alongDistance
    // Distance plots can also run along moving time.
    val timed = profile.movingClock() != null
    var overTime by rememberSaveable(channel) { mutableStateOf(false) }
    val clocked = !byTime && timed && overTime
    val switchable = lengths || !byTime && timed
    var logarithmic by rememberSaveable(channel) { mutableStateOf(true) }
    val views = remember(profile, channel, device) { profile.chartViews(channel, device) }
    var preferred by rememberSaveable(channel) { mutableStateOf<ChartView?>(null) }
    val view = preferred?.takeIf { it in views } ?: defaultChartView(views, points.size >= 2)
    val bars = if (byTime) emptyList() else views.getValue(view)
    val cursor = rememberSaveable(channel, saver = ChartCursor.Saver) { ChartCursor() }
    cursor.view = "$curve/$byDistance/$clocked/$logarithmic"
    val backdrops = remember(profile, channel, curve, byDistance) {
        if (byTime) mcpBackdrops(channel, profile.efforts(channel, curve, byDistance))
        else Backdrop.entries.filter { it.channel != channel && profile.series(it).size > 1 }
    }
    var shade by rememberSaveable(channel) { mutableStateOf(Backdrop.ALTITUDE) }
    var curveShade by rememberSaveable(channel) { mutableStateOf<Backdrop?>(null) }
    val behind = (if (byTime) curveShade else shade)?.takeIf { it in backdrops } ?: backdrops.firstOrNull()
    val plot = remember(profile, channel, curve, byDistance, clocked, logarithmic, bars, behind) {
        ChartPlot(profile, channel, curve, byDistance, clocked, logarithmic, bars, behind)
    }
    val selected = cursor.marker?.let(plot::position)
    Row(Modifier.fillMaxWidth().heightIn(min = 70.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(channel.title, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        // The label keeps its own width and never wraps. A long one may cover the free space beside it.
        Box(Modifier.weight(1f).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
            if (selected != null) {
                val ink = Color(0xFF15202A)
                Column(Modifier.wrapContentWidth(unbounded = true).background(channel.color, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 5.dp)) {
                    plot.callout(selected).forEachIndexed { i, text ->
                        val size = if (i == 0) 16 else 12
                        Text(text, color = ink, fontSize = size.sp, lineHeight = (size + 3).sp, maxLines = 1, softWrap = false,
                            fontWeight = if (i == 0) FontWeight.Bold else null)
                    }
                }
            }
        }
        @Composable fun backdropSwitch() {
            if (behind != null && backdrops.size > 1) {
                val next = backdrops[(backdrops.indexOf(behind) + 1) % backdrops.size]
                BackdropButton(behind, next) { if (byTime) curveShade = next else shade = next }
            }
        }
        if (!byTime) backdropSwitch()
        if (!byTime && views.size > 1) {
            val next = views.keys.elementAt((views.keys.indexOf(view) + 1) % views.size)
            ViewButton(view, next, channel) { preferred = next }
        }
        if (modes.size > 1) {
            val next = modes[(modes.indexOf(curve) + 1) % modes.size]
            CurveButton(curve, next, channel, byDistance) { chosen = next }
        }
        if (byTime) backdropSwitch()
        if (plot.scalable) ScaleButton(logarithmic) { logarithmic = !logarithmic }
    }
    // Under the row, so a long curve name does not squeeze the value label.
    val note = listOfNotNull(if (byTime) curveName(channel, curve, byDistance) else null,
        stringResource(R.string.device_laps).takeIf { !byTime && view == ChartView.LAPS },
        stringResource(R.string.strava_estimate).takeIf { channel == Channel.POWER && profile.estimatedPower })
    if (note.isNotEmpty()) Text(note.joinToString(" · "), Modifier.padding(bottom = 6.dp), fontSize = 12.sp,
        lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Box(Modifier.fillMaxWidth().aspectRatio(1.55f)) {
        Canvas(Modifier.matchParentSize()
            .semantics {
                contentDescription = if (byTime) "${channel.title}. ${curveName(channel, curve, byDistance)}"
                    else localized(R.string.chart_description, if (clocked) localized(R.string.by_time) else localized(R.string.by_distance), channel.title)
            }
            .pointerInput(Unit) {
                detectTapGestures { point ->
                    cursor.pick(plotShare(point.x))
                }
            }.pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    cursor.pick(plotShare(change.position.x))
                }
            }) {
            drawChart(plot, selected, switchable)
        }
        // Under the unit label, centred on the Y axis.
        if (switchable) AxisButton(if (byTime) byDistance else !clocked,
            Modifier.align(Alignment.BottomStart).offset(x = PLOT_LEFT - 22.dp)) {
            if (byTime) alongDistance = !alongDistance else overTime = !overTime
        }
    }
    Spacer(Modifier.height(16.dp))
    Measures(profile, channel)
}

// Where a touch falls across the plot, 0 to 1.
private fun PointerInputScope.plotShare(x: Float): Double {
    val left = PLOT_LEFT.toPx()
    return ((x - left) / (size.width - left - PLOT_RIGHT.toPx())).toDouble().coerceIn(0.0, 1.0)
}

private fun DrawScope.drawChart(plot: ChartPlot, selected: Double?, switchable: Boolean) {
    val (from, to, tick) = plot.axis
    val pace = plot.channel == Channel.PACE
    val color = plot.channel.color
    val average = plot.average
    val bars = plot.bars
    val heights = plot.heights
    val value = selected?.let(plot::valueAt)
    val back = selected?.let(plot::backdropAt)
    val left = PLOT_LEFT.toPx()
    val right = size.width - PLOT_RIGHT.toPx()
    val top = 6.dp.toPx()
    val bottom = size.height - 30.dp.toPx()
    val grid = Color.White.copy(alpha = .21f)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        this.color = android.graphics.Color.WHITE
        textSize = 11.dp.toPx()
        textAlign = Paint.Align.RIGHT
    }
    val canvas = drawContext.canvas.nativeCanvas
    fun across(share: Double) = left + (right - left) * share.toFloat()
    fun x(at: Double) = across(plot.fraction(at))
    fun y(value: Double): Float {
        val fraction = ((value - from) / (to - from)).toFloat().coerceIn(0f, 1f)
        return top + (bottom - top) * if (pace) fraction else 1 - fraction
    }
    fun horizontal(y: Float) = drawLine(grid, Offset(left, y), Offset(right, y), 1.dp.toPx())
    fun vertical(x: Float) = drawLine(grid, Offset(x, top), Offset(x, bottom), 1.dp.toPx())
    horizontal(top)
    horizontal(bottom)
    vertical(left)
    vertical(right)
    for (i in 1 until ((to - from) / tick).roundToInt().coerceAtMost(30)) {
        val value = from + tick * i
        horizontal(y(value))
        canvas.drawText(plot.label(value), left - 6.dp.toPx(), y(value) + 4.dp.toPx(), paint)
    }
    canvas.drawText(plot.channel.unit, left - 6.dp.toPx(), bottom + 4.dp.toPx(), paint)
    paint.textAlign = Paint.Align.CENTER
    if (plot.byTime && plot.logarithmic) {
        // Labels keep clear of the axis switch.
        var last = left
        for (mark in plot.windowMarks()) {
            val at = min(across(mark.at), right)
            if (at - last < 44.dp.toPx()) continue
            last = at
            if (at < right) vertical(at)
            val center = min(at, size.width - paint.measureText(mark.text) / 2 - 1.dp.toPx())
            canvas.drawText(mark.text, center, bottom + 23.dp.toPx(), paint)
        }
    } else {
        for (mark in plot.linearMarks()) {
            val at = across(mark.at)
            vertical(at)
            if (switchable && at - left < 44.dp.toPx()) continue
            canvas.drawText(mark.text, at, bottom + 23.dp.toPx(), paint)
        }
    }
    // Terrain lies behind the data on a separate vertical scale. Its outline is drawn again
    // over the data, so the shape of the course stays visible under any value.
    fun heightY(h: Double): Float {
        return bottom - (bottom - top) * (.04f + .94f * plot.relief(h).toFloat())
    }
    val ridge = Path()
    if (heights.size > 1) {
        ridge.moveTo(x(heights.first().meters), heightY(heights.first().value))
        for (i in 1 until heights.size) ridge.lineTo(x(heights[i].meters), heightY(heights[i].value))
        val terrain = Path().apply {
            addPath(ridge)
            lineTo(x(heights.last().meters), bottom)
            lineTo(x(heights.first().meters), bottom)
            close()
        }
        drawPath(terrain, Color(0xFF676765).copy(alpha = .44f))
    }
    if (bars.isNotEmpty()) {
        for (bar in bars) {
            val value = bar.value ?: continue
            val startX = x(bar.start)
            val width = x(bar.end) - startX
            if (width <= 0f) continue
            val gap = min(2.dp.toPx(), width * .12f)
            val topY = y(value)
            drawRect(color, Offset(startX + gap / 2, topY), Size(width - gap, bottom - topY))
        }
    } else {
        val series = plot.series
        val path = Path()
        path.moveTo(left, bottom)
        path.lineTo(left, y(series.first().value))
        series.forEach { path.lineTo(x(it.meters), y(it.value)) }
        path.lineTo(right, y(series.last().value))
        path.lineTo(right, bottom)
        path.close()
        drawPath(path, color)
    }
    if (heights.size > 1) {
        // A dark edge under a light line reads on red, blue and violet alike.
        drawPath(ridge, Color.Black.copy(alpha = .28f), style = Stroke(2.6.dp.toPx(), join = StrokeJoin.Round))
        drawPath(ridge, Color(0xFFF4F4F0).copy(alpha = .62f), style = Stroke(1.2.dp.toPx(), join = StrokeJoin.Round))
    }
    if (average != null && average > 0) drawLine(Color.White, Offset(left, y(average)), Offset(right, y(average)),
        strokeWidth = 1.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())))
    if (selected != null) {
        val cursorX = x(selected)
        drawLine(Color.White, Offset(cursorX, 0f), Offset(cursorX, bottom), 1.7.dp.toPx())
        if (back != null && heights.size > 1) {
            val center = Offset(cursorX, heightY(plot.shape(back)))
            drawCircle(Color.White, 3.dp.toPx(), center)
            drawCircle(Color.DarkGray, 2.dp.toPx(), center)
        }
        if (value != null) {
            val center = Offset(cursorX, y(value))
            drawCircle(Color.White.copy(alpha = .35f), 6.dp.toPx(), center)
            drawCircle(Color.White, 3.dp.toPx(), center)
        }
    }
}

// The totals under the chart.
@Composable
private fun Measures(profile: Profile, channel: Channel) {
    when (channel) {
        Channel.PACE -> {
            if (profile.moving > 0) {
                Measure(stringResource(R.string.average_pace), stringResource(R.string.pace_value, duration(profile.averagePace)))
                Measure(stringResource(R.string.moving), duration(profile.moving))
            }
            if (profile.elapsed > 0) {
                Measure(stringResource(R.string.pace_with_pauses), stringResource(R.string.pace_value, duration(profile.elapsed * 1000 / profile.distance)))
                Measure(stringResource(R.string.elapsed_time), duration(profile.elapsed))
            }
            profile.fastest?.let { Measure(if (profile.byLap) stringResource(R.string.fastest_lap) else stringResource(R.string.best_split), stringResource(R.string.pace_value, duration(it))) }
        }
        Channel.HEART -> {
            profile.pulse?.let { Measure(stringResource(R.string.average_heart), stringResource(R.string.heart_value, it)) }
            profile.maxPulse?.let { Measure(stringResource(R.string.max_heart), stringResource(R.string.heart_value, it)) }
        }
        Channel.POWER -> {
            profile.averagePower?.let { Measure(stringResource(R.string.average_power), stringResource(R.string.power_value, it)) }
            profile.maxPower?.let { Measure(stringResource(R.string.max_power), stringResource(R.string.power_value, it)) }
        }
    }
}

@Composable
private fun Measure(label: String, value: String) {
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), fontSize = 15.sp)
        Text(value, fontSize = 17.sp, fontWeight = FontWeight.Bold)
    }
}
