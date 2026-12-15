package dev.stride.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.hypot
import kotlin.math.roundToInt

internal class MapBrowser(val store: FeedStore, initial: MapViewState = MapViewState(), val expired: () -> Unit) {
    private val world = Camera(.5, .5, 2.0)
    var home by mutableStateOf(world)
    val position = mutableStateOf(initial.camera)
    var actions by mutableStateOf<FeedActions?>(null)
    var library by mutableStateOf<Layer.SegmentMap?>(null)
    val savedLines by derivedStateOf {
        library?.let { map -> map.rows.mapNotNull { row -> map.collection.tracks[row.id]?.let(row::line) } }
    }
    var mode by mutableStateOf(initial.mode)
    var sport by mutableStateOf(initial.sport)
    var heat by mutableStateOf(initial.heat)
    val restoreLocation = initial.showLocation
    var location by mutableStateOf<MapPoint?>(null)
        private set
    var tap by mutableStateOf<Offset?>(null)
    var selection by mutableStateOf(emptyList<ExploreLine>())
        private set
    var index by mutableIntStateOf(0)
        private set
    val selected get() = selection.getOrNull(index)
    var details by mutableStateOf<MapSegment?>(null)
    var exporting by mutableStateOf(false)
    val freeRotation = mutableStateOf(initial.freeRotation)
    private var beforeSelection by mutableStateOf<Pair<Camera?, Boolean>?>(null)

    fun viewState(): MapViewState {
        val camera = beforeSelection?.first ?: position.value ?: home.takeUnless { it == world }
        return MapViewState(mode, sport, heat, camera, beforeSelection?.second ?: freeRotation.value,
            restoreLocation || location != null)
    }

    fun showLocation(point: MapPoint, expected: Camera?, center: Boolean): Boolean {
        location = point
        // A late GPS fix must not undo a gesture or move the restored view.
        if (!center || selected != null || position.value != expected) return false
        position.value = Camera(point.x, point.y, 14.0, expected?.bearing ?: 0.0)
        return true
    }

    fun select(items: List<ExploreLine> = emptyList(), page: Int = 0) {
        if (exporting) return
        val next = items.getOrNull(page)
        if (next?.segment == true) {
            // A null position keeps fitting the collection as more tracks arrive.
            if (beforeSelection == null) beforeSelection = (position.value ?: home.takeIf { library == null }) to freeRotation.value
        } else {
            beforeSelection?.let { (camera, free) ->
                position.value = camera
                freeRotation.value = free
            }
            beforeSelection = null
        }
        if (next?.id != selected?.id) details = next?.let { library?.collection?.tracks?.get(it.id) }
        selection = items
        index = page
    }
}

private data class Load<T>(val data: T? = null, val failed: Boolean = false)

@Composable
private fun <T> loadOverlay(key: Any, retry: Int, wait: Long, expired: () -> Unit, fetch: suspend () -> T): Load<T> {
    var result by remember(key, retry) { mutableStateOf(Load<T>()) }
    LaunchedEffect(key, retry) {
        delay(wait)
        result = try {
            Load(fetch())
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
            Load(failed = true)
        } catch (_: Exception) {
            Load(failed = true)
        }
    }
    return result
}

// Strava's grayscale tiles are opaque. Use luminance as alpha so the base map stays readable.
private val heatColors = ColorFilter.colorMatrix(ColorMatrix(floatArrayOf(
    0f, 0f, 0f, 0f, 255f,
    -.6f, 0f, 0f, 0f, 143f,
    .4f, 0f, 0f, 0f, 0f,
    2f, 0f, 0f, 0f, 0f
)))

