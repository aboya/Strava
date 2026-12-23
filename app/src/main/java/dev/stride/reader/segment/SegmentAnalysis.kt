package dev.stride.reader.segment

import android.os.SystemClock
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.map.MapTiles
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.athlete.Avatar
import dev.stride.reader.feed.AthleteName
import dev.stride.reader.map.MapPin
import dev.stride.reader.map.RouteMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Collections
import java.util.Locale
import kotlin.math.*

private val red = Color(0xFFE95C5C)
private val blue = Color(0xFF509DE7)
private val violet = Color(0xFFBE91FF)
private val terrain = Color(0xFF858580)
private val ahead = Color(0xFF66CF98)
private val reference = Color(0xFFFF2B2B)

internal enum class Chart { TERRAIN, PACE, HEART, POWER, DIFF, MAP }

internal const val MAX_ATTEMPTS = 5

internal class Attempt(val effort: SegmentEffort, val label: String, val name: String, val avatar: String?,
                       val mine: Boolean, val record: Boolean)

// Lives in the segment screen, so the picker that replaces this screen keeps the choice.
internal class AnalysisState {
    // Null keeps the selected attempt and the previous best. The first attempt is the reference.
    var order by mutableStateOf<List<SegmentEffort>?>(null)
    var fraction by mutableFloatStateOf(0f)
    var hidden by mutableStateOf(emptySet<Chart>())
    var replacing = 0
    // Null records an attempt without accessible streams.
    val traces = mutableStateMapOf<String, SegmentTrace?>()
    // The workout page that the trace is loaded from names the workout and its athlete.
    val pages = mutableStateMapOf<String, ActivityPage>()
    // Replay tracks of attempts, kept while the map is closed and opened again.
    val paths = mutableStateMapOf<String, AttemptPath>()

    fun attempts(selected: SegmentEffort, previous: SegmentEffort?) = order ?: listOfNotNull(selected, previous)

    fun toggle(chart: Chart) {
        hidden = if (chart in hidden) hidden - chart else hidden + chart
    }
}

private fun gapColor(seconds: Double) = when {
    abs(seconds) < .05 -> Color.LightGray
    seconds < 0 -> ahead
    else -> Orange
}

private fun gapSeconds(delta: Double): String {
    val seconds = abs(delta)
    return if (seconds < 10 && seconds % 1 != 0.0) String.format(Locale.getDefault(), "%.1f", seconds)
    else seconds.roundToInt().toString()
}

internal suspend fun AccountSession.previousTrace(previous: SegmentEffort, page: ActivityPage, profile: Profile?, mine: Boolean = true,
                                   segmentId: String? = null,
                                   wholeActivity: Boolean = false,
                                   loaded: (ActivityPage) -> Unit = {}): SegmentTrace? {
    val id = segments.effortActivity(previous)
    val same = id == page.workout.id
    val details = if (same) page else activities.details(previous.workout(id, page.workout.sport, mine))
    avatars.keep(details.workout)
    loaded(details)
    if (wholeActivity) {
        val source = if (same) profile else activities.profile(details.workout, details.streams, keepStreams = true)
        return source?.streams?.full()
    }
    val match = if (segmentId != null) details.matchSegment(segmentId, previous)
        else details.segments.firstOrNull { it.segment?.effort?.id == previous.id }?.segment
    val range = previous.range ?: match?.effort?.range ?: return null
    val source = if (same) profile else activities.profile(details.workout, details.streams, keepStreams = true)
    return source?.streams?.section(range)
}

