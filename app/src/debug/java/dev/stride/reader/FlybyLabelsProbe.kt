package dev.stride.reader

import android.content.res.Resources
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import dev.stride.reader.workout.flybyLabelBounds
import dev.stride.reader.workout.flybyLabelDistance
import dev.stride.reader.workout.flybyLabelText
import dev.stride.reader.workout.flybyMarkerBounds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.time.LocalTime
import kotlin.math.ceil
import kotlin.math.round
import kotlin.math.roundToInt

internal suspend fun flybyLabelsProbe(id: String, clock: LocalTime, viewport: String?): Map<String, Any?> {
    val size = (viewport ?: "400x700").split('x')
    if (size.size != 2) throw BadProbe("viewport")
    val (width, height) = size.map { it.toIntOrNull()?.takeIf { n -> n in 100..4000 } ?: throw BadProbe("viewport") }
    val entries = probeAccount.flyby.matches(id)
    if (entries.size > 200) throw BadProbe("too_many_participants")
    val main = probeAccount.flyby.track(id, id)
    val second = replaySecond(main, clock)
    val tracks = coroutineScope {
        entries.map { async { if (it.id == id) main else probeAccount.flyby.track(id, it.id) } }.awaitAll()
    }
    val metrics = Resources.getSystem().displayMetrics
    fun sp(n: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, n, metrics)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(12f)
        typeface = Typeface.DEFAULT_BOLD
        letterSpacing = sp(.5f) / textSize
    }
    val rows = flybyLabelRows(tracks, second, width, height, metrics.density) { text ->
        IntSize(ceil(paint.measureText(text)).toInt() + 2 * (7 * metrics.density).roundToInt(),
            ceil(sp(14f)).toInt() + 2 * (3 * metrics.density).roundToInt())
    }
    return mapOf("viewportDp" to listOf(width, height), "participants" to rows.mapIndexed { i, row ->
        row + ("activity" to entries[i].id)
    })
}

// Reproduce the initial camera with all participants selected. Only return relative distances.
internal fun flybyLabelRows(tracks: List<FlybyTrack>, second: Double, widthDp: Int, heightDp: Int,
                            density: Float, measure: (String) -> IntSize): List<Map<String, Any?>> {
    val main = tracks.first()
    val width = (widthDp * density).roundToInt()
    val height = (heightDp * density).roundToInt()
    val camera = main.route.fitSelection(width.toDouble() / density, height.toDouble() / density)
    val centers = tracks.map { track -> track.at(second)?.let {
        IntOffset(((it.x - camera.x) * camera.scale * density + width / 2.0).roundToInt(),
            ((it.y - camera.y) * camera.scale * density + height / 2.0).roundToInt())
    } }
    val radius = (17 * density).roundToInt()
    val taken = flybyMarkerBounds(centers, radius)
    fun dp(px: Double) = round(px * 10 / density) / 10
    return tracks.mapIndexed { i, track ->
        val center = centers[i] ?: return@mapIndexed mapOf("status" to "missing")
        if (center.x !in 0..width || center.y !in 0..height) return@mapIndexed mapOf("status" to "offscreen")
        val seconds = when {
            track === main -> 0
            centers.first() == null -> null
            else -> FlybyGaps(main, track).ahead(second)
        }
        val (w, h) = measure(flybyLabelText(seconds))
        val rect = flybyLabelBounds(center, radius, w, h, width, height, i, taken)
            ?: return@mapIndexed mapOf("status" to "no_room")
        taken.add(rect)
        val gap = flybyLabelDistance(center, rect) - (16 * density).roundToInt()
        mapOf("status" to "ok", "aheadSeconds" to seconds, "gapDp" to dp(gap),
            "offsetDp" to listOf(dp((rect.center.x - center.x).toDouble()), dp((rect.center.y - center.y).toDouble())))
    }
}
