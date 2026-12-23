package dev.stride.reader.record

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp

@Composable
internal fun FollowCursorIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.86f, h * 0.14f)
            lineTo(w * 0.10f, h * 0.44f)
            lineTo(w * 0.46f, h * 0.54f)
            lineTo(w * 0.56f, h * 0.90f)
            close()
        }
        drawPath(path, color)
    }
}

@Composable
internal fun PlayIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.25f, h * 0.14f)
            lineTo(w * 0.88f, h * 0.50f)
            lineTo(w * 0.25f, h * 0.86f)
            close()
        }
        drawPath(path, color)
    }
}

@Composable
internal fun PauseIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val barW = w * 0.24f
        drawRoundRect(color, topLeft = Offset(w * 0.20f, h * 0.16f), size = Size(barW, h * 0.68f), cornerRadius = CornerRadius(3f))
        drawRoundRect(color, topLeft = Offset(w * 0.56f, h * 0.16f), size = Size(barW, h * 0.68f), cornerRadius = CornerRadius(3f))
    }
}

@Composable
internal fun StopIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        drawRoundRect(color, topLeft = Offset(w * 0.18f, h * 0.18f), size = Size(w * 0.64f, h * 0.64f), cornerRadius = CornerRadius(4f))
    }
}

@Composable
internal fun ResumeLastIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        // Circular arc with arrow head + small play triangle inside
        drawArc(
            color = color,
            startAngle = -50f,
            sweepAngle = 275f,
            useCenter = false,
            style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
        )
        val arrow = Path().apply {
            moveTo(w * 0.78f, h * 0.08f)
            lineTo(w * 0.92f, h * 0.28f)
            lineTo(w * 0.68f, h * 0.28f)
            close()
        }
        drawPath(arrow, color)
        val play = Path().apply {
            moveTo(w * 0.40f, h * 0.34f)
            lineTo(w * 0.68f, h * 0.50f)
            lineTo(w * 0.40f, h * 0.66f)
            close()
        }
        drawPath(play, color)
    }
}

@Composable
internal fun CrankIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val cx = w * 0.5f
        val cy = h * 0.5f
        val stroke = 1.6.dp.toPx()
        // Chainring
        drawCircle(color, radius = w * 0.22f, center = Offset(cx, cy), style = Stroke(width = stroke))
        // Upper-left crank arm + horizontal pedal
        drawLine(color, Offset(cx, cy), Offset(w * 0.24f, h * 0.24f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.08f, h * 0.24f), Offset(w * 0.34f, h * 0.24f), strokeWidth = stroke, cap = StrokeCap.Round)
        // Lower-right crank arm + horizontal pedal
        drawLine(color, Offset(cx, cy), Offset(w * 0.76f, h * 0.76f), strokeWidth = stroke, cap = StrokeCap.Round)
        drawLine(color, Offset(w * 0.66f, h * 0.76f), Offset(w * 0.92f, h * 0.76f), strokeWidth = stroke, cap = StrokeCap.Round)
    }
}

@Composable
internal fun SpeedometerIcon(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width
        val h = size.height
        val stroke = 1.8.dp.toPx()
        // Gauge arc (220 deg)
        drawArc(
            color = color,
            startAngle = 160f,
            sweepAngle = 220f,
            useCenter = false,
            style = Stroke(width = stroke, cap = StrokeCap.Round)
        )
        // Needle pointing top-right
        val cx = w * 0.5f
        val cy = h * 0.56f
        drawLine(
            color = color,
            start = Offset(cx, cy),
            end = Offset(w * 0.78f, h * 0.28f),
            strokeWidth = stroke,
            cap = StrokeCap.Round
        )
        drawCircle(color, radius = 1.8.dp.toPx(), center = Offset(cx, cy))
    }
}
