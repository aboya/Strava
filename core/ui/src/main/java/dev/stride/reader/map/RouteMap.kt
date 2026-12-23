package dev.stride.reader.map

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.ui.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt

private data class TileImage(val image: ImageBitmap? = null, val failed: Boolean = false)

// Pictures of the base map. The map itself makes no requests.
interface MapTiles {
    // The provider decides the logo and the copyright line.
    val mapy: Boolean
    suspend fun tile(tile: MapTile): ImageBitmap?
}

// The view of a map that outlives its screen. home is the view to return to, a null position keeps to it.
open class MapState(home: Camera, camera: Camera? = null, freeRotation: Boolean = false) {
    var home by mutableStateOf(home)
    val position = mutableStateOf(camera)
    val freeRotation = mutableStateOf(freeRotation)
    var tap by mutableStateOf<Offset?>(null)
}

// Something the screen draws over the base map. The viewport is in pixels.
typealias MapOverlay = @Composable BoxScope.(camera: Camera, width: Int, height: Int, project: (MapPoint) -> Offset) -> Unit

// An athlete on the map, drawn by the screen inside a ring. The first pin is drawn on top.
class MapPin(val point: MapPoint, val ring: Color, val face: @Composable (Modifier) -> Unit)

@Composable
private fun tileImage(tile: MapTile, source: MapTiles, retry: Int): TileImage {
    var state by remember(tile, source) { mutableStateOf(TileImage()) }
    LaunchedEffect(tile, source, retry) {
        if (state.image != null) return@LaunchedEffect
        state = TileImage()
        delay(100) // Skip tiles that only flash into view during a gesture.
        state = try {
            val bitmap = source.tile(tile)
            TileImage(bitmap, bitmap == null)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            TileImage(failed = true)
        }
    }
    return state
}