@Composable
internal fun SegmentAnalysis(state: AnalysisState, attempts: List<Attempt>, current: SegmentEffort, trace: SegmentTrace?,
                             complete: Boolean, history: SegmentBoard?, page: ActivityPage, profile: Profile?,
                             route: Route?, tiles: MapTiles?, demo: Boolean, segmentId: String?,
                             replace: (Int) -> Unit, reorder: (List<SegmentEffort>) -> Unit,
                             remove: (SegmentEffort) -> Unit, open: (Attempt) -> Unit, expand: (() -> Unit)? = null) {
    val account = LocalAccount.current
    var loading by remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<Attempt?>(null) }
    // While a row is dragged the list is only previewed. The new order applies on release.
    var preview by remember { mutableStateOf<List<Attempt>?>(null) }
    var dragged by remember { mutableStateOf<String?>(null) }
    var lift by remember { mutableFloatStateOf(0f) }
    val heights = remember { HashMap<String, Int>() }
    fun drag(id: String, dy: Float) {
        val list = preview?.toMutableList() ?: return
        lift += dy
        var i = list.indexOfFirst { it.effort.id == id }
        while (lift != 0f) {
            val j = if (lift > 0) i + 1 else i - 1
            val height = list.getOrNull(j)?.let { heights[it.effort.id] } ?: break
            if (abs(lift) < height / 2f) break
            Collections.swap(list, i, j)
            lift -= sign(lift) * height
            i = j
        }
        preview = list
    }
    fun drop() {
        val list = preview?.map { it.effort }
        if (list != null && list.map { it.id } != attempts.map { it.effort.id }) reorder(list)
        preview = null
        dragged = null
        lift = 0f
    }
    LaunchedEffect(attempts.map { it.effort.id }, profile) {
        if (profile == null) return@LaunchedEffect
        try {
            for (attempt in attempts) {
                val row = attempt.effort
                if (row.id == current.id || state.traces.containsKey(row.id)) continue
                if (demo) {
                    state.traces[row.id] = trace?.let { sampleComparison(it, row.seconds) }
                    continue
                }
                loading = true
                state.traces[row.id] = try {
                    account.previousTrace(row, page, profile, attempt.mine, segmentId, wholeActivity = segmentId == null) {
                        state.pages[row.id] = it
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: LoginRequired) {
                    return@LaunchedEffect
                } catch (_: Exception) {
                    null // The final times still compare even when an activity has no accessible streams.
                }
            }
        } finally {
            loading = false
        }
    }
    fun traceOf(row: SegmentEffort) = if (row.id == current.id) trace else state.traces[row.id]
    val first = attempts.firstOrNull()?.let { traceOf(it.effort) }
    val second = attempts.getOrNull(1)?.let { traceOf(it.effort) }
    val base = first ?: second ?: trace
    val gap = remember(first, second) {
        if (first != null && second != null) first.timeGap(second) else emptyList()
    }
    val fraction = state.fraction
    val pins = if (route == null) emptyList() else {
        // The reference sits at the slider. The others are where they were at the same second.
        val clock = first?.elapsed(fraction) ?: attempts.firstOrNull()?.effort?.seconds?.times(fraction)
        attempts.mapIndexed { i, attempt ->
            val at = if (i == 0 || clock == null) fraction.toDouble()
            else traceOf(attempt.effort)?.fractionAt(clock) ?: (clock / attempt.effort.seconds).coerceIn(0.0, 1.0)
            MapPin(route.at(at), if (i == 0) reference else Color.White) { Avatar(attempt.name, attempt.avatar, it) }
        }
    }
    val hasMap = route != null && tiles != null || demo
    val map: (@Composable () -> Unit)? = if (hasMap) ({
        RouteMap(route, tiles, expand, Modifier.fillMaxWidth().aspectRatio(2f), pins)
    }) else null

    @Composable
    fun AnalysisDetailsColumn(modifier: Modifier, inlineMap: (@Composable () -> Unit)?) {
        Column(modifier.verticalScroll(rememberScrollState())) {
            if (base != null) {
                AnalysisGraph(base, gap, state, inlineMap, hasMapToggle = hasMap)
            } else {
                Text(stringResource(R.string.effort_no_measurements), Modifier.padding(16.dp), color = Color.LightGray)
            }
            if (history != null && !history.incomplete) BoardStatus(history, false)
            if (loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            val shown = preview ?: attempts
            val ids = attempts.map { it.effort.id }
            shown.forEachIndexed { i, attempt ->
                val id = attempt.effort.id
                key(id) {
                    val own = traceOf(attempt.effort)
                    val lifted = dragged == id
                    fun move(by: Int) {
                        val list = attempts.map { it.effort }.toMutableList()
                        Collections.swap(list, i, i + by)
                        reorder(list)
                    }
                    ComparisonLine(attempt, i == 0, own?.elapsed(fraction), own, fraction,
                        delta = if (shown.size > 2 && i > 0) shown[0].effort.seconds - attempt.effort.seconds else null,
                        add = if (i == shown.lastIndex && attempts.size < MAX_ATTEMPTS && dragged == null)
                            ({ replace(attempts.size) }) else null,
                        removable = attempts.size > 2 && dragged == null, lifted = lifted,
                        modifier = Modifier.zIndex(if (lifted) 1f else 0f)
                            .graphicsLayer { translationY = if (lifted) lift else 0f }
                            .onSizeChanged { heights[id] = it.height },
                        start = {
                            preview = attempts
                            dragged = id
                            lift = 0f
                        },
                        drag = { drag(id, it) }, drop = ::drop,
                        up = if (i > 0 && dragged == null) ({ move(-1) }) else null,
                        down = if (i < ids.lastIndex && dragged == null) ({ move(1) }) else null,
                        replace = { replace(i) }, remove = { remove(attempt.effort) }, details = { details = attempt })
                }
            }
            if (attempts.size < 2 && (complete || state.order != null)) Text(when {
                state.order != null -> stringResource(R.string.add_attempt_hint)
                current.start == null -> stringResource(R.string.compare_date_missing)
                history?.incomplete == true -> stringResource(R.string.compare_no_earlier)
                else -> stringResource(R.string.compare_no_earlier_own)
            }, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), fontSize = 13.sp, lineHeight = 17.sp, color = Color.LightGray)
            if (attempts.size > 1) {
                HorizontalDivider()
                if (base != null) gap.interpolate(base.meters * fraction)?.let {
                    Difference(if (attempts.size > 2) stringResource(R.string.at_point_1_2) else stringResource(R.string.at_point), it)
                }
                if (attempts.size == 2) Difference(stringResource(R.string.at_finish), attempts[0].effort.seconds - attempts[1].effort.seconds)
            }
            Spacer(Modifier.height(20.dp))
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize()) {
        val sideMap = isCompactLandscape(maxWidth, maxHeight) && hasMap && Chart.MAP !in state.hidden
        val mapWidth = minOf(maxWidth * 0.44f, 360.dp)
        if (sideMap) {
            Row(Modifier.fillMaxSize()) {
                RouteMap(route, tiles, expand, Modifier.width(mapWidth).fillMaxHeight(), pins)
                VerticalDivider(color = Color.Black)
                AnalysisDetailsColumn(Modifier.weight(1f).fillMaxHeight(), inlineMap = null)
            }
        } else {
            AnalysisDetailsColumn(Modifier.fillMaxSize(), inlineMap = map)
        }
    }
    details?.let { attempt ->
        AttemptDialog(attempt, page.workout.sport, demo, { details = null },
            heading = if (segmentId == null) stringResource(R.string.on_run) else stringResource(R.string.on_segment)) { open(attempt) }
    }
}

@Composable
private fun Difference(label: String, delta: Double) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
        Text(label, Modifier.weight(1f), fontSize = 14.sp)
        val value = when {
            abs(delta) < .05 -> stringResource(R.string.equal)
            delta < 0 -> stringResource(R.string.faster_by, gapAmount(delta))
            else -> stringResource(R.string.slower_by, gapAmount(delta))
        }
        Text(value, fontSize = 14.sp, color = gapColor(delta))
    }
}

