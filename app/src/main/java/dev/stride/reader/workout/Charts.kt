package dev.stride.reader.workout

import android.graphics.Paint
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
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

// Each column of the splits table keeps its own value. The first one shows distance or the split number.
internal class SplitColumnChoice {
    val values = mutableStateMapOf<SplitValue, SplitValue>()
    var numbered by mutableStateOf(false)

    fun value(slot: SplitValue, rows: List<Split>) = values[slot]?.takeIf { it.available(rows) } ?: slot

    fun rotate(slot: SplitValue, rows: List<Split>) {
        values[slot] = SplitValue.next(value(slot, rows), rows)
    }

    companion object {
        val Saver = listSaver<SplitColumnChoice, String>({ choice ->
            listOf(choice.numbered.toString()) + choice.values.map { (slot, value) -> "${slot.name}=${value.name}" }
        }) { saved ->
            SplitColumnChoice().apply {
                numbered = saved.first().toBoolean()
                for (entry in saved.drop(1)) {
                    val slot = SplitValue.entries.find { it.name == entry.substringBefore('=') } ?: continue
                    values[slot] = SplitValue.entries.find { it.name == entry.substringAfter('=') } ?: continue
                }
            }
        }
    }
}

@Composable
internal fun Splits(rows: List<Split>, byLap: Boolean, canSwitch: Boolean, selection: SplitSelection, toggle: () -> Unit) {
    if (rows.isEmpty()) return
    // Without altitude samples, lap grade only gives the approximate net change.
    val climbs = rows.any { it.climb != null }
    val channels = splitChannels(rows)
    val choice = rememberSaveable(saver = SplitColumnChoice.Saver) { SplitColumnChoice() }
    val slots = SplitValue.columns(rows)
    val left = slots.take(SplitValue.LEFT)
    val right = slots.drop(SplitValue.LEFT)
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
    fun width(value: SplitValue) = when (value) {
        SplitValue.TIME -> timeWidth
        SplitValue.HEIGHT -> if (climbs) 50 else 42
        SplitValue.HEART, SplitValue.TEMPERATURE, SplitValue.CADENCE -> 34
        SplitValue.POWER, SplitValue.PER_BEAT, SplitValue.HILL -> 36
        else -> 40
    }
    @Composable fun cell(text: String, width: Int, start: Boolean = false) =
        Text(text, Modifier.width(width.dp), textAlign = if (start) TextAlign.Start else TextAlign.End,
            fontSize = 12.sp, lineHeight = 16.sp, maxLines = 1, softWrap = false)
    // A header is the switch for its column. The icon names the value shown now.
    @Composable fun header(width: Int, start: Boolean, description: String, action: String, onClick: () -> Unit,
                           content: @Composable () -> Unit) =
        Box(Modifier.width(width.dp).heightIn(min = 32.dp).semantics { contentDescription = description }
            .clickable(onClickLabel = action, onClick = onClick),
            contentAlignment = if (start) Alignment.CenterStart else Alignment.CenterEnd) { content() }
    @Composable fun slot(column: SplitValue, start: Boolean) {
        val value = choice.value(column, rows)
        val following = SplitValue.next(value, rows)
        header(width(value), start, value.title, "Показать: ${following.title.lowercase()}",
            { choice.rotate(column, rows) }) { SplitIcon(value, byLap && !climbs) }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        header(40, true, if (choice.numbered) "Номер отрезка" else "Дистанция",
            if (choice.numbered) "Показать дистанцию" else "Показать номер", { choice.numbered = !choice.numbered }) {
            Text(if (choice.numbered) "№" else "Км", fontSize = 12.sp, lineHeight = 16.sp)
        }
        for (column in left) slot(column, true)
        Box(Modifier.weight(1f).padding(end = 4.dp)) {
            if (channels.size > 1) BoxWithConstraints {
                val labelWidth = if (current == Channel.POWER) 88.dp else 62.dp
                BarsButton(current, next, maxWidth >= labelWidth) { selected = next }
            }
        }
        for (column in right) slot(column, false)
    }
    HorizontalDivider(Modifier.padding(vertical = 8.dp))
    val leftValues = left.map { choice.value(it, rows) }
    val rightValues = right.map { choice.value(it, rows) }
    Column(Modifier.fillMaxWidth().splitGestures(selection, rows.size)) {
        rows.forEachIndexed { i, split ->
            val km = when {
                choice.numbered -> (i + 1).toString()
                byLap && split.meters < 999.5 -> "${split.meters.roundToInt()} м"
                byLap -> String.format(Locale.ROOT, "%.3f", split.meters / 1000).trimEnd('0').trimEnd('.')
                split.meters >= 999.99 -> ((split.start / 1000).toInt() + 1).toString()
                split.meters < 100 -> "${split.meters.roundToInt()} м"
                else -> String.format(Locale.ROOT, "%.1f", floor(split.meters / 100) / 10)
            }
            Row(Modifier.splitHighlight(selection, i, color).fillMaxWidth().heightIn(min = 20.dp),
                verticalAlignment = Alignment.CenterVertically) {
                cell(km, 40, start = true)
                for (value in leftValues) cell(value.text(split), width(value), start = true)
                Box(Modifier.weight(1f).padding(end = 4.dp)) {
                    val value = values[i] ?: return@Box
                    val ratio = if (high == low) 1.0 else (value - low) / (high - low)
                    Spacer(Modifier.fillMaxWidth((.18 + .82 * ratio).toFloat().coerceIn(.18f, 1f)).height(12.dp)
                        .background(color, RoundedCornerShape(3.dp)))
                }
                for (value in rightValues) cell(value.text(split), width(value))
            }
        }
    }
}

