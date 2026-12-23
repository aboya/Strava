package dev.stride.reader.workout

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import dev.stride.reader.*
import dev.stride.reader.R
import kotlin.math.*

@Composable
internal fun BackdropButton(current: Backdrop, next: Backdrop, toggle: () -> Unit) {
    val ink = Color(0xFFE0E0DC)
    IconButton(onClick = toggle, modifier = Modifier.semantics {
        contentDescription = localized(R.string.backdrop_switch, current.title.lowercase(), next.title.lowercase())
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
internal fun ScaleButton(logarithmic: Boolean, toggle: () -> Unit) {
    IconButton(onClick = toggle) {
        Canvas(Modifier.size(24.dp).semantics {
            contentDescription = if (logarithmic) localized(R.string.axis_logarithmic)
                else localized(R.string.axis_linear)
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

// A small switch under the unit label: a clock for time windows, a measured span for distance.
@Composable
internal fun AxisButton(byDistance: Boolean, modifier: Modifier, toggle: () -> Unit) {
    val shift by animateFloatAsState(if (byDistance) 1f else 0f, label = "axis")
    Box(modifier.size(44.dp, 28.dp)
        .semantics { contentDescription = if (byDistance) localized(R.string.axis_distance) else localized(R.string.axis_time) }
        .clickable(onClickLabel = if (byDistance) stringResource(R.string.show_by_time) else stringResource(R.string.show_by_distance), onClick = toggle),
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
internal fun CurveButton(curve: Curve, next: Curve, channel: Channel, byDistance: Boolean, toggle: () -> Unit) {
    val action = if (next == Curve.OFF) stringResource(R.string.chart_by_distance) else curveName(channel, next, byDistance)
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
internal fun ViewButton(view: ChartView, next: ChartView, channel: Channel, toggle: () -> Unit) {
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