@Composable
fun RouteMap(route: Route?, source: MapTiles?, expand: (() -> Unit)?, modifier: Modifier,
                      pins: List<MapPin> = emptyList(), cursor: MapPoint? = null, rotatable: Boolean = false,
                      state: MapState? = null,
                      overlay: MapOverlay? = null,
                      focusRoute: Route? = null,
                      cameraPosition: MutableState<Camera?>? = null,
                      onUserGesture: (() -> Unit)? = null,
                      onCenter: (() -> Unit)? = null,
                      routeLayer: (@Composable BoxScope.((MapPoint) -> Offset) -> Unit)? = null,
                      belowCenterControls: @Composable ColumnScope.() -> Unit = {},
                      controls: @Composable ColumnScope.() -> Unit = {}) {
    val density = LocalDensity.current.density
    val uri = LocalUriHandler.current
    BoxWithConstraints(modifier.clipToBounds().background(Color(0xFFE9E9E4))) {
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val initial = state?.home ?: remember(route, width, height, density) {
            if (routeLayer != null) requireNotNull(route).fitSelection(width.toDouble() / density, height.toDouble() / density)
            else route?.fit(width.toDouble() / density, height.toDouble() / density) ?: Camera(.5, .5, 10.0)
        }
        // The fit follows the viewport size until the user moves the map, so a resize keeps their view.
        var moved by (state?.position ?: cameraPosition ?: remember(route) { mutableStateOf<Camera?>(null) })
        LaunchedEffect(focusRoute, width, height, density) {
            if (focusRoute != null && width > 0 && height > 0) {
                moved = focusRoute.fit(width.toDouble() / density, height.toDouble() / density)
            }
        }
        val camera = moved ?: initial
        val rotation: MutableState<Boolean> = state?.freeRotation ?: remember { mutableStateOf(false) }
        var free by rotation
        var retry by remember { mutableIntStateOf(0) }
        val currentInitial by rememberUpdatedState(initial)
        val currentWidth by rememberUpdatedState(width)
        val currentHeight by rememberUpdatedState(height)
        val currentGesture by rememberUpdatedState(onUserGesture)
        val currentExpand by rememberUpdatedState(expand)
        fun transform(focus: Offset, pan: Offset, zoom: Float, turn: Float = 0f) {
            currentGesture?.invoke()
            moved = (moved ?: currentInitial).move(
                (focus.x - currentWidth / 2.0) / density,
                (focus.y - currentHeight / 2.0) / density,
                pan.x.toDouble() / density,
                pan.y.toDouble() / density,
                zoom.toDouble(),
                turn.toDouble()
            )
        }
        val gestures = Modifier.matchParentSize().semantics {
            contentDescription = localized(R.string.ui_route_map)
            if (expand != null) onClick(localized(R.string.ui_open_full_screen)) { expand(); true }
        }.pointerInput(Unit) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    if (event.changes.any { it.pressed }) {
                        currentGesture?.invoke()
                    }
                }
            }
        }.pointerInput(expand == null) {
            detectTapGestures(
                onTap = { point -> state?.tap = point; currentExpand?.invoke() },
                onDoubleTap = if (expand == null) ({ point -> transform(point, Offset.Zero, 2f) }) else null
            )
        }.pointerInput(free) {
            // The lock lets a turn start only on a clear twist, so a pinch does not tilt the map.
            detectTransformGestures(panZoomLock = free) { focus, pan, zoom, turn ->
                transform(focus, pan, zoom, if (free) turn else 0f)
            }
        }
        val angle = Math.toRadians(camera.bearing)
        val cos = kotlin.math.cos(angle)
        val sin = kotlin.math.sin(angle)

        if (route == null && state == null) {
            // The offline demo uses its local vector drawing and never requests tiles.
            Image(painterResource(R.drawable.sample_route), null, gestures.graphicsLayer {
                scaleX = (camera.scale / initial.scale).toFloat()
                scaleY = scaleX
                val dx = (initial.x - camera.x) * camera.scale * density
                val dy = (initial.y - camera.y) * camera.scale * density
                translationX = (dx * cos - dy * sin).toFloat()
                translationY = (dx * sin + dy * cos).toFloat()
                rotationZ = camera.bearing.toFloat()
            })
        } else if (source != null || routeLayer != null) {
            // A turned viewport needs tiles under its corners too.
            val side = if (camera.bearing == 0.0) 0 else kotlin.math.hypot(width.toDouble(), height.toDouble()).toInt() + 2
            val boxes = if (side == 0) camera.tiles(width, height, density) else camera.tiles(side, side, density)
            val shift = if (side == 0) IntOffset.Zero else IntOffset((width - side) / 2, (height - side) / 2)
            val images = boxes.map { box -> key(box.tile) { if (source != null) tileImage(box.tile, source, retry) else TileImage() } }
            val scale = camera.scale * density
            fun project(p: MapPoint): Offset {
                val dx = (p.x - camera.x) * scale
                val dy = (p.y - camera.y) * scale
                return Offset((dx * cos - dy * sin + width / 2.0).toFloat(), (dx * sin + dy * cos + height / 2.0).toFloat())
            }
            Canvas(gestures) {
                rotate(camera.bearing.toFloat()) {
                    boxes.forEachIndexed { index, box ->
                        images[index].image?.let { bitmap ->
                            drawImage(bitmap, dstOffset = IntOffset(box.x, box.y) + shift,
                                dstSize = IntSize(box.width, box.height))
                        }
                    }
                }
                if (route == null || routeLayer != null) return@Canvas
                val path = Path()
                for (line in route.segments) {
                    var previous = project(line.first())
                    path.moveTo(previous.x, previous.y)
                    for (i in 1 until line.size) {
                        val point = project(line[i])
                        if (i != line.lastIndex && abs(point.x - previous.x) + abs(point.y - previous.y) < 1f) continue
                        path.lineTo(point.x, point.y)
                        previous = point
                    }
                }
                fun stroke(dp: Float) = Stroke(dp * density, cap = StrokeCap.Round, join = StrokeJoin.Round)
                drawPath(path, Color.White, style = stroke(6f))
                drawPath(path, Orange, style = stroke(3.5f))
                fun marker(point: MapPoint, color: Color) {
                    drawCircle(Color.White, 7.dp.toPx(), project(point))
                    drawCircle(color, 5.dp.toPx(), project(point))
                }
                marker(route.segments.first().first(), Color(0xFF16864E))
                marker(route.segments.last().last(), Color(0xFF262629))
                cursor?.let {
                    val at = project(it)
                    drawCircle(Color.Black.copy(alpha = .25f), 10.dp.toPx(), at)
                    drawCircle(Color.White, 8.5.dp.toPx(), at)
                    drawCircle(Color(0xFF15202A), 5.5.dp.toPx(), at)
                }
            }
            routeLayer?.invoke(this, ::project)
            overlay?.invoke(this, camera, width, height, ::project)
            val half = (15 * density).roundToInt()
            for (pin in pins.asReversed()) {
                val at = project(pin.point)
                pin.face(Modifier.offset { IntOffset(at.x.roundToInt() - half, at.y.roundToInt() - half) }
                    .size(30.dp).border(2.5.dp, pin.ring, CircleShape))
            }
            if (images.any { it.failed }) {
                TextButton(onClick = { retry++ }, modifier = Modifier.align(if (state == null && routeLayer == null) Alignment.TopStart else Alignment.CenterStart)
                    .padding(8.dp).background(Color.White, RoundedCornerShape(12.dp))) { Text(stringResource(R.string.ui_retry_map_download)) }
            }
            if (source?.mapy == true) {
                Image(painterResource(R.drawable.mapy_logo), "Mapy.com",
                    Modifier.align(Alignment.BottomStart).padding(6.dp).size(96.dp, 32.dp)
                        .clickable { uri.openUri("https://mapy.com/") })
            }
            if (source != null) Text(if (source.mapy) "© Seznam.cz a.s. and others" else "© OpenStreetMap contributors",
                Modifier.align(Alignment.BottomEnd).fillMaxWidth(.62f).wrapContentWidth(Alignment.End)
                .background(Color.White.copy(alpha = .92f)).clickable {
                    uri.openUri(if (source.mapy) "https://api.mapy.com/copyright" else "https://www.openstreetmap.org/copyright")
                }.padding(horizontal = 6.dp, vertical = 2.dp), color = Color.Black, fontSize = 11.sp, lineHeight = 14.sp)
        }
        Column(Modifier.align(Alignment.CenterEnd).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            controls()
            if (rotatable) {
                // Unlocking lets two fingers turn the map. Locking returns north to the top.
                MapButton(if (free) stringResource(R.string.ui_lock_rotation) else stringResource(R.string.ui_allow_rotation),
                    if (free) Orange else null, onClick = {
                        if (free) moved = moved?.let { it.turn(0.0, 0.0, -it.bearing) }
                        free = !free
                    }) { Compass(camera.bearing.toFloat(), free) }
                Spacer(Modifier.height(6.dp))
            }
            // Zoom is a pinch. Only the return to the whole route needs a button.
            MapButton(if (state == null && onCenter == null) stringResource(R.string.ui_show_whole_route) else stringResource(R.string.ui_center_map),
                onClick = {
                    moved = null
                    onCenter?.invoke()
                }) { Text("◎", fontSize = 22.sp) }
            belowCenterControls()
        }
    }
}

// A needle pointing to the north of the map as it is drawn now.
@Composable
private fun Compass(bearing: Float, free: Boolean) {
    Canvas(Modifier.size(24.dp)) {
        val north = if (free) Color.White else Orange
        val south = if (free) Color(0xFF15202A) else Color(0xFFE0E0DC)
        val w = size.width
        val h = size.height
        rotate(bearing) {
            drawPath(Path().apply {
                moveTo(w * .5f, h * .04f); lineTo(w * .68f, h * .5f); lineTo(w * .32f, h * .5f); close()
            }, north)
            drawPath(Path().apply {
                moveTo(w * .5f, h * .96f); lineTo(w * .68f, h * .5f); lineTo(w * .32f, h * .5f); close()
            }, south)
        }
    }
}

// A round button at the side of the map. A selected one is filled with its colour.
@Composable
fun MapButton(description: String, fill: Color? = null, onClick: () -> Unit, content: @Composable () -> Unit) {
    Surface(onClick = onClick, shape = CircleShape, shadowElevation = 2.dp,
        color = fill ?: MaterialTheme.colorScheme.surface,
        modifier = Modifier.size(42.dp).semantics { contentDescription = description }) {
        Box(contentAlignment = Alignment.Center) { content() }
    }
}