@Composable
internal fun BoxScope.ExploreLayers(browser: MapBrowser, camera: Camera, width: Int, height: Int,
                                    project: (MapPoint) -> Offset) {
    val density = LocalDensity.current.density
    val viewport = Viewport(camera, width.toDouble() / density, height.toDouble() / density)
    val selected = browser.selected?.takeIf { it.segment }
    val focused = browser.details?.route
    LaunchedEffect(focused, width, height, density) {
        if (focused != null) browser.position.value = focused.fitSelection(viewport.width, viewport.height)
    }
    val mode = browser.mode
    val sport = browser.sport
    val owner = browser.store.ownerId
    val actions = browser.actions ?: browser.store.actions
    var retry by remember { mutableIntStateOf(0) }
    val saved = browser.savedLines
    val tooFar = saved == null && camera.zoom < 8
    val side = if (camera.bearing == 0.0) 0 else hypot(width.toDouble(), height.toDouble()).toInt() + 2
    val shift = if (side == 0) IntOffset.Zero else IntOffset((width - side) / 2, (height - side) / 2)
    fun boxes(maxZoom: Int) = camera.tiles(if (side == 0) width else side, if (side == 0) height else side,
        density, (camera.zoom.roundToInt() - 1).coerceIn(1, maxZoom))
    val heat = if (browser.heat) boxes(14).map { box ->
        box to key(box.tile) {
            loadOverlay(box.tile, retry, 180, browser.expired) { Workouts.heatTile(box.tile) }
        }
    } else emptyList()
    val results = when {
        saved != null -> emptyList()
        tooFar || mode == ExploreMode.NONE -> emptyList()
        mode == ExploreMode.ROUTES -> listOf(loadOverlay(Triple(viewport, sport, actions), retry, 400, browser.expired) {
            Workouts.routes(viewport, sport, actions)
        })
        else -> boxes(16).map { box ->
            key(box.tile) {
                loadOverlay(box.tile to owner, retry, 220, browser.expired) {
                    Workouts.segmentTile(box.tile, requireNotNull(owner))
                }
            }
        }
    }
    val lines = if (saved != null) {
        val filtered = remember(saved, sport) { saved.filter { sport == ExploreSport.ALL || it.sport == sport.wire } }
        LaunchedEffect(filtered, selected == null, width, height, density) {
            if (filtered.isNotEmpty() && selected == null) {
                browser.home = Route(filtered.flatMap { it.lines }).fitSelection(viewport.width, viewport.height)
            }
        }
        // The circumscribed circle also covers the corners when the map is rotated.
        val radius = (hypot(viewport.width, viewport.height) / 2 + 20) / camera.scale
        val tracks = requireNotNull(browser.library).collection.tracks
        filtered.filter { tracks[it.id]?.route?.intersects(camera, radius) == true }
    } else results.flatMap { it.data.orEmpty() }.filter { sport == ExploreSport.ALL || it.sport == sport.wire }
    val tap = browser.tap
    LaunchedEffect(tap) {
        if (tap != null) {
            val hits = viewport.closest(lines, tap.x.toDouble() / density, tap.y.toDouble() / density)
            browser.select(hits)
            browser.tap = null
        }
    }
    Canvas(Modifier.matchParentSize()) {
        rotate(camera.bearing.toFloat()) {
            for ((box, tile) in heat) tile.data?.let {
                drawImage(it, dstOffset = IntOffset(box.x, box.y) + shift,
                    dstSize = IntSize(box.width, box.height), colorFilter = heatColors, alpha = .85f)
            }
        }
        fun stroke(dp: Float) = Stroke(dp.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        fun trace(parts: List<List<MapPoint>>, segment: Boolean, active: Boolean) {
            val path = Path()
            for (line in parts) {
                val start = project(line.first())
                path.moveTo(start.x, start.y)
                var previous = start
                for (i in 1 until line.size) {
                    val point = project(line[i])
                    if (saved != null && !active && i < line.lastIndex && (point - previous).getDistanceSquared() < 1f) continue
                    path.lineTo(point.x, point.y)
                    previous = point
                }
            }
            val alpha = if (selected == null || active) 1f else .24f
            if (active) drawPath(path, Color(0x669052FF), style = stroke(19f))
            drawPath(path, Color.White.copy(alpha = .9f * alpha), style = stroke(if (active) 12f else 7.5f))
            val color = if (segment) Color(0xFF8955F8) else Color(0xFF168DF4)
            drawPath(path, color.copy(alpha = alpha), style = stroke(if (active) 9f else 5.5f))
            drawPath(path, Color.Black.copy(alpha = alpha), style = stroke(if (active) 2.5f else 1.5f))
        }
        for (item in lines) {
            if (item.id != selected?.id) trace(item.lines, item.segment, false)
        }
        if (selected != null) {
            val parts = focused?.segments ?: lines.filter { it.id == selected.id }.flatMap { it.lines }.ifEmpty { selected.lines }
            trace(parts, true, true)
            if (focused != null) raceMarkers(project(parts.first().first()), project(parts.last().last()))
        }
        browser.location?.let {
            drawCircle(Color.White, 9.dp.toPx(), project(it))
            drawCircle(Color(0xFF1976F0), 6.dp.toPx(), project(it))
        }
    }
    for (item in lines) if (!item.segment) key(item.id) {
        val at = project(item.lines.first().first())
        val radius = 18 * density
        if (at.x in -radius..(width + radius) && at.y in -radius..(height + radius)) {
            Box(Modifier.offset { IntOffset((at.x - radius).roundToInt(), (at.y - radius).roundToInt()) }
                .size(36.dp).clip(CircleShape).background(Orange).border(2.dp, Color.White, CircleShape)
                .padding(4.dp).clip(CircleShape)) {
                item.photo?.let { remotePhoto(it, 256) }?.let {
                    Image(it, item.name, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
            }
        }
    }
    val failed = results.any { it.failed }
    val heatError = heat.any { it.second.failed }
    val loading = results.any { it.data == null && !it.failed }
    val message = when {
        failed -> "Объекты не загружены · Повторить"
        heatError -> "Тепловая карта недоступна · Повторить"
        tooFar && mode != ExploreMode.NONE -> "Приблизьте карту"
        saved == null && !loading && lines.isEmpty() && mode != ExploreMode.NONE -> "В этой области ничего не найдено"
        else -> null
    }
    if (loading || heat.any { it.second.data == null && !it.second.failed }) {
        LinearProgressIndicator(Modifier.align(Alignment.TopCenter).fillMaxWidth().height(2.dp), color = Orange)
    }
    if (message != null && selected == null) {
        Surface(onClick = { retry++ }, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 48.dp),
            shape = CircleShape, shadowElevation = 2.dp) {
            Text(message, Modifier.padding(horizontal = 14.dp, vertical = 8.dp), fontSize = 13.sp)
        }
    }
}

private fun DrawScope.raceMarkers(start: Offset, finish: Offset) {
    val u = 1.dp.toPx()
    drawCircle(Color.White, 10 * u, start)
    drawCircle(Color(0xFF00A752), 7.5f * u, start)
    // For loops, leave the start visible and connect the badge to the finish.
    val badge = if ((finish - start).getDistance() < 24 * u) {
        val shifted = finish + Offset(if (finish.x > center.x) -29 * u else 29 * u, 0f)
        drawLine(Color.Black, finish, shifted, 1.5f * u)
        shifted
    } else finish
    drawCircle(Color.White, 14 * u, badge)
    drawCircle(Color.Black, 12 * u, badge, style = Stroke(1.8f * u))
    val origin = badge - Offset(6 * u, 6 * u)
    drawLine(Color.Black, origin, origin + Offset(0f, 13 * u), 1.6f * u)
    drawRect(Color.Black, origin, Size(13 * u, 9 * u), style = Stroke(u))
    for (y in 0..2) for (x in 0..3) if ((x + y) % 2 == 0) {
        drawRect(Color.Black, origin + Offset(x * 3.25f * u, y * 3 * u), Size(3.25f * u, 3 * u))
    }
}
