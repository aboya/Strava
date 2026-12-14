package dev.stride.reader

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlin.math.max
import kotlin.math.min

private const val TILE_EDGE = 1024
private const val FULL_EDGE = 2048

@Composable
internal fun remotePhoto(url: String, edge: Int): ImageBitmap? {
    var image by remember(url, edge) { mutableStateOf(Workouts.cachedPhoto(url, edge) ?: Workouts.cachedPhoto(url, TILE_EDGE)) }
    LaunchedEffect(url, edge) {
        try {
            Workouts.photo(url, edge)?.let { image = it }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The placeholder stays for missing and expired pictures.
        }
    }
    return image
}

// The map comes first, photos follow in a horizontally scrolled strip of equal height.
@Composable
internal fun FeedMedia(item: Workout, demo: Boolean, open: (Int) -> Unit, expand: (() -> Unit)? = null) {
    // With expand, a tap on the map opens it full screen instead of the activity details.
    val tap = if (expand == null) Modifier else Modifier.clickable(onClickLabel = "Открыть карту", onClick = expand)
    if (item.photos.isEmpty()) return WorkoutMap(item, demo, tap)
    val map = if (demo) item.mine else item.mapUrl != null || item.darkMapUrl != null
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val height = maxWidth * (210f / 400f)
        LazyRow(Modifier.fillMaxWidth().height(height), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            if (map) item(key = "map") {
                Box(Modifier.width(maxWidth * .86f).fillMaxHeight().then(tap)) {
                    WorkoutMap(item, demo, Modifier.fillMaxSize())
                }
            }
            itemsIndexed(item.photos, key = { _, photo -> photo.url }) { index, photo ->
                val image = remotePhoto(photo.url, TILE_EDGE)
                val ratio = (image?.let { it.width.toFloat() / it.height }
                    ?: photo.width?.let { w -> photo.height?.let { h -> w.toFloat() / h } } ?: 1f).coerceIn(.5f, 1.8f)
                Box(Modifier.width(height * ratio).fillMaxHeight().background(Color(0xFF2A2A28))
                    .clickable(onClickLabel = "Открыть фото") { open(index) }, contentAlignment = Alignment.Center) {
                    if (image != null) Image(image, "Фото ${index + 1}", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    if (photo.video) VideoBadge()
                }
            }
        }
    }
}

@Composable
internal fun VideoBadge() {
    Box(Modifier.size(44.dp).background(Color.Black.copy(alpha = .55f), CircleShape), contentAlignment = Alignment.Center) {
        Icon(Icons.Default.PlayArrow, "Видео", Modifier.size(28.dp), Color.White)
    }
}

@Composable
internal fun PhotoWorkoutButton(workout: Workout, modifier: Modifier, open: (Workout) -> Unit) {
    IconButton(onClick = { open(workout) }, modifier = modifier.size(48.dp)) {
        Icon(painterResource(sportIcon(workout.sport)), "Открыть тренировку",
            Modifier.size(32.dp).background(Color.Black.copy(alpha = .7f), CircleShape).padding(6.dp),
            tint = Color.White)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PhotoViewer(layer: Layer.Photos, back: () -> Unit, open: (Workout) -> Unit) {
    val photos = layer.photos
    val start = layer.start
    val pager = rememberPagerState(initialPage = start.coerceIn(0, max(0, photos.lastIndex))) { photos.size }
    Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
        Box(Modifier.fillMaxSize()) {
            HorizontalPager(pager, Modifier.fillMaxSize(), key = { photos[it].url }) { page ->
                ZoomablePhoto(photos[page])
            }
            Row(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = .45f)).heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BackButton(back)
                Text("${pager.currentPage + 1} из ${photos.size}", Modifier.weight(1f), fontSize = 17.sp)
                layer.workouts[photos[pager.currentPage].url]?.let { workout ->
                    PhotoWorkoutButton(workout, Modifier, open)
                }
            }
            if (photos.getOrNull(pager.currentPage)?.video == true) {
                Text("Видео: показан кадр. Просмотр доступен в Strava.",
                    Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color.Black.copy(alpha = .45f))
                        .padding(16.dp), fontSize = 14.sp)
            }
        }
    }
}

// One finger pans only a zoomed picture. Otherwise the pager receives the swipe.
@Composable
private fun ZoomablePhoto(photo: Photo) {
    val image = remotePhoto(photo.url, FULL_EDGE)
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
        if (image == null) {
            CircularProgressIndicator(color = Orange)
            return@BoxWithConstraints
        }
        val width = constraints.maxWidth.toFloat()
        val height = constraints.maxHeight.toFloat()
        val fit = min(width / image.width, height / image.height)
        fun clamp(value: Offset, zoom: Float): Offset {
            val x = max(0f, (image.width * fit * zoom - width) / 2)
            val y = max(0f, (image.height * fit * zoom - height) / 2)
            return Offset(value.x.coerceIn(-x, x), value.y.coerceIn(-y, y))
        }
        val center = Offset(width / 2, height / 2)
        Image(image, if (photo.video) "Кадр видео" else "Фото", Modifier.fillMaxSize()
            .pointerInput(image) {
                detectTapGestures(onDoubleTap = { point ->
                    if (scale > 1f) {
                        scale = 1f
                        offset = Offset.Zero
                    } else {
                        offset = clamp((center - point) * 1.5f, 2.5f)
                        scale = 2.5f
                    }
                })
            }
            .pointerInput(image) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    do {
                        val event = awaitPointerEvent()
                        val fingers = event.changes.count { it.pressed }
                        if (fingers > 1 || scale > 1f) {
                            val zoom = (scale * event.calculateZoom()).coerceIn(1f, 5f)
                            val focus = event.calculateCentroid(useCurrent = true).takeIf { it != Offset.Unspecified }
                                ?.minus(center) ?: Offset.Zero
                            offset = clamp(focus - (focus - offset) * (zoom / scale) + event.calculatePan(), zoom)
                            scale = zoom
                            if (scale == 1f) offset = Offset.Zero
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        }
                    } while (event.changes.any { it.pressed })
                }
            }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
                translationX = offset.x
                translationY = offset.y
            }, contentScale = ContentScale.Fit)
    }
}