private val climbGray = Color(0xFF9A9A94)

// Header icons of the splits table. approximate marks a height from lap grade only.
@Composable
private fun SplitIcon(value: SplitValue, approximate: Boolean) {
    val size = Modifier.size(18.dp)
    when (value) {
        SplitValue.HEART -> Icon(Icons.Default.Favorite, null, size, tint = heartRed)
        SplitValue.PER_BEAT -> Box(size) { HeartBolt(Modifier.fillMaxSize()) }
        SplitValue.HILL -> Box(Modifier.size(22.dp, 18.dp)) {
            Canvas(Modifier.fillMaxSize()) { drawPath(mountain(), climbGray) }
            HeartBolt(Modifier.size(12.dp).align(Alignment.BottomCenter))
        }
        else -> Canvas(size) {
            val u = this.size.width / 24
            val line = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            when (value) {
                SplitValue.TIME -> {
                    drawCircle(Color.LightGray, 8.5f * u, Offset(12 * u, 13.5f * u), style = line)
                    drawLine(Color.LightGray, Offset(12 * u, 2 * u), Offset(12 * u, 5 * u), line.width, StrokeCap.Round)
                    drawLine(Color.LightGray, Offset(9.5f * u, 2 * u), Offset(14.5f * u, 2 * u), line.width, StrokeCap.Round)
                    drawLine(Color.LightGray, Offset(12 * u, 13.5f * u), Offset(15.5f * u, 10 * u), line.width, StrokeCap.Round)
                }
                SplitValue.PACE -> {
                    drawArc(paceBlue, 150f, 240f, false, Offset(3 * u, 4 * u), Size(18 * u, 18 * u), style = line)
                    drawLine(paceBlue, Offset(12 * u, 13 * u), Offset(17 * u, 8 * u), line.width, StrokeCap.Round)
                    drawCircle(paceBlue, 1.8f * u, Offset(12 * u, 13 * u))
                }
                SplitValue.HEIGHT -> {
                    drawPath(mountain(), climbGray, style = line)
                    if (approximate) drawCircle(climbGray, 1.6f * u, Offset(20 * u, 4 * u))
                }
                SplitValue.POWER -> drawPath(bolt(), powerViolet)
                SplitValue.TEMPERATURE -> {
                    val ink = Color(0xFFFF9C5B)
                    drawRoundRect(ink, Offset(9.5f * u, 2 * u), Size(5 * u, 14 * u), CornerRadius(2.5f * u), style = line)
                    drawCircle(ink, 4.2f * u, Offset(12 * u, 18.5f * u))
                    drawLine(ink, Offset(12 * u, 8 * u), Offset(12 * u, 17 * u), 2.2f * u, StrokeCap.Round)
                }
                SplitValue.CADENCE -> {
                    val ink = Color(0xFF5CC8B8)
                    drawOval(ink, Offset(3 * u, 9 * u), Size(6 * u, 9.5f * u))
                    drawOval(ink, Offset(4 * u, 19.5f * u), Size(4.5f * u, 3.5f * u))
                    drawOval(ink, Offset(14 * u, 2 * u), Size(6 * u, 9.5f * u))
                    drawOval(ink, Offset(15 * u, 12.5f * u), Size(4.5f * u, 3.5f * u))
                }
                else -> Unit
            }
        }
    }
}

