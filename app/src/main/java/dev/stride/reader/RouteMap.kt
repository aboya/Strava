package dev.stride.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlin.math.abs

private data class TileImage(val image: ImageBitmap? = null, val failed: Boolean = false)

@Composable
private fun tileImage(tile: MapTile, source: TileSource, retry: Int): TileImage {
    var state by remember(tile, source) { mutableStateOf(TileImage()) }
    LaunchedEffect(tile, source, retry) {
        if (state.image != null) return@LaunchedEffect
        state = TileImage()
        delay(100) // Skip tiles that only flash into view during a gesture.
        state = try {
            val bitmap = Workouts.tile(tile, source)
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
internal fun RouteMap(route: Route?, source: TileSource?, expand: (() -> Unit)?, modifier: Modifier) {
    val density = LocalDensity.current.density
    val uri = LocalUriHandler.current
    BoxWithConstraints(modifier.clipToBounds().background(Color(0xFFE9E9E4))) {
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val initial = remember(route, width, height, density) {
            route?.fit(width.toDouble() / density, height.toDouble() / density) ?: Camera(.5, .5, 10.0)
        }
        var camera by remember(initial) { mutableStateOf(initial) }
        var retry by remember { mutableIntStateOf(0) }
        fun transform(focus: Offset, pan: Offset, zoom: Float) {
            camera = camera.move((focus.x - width / 2.0) / density, (focus.y - height / 2.0) / density,
                pan.x.toDouble() / density, pan.y.toDouble() / density, zoom.toDouble())
        }
        val gestures = Modifier.matchParentSize().semantics {
            contentDescription = "Карта маршрута"
            if (expand != null) onClick("Открыть на весь экран") { expand(); true }
        }.pointerInput(initial) {
            detectTapGestures(onTap = { expand?.invoke() },
                onDoubleTap = if (expand == null) ({ point -> transform(point, Offset.Zero, 2f) }) else null)
        }.pointerInput(initial) {
            detectTransformGestures { focus, pan, zoom, _ -> transform(focus, pan, zoom) }
        }

        if (route == null) {
            // The offline demo uses its local vector drawing and never requests tiles.
            Image(painterResource(R.drawable.sample_route), null, gestures.graphicsLayer {
                scaleX = (camera.scale / initial.scale).toFloat()
                scaleY = scaleX
                translationX = ((initial.x - camera.x) * camera.scale * density).toFloat()
                translationY = ((initial.y - camera.y) * camera.scale * density).toFloat()
            })
        } else if (source != null) {
            val boxes = camera.tiles(width, height, density)
            val images = boxes.map { box -> key(box.tile) { tileImage(box.tile, source, retry) } }
            Canvas(gestures) {
                boxes.forEachIndexed { index, box ->
                    images[index].image?.let { bitmap ->
                        drawImage(bitmap, dstOffset = IntOffset(box.x, box.y), dstSize = IntSize(box.width, box.height))
                    }
                }
                val scale = camera.scale * density
                fun project(p: MapPoint) = Offset(((p.x - camera.x) * scale + width / 2.0).toFloat(),
                    ((p.y - camera.y) * scale + height / 2.0).toFloat())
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
            }
            if (images.any { it.failed }) {
                TextButton(onClick = { retry++ }, modifier = Modifier.align(Alignment.TopStart)
                    .padding(8.dp).background(Color.White, RoundedCornerShape(12.dp))) { Text("Повторить загрузку карты") }
            }
            if (source.mapy) {
                Image(painterResource(R.drawable.mapy_logo), "Mapy.com",
                    Modifier.align(Alignment.BottomStart).padding(6.dp).size(96.dp, 32.dp)
                        .clickable { uri.openUri("https://mapy.com/") })
            }
            Text(if (source.mapy) "© Seznam.cz a.s. and others" else "© OpenStreetMap contributors",
                Modifier.align(Alignment.BottomEnd).fillMaxWidth(.62f).wrapContentWidth(Alignment.End)
                .background(Color.White.copy(alpha = .92f)).clickable {
                    uri.openUri(if (source.mapy) "https://api.mapy.com/copyright" else "https://www.openstreetmap.org/copyright")
                }.padding(horizontal = 6.dp, vertical = 2.dp), color = Color.Black, fontSize = 11.sp, lineHeight = 14.sp)
        }
        Column(Modifier.align(Alignment.CenterEnd).padding(end = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            @Composable fun control(text: String, description: String, action: () -> Unit) {
                Surface(onClick = action, shape = CircleShape, shadowElevation = 2.dp,
                    modifier = Modifier.size(42.dp).semantics { contentDescription = description }) {
                    Box(contentAlignment = Alignment.Center) { Text(text, fontSize = 22.sp) }
                }
            }
            fun zoom(factor: Double) { camera = camera.move(0.0, 0.0, 0.0, 0.0, factor) }
            control("+", "Приблизить") { zoom(2.0) }
            control("−", "Отдалить") { zoom(.5) }
            control("◎", "Показать весь маршрут") { camera = initial }
        }
    }
}
