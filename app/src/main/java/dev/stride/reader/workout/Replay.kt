package dev.stride.reader.workout

import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.map.MapTiles
import dev.stride.reader.athlete.Avatar
import dev.stride.reader.map.MapButton
import dev.stride.reader.map.RouteMap
import kotlinx.coroutines.CancellationException
import kotlin.math.roundToInt

internal val replayColors = listOf(Orange, Color(0xFF2474FC), Color(0xFF009C76), Color(0xFFDC2776),
    Color(0xFF8044D4), Color(0xFF008BAC), Color(0xFFE19800), Color(0xFFC33627))

// One track on the replay map: a Flyby participant or an attempt on a segment. item is the caller's row.
internal class ReplayTrack<T>(val item: T, val key: String, val name: String, val color: Color,
                              track: FlybyTrack? = null, selected: Boolean = true) {
    var track by mutableStateOf(track)
    var selected by mutableStateOf(selected)
    var failed by mutableStateOf(false)
    // Seconds by which the leader reaches this track's place later, at a clock second. Null when unknown.
    var comparison by mutableStateOf<Pair<ReplayTrack<T>, (Double) -> Int?>?>(null)
}

// What differs between Flyby and segment attempts. The map, playback, Time Ahead labels and the side list are shared.
internal interface ReplaySource<T> {
    val title: String
    val listTitle: String
    val rowTitle: String
    // Under the first row when Time Ahead is off.
    val mainLabel: String
    val footnote: String?
    fun avatar(track: ReplayTrack<T>): String?
    // The tracks that are not loaded with the list come when they are first selected.
    suspend fun load(track: ReplayTrack<T>): FlybyTrack
    // Pictures for markers and rows. Called for the selected tracks and, with the list open, for every row.
    suspend fun picture(track: ReplayTrack<T>) {}
    fun leader(main: ReplayTrack<T>, visible: List<ReplayTrack<T>>): ReplayTrack<T>?
    suspend fun compare(leader: ReplayTrack<T>, track: ReplayTrack<T>): (Double) -> Int?
    fun clock(seconds: Double): String
    // The clock runs over this span. Flyby keeps the original activity, attempts run to the slowest one.
    fun span(main: FlybyTrack, visible: List<FlybyTrack>): ClosedFloatingPointRange<Double> = main.start..main.end
    @Composable fun ColumnTitles()
    @Composable fun Columns(track: ReplayTrack<T>)
}

@Composable
internal fun <T> ReplayScreen(source: ReplaySource<T>, tracks: List<ReplayTrack<T>>, tiles: MapTiles?, demo: Boolean,
                              me: @Composable () -> Unit, back: () -> Unit, preview: (ReplayTrack<T>) -> Unit,
                              drawer: MutableState<Boolean> = remember { mutableStateOf(false) }) {
    val main = tracks.first()
    val track = requireNotNull(main.track)
    var open by drawer
    var timeAhead by remember { mutableStateOf(false) }
    if (!demo) {
        for (row in tracks.filter { it.selected || open }) key(row.key) {
            LaunchedEffect(row.key) {
                try {
                    source.picture(row)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // Initials remain usable without a picture.
                }
            }
        }
        for (row in tracks) key(row.key) {
            if (row.selected && row.track == null && !row.failed) LaunchedEffect(row) {
                try {
                    row.track = source.load(row)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    row.failed = true
                }
            }
        }
    }
    val selected = tracks.filter { it.selected }
    val visible = selected.filter { it.track != null }
    val span = source.span(track, visible.mapNotNull { it.track })
    val player = remember(track) { FlybyPlayback(span.start, span.endInclusive) }
    SideEffect { player.end = span.endInclusive }
    val leader = source.leader(main, visible)
    if (timeAhead && leader != null) CompareTracks(source, leader, visible)
    val failures = selected.count { it.failed }
    Box(Modifier.fillMaxSize()) {
        Column {
            Box(Modifier.fillMaxWidth().weight(1f)) {
                RouteMap(track.route, tiles, null, Modifier.fillMaxSize(), rotatable = true,
                    routeLayer = { project ->
                        ReplayLayer(source, visible, player, project)
                        if (timeAhead && leader != null) GapLabels(visible, leader, player, project)
                    }) {
                    MapButton(source.listTitle, onClick = { open = true }, content = me)
                }
                Surface(Modifier.padding(10.dp), shape = CircleShape, shadowElevation = 3.dp) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BackButton(back)
                        Row(Modifier.clickable { open = true }.padding(end = 16.dp).height(48.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(source.title, fontWeight = FontWeight.Bold)
                            Text("${visible.size} / ${tracks.size}", fontSize = 13.sp, color = Color(0xFFFFAC87))
                            if (failures > 0) Text("! $failures", color = Color(0xFFFF8585))
                            if (visible.size + failures < selected.size) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
            PlayerControls(player, source::clock)
        }
        androidx.compose.animation.AnimatedVisibility(open, enter = fadeIn(), exit = fadeOut()) {
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .35f)).clickable { open = false })
        }
        androidx.compose.animation.AnimatedVisibility(open, Modifier.align(Alignment.CenterEnd),
            enter = slideInHorizontally { it }, exit = slideOutHorizontally { it }) {
            TrackDrawer(source, tracks, leader, timeAhead, { timeAhead = it }, {
                player.playing = false
                preview(it)
            }) { open = false }
        }
    }
}