@Composable
private fun AttemptAvatar(attempt: Attempt, first: Boolean, size: Int, modifier: Modifier = Modifier) {
    Avatar(attempt.name, attempt.avatar, modifier.size(size.dp)
        .border(2.5.dp, if (first) reference else Color.Transparent, CircleShape))
}

@Composable
private fun ComparisonLine(attempt: Attempt, first: Boolean, time: Double?, trace: SegmentTrace?, fraction: Float,
                           delta: Double?, add: (() -> Unit)?, removable: Boolean, lifted: Boolean, modifier: Modifier,
                           start: () -> Unit, drag: (Float) -> Unit, drop: () -> Unit, up: (() -> Unit)?, down: (() -> Unit)?,
                           replace: () -> Unit, remove: () -> Unit, details: () -> Unit) {
    val row = attempt.effort
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val swipe = remember { Animatable(0f) }
    var width by remember { mutableIntStateOf(0) }
    // A long press ends with a release, which would otherwise count as a tap.
    var released by remember { mutableLongStateOf(0L) }
    val onStart by rememberUpdatedState(start)
    val onDrag by rememberUpdatedState(drag)
    val onDrop by rememberUpdatedState(drop)
    val onRemove by rememberUpdatedState(remove)
    LaunchedEffect(removable) { if (!removable) swipe.snapTo(0f) }
    val surface = MaterialTheme.colorScheme.surface
    Box(modifier.fillMaxWidth().shadow(if (lifted) 10.dp else 0.dp).onSizeChanged { width = it.width }
        .semantics {
            customActions = listOfNotNull(
                up?.let { CustomAccessibilityAction(localized(R.string.move_up)) { it(); true } },
                down?.let { CustomAccessibilityAction(localized(R.string.move_down)) { it(); true } },
                if (removable) CustomAccessibilityAction(localized(R.string.remove_from_comparison)) { onRemove(); true } else null)
        }
        .pointerInput(Unit) {
            fun end() {
                released = SystemClock.uptimeMillis()
                onDrop()
            }
            detectDragGesturesAfterLongPress(
                onDragStart = {
                    released = Long.MAX_VALUE
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    onStart()
                },
                onDragEnd = ::end, onDragCancel = ::end,
                onDrag = { change, amount ->
                    change.consume()
                    onDrag(amount.y)
                })
        }
        .draggable(rememberDraggableState { dx ->
            scope.launch { swipe.snapTo((swipe.value + dx).coerceIn(-width.toFloat(), width.toFloat())) }
        }, Orientation.Horizontal, enabled = removable, onDragStopped = { velocity ->
            val fling = abs(velocity) > 1800f && sign(velocity) == sign(swipe.value)
            if (swipe.value != 0f && (abs(swipe.value) > width * .35f || fling)) {
                swipe.animateTo(sign(swipe.value) * width)
                onRemove()
            } else swipe.animateTo(0f)
        })) {
        if (swipe.value != 0f) {
            Row(Modifier.matchParentSize().background(Color(0xFFB3261E)).padding(horizontal = 20.dp),
                horizontalArrangement = if (swipe.value > 0) Arrangement.Start else Arrangement.End,
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Delete, null, tint = Color.White)
                Text(stringResource(R.string.remove), Modifier.padding(start = 6.dp), color = Color.White, fontSize = 14.sp)
            }
        }
        Row(Modifier.fillMaxWidth().offset { IntOffset(swipe.value.roundToInt(), 0) }
            .background(if (lifted) Color(0xFF262624) else surface)
            .clickable(onClickLabel = stringResource(R.string.replace_attempt)) {
                if (SystemClock.uptimeMillis() - released > 300) replace()
            }
            .padding(vertical = 2.8.dp, horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            AttemptAvatar(attempt, first, 40, Modifier.clip(CircleShape)
                .clickable(onClickLabel = stringResource(R.string.workout_details), onClick = details))
            Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    AthleteName(attempt.label, 14.sp, Modifier.weight(1f, fill = false), weight = FontWeight.SemiBold)
                    val badge = when {
                        attempt.record -> "PR"
                        !attempt.mine && row.rank != null -> "№ ${row.rank}"
                        else -> null
                    }
                    if (badge != null) Text(badge, Modifier.padding(start = 6.dp), fontSize = 12.sp,
                        fontWeight = FontWeight.Bold, color = recordGold)
                }
                Text(row.day, fontSize = 12.sp, lineHeight = 16.sp, color = Color.LightGray)
                if (time != null && trace != null && fraction > 0f && fraction < 1f) {
                    val x = trace.meters * fraction
                    Text(listOfNotNull(duration(time * 1000 / x) + " /km",
                        trace.heart.interpolate(x)?.let { "${it.roundToInt()} bpm" },
                        trace.power.interpolate(x)?.let { "${it.roundToInt()} W" }).joinToString("   "),
                        fontSize = 13.sp, lineHeight = 18.sp)
                } else Text(row.stats(), fontSize = 13.sp, lineHeight = 18.sp)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text(row.time, fontSize = 17.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold)
                if (time != null || delta != null) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (time != null) Text(duration(time), fontSize = 13.sp, lineHeight = 16.sp, color = Orange)
                    // Finish difference from the reference, signed like the Diff chart.
                    if (delta != null) Text(when {
                        abs(delta) < .05 -> "="
                        delta < 0 -> "−" + gapAmount(delta)
                        else -> "+" + gapAmount(delta)
                    }, fontSize = 13.sp, lineHeight = 16.sp, color = gapColor(delta))
                }
                if (add != null) Box(Modifier.padding(top = 2.dp).size(24.dp).clip(CircleShape).background(Orange)
                    .clickable(onClickLabel = stringResource(R.string.add_attempt), onClick = add), contentAlignment = Alignment.Center) {
                    Icon(Icons.Default.Add, stringResource(R.string.add_attempt), Modifier.size(18.dp), tint = Color.Black)
                }
            }
        }
    }
}

