package dev.stride.reader.record

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.stride.reader.MapPoint
import dev.stride.reader.Orange
import dev.stride.reader.R
import dev.stride.reader.Route
import dev.stride.reader.geoPoint
import dev.stride.reader.map.MapButton
import dev.stride.reader.map.RouteMap
import dev.stride.reader.map.rememberTileSource
import kotlin.math.abs

// Each second brings a new list with the same records but the last few, so only those are projected.
internal class TrackProjection {
    private var records: List<FitRecord> = emptyList()
    private var points: List<MapPoint> = emptyList()

    fun of(next: List<FitRecord>): List<MapPoint> {
        val known = records
        val old = points
        points = next.mapIndexed { i, r -> if (known.getOrNull(i) === r) old[i] else geoPoint(r.lat, r.lon) }
        records = next
        return points
    }
}

// What the map shows before the camera is set: the track, the surroundings of the cursor, Moscow until the first fix.
internal fun recordRoute(points: List<MapPoint>, cursor: MapPoint?): Route = when {
    points.size >= 2 -> Route(listOf(points))
    cursor != null -> Route(listOf(listOf(
        cursor.copy(x = cursor.x - 0.0001, y = cursor.y - 0.0001),
        cursor.copy(x = cursor.x + 0.0001, y = cursor.y + 0.0001)
    )))
    else -> Route(listOf(listOf(geoPoint(55.74, 37.60), geoPoint(55.77, 37.64))))
}

/** The compass, or the direction of movement on a phone without one. */
internal val RecordingState.cursorAzimuth: Float
    get() = compassAzimuthDeg?.takeIf { hasCompass } ?: trackBearingDeg

@Composable
internal fun RecordMap(state: RecordingState, modifier: Modifier = Modifier) {
    val projection = remember { TrackProjection() }
    val points = remember(state.points) { projection.of(state.points.filter { it.hasPosition }) }
    val route = remember(points.size, state.currentLocation) { recordRoute(points, state.currentLocation) }
    val cursor = state.currentLocation ?: points.lastOrNull()
    val follow = remember { CursorFollow() }
    LaunchedEffect(cursor, follow.on, follow.away) { follow.moved(cursor) }
    LaunchedEffect(follow.on, follow.away, follow.gestures) { follow.comeBack() }

    RouteMap(
        route = route,
        source = rememberTileSource(),
        expand = null,
        modifier = modifier,
        rotatable = true,
        cameraPosition = follow.camera,
        onUserGesture = follow::gesture,
        onCenter = { follow.fitted(hasTrack = points.size >= 2, cursor) },
        belowCenterControls = { FollowButton(follow) { follow.toggle(cursor) } },
        routeLayer = { project -> TrackLayer(points, cursor, state.cursorAzimuth, project) }
    )
}

@Composable
private fun FollowButton(follow: CursorFollow, onClick: () -> Unit) = MapButton(
    description = if (follow.on) stringResource(R.string.cursor_follow_off) else stringResource(R.string.cursor_follow_on),
    fill = when {
        !follow.on -> null
        follow.away -> Orange.copy(alpha = 0.65f)
        else -> Orange
    },
    onClick = onClick
) {
    FollowCursorIcon(if (follow.on) Color.White else Orange, Modifier.size(20.dp))
}

@Composable
private fun TrackLayer(points: List<MapPoint>, cursor: MapPoint?, azimuth: Float, project: (MapPoint) -> Offset) {
    Canvas(Modifier.fillMaxSize()) {
        if (points.size >= 2) {
            val path = Path()
            var prev = project(points.first())
            path.moveTo(prev.x, prev.y)
            for (i in 1 until points.size) {
                val pt = project(points[i])
                if (i != points.lastIndex && abs(pt.x - prev.x) + abs(pt.y - prev.y) < 1f) continue
                path.lineTo(pt.x, pt.y)
                prev = pt
            }
            fun stroke(width: Float) = Stroke(width.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawPath(path, Color.White, style = stroke(6f))
            drawPath(path, Orange, style = stroke(3.5f))

            val startAt = project(points.first())
            drawCircle(Color.White, 7.dp.toPx(), startAt)
            drawCircle(Color(0xFF16864E), 5.dp.toPx(), startAt)
        }
        cursor?.let { loc ->
            val at = project(loc)
            val r = 13.dp.toPx()
            rotate(azimuth, pivot = at) {
                val arrow = Path().apply {
                    moveTo(at.x, at.y - r)
                    lineTo(at.x + r * 0.72f, at.y + r * 0.78f)
                    lineTo(at.x, at.y + r * 0.42f)
                    lineTo(at.x - r * 0.72f, at.y + r * 0.78f)
                    close()
                }
                drawPath(arrow, Color.White, style = Stroke(3.5.dp.toPx(), join = StrokeJoin.Round))
                drawPath(arrow, Color(0xFF1976D2))
            }
        }
    }
}
