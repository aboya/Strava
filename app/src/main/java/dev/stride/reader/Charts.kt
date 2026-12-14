package dev.stride.reader

import android.graphics.Paint
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.*

private val splitBlue = Color(0xFF347FD4)
private val paceBlue = Color(0xFF679FE0)
private val heartRed = Color(0xFFEF7474)
private val powerViolet = Color(0xFFB792EE)

internal fun splitChannels(rows: List<Split>) = buildList {
    add(Channel.PACE)
    if (rows.any { it.power != null }) add(Channel.POWER)
    if (rows.any { it.pulse != null }) add(Channel.HEART)
}

internal fun Split.barValue(channel: Channel): Double? = when (channel) {
    Channel.PACE -> if (pace > 0) 1 / pace else null
    Channel.POWER -> power
    Channel.HEART -> pulse?.toDouble()
}

private val Channel.barColor get() = if (this == Channel.PACE) splitBlue else color

@Composable
internal fun Splits(rows: List<Split>, byLap: Boolean, canSwitch: Boolean, selection: SplitSelection, toggle: () -> Unit) {
    if (rows.isEmpty()) return
    // Without altitude samples, lap grade only gives the approximate net change.
    val climbs = rows.any { it.climb != null }
    val elevation = !climbs && rows.any { it.elevation != null }
    val channels = splitChannels(rows)
    val pulse = Channel.HEART in channels
    val watts = Channel.POWER in channels
    var selected by rememberSaveable { mutableStateOf(Channel.PACE) }
    val current = selected.takeIf { it in channels } ?: Channel.PACE
    val next = channels[(channels.indexOf(current) + 1) % channels.size]
    val values = rows.map { it.barValue(current) }
    val low = values.filterNotNull().minOrNull() ?: 0.0
    val high = values.filterNotNull().maxOrNull() ?: 0.0
    val color = current.barColor
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text("Отрезки", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 23.sp, lineHeight = 29.sp)
        if (canSwitch) {
            TextButton(onClick = toggle) {
                Text(if (byLap) "Круги устройства" else "По километрам")
                Spacer(Modifier.width(6.dp))
                Icon(painterResource(R.drawable.ic_swap),
                    if (byLap) "Показать километры" else "Показать круги устройства")
            }
        } else if (byLap) Text("Круги устройства", fontSize = 14.sp)
    }
    Spacer(Modifier.height(8.dp))
    val timeWidth = if (rows.any { it.seconds >= 3599.5 }) 56 else 44
    @Composable fun cell(text: String, width: Int, start: Boolean = false) =
        Text(text, Modifier.width(width.dp), textAlign = if (start) TextAlign.Start else TextAlign.End,
            fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, softWrap = false)
    @Composable fun line(km: String, time: String, pace: String, height: String, hr: String, w: String,
                         modifier: Modifier = Modifier, bar: @Composable BoxScope.() -> Unit) {
        Row(modifier.fillMaxWidth().heightIn(min = 20.dp), verticalAlignment = Alignment.CenterVertically) {
            cell(km, 40, start = true)
            cell(time, timeWidth, start = true)
            cell(pace, 40, start = true)
            Box(Modifier.weight(1f).padding(end = 4.dp), content = bar)
            if (climbs) cell(height, 50)
            if (elevation) cell(height, 42)
            if (pulse) cell(hr, 34)
            if (watts) cell(w, 36)
        }
    }
    line("Км", "Время", "Темп", when {
        climbs -> "↑/↓ м"
        byLap -> "≈ Выс."
        else -> "Выс."
    }, "ЧСС", "Вт") {
        if (channels.size > 1) BoxWithConstraints {
            val labelWidth = if (current == Channel.POWER) 88.dp else 62.dp
            BarsButton(current, next, maxWidth >= labelWidth) { selected = next }
        }
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    Column(Modifier.fillMaxWidth().splitGestures(selection, rows.size)) {
        rows.forEachIndexed { i, split ->
            val km = when {
                byLap && split.meters < 999.5 -> "${split.meters.roundToInt()} м"
                byLap -> String.format(Locale.ROOT, "%.3f", split.meters / 1000).trimEnd('0').trimEnd('.')
                split.meters >= 999.99 -> ((split.start / 1000).toInt() + 1).toString()
                split.meters < 100 -> "${split.meters.roundToInt()} м"
                else -> String.format(Locale.ROOT, "%.1f", floor(split.meters / 100) / 10)
            }
            val height = when {
                climbs -> "${split.climb ?: "—"}/${split.descent ?: "—"}"
                else -> split.elevation?.toString() ?: "—"
            }
            line(km, duration(split.seconds), if (split.pace > 0) duration(split.pace) else "—", height,
                split.pulse?.toString() ?: "—", split.power?.roundToInt()?.toString() ?: "—",
                Modifier.splitHighlight(selection, i, color)) {
                val value = values[i] ?: return@line
                val ratio = if (high == low) 1.0 else (value - low) / (high - low)
                Spacer(Modifier.fillMaxWidth((.18 + .82 * ratio).toFloat().coerceIn(.18f, 1f)).height(12.dp)
                    .background(color, RoundedCornerShape(3.dp)))
            }
        }
    }
}

