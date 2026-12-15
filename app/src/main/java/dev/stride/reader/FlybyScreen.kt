package dev.stride.reader

import androidx.activity.compose.BackHandler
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
import androidx.compose.material.icons.filled.Check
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
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private val colors = listOf(Orange, Color(0xFF2474FC), Color(0xFF009C76), Color(0xFFDC2776),
    Color(0xFF8044D4), Color(0xFF008BAC), Color(0xFFE19800), Color(0xFFC33627))

private class Runner(val entry: FlybyEntry, val color: Color, track: FlybyTrack? = null) {
    var track by mutableStateOf(track)
    var selected by mutableStateOf(true)
    var failed by mutableStateOf(false)
    val avatar get() = Workouts.avatars[entry.athleteId]
    var comparison by mutableStateOf<Pair<Runner, FlybyGaps>?>(null)
}

@Composable
internal fun FlybyScreen(item: Workout, timeline: TimelineState, back: () -> Unit) {
    val demo = timeline.demo
    val ownerId = timeline.store.ownerId
    var drawer by remember { mutableStateOf(false) }
    var timeAhead by remember { mutableStateOf(false) }
    var preview by remember { mutableStateOf<Runner?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var runners by remember { mutableStateOf(emptyList<Runner>()) }
    var error by remember { mutableStateOf<String?>(null) }
    val source = if (demo) null else rememberTileSource()
    BackHandler { if (drawer) drawer = false else back() }
    LaunchedEffect(item.id, attempt) {
        error = null
        try {
            if (demo) {
                runners = sampleRunners()
            } else {
                val id = requireNotNull(item.id)
                val entries = Workouts.flybyMatches(id)
                val main = Workouts.flybyTrack(id, id)
                Workouts.keepAvatar(item)
                runners = entries.mapIndexed { i, entry ->
                    Runner(entry, colors[i % colors.size], main.takeIf { i == 0 })
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = when {
                e is HttpFailure && e.status in listOf(401, 403, 404) || e is IllegalArgumentException ->
                    "Для этой тренировки нет доступного трека Flyby."
                else -> "Не удалось загрузить Flyby. Проверьте подключение и повторите попытку."
            }
        }
    }
    val main = runners.firstOrNull()
    val track = main?.track
    Overlay {
        if (track == null || !demo && source == null) {
            TopBar("Flyby", back)
            Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                val message = error
                if (message == null) CircularProgressIndicator(color = Orange)
                else {
                    Text(message, textAlign = TextAlign.Center)
                    TextButton(onClick = { attempt++ }) { Text("Повторить") }
                }
            }
            return@Overlay
        }
        val me = ownerId ?: main.entry.athleteId.takeIf { item.mine }
        if (!demo) {
            val ids = runners.filter { it.selected || drawer }.map { it.entry.athleteId }.toSet() + listOfNotNull(me)
            for (id in ids) key(id) {
                LaunchedEffect(id) {
                    try {
                        Workouts.flybyAvatar(id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        // Initials remain usable without a picture.
                    }
                }
            }
            for (runner in runners) key(runner) {
                if (runner.selected && runner.track == null && !runner.failed) LaunchedEffect(runner) {
                    try {
                        runner.track = Workouts.flybyTrack(main.entry.id, runner.entry.id)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        runner.failed = true
                    }
                }
            }
        }
        val player = remember(track) { FlybyPlayback(track.start, track.end) }
        val selected = runners.filter { it.selected }
        val visible = selected.filter { it.track != null }
        val reference = flybyLeader(track, visible.mapNotNull { it.track })
        val leader = visible.firstOrNull { it.track === reference }
        if (timeAhead && leader != null) CompareRunners(main, leader, visible, demo)
        val failures = selected.count { it.failed }
        Box(Modifier.fillMaxSize()) {
            Column {
                Box(Modifier.fillMaxWidth().weight(1f)) {
                    RouteMap(track.route, source, null, Modifier.fillMaxSize(), rotatable = true,
                        routeLayer = { project ->
                            FlybyLayer(visible, player, project)
                            if (timeAhead && leader != null) GapLabels(visible, leader, player, project)
                        }) {
                        MapButton("Участники Flyby", onClick = { drawer = true }) {
                            Avatar("Я", me?.let { Workouts.avatars[it] } ?: item.avatar.takeIf { item.mine },
                                Modifier.fillMaxSize().border(2.dp, Color.White, CircleShape))
                        }
                    }
                    Surface(Modifier.padding(10.dp), shape = CircleShape, shadowElevation = 3.dp) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            BackButton(back)
                            Row(Modifier.clickable { drawer = true }.padding(end = 16.dp).height(48.dp),
                                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text("Flyby", fontWeight = FontWeight.Bold)
                                Text("${visible.size} / ${runners.size}", fontSize = 13.sp, color = Color(0xFFFFAC87))
                                if (failures > 0) Text("! $failures", color = Color(0xFFFF8585))
                                if (visible.size + failures < selected.size) CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                            }
                        }
                    }
                }
                PlayerControls(player)
            }
            androidx.compose.animation.AnimatedVisibility(drawer, enter = fadeIn(), exit = fadeOut()) {
                Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = .35f)).clickable { drawer = false })
            }
            androidx.compose.animation.AnimatedVisibility(drawer, Modifier.align(Alignment.CenterEnd),
                enter = slideInHorizontally { it }, exit = slideOutHorizontally { it }) {
                RunnerDrawer(runners, leader, timeAhead, { timeAhead = it }, {
                    player.playing = false
                    preview = it
                }) { drawer = false }
            }
            preview?.let { runner ->
                val workout = runner.entry.workout(runner.avatar, me)
                FlybyPreview(workout, runner.color, dismiss = { preview = null }, profile = {
                    preview = null
                    timeline.openAthlete(Person(runner.entry.athleteId, runner.entry.name, runner.avatar))
                }, details = {
                    preview = null
                    if (runner === main) back() else timeline.openLinkedWorkout(workout)
                })
            }
        }
    }
}

