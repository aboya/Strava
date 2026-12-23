package dev.stride.reader.workout

import androidx.activity.compose.BackHandler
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.activity.ActivityApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.max
import kotlin.math.min

private const val TILE_EDGE = 1024
private const val FULL_EDGE = 2048

@Composable
internal fun remotePhoto(url: String, edge: Int): ImageBitmap? {
    var image by remember(url, edge) { mutableStateOf(Images.cachedPhoto(url, edge) ?: Images.cachedPhoto(url, TILE_EDGE)) }
    LaunchedEffect(url, edge) {
        try {
            Images.photo(url, edge)?.let { image = it }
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
    val tap = if (expand == null) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.open_map), onClick = expand)
    if (item.photos.isEmpty()) return WorkoutMap(item, demo, tap)
    val map = if (demo) item.mine else item.mapUrl != null || item.darkMapUrl != null
    val cfg = LocalConfiguration.current
    val maxHeight = mediaMaxHeight(cfg.screenHeightDp.dp, cfg.screenWidthDp.dp)
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val naturalHeight = maxWidth * (210f / 400f)
        val height = if (maxHeight != Dp.Unspecified) minOf(naturalHeight, maxHeight) else naturalHeight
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
                MediaTile(photo, image, index, Modifier.width(height * ratio).fillMaxHeight(), open)
            }
        }
    }
}

@Composable
internal fun WorkoutGallery(photos: List<Photo>, open: (Int) -> Unit) {
    LazyRow(Modifier.fillMaxWidth().padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        itemsIndexed(photos, key = { _, photo -> photo.url }) { index, photo ->
            MediaTile(photo, remotePhoto(photo.thumbnail ?: photo.url, 256), index,
                Modifier.size(76.dp).clip(RoundedCornerShape(8.dp)), open, compact = true)
        }
    }
}

@Composable
internal fun MediaTile(photo: Photo, image: ImageBitmap?, index: Int, modifier: Modifier, open: (Int) -> Unit,
                       compact: Boolean = false, overlay: @Composable BoxScope.() -> Unit = {}) {
    val label = if (photo.video) stringResource(R.string.video) else stringResource(R.string.photo)
    Box(modifier.background(Color(0xFF2A2A28))
        .clickable(onClickLabel = if (photo.video) stringResource(R.string.play_video) else stringResource(R.string.open_photo)) { open(index) },
        contentAlignment = Alignment.Center) {
        if (image != null) Image(image, "$label ${index + 1}", Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        if (photo.video) {
            Box(Modifier.size(if (compact) 32.dp else 44.dp).background(Color.Black.copy(alpha = .55f), CircleShape),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Default.PlayArrow, null, Modifier.size(if (compact) 22.dp else 28.dp), Color.White)
            }
        }
        overlay()
    }
}

@Composable
internal fun PhotoWorkoutButton(workout: Workout, modifier: Modifier, open: (Workout) -> Unit) {
    IconButton(onClick = { open(workout) }, modifier = modifier.size(48.dp)) {
        Icon(painterResource(sportIcon(workout.sport)), stringResource(R.string.open_workout),
            Modifier.size(32.dp).background(Color.Black.copy(alpha = .7f), CircleShape).padding(6.dp),
            tint = Color.White)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PhotoViewer(layer: Layer.Photos, state: TimelineState) {
    val account = LocalAccount.current
    val photos = layer.photos
    val start = layer.start
    val pager = rememberPagerState(initialPage = start.coerceIn(0, max(0, photos.lastIndex))) { photos.size }
    val current = photos[pager.currentPage]
    var editing by remember(current.url) { mutableStateOf(false) }
    var saving by remember(current.url) { mutableStateOf(false) }
    fun closeEditor() { if (!saving) editing = false }
    BackHandler(enabled = editing) { closeEditor() }
    Surface(Modifier.fillMaxSize(), color = Color.Black, contentColor = Color.White) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
                BackButton { if (editing) closeEditor() else state.nav.pop() }
                Text(stringResource(R.string.count_of, pager.currentPage + 1, photos.size), Modifier.weight(1f), fontSize = 17.sp)
                if (!editing) layer.workouts[current.url]?.let(state.workouts::current)?.let { workout ->
                    PhotoWorkoutButton(workout, Modifier, state.nav::openLinkedWorkout)
                }
            }
            HorizontalPager(pager, Modifier.fillMaxWidth().weight(1f), userScrollEnabled = !editing,
                key = { photos[it].url }) { page ->
                val photo = photos[page]
                if (photo.video) VideoPage(photo, page == pager.settledPage)
                else ZoomablePhoto(photo)
            }
            key(current.url) {
                val caption = state.workouts.caption(current)
                val editable = current.editable && !state.demo
                if (editing) {
                    val scope = rememberCoroutineScope()
                    var failed by remember { mutableStateOf(false) }
                    CaptionEditor(caption, saving, failed, ::closeEditor) { draft ->
                        if (saving) return@CaptionEditor
                        saving = true
                        failed = false
                        scope.launch {
                            try {
                                account.activities.caption(current, draft)
                                state.workouts.captionSaved(current, draft)
                                editing = false
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                failed = true
                            } finally {
                                saving = false
                            }
                        }
                    }
                } else if (editable || caption.isNotBlank()) {
                    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(caption.ifBlank { stringResource(R.string.caption_add) },
                            Modifier.weight(1f).heightIn(max = 132.dp).verticalScroll(rememberScrollState()).padding(vertical = 10.dp),
                            color = if (caption.isBlank()) Color.LightGray else Color.White, fontSize = 15.sp, lineHeight = 20.sp)
                        if (editable) IconButton({ editing = true }, enabled = !pager.isScrollInProgress) {
                            Icon(Icons.Default.Edit, stringResource(R.string.caption_edit), Modifier.size(19.dp), tint = Orange)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CaptionEditor(caption: String, saving: Boolean, failed: Boolean, cancel: () -> Unit, save: (String) -> Unit) {
    var draft by rememberSaveable { mutableStateOf(caption) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(focus) { focus.requestFocus() }
    MaterialTheme(colorScheme = WorkoutColors) {
        Surface(color = Color(0xFF1E1E1C)) {
            Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)) {
                if (failed) Text(stringResource(R.string.caption_save_failed),
                    Modifier.padding(horizontal = 8.dp), color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    CompactTextField(draft, { draft = it }, stringResource(R.string.description),
                        Modifier.weight(1f).focusRequester(focus), maxLines = 5, enabled = !saving,
                        trailing = {
                            IconButton(cancel, enabled = !saving) {
                                Icon(Icons.Default.Close, stringResource(R.string.undo), Modifier.size(18.dp), tint = Color.LightGray)
                            }
                        })
                    if (saving) CircularProgressIndicator(Modifier.padding(14.dp).size(20.dp), color = Orange, strokeWidth = 2.dp)
                    else IconButton({ save(draft) }, enabled = draft != caption) {
                        Icon(Icons.Default.Check, stringResource(R.string.caption_save),
                            tint = if (draft != caption) Orange else MaterialTheme.colorScheme.outline)
                    }
                }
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
        Image(image, stringResource(R.string.photo), Modifier.fillMaxSize()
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