@Composable
private fun BarsButton(current: Channel, next: Channel, showLabel: Boolean, toggle: () -> Unit) {
    val ink = current.barColor
    Row(Modifier.fillMaxWidth().heightIn(min = 32.dp)
        .semantics { contentDescription = "Полоски · ${current.title}" }
        .clickable(onClickLabel = "Показать ${next.title.lowercase()}", onClick = toggle),
        verticalAlignment = Alignment.CenterVertically) {
        if (current == Channel.HEART) {
            Icon(Icons.Default.Favorite, null, Modifier.size(18.dp), tint = ink)
        } else Canvas(Modifier.size(18.dp)) {
            val bolt = Path()
            listOf(.62f to .04f, .18f to .58f, .48f to .58f, .38f to .96f, .82f to .4f, .52f to .4f)
                .forEachIndexed { i, (x, y) ->
                    if (i == 0) bolt.moveTo(size.width * x, size.height * y) else bolt.lineTo(size.width * x, size.height * y)
                }
            bolt.close()
            if (current == Channel.POWER) drawPath(bolt, ink)
            else drawPath(bolt, ink, style = Stroke(1.6.dp.toPx(), join = StrokeJoin.Round))
        }
        if (showLabel) Text(current.title.lowercase(), Modifier.padding(start = 3.dp), color = ink,
            fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1, softWrap = false)
    }
}

private fun step(range: Double): Double {
    val power = 10.0.pow(floor(log10(range)))
    return power * when {
        range <= power * 1.25 -> 1.0
        range <= power * 2.5 -> 2.0
        range <= power * 6 -> 5.0
        else -> 10.0
    }
}

internal enum class Channel(val title: String, val unit: String, val color: Color, val scale: Scale) {
    HEART("Пульс", "уд/мин", heartRed, Scale.PULSE),
    PACE("Темп", "/км", paceBlue, Scale.PACE),
    POWER("Мощность", "Вт", powerViolet, Scale.POWER)
}

// HIGH is the best sustained value: the fastest pace, the highest pulse or power.
private enum class Curve { OFF, HIGH, LOW }