private fun gapAmount(delta: Double) = if (abs(delta) < 60) gapSeconds(delta) + localized(R.string.seconds_suffix) else duration(abs(delta))

@Composable
internal fun AttemptDialog(attempt: Attempt, sport: String, demo: Boolean,
                          dismiss: () -> Unit, heading: String = stringResource(R.string.on_segment), open: () -> Unit) {
    val account = LocalAccount.current
    val row = attempt.effort
    var workout by remember(row.id) { mutableStateOf<Workout?>(null) }
    var failed by remember(row.id) { mutableStateOf(false) }
    LaunchedEffect(row.id) {
        if (demo) return@LaunchedEffect
        try {
            val id = account.segments.effortActivity(row)
            workout = account.activities.details(row.workout(id, sport, attempt.mine)).workout
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            dismiss()
        } catch (_: Exception) {
            failed = true
        }
    }
    AlertDialog(onDismissRequest = dismiss,
        confirmButton = {
            TextButton({
                dismiss()
                open()
            }) { Text(stringResource(R.string.open_workout), color = Orange) }
        },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.close)) } },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AttemptAvatar(attempt, false, 40)
                Column(Modifier.padding(start = 12.dp)) {
                    AthleteName(attempt.name, 17.sp, weight = FontWeight.Bold)
                    Text(attempt.label, fontSize = 13.sp, color = Color.LightGray, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                val item = workout
                when {
                    item != null -> {
                        if (item.title.isNotBlank()) Text(item.title, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Text(listOf(item.date, item.sport).filter(String::isNotBlank).joinToString(" · "),
                            fontSize = 13.sp, color = Color.LightGray)
                        Spacer(Modifier.height(8.dp))
                        for (metric in item.metrics) DialogValue(metric.label, metric.value)
                    }
                    failed -> Text(stringResource(R.string.workout_load_failed), color = Color.LightGray)
                    !demo -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                }
                HorizontalDivider(Modifier.padding(vertical = 10.dp))
                Text(heading, fontSize = 13.sp, color = Color.LightGray)
                DialogValue(stringResource(R.string.date), row.day)
                DialogValue(stringResource(R.string.time), row.time)
                DialogValue(stringResource(R.string.pace), row.pace)
                row.pulse?.let { DialogValue(stringResource(R.string.heart_rate), "$it bpm") }
                row.watts?.let { DialogValue(stringResource(R.string.power), "$it W") }
                row.rank?.let { if (!attempt.mine) DialogValue(stringResource(R.string.place), it.toString()) }
            }
        })
}