// A heart with a lightning bolt across it, the sign of power per heartbeat.
@Composable
private fun HeartBolt(modifier: Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Icon(Icons.Default.Favorite, null, Modifier.fillMaxSize(), tint = heartRed)
        Canvas(Modifier.fillMaxSize(.62f)) { drawPath(bolt(), Color.White) }
    }
}

private fun DrawScope.mountain() = Path().apply {
    val w = size.width
    val h = size.height
    moveTo(0f, h * .94f)
    lineTo(w * .38f, h * .2f)
    lineTo(w * .56f, h * .52f)
    lineTo(w * .7f, h * .34f)
    lineTo(w, h * .94f)
    close()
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
            val bolt = bolt()
            if (current == Channel.POWER) drawPath(bolt, ink)
            else drawPath(bolt, ink, style = Stroke(1.6.dp.toPx(), join = StrokeJoin.Round))
        }
        if (showLabel) Text(current.title.lowercase(), Modifier.padding(start = 3.dp), color = ink,
            fontSize = 11.sp, lineHeight = 14.sp, maxLines = 1, softWrap = false)
    }
}

private fun DrawScope.bolt() = Path().apply {
    listOf(.62f to .04f, .18f to .58f, .48f to .58f, .38f to .96f, .82f to .4f, .52f to .4f)
        .forEachIndexed { i, (x, y) ->
            if (i == 0) moveTo(size.width * x, size.height * y) else lineTo(size.width * x, size.height * y)
        }
    close()
}

// About five round intervals of time.
private fun timeStep(seconds: Double) = listOf(5, 10, 15, 30, 60, 120, 300, 600, 900, 1200, 1800, 3600, 7200, 10800, 21600)
    .firstOrNull { seconds / it <= 6 }?.toDouble() ?: 43200.0

