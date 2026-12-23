package dev.stride.reader.workout

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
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
        Text(stringResource(R.string.splits), Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 23.sp, lineHeight = 29.sp)
        if (canSwitch) {
            TextButton(onClick = toggle) {
                Text(if (byLap) stringResource(R.string.device_laps) else stringResource(R.string.by_kilometers))
                Spacer(Modifier.width(6.dp))
                Icon(painterResource(R.drawable.ic_swap),
                    if (byLap) stringResource(R.string.show_kilometers) else stringResource(R.string.show_device_laps))
            }
        } else if (byLap) Text(stringResource(R.string.device_laps), fontSize = 14.sp)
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
        header(width(value), start, value.title, stringResource(R.string.show_value, following.title.lowercase()),
            { choice.rotate(column, rows) }) { SplitIcon(value, byLap && !climbs) }
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        header(40, true, if (choice.numbered) stringResource(R.string.split_number) else stringResource(R.string.distance),
            if (choice.numbered) stringResource(R.string.show_distance) else stringResource(R.string.show_number), { choice.numbered = !choice.numbered }) {
            Text(if (choice.numbered) "№" else stringResource(R.string.km_header), fontSize = 12.sp, lineHeight = 16.sp)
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
                byLap && split.meters < 999.5 -> stringResource(R.string.meters_value, split.meters.roundToInt())
                byLap -> String.format(Locale.ROOT, "%.3f", split.meters / 1000).trimEnd('0').trimEnd('.')
                split.meters >= 999.99 -> ((split.start / 1000).toInt() + 1).toString()
                split.meters < 100 -> stringResource(R.string.meters_value, split.meters.roundToInt())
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
        .semantics { contentDescription = localized(R.string.bars_of, current.title) }
        .clickable(onClickLabel = stringResource(R.string.show_metric, next.title.lowercase()), onClick = toggle),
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

internal fun DrawScope.bolt() = Path().apply {
    listOf(.62f to .04f, .18f to .58f, .48f to .58f, .38f to .96f, .82f to .4f, .52f to .4f)
        .forEachIndexed { i, (x, y) ->
            if (i == 0) moveTo(size.width * x, size.height * y) else lineTo(size.width * x, size.height * y)
        }
    close()
}