@Composable
private fun BoxScope.FlybyLayer(runners: List<Runner>, player: FlybyPlayback, project: (MapPoint) -> Offset) {
    Canvas(Modifier.matchParentSize()) {
        for (runner in runners.asReversed()) {
            val path = Path()
            for (line in requireNotNull(runner.track).route.segments) {
                val first = project(line.first())
                path.moveTo(first.x, first.y)
                for (i in 1 until line.size) {
                    val p = project(line[i])
                    path.lineTo(p.x, p.y)
                }
            }
            fun stroke(w: Float) = Stroke(w * density, cap = StrokeCap.Round, join = StrokeJoin.Round)
            drawPath(path, Color.White.copy(alpha = .78f), style = stroke(5f))
            drawPath(path, runner.color.copy(alpha = .88f), style = stroke(3f))
        }
    }
    // Read the clock only in placement. The base tiles and paths do not change on playback frames.
    val half = with(LocalDensity.current) { 16.dp.roundToPx() }
    for (runner in runners.asReversed()) key(runner) {
        val track = requireNotNull(runner.track)
        Avatar(runner.entry.name, runner.avatar, Modifier.offset {
            val p = track.at(player.time)?.let(project)
            if (p == null) IntOffset(-4 * half, -4 * half)
            else IntOffset(p.x.roundToInt() - half, p.y.roundToInt() - half)
        }.size(32.dp).shadow(3.dp, CircleShape).border(2.5.dp, runner.color, CircleShape))
    }
}

private val speeds = listOf(1, 2, 5, 10, 20, 30, 60, 120, 240)

