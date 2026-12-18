package dev.stride.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.activity.ActivityActionParser
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.activity.ActivityEditorStreams
import dev.stride.reader.activity.CreateSegmentData
import dev.stride.reader.activity.MapVisibilityData
import dev.stride.reader.activity.TruncateLoadData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

private enum class TrimHandle { START, END }

private val RemovedBlue = Color(0xFF347FD4)
private val MutedTrack = Color(0xFF7D8590)
private val AltitudeGreen = Color(0xFF2EA043)
private val HeartRateRed = Color(0xFFEF7474)

@Composable
internal fun AdjustElevationScreen(onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    MaterialTheme(colorScheme = WorkoutColors) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BackButton(onBack)
                    Text("Коррекция высоты", fontSize = 19.sp, fontWeight = FontWeight.Bold)
                }
                HorizontalDivider()
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "Коррекция высоты пока недоступна",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 15.sp
                    )
                }
            }
        }
    }
}

@Composable
internal fun CropActivityScreen(
    item: Workout,
    demo: Boolean,
    expired: () -> Unit,
    onDone: () -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    var reloadKey by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf<TruncateLoadData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(item.id, reloadKey) {
        error = null
        try {
            loaded = if (demo) {
                demoTruncateData()
            } else {
                ActivityApi.loadTruncate(item)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (e: HttpFailure) {
            error = if (e.status == 403) {
                "Strava не разрешает обрезку этой тренировки (HTTP 403)."
            } else {
                "Не удалось загрузить данные для обрезки (HTTP ${e.status})."
            }
        } catch (_: Exception) {
            error = "Не удалось загрузить данные для обрезки."
        }
    }

    MaterialTheme(colorScheme = WorkoutColors) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                val data = loaded
                val streams = data?.streams
                val lastIndex = ((streams?.points?.size ?: 0) - 1).coerceAtLeast(1)
                var startIndex by remember(data) { mutableIntStateOf(0) }
                var endIndex by remember(data) { mutableIntStateOf(lastIndex) }
                var activeHandle by remember(data) { mutableStateOf<TrimHandle?>(null) }
                var frozenWindow by remember(data) { mutableStateOf<IntRange?>(null) }

                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BackButton(onBack)
                    Text("Обрезать тренировку", fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = data != null && !saving && (startIndex > 0 || endIndex < lastIndex) && startIndex < endIndex,
                        onClick = {
                            if (data == null || saving) return@TextButton
                            saving = true
                            error = null
                            scope.launch {
                                try {
                                    if (!demo) {
                                        ActivityApi.truncateActivity(
                                            requireNotNull(item.id),
                                            data.token,
                                            data.csrf,
                                            startIndex,
                                            endIndex
                                        )
                                    }
                                    onDone()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: LoginRequired) {
                                    expired()
                                } catch (_: Exception) {
                                    error = "Не удалось обрезать тренировку."
                                    saving = false
                                }
                            }
                        }
                    ) { Text("Обрезать", fontWeight = FontWeight.Bold) }
                }
                HorizontalDivider()
                if ((data == null && error == null) || saving) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                }
                error?.let { msg ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(msg, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        if (data == null) TextButton(onClick = { reloadKey++ }) { Text("Повторить") }
                    }
                }
                if (streams == null || streams.points.size < 2) return@Column

                val computedWindow = cropZoomWindow(streams.points.size, startIndex, endIndex, activeHandle)
                val window = frozenWindow ?: computedWindow
                val focusRoute = remember(streams.route, computedWindow, activeHandle, frozenWindow) {
                    if (activeHandle == null || frozenWindow != null) null else streams.route?.section(computedWindow)
                }
                val source = if (streams.route != null) rememberTileSource() else null

                Box(Modifier.fillMaxWidth().height(260.dp)) {
                    RouteMap(
                        route = streams.route,
                        source = source,
                        expand = null,
                        modifier = Modifier.fillMaxSize(),
                        focusRoute = focusRoute,
                        onCenter = {
                            frozenWindow = null
                            activeHandle = null
                        },
                        routeLayer = { project ->
                            DrawSplitRoute(
                                points = streams.points,
                                keepStart = startIndex,
                                keepEnd = endIndex,
                                keepColor = Orange,
                                otherColor = RemovedBlue,
                                project = project
                            )
                        }
                    )
                }

                val isRunPace = item.usesShoes
                val activeIndex = if (activeHandle == TrimHandle.END) endIndex else startIndex

                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val startCutSec = ((streams.time.getOrNull(startIndex) ?: 0) - (streams.time.firstOrNull() ?: 0)).coerceAtLeast(0)
                    val endCutSec = ((streams.time.lastOrNull() ?: 0) - (streams.time.getOrNull(endIndex) ?: 0)).coerceAtLeast(0)
                    val keptSec = ((streams.time.getOrNull(endIndex) ?: 0) - (streams.time.getOrNull(startIndex) ?: 0)).coerceAtLeast(0)

                    Text(
                        "Оранжевый — останется (${formatSec(keptSec)}) · Синий — удалится",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    RangeSlider(
                        value = startIndex.toFloat()..endIndex.toFloat(),
                        onValueChange = { range ->
                            val nextStart = range.start.roundToInt().coerceIn(0, lastIndex - 1)
                            val nextEnd = range.endInclusive.roundToInt().coerceIn(nextStart + 1, lastIndex)
                            frozenWindow = null
                            if (nextStart != startIndex) activeHandle = TrimHandle.START
                            else if (nextEnd != endIndex) activeHandle = TrimHandle.END
                            startIndex = nextStart
                            endIndex = nextEnd
                        },
                        valueRange = 0f..lastIndex.toFloat(),
                        enabled = !saving,
                        colors = SliderDefaults.colors(
                            thumbColor = Orange,
                            activeTrackColor = Orange,
                            inactiveTrackColor = RemovedBlue.copy(alpha = 0.45f)
                        )
                    )

                    TrimControlRow(
                        label = "Начало",
                        valueText = "-$startCutSec с",
                        canMinus = !saving && startIndex > 0,
                        canPlus = !saving && startIndex + 1 < endIndex,
                        onMinus = {
                            frozenWindow = null
                            startIndex = (startIndex - 1).coerceAtLeast(0)
                            activeHandle = TrimHandle.START
                        },
                        onPlus = {
                            frozenWindow = null
                            startIndex = (startIndex + 1).coerceAtMost(endIndex - 1)
                            activeHandle = TrimHandle.START
                        }
                    )

                    TrimControlRow(
                        label = "Конец",
                        valueText = "-$endCutSec с",
                        canMinus = !saving && endIndex - 1 > startIndex,
                        canPlus = !saving && endIndex < lastIndex,
                        onMinus = {
                            frozenWindow = null
                            endIndex = (endIndex - 1).coerceAtLeast(startIndex + 1)
                            activeHandle = TrimHandle.END
                        },
                        onPlus = {
                            frozenWindow = null
                            endIndex = (endIndex + 1).coerceAtMost(lastIndex)
                            activeHandle = TrimHandle.END
                        }
                    )

                    RangeChart(
                        title = if (isRunPace) "Темп" else "Скорость",
                        values = streams.speedKmh,
                        window = window,
                        keepStart = startIndex,
                        keepEnd = endIndex,
                        activeIndex = activeIndex,
                        lastIndex = lastIndex,
                        keepColor = Orange,
                        otherColor = RemovedBlue,
                        formatValue = { v ->
                            if (isRunPace) {
                                if (v > 0.3) formatPaceSeconds(3600.0 / v) else "—"
                            } else {
                                String.format(java.util.Locale.US, "%.1f км/ч", v)
                            }
                        },
                        onDragStart = { next ->
                            if (frozenWindow == null) frozenWindow = window
                            activeHandle = TrimHandle.START
                            startIndex = next.coerceIn(0, endIndex - 1)
                        },
                        onDragEnd = { next ->
                            if (frozenWindow == null) frozenWindow = window
                            activeHandle = TrimHandle.END
                            endIndex = next.coerceIn(startIndex + 1, lastIndex)
                        }
                    )
                }
            }
        }
    }
}