@Composable
private fun DialogValue(label: String, value: String) {
    if (value.isBlank()) return
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, Modifier.weight(1f), fontSize = 14.sp, color = Color.LightGray)
        Text(value, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun AnalysisGraph(
    trace: SegmentTrace,
    gap: List<Point>,
    state: AnalysisState,
    map: (@Composable () -> Unit)?,
    hasMapToggle: Boolean = map != null
) {
    val fraction = state.fraction
    val change: (Float) -> Unit = { state.fraction = it }
    val at = fraction * trace.meters
    fun shown(chart: Chart) = chart !in state.hidden
    val gesture = Modifier.pointerInput(trace) {
        detectTapGestures { point -> change((point.x / size.width).coerceIn(0f, 1f)) }
    }.pointerInput(trace) {
        detectHorizontalDragGestures { event, _ ->
            event.consume()
            change((event.position.x / size.width).coerceIn(0f, 1f))
        }
    }
    Column(Modifier.fillMaxWidth().background(Color(0xFF10110F))) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            @Composable fun toggle(chart: Chart, label: String, color: Color) = Toggle(label, color, shown(chart)) { state.toggle(chart) }
            if (trace.height.isNotEmpty()) toggle(Chart.TERRAIN, stringResource(R.string.terrain), terrain)
            if (trace.pace.isNotEmpty()) toggle(Chart.PACE, stringResource(R.string.pace), blue)
            if (trace.heart.isNotEmpty()) toggle(Chart.HEART, stringResource(R.string.heart_rate), red)
            if (trace.power.isNotEmpty()) toggle(Chart.POWER, if (trace.estimated) stringResource(R.string.watts_estimated) else stringResource(R.string.power), violet)
            if (gap.isNotEmpty()) toggle(Chart.DIFF, "Diff", ahead)
            if (hasMapToggle) toggle(Chart.MAP, "Map", Orange)
        }
        if (map != null && shown(Chart.MAP)) map()
        Box {
            Column {
                if (trace.heart.isNotEmpty() && shown(Chart.HEART)) Plot(trace.heart, trace.meters, fraction, red,
                    trace.heart.interpolate(at)?.roundToInt().toString(), "bpm")
                if (trace.power.isNotEmpty() && shown(Chart.POWER)) Plot(trace.power, trace.meters, fraction, violet,
                    trace.power.interpolate(at)?.roundToInt().toString(), "W")
                if (trace.pace.isNotEmpty() && shown(Chart.PACE)) Plot(trace.pace, trace.meters, fraction, blue,
                    duration(trace.pace.interpolate(at)!!), "/km")
                if (shown(Chart.DIFF)) gap.interpolate(at)?.let { delta ->
                    val label = when {
                        abs(delta) < .05 -> "0"
                        delta < 0 -> "−" + gapSeconds(delta)
                        else -> "+" + gapSeconds(delta)
                    }
                    Plot(gap, trace.meters, fraction, gapColor(delta), label, stringResource(R.string.seconds_unit), isGap = true)
                }
                if (trace.height.isNotEmpty() && shown(Chart.TERRAIN)) Plot(trace.height, trace.meters, fraction, terrain,
                    trace.grade(at)?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "—", "%")
                HorizontalDivider()
            }
            Box(Modifier.matchParentSize().padding(start = 54.dp, end = 16.dp).then(gesture))
        }
        // The distance sits in the free space above the slider thumb. The list overlaps the free space below it.
        Box(Modifier.fillMaxWidth().layout { measurable, constraints ->
            val slider = measurable.measure(constraints)
            layout(slider.width, (slider.height - 8.dp.roundToPx()).coerceAtLeast(0)) { slider.place(0, 0) }
        }) {
            Slider(fraction, onValueChange = change, modifier = Modifier.fillMaxWidth().padding(start = 44.dp, end = 6.dp)
                .semantics { contentDescription = localized(R.string.segment_position) },
                colors = SliderDefaults.colors(thumbColor = Orange, activeTrackColor = Orange, inactiveTrackColor = Color.DarkGray))
            Text(String.format(Locale.ROOT, "%.2f / %.2f km", at / 1000, trace.meters / 1000),
                Modifier.align(Alignment.TopCenter).padding(start = 38.dp), fontSize = 11.sp, lineHeight = 12.sp,
                color = Color.LightGray)
        }
    }
}