private fun Profile.efforts(channel: Channel, curve: Curve): List<Effort> {
    val data = curves ?: return emptyList()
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

private fun curveName(channel: Channel, curve: Curve) = when {
    curve == Curve.LOW -> "Минимальный пульс за время"
    channel == Channel.PACE -> "Лучший темп за время"
    channel == Channel.HEART -> "Максимальный пульс за время"
    else -> "Максимальная мощность за время"
}

private fun span(seconds: Double): String {
    val s = seconds.roundToInt()
    return when {
        s < 60 -> "$s с"
        s < 3600 && s % 60 == 0 -> "${s / 60} мин"
        s % 3600 == 0 -> "${s / 3600} ч"
        else -> duration(seconds)
    }
}

@Composable
private fun CurveButton(curve: Curve, next: Curve, channel: Channel, toggle: () -> Unit) {
    val action = if (next == Curve.OFF) "График по дистанции" else curveName(channel, next)
    IconButton(onClick = toggle) {
        Canvas(Modifier.size(24.dp).semantics { contentDescription = "${channel.title}. $action" }) {
            val ink = if (curve == Curve.OFF) Color(0xFFE0E0DC) else Orange
            val stroke = 2.dp.toPx()
            fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
            drawLine(ink, point(.08f, .1f), point(.08f, .9f), stroke, StrokeCap.Round)
            drawLine(ink, point(.08f, .9f), point(.94f, .9f), stroke, StrokeCap.Round)
            val path = Path()
            for (i in 0..12) {
                val x = i / 12f
                val rise = 1 - exp(-4f * x)
                val target = point(.2f + .74f * x, if (curve == Curve.LOW) .72f - .52f * rise else .18f + .52f * rise)
                if (i == 0) path.moveTo(target.x, target.y) else path.lineTo(target.x, target.y)
            }
            drawPath(path, ink, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
        }
    }
}

// Kilometre bars or the continuous line. During a curve the icon is dimmed and returns to distance.
@Composable
private fun ViewButton(bars: Boolean, active: Boolean, channel: Channel, toggle: () -> Unit) {
    val action = when {
        !active -> "График по дистанции"
        bars -> "Непрерывный график"
        else -> "Столбцы по километрам"
    }
    IconButton(onClick = toggle) {
        Canvas(Modifier.size(24.dp).semantics { contentDescription = "${channel.title}. $action" }) {
            val ink = Color(0xFFE0E0DC).copy(alpha = if (active) 1f else .45f)
            val stroke = 2.dp.toPx()
            fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
            drawLine(ink, point(.06f, .92f), point(.94f, .92f), stroke, StrokeCap.Round)
            if (bars) {
                listOf(.5f, .28f, .62f, .4f).forEachIndexed { i, top ->
                    val start = point(.1f + i * .215f, top)
                    drawRect(ink, start, Size(size.width * .16f, size.height * .84f - start.y))
                }
            } else {
                val path = Path()
                for (i in 0..16) {
                    val x = i / 16f
                    val target = point(.08f + .84f * x, .5f - .2f * sin(x * 7f) - .1f * sin(x * 17f))
                    if (i == 0) path.moveTo(target.x, target.y) else path.lineTo(target.x, target.y)
                }
                drawPath(path, ink, style = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round))
            }
        }
    }
}

@Composable
internal fun Graph(profile: Profile, channel: Channel) {
    val points = when (channel) {
        Channel.HEART -> profile.heart
        Channel.PACE -> profile.pace
        Channel.POWER -> profile.power
    }
    if (points.isEmpty()) return
    val pace = channel == Channel.PACE
    val modes = listOf(Curve.OFF) + listOf(Curve.HIGH, Curve.LOW).filter { profile.efforts(channel, it).size > 1 }
    var chosen by rememberSaveable(channel) { mutableStateOf(Curve.OFF) }
    val curve = chosen.takeIf { it in modes } ?: Curve.OFF
    val efforts = profile.efforts(channel, curve)
    val byTime = curve != Curve.OFF
    val average = if (byTime) null else when (channel) {
        Channel.HEART -> profile.pulse?.toDouble()
        Channel.PACE -> profile.averagePace
        Channel.POWER -> profile.averagePower?.toDouble()
    }
    // Distance plots show kilometre bars or the stream line. Without splits only the line remains.
    val kilometers = remember(profile, channel) {
        if (channel == Channel.POWER) profile.kilometers(false) { it.power } else profile.kilometers(pace)
    }
    val split = kilometers.any { it != null }
    var columns by rememberSaveable(channel) { mutableStateOf(true) }
    val bars = !byTime && split && columns
    var marker by rememberSaveable(channel, curve) { mutableStateOf<Double?>(null) }
    val (from, to, tick) = remember(profile, channel, curve, bars) {
        chartAxis(when {
            byTime -> efforts.map { it.value }
            bars -> kilometers.filterNotNull()
            else -> points.map { it.value }
        }, average, channel.scale)
    }
    val unit = channel.unit
    fun label(value: Double) = if (pace) duration(value) else value.roundToInt().toString()
    val distance = profile.distance
    val interval = step(distance / 5)
    val shortest = efforts.firstOrNull()?.seconds ?: 1.0
    val longest = efforts.lastOrNull()?.seconds ?: 1.0
    val selected = marker?.let {
        if (byTime) exp(ln(shortest) + it * (ln(longest) - ln(shortest))) else it * distance
    }
    val value = selected?.let {
        when {
            byTime -> efforts.effortAt(it)
            bars -> kilometers.barAt(it)
            else -> points.interpolate(it)
        }
    }
    val elevation = selected?.takeIf { !byTime }?.let { profile.heightAt(it) }
    val color = channel.color
    Row(Modifier.fillMaxWidth().heightIn(min = 70.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(channel.title, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        // The label keeps its own width and never wraps. A long one may cover the free space beside it.
        Box(Modifier.weight(1f).padding(horizontal = 6.dp), contentAlignment = Alignment.Center) {
            if (selected != null) {
                val ink = Color(0xFF15202A)
                @Composable fun line(text: String, size: Int, bold: Boolean = false) = Text(text, color = ink,
                    fontSize = size.sp, lineHeight = (size + 3).sp, maxLines = 1, softWrap = false,
                    fontWeight = if (bold) FontWeight.Bold else null)
                Column(Modifier.wrapContentWidth(unbounded = true).background(color, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 5.dp)) {
                    line("${value?.let(::label) ?: "—"} $unit", 16, bold = true)
                    if (byTime) {
                        line("за ${span(selected)}", 12)
                    } else {
                        line(String.format(Locale.ROOT, "%.2f км", selected / 1000), 12)
                        line(when {
                            elevation == null -> "Высота —"
                            profile.byLap -> String.format(Locale.ROOT, "≈ %+.0f м от старта", elevation)
                            else -> "Высота ${elevation.roundToInt()} м"
                        }, 12)
                    }
                }
            }
        }
        if (split) ViewButton(columns, !byTime, channel) { if (byTime) chosen = Curve.OFF else columns = !columns }
        if (modes.size > 1) {
            val next = modes[(modes.indexOf(curve) + 1) % modes.size]
            CurveButton(curve, next, channel) { chosen = next }
        }
    }
    // Under the row, so a long curve name does not squeeze the value label.
    val note = listOfNotNull(if (byTime) curveName(channel, curve) else null,
        "расчёт Strava".takeIf { channel == Channel.POWER && profile.estimatedPower })
    if (note.isNotEmpty()) Text(note.joinToString(" · "), Modifier.padding(bottom = 6.dp), fontSize = 12.sp,
        lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    val heights = if (byTime) emptyList() else profile.altitude
    val base = remember(heights) { heights.minOfOrNull { it.value } ?: 0.0 }
    val peak = remember(heights) { heights.maxOfOrNull { it.value } ?: 0.0 }
    Canvas(Modifier.fillMaxWidth().aspectRatio(1.55f)
        .semantics {
            contentDescription = if (byTime) "${channel.title}. ${curveName(channel, curve)}" else "График по дистанции. ${channel.title}"
        }
        .pointerInput(distance, curve) {
            detectTapGestures { point ->
                val left = 39.dp.toPx()
                marker = ((point.x - left) / (size.width - left - 8.dp.toPx())).toDouble().coerceIn(0.0, 1.0)
            }
        }.pointerInput(distance, curve) {
            detectHorizontalDragGestures { change, _ ->
                change.consume()
                val left = 39.dp.toPx()
                marker = ((change.position.x - left) / (size.width - left - 8.dp.toPx())).toDouble().coerceIn(0.0, 1.0)
            }
        }) {
        val left = 39.dp.toPx()
        val right = size.width - 8.dp.toPx()
        val top = 6.dp.toPx()
        val bottom = size.height - 30.dp.toPx()
        val grid = Color.White.copy(alpha = .21f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = android.graphics.Color.WHITE
            textSize = 11.dp.toPx()
            textAlign = Paint.Align.RIGHT
        }
        val canvas = drawContext.canvas.nativeCanvas
        // Distance runs linearly. Effort durations use a logarithmic scale.
        fun x(at: Double) = left + (right - left) * when {
            !byTime -> (at / distance).toFloat()
            longest <= shortest -> 0f
            else -> (ln(at / shortest) / ln(longest / shortest)).toFloat()
        }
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
            canvas.drawText(label(value), left - 6.dp.toPx(), y(value) + 4.dp.toPx(), paint)
        }
        canvas.drawText(unit, left - 6.dp.toPx(), bottom + 4.dp.toPx(), paint)
        paint.textAlign = Paint.Align.CENTER
        if (byTime) {
            var last = Float.NEGATIVE_INFINITY
            for (mark in listOf(5, 15, 30, 60, 120, 300, 600, 1200, 1800, 3600, 7200, 10800, 18000, 36000)) {
                if (mark <= shortest * 1.05 || mark >= longest * .95) continue
                val at = x(mark.toDouble())
                if (at - last < 44.dp.toPx()) continue
                last = at
                vertical(at)
                canvas.drawText(span(mark.toDouble()), at, bottom + 23.dp.toPx(), paint)
            }
        } else for (i in 1..10) {
            val m = i * interval
            if (m >= distance * .97) break
            vertical(x(m))
            val km = (m / 1000).toString().removeSuffix(".0")
            canvas.drawText(if (interval < 1000) "${m.roundToInt()} м" else "$km км", x(m), bottom + 23.dp.toPx(), paint)
        }
        // Terrain lies behind the data on a separate vertical scale. Its outline is drawn again
        // over the data, so the shape of the course stays visible under any value.
        fun heightY(h: Double): Float {
            val fraction = if (peak == base) .5 else (h - base) / (peak - base)
            return bottom - (bottom - top) * (.04f + .94f * fraction.toFloat())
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
        if (bars) {
            kilometers.forEachIndexed { i, value ->
                if (value == null) return@forEachIndexed
                val startX = x(i * 1000.0)
                val width = x(min(distance, (i + 1) * 1000.0)) - startX
                val gap = min(2.dp.toPx(), width * .12f)
                val topY = y(value)
                drawRect(color, Offset(startX + gap / 2, topY), Size(width - gap, bottom - topY))
            }
        } else {
            val series = if (byTime) efforts.map { Point(it.seconds, it.value) } else points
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
            if (elevation != null && heights.size > 1) {
                val center = Offset(cursorX, heightY(elevation))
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
    Spacer(Modifier.height(16.dp))
    when (channel) {
        Channel.PACE -> {
            if (profile.moving > 0) {
                Measure("Средний темп", "${duration(profile.averagePace)} /км")
                Measure("В движении", duration(profile.moving))
            }
            if (profile.elapsed > 0) {
                Measure("Темп с паузами", "${duration(profile.elapsed * 1000 / distance)} /км")
                Measure("Общее время", duration(profile.elapsed))
            }
            profile.fastest?.let { Measure(if (profile.byLap) "Самый быстрый круг" else "Лучший отрезок", "${duration(it)} /км") }
        }
        Channel.HEART -> {
            profile.pulse?.let { Measure("Средний пульс", "$it уд/мин") }
            profile.maxPulse?.let { Measure("Максимальный пульс", "$it уд/мин") }
        }
        Channel.POWER -> {
            profile.averagePower?.let { Measure("Средняя мощность", "$it Вт") }
            profile.maxPower?.let { Measure("Максимальная мощность", "$it Вт") }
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
