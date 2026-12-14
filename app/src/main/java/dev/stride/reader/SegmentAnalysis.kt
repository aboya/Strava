package dev.stride.reader

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import java.util.Locale
import kotlin.math.*

private val red = Color(0xFFE95C5C)
private val blue = Color(0xFF509DE7)
private val violet = Color(0xFFBE91FF)
private val terrain = Color(0xFF858580)
private val ahead = Color(0xFF66CF98)

private fun gapColor(seconds: Double) = when {
    abs(seconds) < .05 -> Color.LightGray
    seconds < 0 -> ahead
    else -> Orange
}

private fun gapSeconds(delta: Double): String {
    val seconds = abs(delta)
    return if (seconds < 10 && seconds % 1 != 0.0) String.format(Locale.getDefault(), "%.1f", seconds)
    else seconds.roundToInt().toString()
}

internal suspend fun previousTrace(previous: SegmentEffort, page: Details, profile: Profile?): SegmentTrace? {
    val id = Workouts.segmentActivity(previous)
    val same = id == page.workout.id
    val details = if (same) page else Workouts.details(previous.workout(id, page.workout.sport, true))
    val range = previous.range ?: details.segments.firstNotNullOfOrNull {
        it.segment?.effort?.takeIf { e -> e.id == previous.id }?.range
    } ?: return null
    val source = if (same) profile else Workouts.profile(details.workout, details.streams, keepStreams = true)
    return source?.streams?.section(range)
}

@Composable
internal fun SegmentAnalysis(current: SegmentEffort, trace: SegmentTrace?, previous: SegmentEffort?,
                             history: SegmentBoard, page: Details, profile: Profile?, demo: Boolean, expired: () -> Unit,
                             confirmed: Boolean) {
    var fraction by remember { mutableFloatStateOf(0f) }
    var prior by remember { mutableStateOf<SegmentTrace?>(null) }
    var comparing by remember { mutableStateOf(false) }
    val complete = !history.more
    LaunchedEffect(previous, complete, profile) {
        prior = null
        if (!complete || previous == null || profile == null) return@LaunchedEffect
        if (demo) {
            prior = trace?.let { sampleComparison(it, previous.seconds) }
            return@LaunchedEffect
        }
        comparing = true
        try {
            prior = previousTrace(previous, page, profile)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            // The final times still compare even when a previous activity has no accessible streams.
        } finally {
            comparing = false
        }
    }
    val old = prior
    val gap = remember(trace, old) {
        if (trace != null && old != null) trace.timeGap(old) else emptyList()
    }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        if (trace != null) {
            AnalysisGraph(trace, gap, fraction) { fraction = it }
        } else {
            Text("Нет доступных измерений на этом отрезке.", Modifier.padding(16.dp), color = Color.LightGray)
        }
        if (!history.incomplete) BoardStatus(history, false)
        if (comparing) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        val nowTime = trace?.elapsed(fraction)
        val oldTime = old?.elapsed(fraction)
        val faster = complete && confirmed && previous != null && page.workout.mine && current.seconds < previous.seconds
        ComparisonLine("Выбранное прохождение", current, if (faster) 1 else null, nowTime, trace, fraction)
        if (previous != null && complete) {
            ComparisonLine(if (confirmed) "Прошлый лучший" else "Лучший из доступных ранее",
                previous, if (confirmed) 1 else null, oldTime, old, fraction)
            HorizontalDivider()
            if (trace != null) gap.interpolate(trace.meters * fraction)?.let { Difference("В выбранной точке", it) }
            Difference("На финише", current.seconds - previous.seconds)
        } else if (complete) {
            Text(when {
                current.start == null -> "Для сравнения не хватает даты прохождения."
                history.incomplete -> "В доступной истории нет более раннего результата."
                else -> "Более ранних личных результатов нет."
            }, Modifier.padding(16.dp), color = Color.LightGray)
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun Difference(label: String, delta: Double) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(label, Modifier.weight(1f), fontSize = 14.sp)
        val seconds = abs(delta)
        val amount = if (seconds < 60) "${gapSeconds(delta)} с" else duration(seconds)
        val value = when {
            seconds < .05 -> "Одинаково"
            delta < 0 -> "Быстрее на $amount"
            else -> "Медленнее на $amount"
        }
        Text(value, fontSize = 14.sp, color = gapColor(delta))
    }
}

@Composable
private fun ComparisonLine(label: String, row: SegmentEffort, rank: Int?, time: Double?, trace: SegmentTrace?, fraction: Float) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        ResultBadge(ResultRow("", "", rank = rank), personalRecord = rank == 1)
        Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
            Text(label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
            Text(row.day, fontSize = 12.sp, lineHeight = 16.sp, color = Color.LightGray)
            if (time != null && trace != null && fraction > 0f && fraction < 1f) {
                val x = trace.meters * fraction
                Text(listOfNotNull(duration(time * 1000 / x) + " /km",
                    trace.heart.interpolate(x)?.let { "${it.roundToInt()} bpm" },
                    trace.power.interpolate(x)?.let { "${it.roundToInt()} W" }).joinToString("   "),
                    fontSize = 13.sp, lineHeight = 18.sp)
            } else Text(row.stats(), fontSize = 13.sp, lineHeight = 18.sp)
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(row.time, fontSize = 17.sp, fontWeight = FontWeight.Bold)
            if (time != null) Text(duration(time), fontSize = 13.sp, color = Orange)
        }
    }
}