// No minimum touch size here: the chips sit tight under the top bar.
@Composable
private fun Toggle(label: String, color: Color, on: Boolean, toggle: () -> Unit) {
    Row(Modifier.clip(CircleShape).background(if (on) color.copy(alpha = .16f) else Color.Transparent)
        .border(1.dp, if (on) color else Color.DarkGray, CircleShape)
        .toggleable(on, role = Role.Switch, onValueChange = { toggle() })
        .padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(8.dp).then(if (on) Modifier.background(color, CircleShape)
            else Modifier.border(1.dp, Color.Gray, CircleShape)))
        Text(label, Modifier.padding(start = 6.dp), color = if (on) Color.White else Color.Gray, fontSize = 12.sp,
            lineHeight = 14.sp)
    }
}

@Composable
private fun Plot(points: List<Point>, length: Double, fraction: Float, color: Color, label: String, unit: String,
                 isGap: Boolean = false) {
    val low = remember(points) { points.minOf { it.value } }
    val high = remember(points) { points.maxOf { it.value } }
    Row(Modifier.fillMaxWidth().height(92.dp).padding(end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(54.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Bold,
                color = if (isGap) color else LocalContentColor.current)
            Text(unit, fontSize = 11.sp, lineHeight = 14.sp, color = Color.LightGray)
        }
        Canvas(Modifier.weight(1f).fillMaxHeight()) {
            val w = size.width
            val h = size.height
            fun y(value: Double): Float {
                if (isGap) {
                    val limit = max(abs(low), abs(high)).coerceAtLeast(1.0)
                    return h * (.5f + .4f * (value / limit).toFloat())
                }
                if (high == low) return h * .5f
                val ratio = ((value - low) / (high - low)).toFloat()
                return h * (.1f + .8f * (if (color == blue) ratio else 1 - ratio))
            }
            drawLine(Color.Gray, Offset.Zero, Offset(w, 0f))
            val curve = Path().apply {
                moveTo(0f, y(points.first().value))
                for (p in points) lineTo((p.meters / length).toFloat() * w, y(p.value))
                lineTo(w, y(points.last().value))
            }
            if (isGap) {
                drawLine(Color.Gray, Offset(0f, h / 2), Offset(w, h / 2), 1.dp.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(5.dp.toPx(), 4.dp.toPx())))
                val colors = Brush.verticalGradient(
                    0f to ahead, .49f to ahead, .5f to Color.LightGray, .51f to Orange, 1f to Orange,
                    startY = 0f, endY = h
                )
                drawPath(curve, colors, style = Stroke(2.dp.toPx(), join = StrokeJoin.Round))
            } else if (color == terrain) {
                curve.lineTo(w, h)
                curve.lineTo(0f, h)
                curve.close()
                drawPath(curve, color.copy(alpha = .64f))
            } else drawPath(curve, color, style = Stroke(1.25.dp.toPx(), join = StrokeJoin.Round))
            val x = fraction * w
            val value = y(points.interpolate(fraction * length)!!)
            if (!isGap) drawLine(color.copy(alpha = .4f), Offset(0f, value), Offset(w, value),
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(6f, 7f)))
            drawLine(Color.White.copy(alpha = .12f), Offset(x, 0f), Offset(x, h), 9.dp.toPx())
            drawLine(Color.LightGray, Offset(x, 0f), Offset(x, h), 1.dp.toPx())
            drawCircle(color, 4.dp.toPx(), Offset(x, value))
        }
    }
}