internal class FlybyPlayback(val start: Double, val end: Double) {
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
private fun PlayerControls(player: FlybyPlayback) {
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
    val clock = remember { DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault()) }
    val elapsed = player.time - player.start
    val length = player.end - player.start
    Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            FilledIconButton(onClick = player::toggle, modifier = Modifier.size(50.dp),
                colors = IconButtonDefaults.filledIconButtonColors(containerColor = Orange, contentColor = Color.White)) {
                if (player.playing) Canvas(Modifier.size(24.dp).semantics { contentDescription = "Пауза" }) {
                    for (x in listOf(.34f, .66f)) drawLine(Color.White, Offset(size.width*x, size.height*.16f),
                        Offset(size.width*x, size.height*.84f), 4.dp.toPx())
                } else Icon(Icons.Default.PlayArrow, "Воспроизвести", Modifier.size(32.dp))
            }
            Column(Modifier.weight(1f).padding(start = 10.dp)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(clock.format(Instant.ofEpochSecond(player.clockSecond)), fontFamily = FontFamily.Monospace,
                        fontSize = 17.sp, fontWeight = FontWeight.Bold)
                    Text("${duration(elapsed)} / ${duration(length)}", fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Slider(value = (elapsed / length).toFloat().coerceIn(0f, 1f), onValueChange = {
                    player.seeking = true
                    player.time = player.start + it * length
                }, onValueChangeFinished = { player.seeking = false },
                    modifier = Modifier.height(40.dp).semantics { contentDescription = "Позиция воспроизведения" })
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center) {
            Text("Скорость", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Slider(value = player.speedIndex.toFloat(), onValueChange = { player.speedIndex = it.roundToInt() },
                steps = speeds.size - 2, valueRange = 0f..speeds.lastIndex.toFloat(),
                modifier = Modifier.fillMaxWidth(.56f).height(40.dp).semantics { contentDescription = "Скорость воспроизведения" },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White))
            Text("${player.speed}×", Modifier.width(44.dp), fontWeight = FontWeight.Bold, fontSize = 14.sp)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun RunnerDrawer(runners: List<Runner>, leader: Runner?, timeAhead: Boolean, toggle: (Boolean) -> Unit,
                         preview: (Runner) -> Unit, close: () -> Unit) {
    val count = runners.count { it.selected }
    val all = count == runners.size
    Surface(Modifier.widthIn(max = 396.dp).fillMaxWidth(.94f).fillMaxHeight(),
        shape = RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp), shadowElevation = 10.dp) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).heightIn(min = 56.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Участники", Modifier.weight(1f), fontWeight = FontWeight.Bold, fontSize = 19.sp)
                Text("$count / ${runners.size}", fontSize = 14.sp, color = Color(0xFFFFAC87))
                IconButton(onClick = close) { Icon(Icons.Default.Close, "Закрыть список") }
            }
            Row(Modifier.padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                TriStateCheckbox(when {
                    all -> ToggleableState.On
                    count == 0 -> ToggleableState.Off
                    else -> ToggleableState.Indeterminate
                }, onClick = { runners.forEach { it.selected = !all } },
                    modifier = Modifier.semantics { contentDescription = "Все участники" })
                Text("Спортсмен", fontSize = 12.sp)
                Row(Modifier.weight(1f).heightIn(min = 48.dp)
                    .toggleable(timeAhead, role = Role.Checkbox, onValueChange = toggle)
                    .padding(end = 4.dp), horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(timeAhead, onCheckedChange = null, modifier = Modifier.width(28.dp))
                    Text("Time Ahead", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, lineHeight = 14.sp)
                }
                for (title in listOf("F", "C", "S", "D")) Cell(title)
            }
            HorizontalDivider()
            LazyColumn(Modifier.weight(1f)) {
                items(runners, key = { it.entry.id }) { runner ->
                    val entry = runner.entry
                    Row(Modifier.fillMaxWidth().semantics { toggleableState = ToggleableState(runner.selected) }
                        .combinedClickable(role = Role.Checkbox, onClick = { runner.selected = !runner.selected },
                            onLongClickLabel = "Сводка тренировки", onLongClick = { preview(runner) })
                        .padding(end = 8.dp).heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(runner.selected, onCheckedChange = null, modifier = Modifier.width(48.dp),
                            colors = CheckboxDefaults.colors(checkedColor = runner.color, checkmarkColor = Color.White))
                        Avatar(entry.name, runner.avatar, Modifier.size(34.dp).border(2.dp, runner.color, CircleShape))
                        Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                            Text(entry.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 14.sp)
                            if (runner === (if (timeAhead) leader else runners.first()))
                                Text(if (timeAhead) "Лидер · 0 с" else "Основной трек", fontSize = 10.sp, lineHeight = 12.sp,
                                color = Color(0xFFFFAC87))
                            if (runner.selected && !runner.failed && runner.track == null)
                                LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                        }
                        if (entry.crossing) Icon(Icons.Default.Check, "Встреча", Modifier.width(32.dp).size(18.dp))
                        else Cell("")
                        fun percent(value: Double?) = value?.let { (it * 100).toInt().coerceIn(0, 99).toString() } ?: "–"
                        Cell(percent(entry.correlation), Color(0xFF3ADD84), entry.correlation)
                        Cell(percent(entry.spatial), Color(0xFF638EFF), entry.spatial)
                        Cell(entry.meters?.let { (it / 1609.344).toInt().toString() } ?: "–", Color(0xFFFF736A), .35)
                    }
                    if (runner.failed) TextButton(onClick = { runner.selected = true; runner.failed = false },
                        modifier = Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Refresh, null)
                        Text("Повторить загрузку трека")
                    }
                    HorizontalDivider()
                }
                if (runners.size == 1) item {
                    Text("Других участников рядом не найдено.", Modifier.padding(16.dp), fontSize = 14.sp)
                }
                item {
                    Text("F — встреча в пределах 50 м\nC — время рядом, %   ·   S — сходство маршрутов, %\nD — дистанция в милях",
                        Modifier.padding(16.dp), fontSize = 12.sp, lineHeight = 18.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun Cell(text: String, tint: Color = Color.Transparent, intensity: Double? = null) {
    val background = if (intensity == null) Color.Transparent else tint.copy(alpha = .46f * intensity.toFloat().coerceIn(0f, 1f))
    Box(Modifier.size(32.dp, 44.dp).background(background, RoundedCornerShape(4.dp)), contentAlignment = Alignment.Center) {
        Text(text, fontSize = 13.sp, maxLines = 1)
    }
}

// Offline examples have no activity IDs or network access.
private fun sampleRunners(): List<Runner> {
    val start = 7 * 3600 + 15 * 60 - ZoneId.systemDefault().rules.getOffset(Instant.EPOCH).totalSeconds
    return listOf("Анна", "Максим", "Ира").mapIndexed { i, name ->
        val points = (0..100).map { j ->
            val angle = j * Math.PI / 50
            MapPoint(.5 + .00004 * kotlin.math.sin(angle), .5 + (.00004 + i * .00000025) * kotlin.math.cos(angle), j)
        }
        val times = points.indices.map { start + (20.96 + i) * it - i * 120.0 }
        Runner(FlybyEntry("$i", if (i == 0) "3" else "$i", name, 9930.0, if (i == 0) 1.0 else .1, 1.0 - i * .12, i != 0,
            "Круг по парку", "Бег", elapsed = (times.last() - times.first()).roundToInt()),
            colors[i], FlybyTrack(Route(listOf(points)), times))
    }
}

@Composable
private fun CompareRunners(main: Runner, leader: Runner, visible: List<Runner>, demo: Boolean) {
    val reference = requireNotNull(leader.track)
    for (runner in visible) {
        if (runner === leader || runner.comparison?.first === leader) continue
        key(runner) {
            LaunchedEffect(leader) {
                val track = requireNotNull(runner.track)
                try {
                    // After a leader change use a direct comparison, even on paths the original owner never took.
                    val other = when {
                        demo -> FlybyTrack(track.route, track.times, reference.times.zip(track.times, ::FlybyMatch))
                        leader === main -> track
                        else -> Workouts.flybyTrack(leader.entry.id, runner.entry.id)
                    }
                    val result = withContext(Dispatchers.Default) { FlybyGaps(reference, other) }
                    runner.comparison = leader to result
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
private fun BoxScope.GapLabels(runners: List<Runner>, leader: Runner, player: FlybyPlayback, project: (MapPoint) -> Offset) {
    val ordered = listOf(leader) + (runners - leader)
    val reference = requireNotNull(leader.track)
    Layout(modifier = Modifier.matchParentSize(), content = {
        for (runner in ordered) key(runner) {
            val gap by remember(leader, runner, player) {
                derivedStateOf {
                    val second = player.clockSecond.toDouble()
                    when {
                        runner === leader -> 0
                        reference.at(second) == null -> null
                        else -> runner.comparison?.takeIf { it.first === leader }?.second?.ahead(second)
                    }
                }
            }
            val seconds = gap
            val (label, ink) = when {
                seconds == null -> "N/A" to Color(0xFFC52232)
                seconds > 0 -> "+$seconds с" to Color(0xFF00714A)
                seconds < 0 -> "−${-seconds} с" to Color(0xFFB3430D)
                else -> "0 с" to Color(0xFF182432)
            }
            Surface(shape = CircleShape, shadowElevation = 2.dp, color = Color.White,
                border = androidx.compose.foundation.BorderStroke(1.5.dp, runner.color)) {
                Text(label, Modifier.padding(horizontal = 7.dp, vertical = 3.dp), color = ink, maxLines = 1,
                    fontWeight = FontWeight.Bold, fontSize = 12.sp, lineHeight = 14.sp)
            }
        }
    }) { measurables, constraints ->
        val labels = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        val radius = 17.dp.roundToPx()
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        layout(width, height) {
            val centers = ordered.map { runner -> runner.track?.at(player.time)?.let(project)?.let { p ->
                IntOffset(p.x.roundToInt(), p.y.roundToInt())
            } }
            val taken = centers.filterNotNull().map { (x, y) ->
                IntRect(x - radius, y - radius, x + radius, y + radius)
            }.toMutableList()
            labels.forEachIndexed { index, label ->
                val center = centers[index] ?: return@forEachIndexed
                val preferred = colors.indexOf(ordered[index].color)
                val rect = flybyLabelBounds(center, radius, label.width, label.height, width, height,
                    preferred, taken) ?: return@forEachIndexed
                taken.add(rect)
                label.place(rect.left, rect.top)
            }
        }
    }
}

// Each track keeps its preferred side as the group moves or the selection changes.
private val labelSides = listOf(1 to 0, -1 to 0, 1 to -1, -1 to 1, -1 to -1, 1 to 1, 0 to -1, 0 to 1)

internal fun flybyLabelBounds(center: IntOffset, radius: Int, w: Int, h: Int, width: Int, height: Int,
                              preferred: Int, taken: List<IntRect>): IntRect? {
    val (x, y) = center
    if (x !in 0..width || y !in 0..height || w > width || h > height) return null
    val gap = (radius / 8).coerceAtLeast(1)
    for (ring in 0..taken.size) {
        val offset = radius + ring * (h + gap)
        if (offset > maxOf(width, height)) break
        for (i in labelSides.indices) {
            val (dx, dy) = labelSides[(preferred + i).mod(labelSides.size)]
            val left = when (dx) {
                -1 -> x - offset - w
                1 -> x + offset
                else -> (x - w / 2).coerceIn(0, width - w)
            }
            val top = when (dy) {
                -1 -> y - offset - h
                1 -> y + offset
                else -> (y - h / 2).coerceIn(0, height - h)
            }
            if (left < 0 || top < 0 || left + w > width || top + h > height) continue
            val rect = IntRect(left, top, left + w, top + h)
            if (taken.none { it.overlaps(rect) }) return rect
        }
    }
    return null
}