private fun clockMark(seconds: Double): String {
    val s = seconds.roundToInt()
    return when {
        s < 60 -> "$s с"
        s < 3600 -> "${s / 60} мин"
        s % 3600 == 0 -> "${s / 3600} ч"
        else -> String.format(Locale.ROOT, "%d:%02d", s / 3600, s / 60 % 60)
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

internal fun Profile.points(channel: Channel) = when (channel) {
    Channel.HEART -> heart
    Channel.PACE -> pace
    Channel.POWER -> power
}

// The shape behind a distance plot: the terrain or another measurement on its own scale.
internal enum class Backdrop(val title: String, val channel: Channel?) {
    ALTITUDE("Высота", null),
    POWER("Мощность", Channel.POWER),
    PACE("Темп", Channel.PACE),
    HEART("Пульс", Channel.HEART)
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

private fun Profile.series(backdrop: Backdrop) = backdrop.channel?.let(::points) ?: altitude

@Composable
private fun BackdropButton(current: Backdrop, next: Backdrop, toggle: () -> Unit) {
    val ink = Color(0xFFE0E0DC)
    IconButton(onClick = toggle, modifier = Modifier.semantics {
        contentDescription = "Фон: ${current.title.lowercase()}. Показать ${next.title.lowercase()}"
    }) {
        if (current == Backdrop.HEART) Icon(Icons.Default.Favorite, null, Modifier.size(22.dp), tint = ink)
        else Canvas(Modifier.size(24.dp)) {
            fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
            when (current) {
                Backdrop.POWER -> drawPath(bolt(), ink)
                Backdrop.PACE -> {
                    val stroke = 2.dp.toPx()
                    val center = point(.5f, .6f)
                    val radius = size.width * .4f
                    drawArc(ink, 150f, 240f, false, center - Offset(radius, radius), Size(radius * 2, radius * 2),
                        style = Stroke(stroke, cap = StrokeCap.Round))
                    val angle = Math.toRadians(-50.0)
                    val tip = center + Offset(cos(angle).toFloat(), sin(angle).toFloat()) * (radius * .78f)
                    drawLine(ink, center, tip, stroke, StrokeCap.Round)
                    drawCircle(ink, 2.2.dp.toPx(), center)
                }
                else -> drawPath(Path().apply {
                    listOf(.02f to .86f, .36f to .26f, .52f to .52f, .68f to .14f, .98f to .86f)
                        .forEachIndexed { i, (x, y) ->
                            val at = point(x, y)
                            if (i == 0) moveTo(at.x, at.y) else lineTo(at.x, at.y)
                        }
                    close()
                }, ink)
            }
        }
    }
}

// Ticks closing up toward each decade, or evenly spaced.
@Composable
private fun ScaleButton(logarithmic: Boolean, toggle: () -> Unit) {
    IconButton(onClick = toggle) {
        Canvas(Modifier.size(24.dp).semantics {
            contentDescription = if (logarithmic) "Ось X логарифмическая. Показать линейную"
                else "Ось X линейная. Показать логарифмическую"
        }) {
            val ink = Color(0xFFE0E0DC)
            fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
            drawLine(ink, point(.06f, .8f), point(.94f, .8f), 2.dp.toPx(), StrokeCap.Round)
            val marks = if (logarithmic) listOf(1, 2, 5, 10, 20, 50, 100).map { log10(it.toFloat()) / 2 }
                else (0..5).map { it / 5f }
            marks.forEachIndexed { i, at ->
                val tall = if (logarithmic) i % 3 == 0 else i == 0 || i == marks.lastIndex
                drawLine(ink, point(.1f + .8f * at, .8f), point(.1f + .8f * at, if (tall) .22f else .52f),
                    1.5.dp.toPx(), StrokeCap.Round)
            }
        }
    }
}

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

private fun curveName(channel: Channel, curve: Curve, byDistance: Boolean = false) = when {
    curve == Curve.LOW -> "Минимальный пульс"
    channel == Channel.PACE -> "Лучший темп"
    channel == Channel.HEART -> "Максимальный пульс"
    else -> "Максимальная мощность"
} + if (byDistance) " на дистанции" else " за время"

private fun length(meters: Double) =
    if (meters < 999.5) "${meters.roundToInt()} м" else String.format(Locale.ROOT, "%.2f км", meters / 1000)

private fun span(seconds: Double): String {
    val s = seconds.roundToInt()
    return when {
        s < 60 -> "$s с"
        s < 3600 && s % 60 == 0 -> "${s / 60} мин"
        s % 3600 == 0 -> "${s / 3600} ч"
        else -> duration(seconds)
    }
}

// A small switch under the unit label: a clock for time windows, a measured span for distance.
@Composable
private fun AxisButton(byDistance: Boolean, modifier: Modifier, toggle: () -> Unit) {
    val shift by animateFloatAsState(if (byDistance) 1f else 0f, label = "axis")
    Box(modifier.size(44.dp, 28.dp)
        .semantics { contentDescription = if (byDistance) "Ось X: расстояние" else "Ось X: время" }
        .clickable(onClickLabel = if (byDistance) "Показать по времени" else "Показать по расстоянию", onClick = toggle),
        contentAlignment = Alignment.BottomCenter) {
        Canvas(Modifier.padding(bottom = 2.dp).size(34.dp, 18.dp)) {
            val light = Color(0xFFE0E0DC)
            val dark = Color(0xFF15202A)
            val radius = CornerRadius(size.height / 2)
            drawRoundRect(Color.White.copy(alpha = .08f), cornerRadius = radius)
            drawRoundRect(Color.White.copy(alpha = .26f), cornerRadius = radius, style = Stroke(1.dp.toPx()))
            val half = size.width / 2
            val inset = 2.dp.toPx()
            drawRoundRect(light, Offset(inset + shift * (half - inset), inset),
                Size(half - inset, size.height - 2 * inset), CornerRadius(size.height / 2 - inset))
            val stroke = 1.3.dp.toPx()
            // Each icon fades from light to dark as the knob slides under it.
            fun ink(on: Float) = lerp(light.copy(alpha = .7f), dark, on)
            val clock = Offset(half / 2 + inset / 2, size.height / 2)
            val clockInk = ink(1 - shift)
            drawCircle(clockInk, 4.4.dp.toPx(), clock, style = Stroke(stroke))
            drawLine(clockInk, clock, clock + Offset(0f, -2.8.dp.toPx()), stroke, StrokeCap.Round)
            drawLine(clockInk, clock, clock + Offset(2.dp.toPx(), 0f), stroke, StrokeCap.Round)
            val span = Offset(half + half / 2 - inset / 2, size.height / 2)
            val spanInk = ink(shift)
            val reach = 5.dp.toPx()
            val tick = 3.dp.toPx()
            drawLine(spanInk, span - Offset(reach, 0f), span + Offset(reach, 0f), stroke, StrokeCap.Round)
            for (x in listOf(-reach, reach)) {
                drawLine(spanInk, span + Offset(x, -tick), span + Offset(x, tick), stroke, StrokeCap.Round)
            }
            drawLine(spanInk, span + Offset(0f, -tick / 2), span + Offset(0f, 0f), stroke, StrokeCap.Round)
        }
    }
}

@Composable
private fun CurveButton(curve: Curve, next: Curve, channel: Channel, byDistance: Boolean, toggle: () -> Unit) {
    val action = if (next == Curve.OFF) "График по дистанции" else curveName(channel, next, byDistance)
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

@Composable
private fun ViewButton(view: ChartView, next: ChartView, channel: Channel, toggle: () -> Unit) {
    IconButton(onClick = toggle) {
        Canvas(Modifier.size(24.dp).semantics { contentDescription = "${channel.title}. ${next.title}" }) {
            val ink = Color(0xFFE0E0DC)
            val stroke = 2.dp.toPx()
            fun point(x: Float, y: Float) = Offset(size.width * x, size.height * y)
            drawLine(ink, point(.06f, .92f), point(.94f, .92f), stroke, StrokeCap.Round)
            if (view == ChartView.LAPS) {
                // Stopwatch above three bars of different widths.
                val center = point(.3f, .34f)
                val thin = 1.6.dp.toPx()
                drawCircle(ink, size.width * .21f, center, style = Stroke(thin))
                drawLine(ink, point(.23f, .05f), point(.37f, .05f), thin, StrokeCap.Round)
                drawLine(ink, point(.3f, .05f), point(.3f, .13f), thin, StrokeCap.Round)
                drawLine(ink, center, point(.38f, .25f), thin, StrokeCap.Round)
                fun bar(x: Float, top: Float, width: Float) =
                    drawRect(ink, point(x, top), Size(size.width * width, size.height * (.84f - top)))
                bar(.1f, .65f, .25f)
                bar(.41f, .58f, .13f)
                bar(.6f, .25f, .3f)
            } else if (view == ChartView.KILOMETERS) {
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

internal fun defaultChartView(views: Map<ChartView, List<ChartBar>>, hasLinePoints: Boolean): ChartView {
    val km = views[ChartView.KILOMETERS].orEmpty()
    if (km.size >= 2 || !hasLinePoints) return views.keys.first()
    val laps = views[ChartView.LAPS].orEmpty()
    return if (laps.size >= 2) ChartView.LAPS else ChartView.LINE
}

@Composable
internal fun Graph(profile: Profile, channel: Channel, device: List<Split>) {
    val points = profile.points(channel)
    if (points.isEmpty()) return
    val pace = channel == Channel.PACE
    val modes = listOf(Curve.OFF) + listOf(Curve.HIGH, Curve.LOW).filter { profile.efforts(channel, it).size > 1 }
    var chosen by rememberSaveable(channel) { mutableStateOf(Curve.OFF) }
    val curve = chosen.takeIf { it in modes } ?: Curve.OFF
    val byTime = curve != Curve.OFF
    // Curves can also run along distance: the best window of each length.
    val lengths = byTime && profile.efforts(channel, curve, true).size > 1
    var alongDistance by rememberSaveable(channel) { mutableStateOf(false) }
    val byDistance = lengths && alongDistance
    // Distance plots can also run along moving time.
    val timeline = profile.clock.takeIf { it.size > 1 && it.last().value > 0 }
    val total = timeline?.last()?.value ?: 0.0
    val moments = remember(timeline) { timeline?.map { Point(it.value, it.meters) }.orEmpty() }
    var overTime by rememberSaveable(channel) { mutableStateOf(false) }
    val clocked = !byTime && timeline != null && overTime
    val switchable = lengths || !byTime && timeline != null
    var logarithmic by rememberSaveable(channel) { mutableStateOf(true) }
    val efforts = profile.efforts(channel, curve, byDistance)
    fun Effort.along() = if (byDistance) meters else seconds
    val average = if (byTime) null else when (channel) {
        Channel.HEART -> profile.pulse?.toDouble()
        Channel.PACE -> profile.averagePace
        Channel.POWER -> profile.averagePower?.toDouble()
    }
    val views = remember(profile, channel, device) { profile.chartViews(channel, device) }
    var preferred by rememberSaveable(channel) { mutableStateOf<ChartView?>(null) }
    val view = preferred?.takeIf { it in views } ?: defaultChartView(views, points.size >= 2)
    val bars = if (byTime) emptyList() else views.getValue(view)
    val cursor = rememberSaveable(channel, saver = ChartCursor.Saver) { ChartCursor() }
    cursor.view = "$curve/$byDistance/$clocked/$logarithmic"
    val marker = cursor.marker
    val (from, to, tick) = remember(profile, channel, curve, bars, byDistance) {
        chartAxis(when {
            byTime -> efforts.map { it.value }
            bars.isNotEmpty() -> bars.mapNotNull { it.value }
            else -> points.map { it.value }
        }, average, channel.scale)
    }
    val unit = channel.unit
    fun label(value: Double) = if (pace) duration(value) else value.roundToInt().toString()
    val distance = profile.distance
    val shortest = efforts.firstOrNull()?.along() ?: 1.0
    val longest = efforts.lastOrNull()?.along() ?: 1.0
    // Share of the plot width: distance or moving time run linearly, effort windows by choice.
    fun fraction(at: Double) = when {
        byTime && longest <= shortest -> 0.0
        byTime && logarithmic -> ln(at / shortest) / ln(longest / shortest)
        byTime -> (at - shortest) / (longest - shortest)
        clocked -> (timeline?.interpolate(at) ?: 0.0) / total
        else -> at / distance
    }
    val selected = marker?.let {
        when {
            byTime && logarithmic -> exp(ln(shortest) + it * (ln(longest) - ln(shortest)))
            byTime -> shortest + it * (longest - shortest)
            clocked -> moments.interpolate(it * total)
            else -> it * distance
        }
    }
    val effort = selected?.takeIf { byTime }?.let { efforts.effortAt(it, byDistance, logarithmic) }
    val value = selected?.let {
        when {
            byTime -> effort?.value
            bars.isNotEmpty() -> bars.barAt(it)
            else -> points.interpolate(it)
        }
    }
    val backdrops = if (byTime) mcpBackdrops(channel, efforts)
    else Backdrop.entries.filter { it.channel != channel && profile.series(it).size > 1 }
    var shade by rememberSaveable(channel) { mutableStateOf(Backdrop.ALTITUDE) }
    var curveShade by rememberSaveable(channel) { mutableStateOf<Backdrop?>(null) }
    val behind = (if (byTime) curveShade else shade)?.takeIf { it in backdrops } ?: backdrops.firstOrNull()
    val behindPoints = remember(byTime, byDistance, behind, efforts, profile) {
        if (behind == null) emptyList()
        else if (byTime) efforts.mapNotNull { e -> e.backdrop(behind)?.let { Point(e.along(), it) } }
        else profile.series(behind)
    }
    // Speed rather than pace keeps slow stretches from flattening the rest of the shape.
    fun shape(v: Double) = if (behind == Backdrop.PACE) 1000 / v else v
    val heights = remember(behind, behindPoints) { behindPoints.map { Point(it.meters, shape(it.value)) } }
    val base = remember(heights) { heights.minOfOrNull { it.value } ?: 0.0 }
    val peak = remember(heights) { heights.maxOfOrNull { it.value } ?: 0.0 }
    val back = selected?.let { at ->
        when {
            byTime -> heights.takeIf { it.isNotEmpty() && at in it.first().meters..it.last().meters }
                ?.interpolate(at, logarithmic)?.let { if (behind == Backdrop.PACE) 1000 / it else it }
            behind == Backdrop.ALTITUDE -> profile.heightAt(at)
            else -> behindPoints.interpolate(at)
        }
    }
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
                        line(effort?.let { "${span(it.seconds)} · ${length(it.meters)}" } ?: "—", 12)
                    } else {
                        val km = String.format(Locale.ROOT, "%.2f км", selected / 1000)
                        line(if (clocked) "${duration(timeline?.interpolate(selected) ?: 0.0)} · $km" else km, 12)
                    }
                    if (behind != null) line(when {
                        back == null -> "—"
                        behind == Backdrop.ALTITUDE && profile.byLap ->
                            String.format(Locale.ROOT, "≈ %+.0f м от старта", back)
                        behind == Backdrop.ALTITUDE -> "${back.roundToInt()} м"
                        behind == Backdrop.PACE -> "${duration(back)} /км"
                        behind == Backdrop.HEART -> "${back.roundToInt()} уд"
                        else -> "${back.roundToInt()} ${behind.channel?.unit}"
                    }, 12)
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
        if (byTime && longest > shortest) ScaleButton(logarithmic) { logarithmic = !logarithmic }
    }
    // Under the row, so a long curve name does not squeeze the value label.
    val note = listOfNotNull(if (byTime) curveName(channel, curve, byDistance) else null,
        "Круги устройства".takeIf { !byTime && view == ChartView.LAPS },
        "расчёт Strava".takeIf { channel == Channel.POWER && profile.estimatedPower })
    if (note.isNotEmpty()) Text(note.joinToString(" · "), Modifier.padding(bottom = 6.dp), fontSize = 12.sp,
        lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Box(Modifier.fillMaxWidth().aspectRatio(1.55f)) {
        Canvas(Modifier.matchParentSize()
            .semantics {
                contentDescription = if (byTime) "${channel.title}. ${curveName(channel, curve, byDistance)}"
                    else "График по ${if (clocked) "времени" else "дистанции"}. ${channel.title}"
            }
            .pointerInput(Unit) {
                detectTapGestures { point ->
                    val left = 39.dp.toPx()
                    cursor.pick(((point.x - left) / (size.width - left - 8.dp.toPx())).toDouble().coerceIn(0.0, 1.0))
                }
            }.pointerInput(Unit) {
                detectHorizontalDragGestures { change, _ ->
                    change.consume()
                    val left = 39.dp.toPx()
                    cursor.pick(((change.position.x - left) / (size.width - left - 8.dp.toPx())).toDouble().coerceIn(0.0, 1.0))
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
            fun x(at: Double) = left + (right - left) * fraction(at).toFloat()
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
            if (byTime && logarithmic) {
                // Labels keep clear of the axis switch. A mark at the very end stays: a 5 km run
                // often records a few metres less, so the last percent still counts as the end.
                var last = left
                val marks = if (byDistance) listOf(100, 200, 500, 1000, 2000, 5000, 10000, 20000, 50000, 100000, 200000)
                    else listOf(5, 15, 30, 60, 120, 300, 600, 1200, 1800, 3600, 7200, 10800, 18000, 36000)
                for (mark in marks) {
                    if (mark <= shortest * 1.05 || mark > longest * 1.01) continue
                    val at = min(x(mark.toDouble()), right)
                    if (at - last < 44.dp.toPx()) continue
                    last = at
                    if (at < right) vertical(at)
                    val text = when {
                        !byDistance -> span(mark.toDouble())
                        mark < 1000 -> "$mark м"
                        else -> "${mark / 1000} км"
                    }
                    val center = min(at, size.width - paint.measureText(text) / 2 - 1.dp.toPx())
                    canvas.drawText(text, center, bottom + 23.dp.toPx(), paint)
                }
            } else {
                // Round steps from the start of the axis: metres, or seconds of moving time.
                val (start, end) = when {
                    byTime -> shortest to longest
                    clocked -> 0.0 to total
                    else -> 0.0 to distance
                }
                val seconds = clocked || byTime && !byDistance
                val interval = if (seconds) timeStep(end) else step(end / 5)
                for (i in 1..12) {
                    val mark = i * interval
                    if (mark >= end * .97) break
                    if (mark <= start) continue
                    val at = left + (right - left) * ((mark - start) / (end - start)).toFloat()
                    vertical(at)
                    if (switchable && at - left < 44.dp.toPx()) continue
                    val text = when {
                        seconds -> clockMark(mark)
                        mark < 999.5 -> "${mark.roundToInt()} м"
                        else -> "${(mark / 1000).toString().removeSuffix(".0")} км"
                    }
                    canvas.drawText(text, at, bottom + 23.dp.toPx(), paint)
                }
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
                val series = if (byTime) efforts.map { Point(it.along(), it.value) } else points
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
                    val center = Offset(cursorX, heightY(shape(back)))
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
        // Under the unit label, centred on the Y axis 39 dp from the edge.
        if (switchable) AxisButton(if (byTime) byDistance else !clocked,
            Modifier.align(Alignment.BottomStart).offset(x = 39.dp - 22.dp)) {
            if (byTime) alongDistance = !alongDistance else overTime = !overTime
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