@Composable
private fun AnalysisGraph(trace: SegmentTrace, gap: List<Point>, fraction: Float, change: (Float) -> Unit) {
    val at = fraction * trace.meters
    val gesture = Modifier.pointerInput(trace) {
        detectTapGestures { point -> change((point.x / size.width).coerceIn(0f, 1f)) }
    }.pointerInput(trace) {
        detectHorizontalDragGestures { event, _ ->
            event.consume()
            change((event.position.x / size.width).coerceIn(0f, 1f))
        }
    }
    Column(Modifier.fillMaxWidth().background(Color(0xFF10110F))) {
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
            if (trace.height.isNotEmpty()) Legend("Рельеф", terrain)
            if (trace.pace.isNotEmpty()) Legend("Темп", blue)
            if (trace.heart.isNotEmpty()) Legend("Пульс", red)
            if (trace.power.isNotEmpty()) Legend(if (trace.estimated) "≈ Вт" else "Мощность", violet)
        }
        Box {
            Column {
                if (trace.heart.isNotEmpty()) Plot(trace.heart, trace.meters, fraction, red,
                    trace.heart.interpolate(at)?.roundToInt().toString(), "bpm")
                if (trace.power.isNotEmpty()) Plot(trace.power, trace.meters, fraction, violet,
                    trace.power.interpolate(at)?.roundToInt().toString(), "W")
                if (trace.pace.isNotEmpty()) Plot(trace.pace, trace.meters, fraction, blue,
                    duration(trace.pace.interpolate(at)!!), "/km")
                if (trace.height.isNotEmpty()) Plot(trace.height, trace.meters, fraction, terrain,
                    trace.grade(at)?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—", "%")
                gap.interpolate(at)?.let { delta ->
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                        Legend("Опережение (−)", ahead)
                        Legend("Отставание (+)", Orange)
                    }
                    val label = when {
                        abs(delta) < .05 -> "0"
                        delta < 0 -> "−" + gapSeconds(delta)
                        else -> "+" + gapSeconds(delta)
                    }
                    Plot(gap, trace.meters, fraction, gapColor(delta), label, "сек", isGap = true)
                }
                HorizontalDivider()
            }
            Box(Modifier.matchParentSize().padding(start = 54.dp, end = 16.dp).then(gesture))
        }
        Slider(fraction, onValueChange = change, modifier = Modifier.fillMaxWidth().padding(start = 44.dp, end = 6.dp)
            .semantics { contentDescription = "Положение на сегменте" },
            colors = SliderDefaults.colors(thumbColor = Orange, activeTrackColor = Orange, inactiveTrackColor = Color.DarkGray))
        Text(String.format(Locale.ROOT, "%.2f / %.2f km", at / 1000, trace.meters / 1000),
            Modifier.align(Alignment.CenterHorizontally).padding(bottom = 10.dp), fontSize = 13.sp)
    }
}

@Composable
private fun Legend(label: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).background(color, androidx.compose.foundation.shape.CircleShape))
        Text(label, Modifier.padding(start = 5.dp), color = Color.LightGray, fontSize = 12.sp)
    }
}

@Composable
private fun Plot(points: List<Point>, length: Double, fraction: Float, color: Color, label: String, unit: String,
                 isGap: Boolean = false) {
    val low = remember(points) { points.minOf { it.value } }
    val high = remember(points) { points.maxOf { it.value } }
    Row(Modifier.fillMaxWidth().height(92.dp).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(54.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold,
                color = if (isGap) color else LocalContentColor.current)
            Text(unit, fontSize = 11.sp, lineHeight = 14.sp, color = Color.LightGray)
        }
        Canvas(Modifier.weight(1f).fillMaxHeight()) {
            val w = size.width
            val h = size.height
            fun y(value: Double): Float {
                if (isGap) {
                    val limit = max(abs(low), abs(high)).coerceAtLeast(1.0)
                    return h * (.5f + .4f * (value / limit).toFloat())
                }
                if (high == low) return h * .5f
                val ratio = ((value - low) / (high - low)).toFloat()
                return h * (.1f + .8f * (if (color == blue) ratio else 1 - ratio))
            }
            drawLine(Color.Gray, Offset.Zero, Offset(w, 0f))
            val curve = Path().apply {
                moveTo(0f, y(points.first().value))
                for (p in points) lineTo((p.meters / length).toFloat() * w, y(p.value))
                lineTo(w, y(points.last().value))
            }
            if (isGap) {
                drawLine(Color.Gray, Offset(0f, h / 2), Offset(w, h / 2), 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())))
                val colors = Brush.verticalGradient(
                    0f to ahead, .49f to ahead, .5f to Color.LightGray, .51f to Orange, 1f to Orange,
                    startY = 0f, endY = h
                )
                drawPath(curve, colors, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
            } else if (color == terrain) {
                curve.lineTo(w, h)
                curve.lineTo(0f, h)
                curve.close()
                drawPath(curve, color.copy(alpha = .64f))
            } else drawPath(curve, color, style = Stroke(1.25.dp.toPx(), join = StrokeJoin.Round))
            val x = fraction * w
            val value = y(points.interpolate(fraction * length)!!)
            if (!isGap) drawLine(color.copy(alpha = .4f), Offset(0f, value), Offset(w, value),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 7f)))
            drawLine(Color.White.copy(alpha = .12f), Offset(x, 0f), Offset(x, h), 9.dp.toPx())
            drawLine(Color.LightGray, Offset(x, 0f), Offset(x, h), 1.dp.toPx())
            drawCircle(color, 4.dp.toPx(), Offset(x, value))
        }
    }
}