@Composable
internal fun CreateSegmentScreen(
    item: Workout,
    existingCsrf: String?,
    demo: Boolean,
    expired: () -> Unit,
    onCreated: (String?) -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    var reloadKey by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf<CreateSegmentData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var warning by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(item.id, reloadKey) {
        error = null
        try {
            loaded = if (demo) demoCreateSegmentData() else ActivityApi.loadCreateSegment(item, existingCsrf)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            error = "Не удалось загрузить данные для создания сегмента."
        }
    }

    MaterialTheme(colorScheme = WorkoutColors) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                val data = loaded
                val streams = data?.streams
                val lastIndex = ((streams?.points?.size ?: 0) - 1).coerceAtLeast(1)
                var startIndex by remember(data) { mutableIntStateOf(data?.initialStartIndex ?: 0) }
                var endIndex by remember(data) { mutableIntStateOf(data?.initialEndIndex ?: lastIndex) }
                var activeHandle by remember(data) { mutableStateOf<TrimHandle?>(null) }
                var frozenWindow by remember(data) { mutableStateOf<IntRange?>(null) }
                var name by remember(data) { mutableStateOf("") }
                var privateSegment by remember(data) { mutableStateOf(true) }

                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BackButton(onBack)
                    Text("Создать сегмент", fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = data != null && !saving && name.isNotBlank() && startIndex < endIndex,
                        onClick = {
                            if (data == null || saving) return@TextButton
                            saving = true
                            error = null
                            warning = null
                            scope.launch {
                                try {
                                    var createdId: String? = null
                                    if (!demo) {
                                        val id = requireNotNull(item.id)
                                        val check = ActivityApi.checkSegments(id, data.csrf, startIndex, endIndex)
                                        if (!check.reason.isNullOrBlank()) {
                                            error = check.reason
                                            saving = false
                                            return@launch
                                        }
                                        createdId = ActivityApi.createSegment(
                                            id,
                                            data.csrf,
                                            name,
                                            startIndex,
                                            endIndex,
                                            if (privateSegment) data.athleteId else null
                                        )
                                    }
                                    onCreated(createdId)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: LoginRequired) {
                                    expired()
                                } catch (_: Exception) {
                                    error = "Не удалось создать сегмент."
                                    saving = false
                                }
                            }
                        }
                    ) { Text("Создать", fontWeight = FontWeight.Bold) }
                }
                HorizontalDivider()
                if ((data == null && error == null) || saving) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                }
                error?.let { msg ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(msg, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        if (data == null) TextButton(onClick = { reloadKey++ }) { Text("Повторить") }
                    }
                }
                warning?.let { msg ->
                    Text(msg, color = Orange, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
                }
                if (streams == null || streams.points.size < 2) return@Column

                val computedWindow = segmentZoomWindow(streams.points.size, startIndex, endIndex, activeHandle)
                val window = frozenWindow ?: computedWindow
                val focusRoute = remember(streams.route, computedWindow, activeHandle, frozenWindow) {
                    if (activeHandle == null || frozenWindow != null) null else streams.route?.section(computedWindow)
                }
                val source = if (streams.route != null) rememberTileSource() else null

                Box(Modifier.fillMaxWidth().height(240.dp)) {
                    RouteMap(
                        route = streams.route,
                        source = source,
                        expand = null,
                        modifier = Modifier.fillMaxSize(),
                        focusRoute = focusRoute,
                        onCenter = {
                            frozenWindow = null
                            activeHandle = null
                        },
                        routeLayer = { project ->
                            DrawSplitRoute(
                                points = streams.points,
                                keepStart = startIndex,
                                keepEnd = endIndex,
                                keepColor = Orange,
                                otherColor = MutedTrack,
                                project = project
                            )
                        }
                    )
                }

                val isRunPace = item.usesShoes
                val activeIndex = if (activeHandle == TrimHandle.END) endIndex else startIndex

                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    CompactTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = "Название сегмента",
                        enabled = !saving,
                        isError = name.isBlank()
                    )

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Приватный сегмент", Modifier.weight(1f), fontSize = 14.sp)
                        Switch(checked = privateSegment, onCheckedChange = { privateSegment = it }, enabled = !saving)
                    }

                    val segDistM = ((streams.distance.getOrNull(endIndex) ?: 0.0) - (streams.distance.getOrNull(startIndex) ?: 0.0)).coerceAtLeast(0.0)
                    val segSec = ((streams.time.getOrNull(endIndex) ?: 0) - (streams.time.getOrNull(startIndex) ?: 0)).coerceAtLeast(0)
                    Text(
                        "Участок: ${formatDistanceMeters(segDistM)} · ${formatSec(segSec)}",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    RangeSlider(
                        value = startIndex.toFloat()..endIndex.toFloat(),
                        onValueChange = { range ->
                            val nextStart = range.start.roundToInt().coerceIn(0, lastIndex - 1)
                            val nextEnd = range.endInclusive.roundToInt().coerceIn(nextStart + 1, lastIndex)
                            frozenWindow = null
                            if (nextStart != startIndex) activeHandle = TrimHandle.START
                            else if (nextEnd != endIndex) activeHandle = TrimHandle.END
                            startIndex = nextStart
                            endIndex = nextEnd
                        },
                        valueRange = 0f..lastIndex.toFloat(),
                        enabled = !saving,
                        colors = SliderDefaults.colors(
                            thumbColor = Orange,
                            activeTrackColor = Orange,
                            inactiveTrackColor = MutedTrack.copy(alpha = 0.4f)
                        )
                    )

                    val startDistM = streams.distance.getOrNull(startIndex) ?: 0.0
                    val endDistM = streams.distance.getOrNull(endIndex) ?: 0.0
                    TrimControlRow(
                        label = "Старт",
                        valueText = formatDistanceMeters(startDistM),
                        canMinus = !saving && startIndex > 0,
                        canPlus = !saving && startIndex + 1 < endIndex,
                        onMinus = {
                            frozenWindow = null
                            startIndex = (startIndex - 1).coerceAtLeast(0)
                            activeHandle = TrimHandle.START
                        },
                        onPlus = {
                            frozenWindow = null
                            startIndex = (startIndex + 1).coerceAtMost(endIndex - 1)
                            activeHandle = TrimHandle.START
                        }
                    )

                    TrimControlRow(
                        label = "Финиш",
                        valueText = formatDistanceMeters(endDistM),
                        canMinus = !saving && endIndex - 1 > startIndex,
                        canPlus = !saving && endIndex < lastIndex,
                        onMinus = {
                            frozenWindow = null
                            endIndex = (endIndex - 1).coerceAtLeast(startIndex + 1)
                            activeHandle = TrimHandle.END
                        },
                        onPlus = {
                            frozenWindow = null
                            endIndex = (endIndex + 1).coerceAtMost(lastIndex)
                            activeHandle = TrimHandle.END
                        }
                    )

                    RangeChart(
                        title = if (isRunPace) "Темп" else "Скорость",
                        values = streams.speedKmh,
                        window = window,
                        keepStart = startIndex,
                        keepEnd = endIndex,
                        activeIndex = activeIndex,
                        lastIndex = lastIndex,
                        keepColor = Orange,
                        otherColor = MutedTrack,
                        formatValue = { v ->
                            if (isRunPace) {
                                if (v > 0.3) formatPaceSeconds(3600.0 / v) else "—"
                            } else {
                                String.format(java.util.Locale.US, "%.1f км/ч", v)
                            }
                        },
                        onDragStart = { next ->
                            if (frozenWindow == null) frozenWindow = window
                            activeHandle = TrimHandle.START
                            startIndex = next.coerceIn(0, endIndex - 1)
                        },
                        onDragEnd = { next ->
                            if (frozenWindow == null) frozenWindow = window
                            activeHandle = TrimHandle.END
                            endIndex = next.coerceIn(startIndex + 1, lastIndex)
                        }
                    )

                    if (streams.altitude.any { it != null }) {
                        RangeChart(
                            title = "Высота",
                            values = streams.altitude,
                            window = window,
                            keepStart = startIndex,
                            keepEnd = endIndex,
                            activeIndex = activeIndex,
                            lastIndex = lastIndex,
                            keepColor = AltitudeGreen,
                            otherColor = MutedTrack,
                            formatValue = { v -> "${v.roundToInt()} м" },
                            onDragStart = { next ->
                                if (frozenWindow == null) frozenWindow = window
                                activeHandle = TrimHandle.START
                                startIndex = next.coerceIn(0, endIndex - 1)
                            },
                            onDragEnd = { next ->
                                if (frozenWindow == null) frozenWindow = window
                                activeHandle = TrimHandle.END
                                endIndex = next.coerceIn(startIndex + 1, lastIndex)
                            }
                        )
                    }

                    if (streams.heartrate.any { it != null }) {
                        RangeChart(
                            title = "Пульс",
                            values = streams.heartrate.map { it?.toDouble() },
                            window = window,
                            keepStart = startIndex,
                            keepEnd = endIndex,
                            activeIndex = activeIndex,
                            lastIndex = lastIndex,
                            keepColor = HeartRateRed,
                            otherColor = MutedTrack,
                            formatValue = { v -> "${v.roundToInt()} уд/мин" },
                            onDragStart = { next ->
                                if (frozenWindow == null) frozenWindow = window
                                activeHandle = TrimHandle.START
                                startIndex = next.coerceIn(0, endIndex - 1)
                            },
                            onDragEnd = { next ->
                                if (frozenWindow == null) frozenWindow = window
                                activeHandle = TrimHandle.END
                                endIndex = next.coerceIn(startIndex + 1, lastIndex)
                            }
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun EditMapVisibilityScreen(
    item: Workout,
    demo: Boolean,
    expired: () -> Unit,
    onDone: () -> Unit,
    onBack: () -> Unit
) {
    BackHandler(onBack = onBack)
    val scope = rememberCoroutineScope()
    var reloadKey by remember { mutableIntStateOf(0) }
    var loaded by remember { mutableStateOf<MapVisibilityData?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var saving by remember { mutableStateOf(false) }

    LaunchedEffect(item.id, reloadKey) {
        error = null
        try {
            loaded = if (demo) demoVisibilityData() else ActivityApi.loadMapVisibility(requireNotNull(item.id))
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            error = "Не удалось загрузить настройки видимости карты."
        }
    }

    MaterialTheme(colorScheme = WorkoutColors) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize()) {
                val data = loaded
                val lastIndex = ((data?.length ?: 0) - 1).coerceAtLeast(1)
                val initialHiddenStart = remember(data) {
                    val priv = data?.privacy ?: emptyList()
                    var i = 0
                    while (i < priv.size && priv[i] != 0) i++
                    i.coerceIn(0, lastIndex)
                }
                val initialHiddenEnd = remember(data) {
                    val priv = data?.privacy ?: emptyList()
                    var i = priv.lastIndex
                    while (i >= 0 && priv[i] != 0) i--
                    (i + 1).coerceIn(initialHiddenStart, lastIndex + 1)
                }
                var hideAll by remember(data) {
                    mutableStateOf(data != null && data.privacy.isNotEmpty() && data.privacy.all { it != 0 })
                }
                var visibleStart by remember(data) { mutableIntStateOf(if (hideAll) 0 else initialHiddenStart) }
                var visibleEnd by remember(data) { mutableIntStateOf(if (hideAll) lastIndex else (initialHiddenEnd - 1).coerceAtLeast(visibleStart)) }

                Row(
                    Modifier.fillMaxWidth().heightIn(min = 56.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BackButton(onBack)
                    Text("Видимость карты", fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    TextButton(
                        enabled = data != null && !saving,
                        onClick = {
                            if (data == null || saving) return@TextButton
                            saving = true
                            error = null
                            scope.launch {
                                try {
                                    if (!demo) {
                                        val subStreams = buildList {
                                            if (hideAll) {
                                                add(0..lastIndex)
                                            } else {
                                                if (visibleStart > 0) add(0 until visibleStart)
                                                if (visibleEnd < lastIndex) add((visibleEnd + 1)..lastIndex)
                                            }
                                        }
                                        ActivityApi.saveMapVisibility(requireNotNull(item.id), data.csrf, subStreams, data.length)
                                    }
                                    onDone()
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: LoginRequired) {
                                    expired()
                                } catch (_: Exception) {
                                    error = "Не удалось сохранить видимость карты."
                                    saving = false
                                }
                            }
                        }
                    ) { Text("Сохранить", fontWeight = FontWeight.Bold) }
                }
                HorizontalDivider()
                if ((data == null && error == null) || saving) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                }
                error?.let { msg ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(msg, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                        if (data == null) TextButton(onClick = { reloadKey++ }) { Text("Повторить") }
                    }
                }
                if (data == null || data.points.size < 2) return@Column

                val source = if (data.route != null) rememberTileSource() else null
                Box(Modifier.fillMaxWidth().height(260.dp)) {
                    RouteMap(
                        route = data.route,
                        source = source,
                        expand = null,
                        modifier = Modifier.fillMaxSize(),
                        routeLayer = { project ->
                            DrawSplitRoute(
                                points = data.points,
                                keepStart = if (hideAll) -1 else visibleStart,
                                keepEnd = if (hideAll) -1 else visibleEnd,
                                keepColor = Orange,
                                otherColor = MutedTrack,
                                project = project
                            )
                        }
                    )
                }

                Column(
                    Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Скрыть всю карту", Modifier.weight(1f), fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Switch(checked = hideAll, onCheckedChange = { hideAll = it }, enabled = !saving)
                    }

                    if (!hideAll) {
                        val hiddenStartM = data.distance.getOrNull(visibleStart) ?: 0.0
                        val totalM = data.distance.lastOrNull() ?: 0.0
                        val hiddenEndM = (totalM - (data.distance.getOrNull(visibleEnd) ?: totalM)).coerceAtLeast(0.0)
                        Text(
                            "Скрыть начало: ${formatDistanceMeters(hiddenStartM)} · Скрыть конец: ${formatDistanceMeters(hiddenEndM)}",
                            fontSize = 13.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        RangeSlider(
                            value = visibleStart.toFloat()..visibleEnd.toFloat(),
                            onValueChange = { range ->
                                val s = range.start.roundToInt().coerceIn(0, lastIndex - 1)
                                val e = range.endInclusive.roundToInt().coerceIn(s + 1, lastIndex)
                                visibleStart = s
                                visibleEnd = e
                            },
                            valueRange = 0f..lastIndex.toFloat(),
                            enabled = !saving,
                            colors = SliderDefaults.colors(
                                thumbColor = Orange,
                                activeTrackColor = Orange,
                                inactiveTrackColor = MutedTrack.copy(alpha = 0.4f)
                            )
                        )
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { visibleStart = 0; visibleEnd = lastIndex },
                                enabled = !saving,
                                modifier = Modifier.weight(1f)
                            ) { Text("Показать всё") }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrimControlRow(
    label: String,
    valueText: String,
    canMinus: Boolean,
    canPlus: Boolean,
    onMinus: () -> Unit,
    onPlus: () -> Unit
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontWeight = FontWeight.Medium, fontSize = 14.sp, modifier = Modifier.width(68.dp))
        OutlinedButton(onClick = onMinus, enabled = canMinus, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            Text("◀")
        }
        Text(valueText, modifier = Modifier.weight(1f).padding(horizontal = 8.dp), fontSize = 14.sp, fontWeight = FontWeight.Bold)
        OutlinedButton(onClick = onPlus, enabled = canPlus, contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)) {
            Text("▶")
        }
    }
}

@Composable
private fun BoxScope.DrawSplitRoute(
    points: List<MapPoint?>,
    keepStart: Int,
    keepEnd: Int,
    keepColor: Color,
    otherColor: Color,
    project: (MapPoint) -> Offset
) {
    Canvas(Modifier.matchParentSize()) {
        val keepPath = Path()
        val otherPath = Path()
        var lastKeep: Offset? = null
        var lastOther: Offset? = null
        var prevInKeep: Boolean? = null

        points.forEachIndexed { index, pt ->
            if (pt == null) {
                lastKeep = null
                lastOther = null
                prevInKeep = null
                return@forEachIndexed
            }
            val pos = project(pt)
            val inKeep = index in keepStart..keepEnd
            val target = if (inKeep) keepPath else otherPath
            val prevPos = if (inKeep) lastKeep else lastOther
            if (prevPos == null || prevInKeep != inKeep) {
                if (prevInKeep != null && prevInKeep != inKeep) {
                    val prevPt = points.getOrNull(index - 1)
                    if (prevPt != null) {
                        val bridge = project(prevPt)
                        target.moveTo(bridge.x, bridge.y)
                        target.lineTo(pos.x, pos.y)
                    } else {
                        target.moveTo(pos.x, pos.y)
                    }
                } else {
                    target.moveTo(pos.x, pos.y)
                }
            } else if (abs(pos.x - prevPos.x) + abs(pos.y - prevPos.y) >= 1f) {
                target.lineTo(pos.x, pos.y)
            }
            if (inKeep) {
                lastKeep = pos
            } else {
                lastOther = pos
            }
            prevInKeep = inKeep
        }

        val outline = Stroke(6.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        val stroke = Stroke(3.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)

        if (!otherPath.isEmpty) {
            drawPath(otherPath, Color.White, style = outline)
            drawPath(otherPath, otherColor, style = stroke)
        }
        if (!keepPath.isEmpty) {
            drawPath(keepPath, Color.White, style = outline)
            drawPath(keepPath, keepColor, style = stroke)
        }
        points.getOrNull(keepStart)?.let {
            val at = project(it)
            drawCircle(Color.White, 7.dp.toPx(), at)
            drawCircle(Color(0xFF16864E), 5.dp.toPx(), at)
        }
        points.getOrNull(keepEnd)?.let {
            val at = project(it)
            drawCircle(Color.White, 7.dp.toPx(), at)
            drawCircle(Color(0xFF262629), 5.dp.toPx(), at)
        }
    }
}

@Composable
private fun RangeChart(
    title: String,
    values: List<Double?>,
    window: IntRange,
    keepStart: Int,
    keepEnd: Int,
    activeIndex: Int,
    lastIndex: Int,
    keepColor: Color,
    otherColor: Color,
    formatValue: (Double) -> String,
    onDragStart: ((Int) -> Unit)? = null,
    onDragEnd: ((Int) -> Unit)? = null
) {
    val start = window.first.coerceIn(0, (values.size - 1).coerceAtLeast(0))
    val end = window.last.coerceIn(start, (values.size - 1).coerceAtLeast(0))
    val slice = (start..end).mapNotNull { values.getOrNull(it) }
    if (slice.isEmpty()) return

    val minVal = slice.minOrNull() ?: 0.0
    val maxVal = slice.maxOrNull() ?: 1.0
    val span = (maxVal - minVal).takeIf { it > 1e-6 } ?: 1.0
    val cursorValue = values.getOrNull(activeIndex)?.let(formatValue) ?: "—"
    val latestStart by rememberUpdatedState(start)
    val latestEnd by rememberUpdatedState(end)
    val latestKeepStart by rememberUpdatedState(keepStart)
    val latestKeepEnd by rememberUpdatedState(keepEnd)
    val latestOnDragStart by rememberUpdatedState(onDragStart)
    val latestOnDragEnd by rememberUpdatedState(onDragEnd)

    Column(
        Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(
                cursorValue,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = keepColor
            )
        }
        val interactive = onDragStart != null || onDragEnd != null
        val gestureModifier = if (!interactive) Modifier else Modifier
            .pointerInput(lastIndex) {
                var active: TrimHandle? = null
                var grabOffsetPx = 0f
                fun xOf(index: Int): Float {
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val count = (latestEnd - latestStart).coerceAtLeast(1)
                    return ((index - latestStart).toFloat() / count) * w
                }
                fun indexAt(x: Float): Int {
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val frac = (x / w).coerceIn(0f, 1f)
                    return (latestStart + (frac * (latestEnd - latestStart)).roundToInt()).coerceIn(0, lastIndex)
                }
                detectHorizontalDragGestures(
                    onDragStart = { offset ->
                        val xStart = xOf(latestKeepStart)
                        val xEnd = xOf(latestKeepEnd)
                        val handle = if (abs(offset.x - xStart) <= abs(offset.x - xEnd)) TrimHandle.START else TrimHandle.END
                        active = handle
                        val handleX = if (handle == TrimHandle.START) xStart else xEnd
                        grabOffsetPx = offset.x - handleX
                    },
                    onDragEnd = {
                        active = null
                        grabOffsetPx = 0f
                    },
                    onDragCancel = {
                        active = null
                        grabOffsetPx = 0f
                    },
                    onHorizontalDrag = { change, _ ->
                        change.consume()
                        val idx = indexAt(change.position.x - grabOffsetPx)
                        when (active ?: TrimHandle.START) {
                            TrimHandle.START -> latestOnDragStart?.invoke(idx)
                            TrimHandle.END -> latestOnDragEnd?.invoke(idx)
                        }
                    }
                )
            }
        Canvas(Modifier.fillMaxWidth().height(92.dp).then(gestureModifier)) {
            val count = (end - start).coerceAtLeast(1)
            fun xAt(index: Int): Float = ((index - start).toFloat() / count) * size.width
            fun yAt(v: Double): Float = size.height - (((v - minVal) / span).toFloat() * (size.height - 8f) + 4f)

            val keepLeft = xAt(keepStart.coerceIn(start, end))
            val keepRight = xAt(keepEnd.coerceIn(start, end))
            if (keepLeft > 0f) {
                drawRect(otherColor.copy(alpha = 0.16f), Offset.Zero, Size(keepLeft, size.height))
            }
            if (keepRight < size.width) {
                drawRect(otherColor.copy(alpha = 0.16f), Offset(keepRight, 0f), Size(size.width - keepRight, size.height))
            }

            val keepPath = Path()
            val otherPath = Path()
            var hasKeep = false
            var hasOther = false

            for (i in start..end) {
                val v = values.getOrNull(i) ?: continue
                val p = Offset(xAt(i), yAt(v))
                val inKeep = i in keepStart..keepEnd
                if (inKeep) {
                    if (!hasKeep) {
                        keepPath.moveTo(p.x, p.y)
                        hasKeep = true
                    } else {
                        keepPath.lineTo(p.x, p.y)
                    }
                    hasOther = false
                } else {
                    if (!hasOther) {
                        otherPath.moveTo(p.x, p.y)
                        hasOther = true
                    } else {
                        otherPath.lineTo(p.x, p.y)
                    }
                    hasKeep = false
                }
            }

            val stroke = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            if (!otherPath.isEmpty) drawPath(otherPath, otherColor, style = stroke)
            if (!keepPath.isEmpty) drawPath(keepPath, keepColor, style = stroke)

            val dash = PathEffect.dashPathEffect(floatArrayOf(8f, 6f), 0f)
            if (keepStart in start..end) {
                val x = xAt(keepStart)
                drawLine(Color.White.copy(alpha = 0.85f), Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.5.dp.toPx(), pathEffect = dash)
                drawCircle(Color.White, 5.5.dp.toPx(), Offset(x, 8.dp.toPx()))
                drawCircle(keepColor, 3.5.dp.toPx(), Offset(x, 8.dp.toPx()))
            }
            if (keepEnd in start..end) {
                val x = xAt(keepEnd)
                drawLine(Color.White.copy(alpha = 0.85f), Offset(x, 0f), Offset(x, size.height), strokeWidth = 1.5.dp.toPx(), pathEffect = dash)
                drawCircle(Color.White, 5.5.dp.toPx(), Offset(x, 8.dp.toPx()))
                drawCircle(keepColor, 3.5.dp.toPx(), Offset(x, 8.dp.toPx()))
            }
        }
    }
}

private fun cropZoomWindow(totalCount: Int, startIndex: Int, endIndex: Int, handle: TrimHandle?): IntRange {
    val last = (totalCount - 1).coerceAtLeast(1)
    return when (handle) {
        null -> 0..last
        TrimHandle.START -> {
            val margin = maxOf(15, (startIndex * 0.35f).toInt(), (totalCount * 0.06f).toInt())
            0..(startIndex + margin).coerceAtMost(last)
        }
        TrimHandle.END -> {
            val cutLen = last - endIndex
            val margin = maxOf(15, (cutLen * 0.35f).toInt(), (totalCount * 0.06f).toInt())
            (endIndex - margin).coerceAtLeast(0)..last
        }
    }
}

private fun segmentZoomWindow(totalCount: Int, startIndex: Int, endIndex: Int, handle: TrimHandle?): IntRange {
    val last = (totalCount - 1).coerceAtLeast(1)
    val margin = maxOf(18, (totalCount * 0.08f).toInt())
    return when (handle) {
        null -> 0..last
        TrimHandle.START -> (startIndex - margin).coerceAtLeast(0)..(startIndex + margin).coerceAtMost(last)
        TrimHandle.END -> (endIndex - margin).coerceAtLeast(0)..(endIndex + margin).coerceAtMost(last)
    }
}

private fun formatPaceSeconds(secPerKm: Double): String {
    val total = secPerKm.roundToInt().coerceAtLeast(0)
    val m = total / 60
    val s = total % 60
    return "$m:%02d /км".format(s)
}

private fun formatSec(seconds: Int): String {
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

private fun formatDistanceMeters(meters: Double): String {
    return if (meters >= 1000.0) String.format(java.util.Locale.US, "%.2f км", meters / 1000.0)
    else "${meters.roundToInt()} м"
}

private fun demoTruncateData(): TruncateLoadData {
    val streams = demoStreams()
    return TruncateLoadData(token = "demo", csrf = "demo", streams = streams)
}

private fun demoCreateSegmentData(): CreateSegmentData {
    val streams = demoStreams()
    return CreateSegmentData(
        csrf = "demo",
        athleteId = "0",
        initialStartIndex = 10,
        initialEndIndex = 40,
        streams = streams
    )
}

private fun demoVisibilityData(): MapVisibilityData {
    val streams = demoStreams()
    return MapVisibilityData(
        csrf = "demo",
        length = streams.points.size,
        points = streams.points,
        distance = streams.distance,
        privacy = List(streams.points.size) { 0 },
        route = streams.route
    )
}

private fun demoStreams(): ActivityEditorStreams {
    val n = 60
    val pts = (0 until n).map { i ->
        val lat = 44.95 + i * 0.0005
        val lon = 34.10 + kotlin.math.sin(i * 0.15) * 0.001
        geoPoint(lat, lon).copy(index = i)
    }
    val route = Route(listOf(pts))
    return ActivityEditorStreams(
        route = route,
        points = pts,
        time = (0 until n).map { it * 5 },
        distance = (0 until n).map { it * 20.0 },
        speedKmh = (0 until n).map { 10.0 + kotlin.math.sin(it * 0.2) * 3.0 },
        altitude = (0 until n).map { 150.0 + it * 0.8 },
        heartrate = (0 until n).map { 140 + (it % 15) }
    )
}