@Composable
private fun <T> BoxScope.ReplayLayer(source: ReplaySource<T>, tracks: List<ReplayTrack<T>>, player: FlybyPlayback,
                                     project: (MapPoint) -> Offset) {
    Canvas(Modifier.matchParentSize()) {
        for (row in tracks.asReversed()) {
            val path = Path()
            for (line in requireNotNull(row.track).route.segments) {
                val first = project(line.first())
                path.moveTo(first.x, first.y)
                for (i in 1 until line.size) {
                    val p = project(line[i])
                    path.lineTo(p.x, p.y)
                }
            }
            fun stroke(w: Float) = Stroke(w * density, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawPath(path, Color.White.copy(alpha = .78f), style = stroke(5f))
            drawPath(path, row.color.copy(alpha = .88f), style = stroke(3f))
        }
    }
    // Read the clock only in placement. The base tiles and paths do not change on playback frames.
    val half = with(LocalDensity.current) { 16.dp.roundToPx() }
    for (row in tracks.asReversed()) key(row.key) {
        val track = requireNotNull(row.track)
        Avatar(row.name, source.avatar(row), Modifier.offset {
            val p = track.at(player.time)?.let(project)
            if (p == null) IntOffset(-4 * half, -4 * half)
            else IntOffset(p.x.roundToInt() - half, p.y.roundToInt() - half)
        }.size(32.dp).shadow(3.dp, CircleShape).border(2.5.dp, row.color, CircleShape))
    }
}

private val speeds = listOf(1, 2, 5, 10, 20, 30, 60, 120, 240)

internal class FlybyPlayback(val start: Double, end: Double) {
    // Attempts on a segment extend the clock as slower ones load.
    var end by mutableStateOf(end)
    var time by mutableStateOf(start)
    // Sample labels at the same second as the clock, while marker motion stays continuous.
    val clockSecond get() = time.toLong()
    var playing by mutableStateOf(false)
    var speedIndex by mutableIntStateOf(5)
    var seeking by mutableStateOf(false)
    val speed get() = speeds[speedIndex]

    fun toggle() {
        if (time >= end) time = start
        playing = !playing
    }

    fun advance(seconds: Double) {
        if (playing && !seeking) {
            time = (time + seconds * speed).coerceAtMost(end)
            if (time >= end) playing = false
        }
    }
}

@Composable
private fun PlayerControls(player: FlybyPlayback, clock: (Double) -> String) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle, player) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) player.playing = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(player.playing, player.seeking) {
        if (!player.playing || player.seeking) return@LaunchedEffect
        var last = withFrameNanos { it }
        while (player.playing && !player.seeking) {
            withFrameNanos { now ->
                player.advance((now - last) / 1e9)
                last = now
            }
        }
    }
    val elapsed = player.time - player.start
    val length = player.end - player.start
    Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledIconButton(onClick = player::toggle, modifier = Modifier.size(50.dp),
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = Orange, contentColor = Color.White)) {
                if (player.playing) Canvas(Modifier.size(24.dp).semantics { contentDescription = localized(R.string.pause) }) {
                    for (x in listOf(.34f, .66f)) drawLine(Color.White, Offset(size.width*x, size.height*.16f),
                        Offset(size.width*x, size.height*.84f), 4.dp.toPx())
                } else Icon(Icons.Default.PlayArrow, stringResource(R.string.play), Modifier.size(32.dp))
            }
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(clock(player.clockSecond.toDouble()), fontFamily = FontFamily.Monospace,
                        fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text("${duration(elapsed)} / ${duration(length)}", fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Slider(value = (elapsed / length).toFloat().coerceIn(0f, 1f), onValueChange = {
                    player.seeking = true
                    player.time = player.start + it * length
                }, onValueChangeFinished = { player.seeking = false },
                    modifier = Modifier.height(40.dp).semantics { contentDescription = localized(R.string.replay_position) })
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center) {
            Text(stringResource(R.string.speed), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(value = player.speedIndex.toFloat(), onValueChange = { player.speedIndex = it.roundToInt() },
                steps = speeds.size - 2, valueRange = 0f..speeds.lastIndex.toFloat(),
                modifier = Modifier.fillMaxWidth(.56f).height(40.dp).semantics { contentDescription = localized(R.string.replay_speed) },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White))
            Text("${player.speed}×", Modifier.width(44.dp), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun <T> TrackDrawer(source: ReplaySource<T>, tracks: List<ReplayTrack<T>>, leader: ReplayTrack<T>?,
                            timeAhead: Boolean, toggle: (Boolean) -> Unit, preview: (ReplayTrack<T>) -> Unit,
                            close: () -> Unit) {
    val count = tracks.count { it.selected }
    val all = count == tracks.size
    Surface(Modifier.widthIn(max = 396.dp).fillMaxWidth(.94f).fillMaxHeight(),
        shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp), shadowElevation = 10.dp) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(source.listTitle, Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 19.sp)
                Text("$count / ${tracks.size}", fontSize = 14.sp, color = Color(0xFFFFAC87))
                IconButton(onClick = close) { Icon(Icons.Default.Close, stringResource(R.string.close_list)) }
            }
            Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TriStateCheckbox(when {
                    all -> ToggleableState.On
                    count == 0 -> ToggleableState.Off
                    else -> ToggleableState.Indeterminate
                }, onClick = { tracks.forEach { it.selected = !all } },
                    modifier = Modifier.semantics { contentDescription = localized(R.string.all) })
                Text(source.rowTitle, fontSize = 12.sp)
                Row(Modifier.weight(1f).heightIn(min = 48.dp)
                    .toggleable(timeAhead, role = Role.Checkbox, onValueChange = toggle)
                    .padding(end = 4.dp), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(timeAhead, onCheckedChange = null, modifier = Modifier.width(28.dp))
                    Text("Time Ahead", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 14.sp)
                }
                source.ColumnTitles()
            }
            HorizontalDivider()
            LazyColumn(Modifier.weight(1f)) {
                items(tracks, key = { it.key }) { row ->
                    Row(Modifier.fillMaxWidth().semantics { toggleableState = ToggleableState(row.selected) }
                        .combinedClickable(role = Role.Checkbox, onClick = { row.selected = !row.selected },
                            onLongClickLabel = stringResource(R.string.workout_summary), onLongClick = { preview(row) })
                        .padding(end = 8.dp).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(row.selected, onCheckedChange = null, modifier = Modifier.width(48.dp),
                            colors = CheckboxDefaults.colors(checkedColor = row.color, checkmarkColor = Color.White))
                        Avatar(row.name, source.avatar(row), Modifier.size(34.dp).border(2.dp, row.color, CircleShape))
                        Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                            Text(row.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                            if (row === (if (timeAhead) leader else tracks.first()))
                                Text(if (timeAhead) stringResource(R.string.leader_zero) else source.mainLabel, fontSize = 10.sp, lineHeight = 12.sp,
                                color = Color(0xFFFFAC87))
                            if (row.selected && !row.failed && row.track == null)
                                LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                        }
                        source.Columns(row)
                    }
                    if (row.failed) TextButton(onClick = { row.selected = true; row.failed = false },
                        modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Refresh, null)
                        Text(stringResource(R.string.track_reload))
                    }
                    HorizontalDivider()
                }
                source.footnote?.let { note ->
                    item {
                        Text(note, Modifier.padding(16.dp), fontSize = 12.sp, lineHeight = 18.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
        }
    }
}

// A fixed-width cell of the side list. intensity tints the background like a heat map.
@Composable
internal fun ReplayCell(text: String, tint: Color = Color.Transparent, intensity: Double? = null, width: Int = 32,
                        color: Color = Color.Unspecified) {
    val background = if (intensity == null) Color.Transparent else tint.copy(alpha = .46f * intensity.toFloat().coerceIn(0f, 1f))
    Box(Modifier.size(width.dp, 44.dp).background(background, RoundedCornerShape(4.dp)), contentAlignment = Alignment.Center) {
        Text(text, fontSize = 13.sp, maxLines = 1, color = color)
    }
}

@Composable
private fun <T> CompareTracks(source: ReplaySource<T>, leader: ReplayTrack<T>, visible: List<ReplayTrack<T>>) {
    for (row in visible) {
        if (row === leader || row.comparison?.first === leader) continue
        key(row.key) {
            LaunchedEffect(leader) {
                try {
                    row.comparison = leader to source.compare(leader, row)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    // The marker remains on the map with N/A. Never show a previous leader's gap.
                }
            }
        }
    }
}

@Composable
private fun <T> BoxScope.GapLabels(rows: List<ReplayTrack<T>>, leader: ReplayTrack<T>,
                                   player: FlybyPlayback, project: (MapPoint) -> Offset) {
    val ordered = listOf(leader) + (rows - leader)
    val reference = requireNotNull(leader.track)
    Layout(modifier = Modifier.matchParentSize(), content = {
        for (row in ordered) key(row.key) {
            val gap by remember(leader, row, player) {
                derivedStateOf {
                    val second = player.clockSecond.toDouble()
                    when {
                        row === leader -> 0
                        reference.at(second) == null -> null
                        else -> row.comparison?.takeIf { it.first === leader }?.second?.invoke(second)
                    }
                }
            }
            val seconds = gap
            val ink = when {
                seconds == null -> Color(0xFFC52232)
                seconds > 0 -> Color(0xFF00714A)
                seconds < 0 -> Color(0xFFB3430D)
                else -> Color(0xFF182432)
            }
            Surface(shape = CircleShape, shadowElevation = 2.dp, color = Color.White,
                border = androidx.compose.foundation.BorderStroke(1.5.dp, row.color)) {
                Text(flybyLabelText(seconds), Modifier.padding(horizontal = 7.dp, vertical = 3.dp), color = ink, maxLines = 1,
                    fontWeight = FontWeight.Bold, fontSize = 12.sp, lineHeight = 14.sp)
            }
        }
    }) { measurables, constraints ->
        val labels = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val radius = 17.dp.roundToPx()
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        layout(width, height) {
            val centers = ordered.map { row -> row.track?.at(player.time)?.let(project)?.let { p ->
                IntOffset(p.x.roundToInt(), p.y.roundToInt())
            } }
            val taken = flybyMarkerBounds(centers, radius)
            labels.forEachIndexed { index, label ->
                val center = centers[index] ?: return@forEachIndexed
                val preferred = replayColors.indexOf(ordered[index].color)
                val rect = flybyLabelBounds(center, radius, label.width, label.height, width, height,
                    preferred, taken) ?: return@forEachIndexed
                taken.add(rect)
                label.place(rect.left, rect.top)
            }
        }
    }
}
