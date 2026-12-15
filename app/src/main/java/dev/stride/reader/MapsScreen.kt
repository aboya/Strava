package dev.stride.reader

import dev.stride.reader.activity.ActivityApi

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.roundToInt

@Composable
private fun LocationButton(browser: MapBrowser, snackbar: SnackbarHostState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember(context) { context.getSharedPreferences("maps", Context.MODE_PRIVATE) }
    val coarse = Manifest.permission.ACCESS_COARSE_LOCATION
    val fine = Manifest.permission.ACCESS_FINE_LOCATION
    fun granted(permission: String) =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    var request by remember(browser) { mutableIntStateOf(0) }
    var waiting by remember(browser) { mutableStateOf(false) }
    LaunchedEffect(browser, request) {
        val manual = request > 0
        if ((!manual && !browser.restoreLocation) || !granted(coarse)) return@LaunchedEffect
        var center = manual
        var expected = browser.position.value
        var found = false
        waiting = manual
        try {
            locate(context, granted(fine)) { point ->
                found = true
                waiting = false
                center = browser.showLocation(point, expected, center)
                expected = browser.position.value
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // The provider or permission can disappear while a request is in flight.
        } finally {
            waiting = false
        }
        if (manual && !found) snackbar.showSnackbar("Проверьте, включено ли определение местоположения")
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (granted(coarse)) request++
        else scope.launch { snackbar.showSnackbar("Доступ к местоположению не разрешён") }
    }
    MapButton("Моё местоположение", onClick = {
        if (!waiting && !browser.exporting) {
            browser.select()
            // Offer existing coarse-only installations the upgrade once. Respect approximate access.
            if (granted(fine) || granted(coarse) && prefs.getBoolean("askedFine", false)) request++
            else {
                prefs.edit().putBoolean("askedFine", true).apply()
                permission.launch(arrayOf(coarse, fine))
            }
        }
    }) {
        if (waiting) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        else Icon(Icons.Default.LocationOn, null)
    }
}

@Composable
private fun HeatIcon(active: Boolean) {
    Canvas(Modifier.size(24.dp)) {
        val u = size.width / 24
        val flame = Path().apply {
            moveTo(10 * u, 1 * u)
            cubicTo(18 * u, 5 * u, 21 * u, 10 * u, 20 * u, 16 * u)
            cubicTo(19 * u, 25 * u, 4 * u, 25 * u, 4 * u, 15 * u)
            quadraticBezierTo(4 * u, 11 * u, 8 * u, 8 * u)
            lineTo(9 * u, 12 * u)
            quadraticBezierTo(13 * u, 8 * u, 10 * u, 1 * u)
            close()
        }
        drawPath(flame, if (active) Color.White else Orange)
    }
}

@Composable
internal fun MapsScreen(state: TimelineState, expired: () -> Unit, library: Layer.SegmentMap? = null) {
    val browser = if (library == null) rememberMapBrowser(state.store, expired) else remember(library) {
        MapBrowser(state.store, MapViewState(mode = ExploreMode.SEGMENTS), expired).apply { this.library = library }
    }
    val snackbar = remember { SnackbarHostState() }
    var board by remember { mutableStateOf<ExploreLine?>(null) }
    LaunchedEffect(browser) {
        if (library != null) return@LaunchedEffect
        try {
            val (home, actions) = Workouts.maps()
            browser.home = home
            browser.actions = actions
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            if (browser.position.value == null) snackbar.showSnackbar("Начальная область недоступна. Выберите место на карте.")
        }
    }
    val selected = browser.selected
    BackHandler(enabled = selected != null) { browser.select() }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val side = maxWidth > maxHeight && maxWidth >= 620.dp
        val density = LocalDensity.current
        var cardHeight by remember { mutableIntStateOf(0) }
        val cardWidth = minOf(maxWidth * .44f, 388.dp)
        val segment = selected?.segment == true
        val end = if (side && segment) cardWidth else 0.dp
        val bottom = if (!side && segment) with(density) { cardHeight.toDp() } else 0.dp
        Box(Modifier.fillMaxSize().padding(end = end, bottom = bottom)) {
            MapCanvas(browser, state, snackbar)
        }
        if (selected != null) {
            val sheet = if (side) Modifier.align(Alignment.CenterEnd).width(cardWidth)
                else Modifier.align(Alignment.BottomCenter).fillMaxWidth().heightIn(max = maxHeight * .48f)
                    .onSizeChanged { cardHeight = it.height }
            key(selected.segment, selected.id) {
                MapPopup(browser, selected, state, sheet) { board = selected }
            }
        }
        board?.let { item ->
            BackHandler { board = null }
            MapBoard(item, browser, state) { board = null }
        }
    }
}

@Composable
private fun BoxScope.MapCanvas(browser: MapBrowser, state: TimelineState, snackbar: SnackbarHostState) {
    val source = rememberTileSource()
    RouteMap(null, source, null, Modifier.fillMaxSize(), rotatable = true, browser = browser) {
        LocationButton(browser, snackbar)
        MapButton(if (browser.heat) "Выключить глобальную тепловую карту" else "Включить глобальную тепловую карту",
            if (browser.heat) Orange else null, { browser.heat = !browser.heat }) {
            HeatIcon(browser.heat)
        }
    }
    Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        MapButton("Назад", onClick = { if (browser.selected != null) browser.select() else state.pop() }) {
            Icon(Icons.AutoMirrored.Filled.ArrowBack, null)
        }
        val library = browser.library
        val sports = ExploreSport.entries.filter {
            if (library != null) it == ExploreSport.ALL || library.rows.any { row -> row.sport == it.wire }
            else browser.mode != ExploreMode.SEGMENTS || it == ExploreSport.ALL || it.segmentType != null
        }
        MapFilter(browser.sport, sports, { it.label }) {
            if (!browser.exporting) {
                browser.select()
                browser.sport = it
                if (library != null) browser.position.value = null
            }
        }
        if (library != null) SegmentMapStatus(library, browser)
        else MapFilter(browser.mode, ExploreMode.entries, { it.label }) {
            if (browser.exporting) return@MapFilter
            browser.select()
            browser.mode = it
            if (it == ExploreMode.SEGMENTS && browser.sport.segmentType == null) browser.sport = ExploreSport.ALL
        }
    }
    SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 38.dp))
}

@Composable
private fun RowScope.SegmentMapStatus(map: Layer.SegmentMap, browser: MapBrowser) {
    val collection = map.collection
    var retry by remember { mutableIntStateOf(0) }
    var failure by remember(retry) { mutableStateOf<String?>(null) }
    var loading by remember(retry) { mutableStateOf(true) }
    LaunchedEffect(map, retry) {
        try {
            snapshotFlow { map.rows }.collect { rows ->
                loading = true
                loadSegmentTracks(rows.filter { it.id !in collection.tracks }, { row, data, error ->
                    if (error == null && data != null) collection.tracks[row.id] = data
                    else failure = error
                })
                loading = false
                if (map.single != null) {
                    val lines = browser.savedLines.orEmpty()
                    if (lines.isNotEmpty()) browser.select(lines)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            browser.expired()
        } catch (e: Exception) {
            failure = detailError(e)
            loading = false
        }
    }
    val lines = browser.savedLines.orEmpty()
    val count = lines.size
    val visible = if (browser.sport == ExploreSport.ALL) count else lines.count { it.sport == browser.sport.wire }
    val error = failure ?: collection.error.takeIf { map.single == null }
    val pending = loading || map.single == null && !collection.complete && collection.error == null
    Surface(modifier = Modifier.weight(1f), shape = CircleShape, shadowElevation = 3.dp) {
        Row(Modifier.height(42.dp).clickable(enabled = !pending && error != null) {
            if (collection.error != null) collection.retry++
            retry++
        }.padding(horizontal = 10.dp), verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.Center) {
            if (pending) {
                CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(6.dp))
            }
            val label = when {
                pending -> "$count из ${map.rows.size}"
                error != null -> "$count/${map.rows.size} · Повторить"
                else -> "${collection.tab.label} · $visible"
            }
            Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun <T> RowScope.MapFilter(current: T, options: List<T>, label: (T) -> String, choose: (T) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box(Modifier.weight(1f)) {
        Surface(onClick = { expanded = true }, shape = CircleShape, shadowElevation = 3.dp) {
            Row(Modifier.fillMaxWidth().height(42.dp).padding(start = 12.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(label(current), Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis,
                    fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                Icon(Icons.Default.ArrowDropDown, null, Modifier.size(20.dp))
            }
        }
        DropdownMenu(expanded, { expanded = false }) {
            for (option in options) DropdownMenuItem(text = { Text(label(option)) },
                trailingIcon = { if (option == current) Icon(Icons.Default.Check, null, tint = Orange) },
                onClick = { expanded = false; choose(option) })
        }
    }
}

@Composable
private fun MapBoard(item: ExploreLine, browser: MapBrowser, state: TimelineState, back: () -> Unit) {
    var filter by remember { mutableStateOf(BoardFilter.ALL) }
    var opening by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    Overlay {
        TopBar(item.name, back)
        Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
            if (opening) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            Leaderboards(filter, { filter = it }, state, browser.expired, { row ->
                if (!opening) scope.launch {
                    opening = true
                    try {
                        state.openMapEffort(item, row)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: LoginRequired) {
                        browser.expired()
                    } catch (_: Exception) {
                        state.snackbar.showSnackbar("Не удалось открыть тренировку")
                    } finally {
                        opening = false
                    }
                }
            }, item.id, item.sportName, browser.details?.viewer ?: state.store.ownerId, browser.details?.record) { page ->
                val result = Workouts.mapBoard(item, filter, page, browser.actions ?: state.store.actions)
                if (result.personalRank != null || result.record != null) {
                    browser.details?.let { details ->
                        if (!details.hasPersonalResult || details.record == null && result.record != null) {
                            browser.details = details.copy(hasPersonalResult = true, record = details.record ?: result.record)
                        }
                    }
                }
                result
            }
        }
    }
}

private val ExploreLine.sportName get() = FeedParser.sports[sport] ?: "Тренировка"

private suspend fun TimelineState.openMapEffort(item: ExploreLine, row: SegmentEffort, personal: Boolean = false) {
    val id = Workouts.segmentActivity(row)
    val mine = personal || row.person?.id?.let { it == store.ownerId } == true
    openLinkedWorkout(row.workout(id, item.sportName, mine))
}

@Composable
private fun MapPopup(browser: MapBrowser, item: ExploreLine, state: TimelineState, sheet: Modifier,
                     leaders: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var message by remember { mutableStateOf("") }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    var opening by remember { mutableStateOf(false) }
    val details = browser.details
    val leader = details?.leader
    val record = details?.record
    val comparison = withPersonalResult(record, listOfNotNull(leader))
    val busy = browser.exporting || opening
    LaunchedEffect(details?.hasPersonalResult, record) {
        if (details?.hasPersonalResult != true || record != null) return@LaunchedEffect
        try {
            val personal = Workouts.mapBoard(item, BoardFilter.MINE, 1, browser.actions ?: state.store.actions)
            val best = personal.bestForViewer(details.viewer ?: state.store.ownerId) ?: return@LaunchedEffect
            if (browser.details === details) browser.details = details.copy(record = best)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            browser.expired()
        } catch (_: Exception) {
            // Some accounts cannot load the personal board. Keep the public segment available.
        }
    }
    fun openEffort(row: SegmentEffort) {
        if (busy) return
        scope.launch {
            opening = true
            try {
                state.openMapEffort(item, row, row == record)
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                browser.expired()
            } catch (_: Exception) {
                message = "Не удалось открыть тренировку"
            } finally {
                opening = false
            }
        }
    }
    LaunchedEffect(retry) {
        if (!item.segment || details != null) return@LaunchedEffect
        failed = false
        try {
            val result = Workouts.mapSegment(item.id)
            if (browser.selected?.id == item.id) browser.details = result
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            browser.expired()
        } catch (_: Exception) {
            failed = true
        }
    }
    fun saveAndOpen() {
        if (browser.exporting) return
        browser.exporting = true
        message = ""
        scope.launch {
            try {
                val track = if (item.segment) ActivityApi.effortGpx(item.id, requireNotNull(leader)) else GpxTrack(item.lines)
                message = context.saveAndOpenGpx(item.name, track)
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                browser.expired()
            } catch (_: Exception) {
                message = if (item.segment) "Не удалось получить полный трек лидера с отметками времени"
                    else "Не удалось подготовить GPX"
            } finally {
                browser.exporting = false
            }
        }
    }
    val export = rememberGpxExport({ message = it }, ::saveAndOpen)
    @Composable fun card(modifier: Modifier) {
        Surface(modifier, shape = RoundedCornerShape(22.dp), shadowElevation = 8.dp) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.name, Modifier.weight(1f), fontSize = 19.sp, lineHeight = 22.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (item.segment) SegmentStar(item.id, details?.starred)
                    IconButton({ browser.select() }, Modifier.size(38.dp), enabled = !busy) {
                        Icon(Icons.Default.Close, "Закрыть")
                    }
                }
                if (!item.segment) item.photo?.let { remotePhoto(it, 1024) ?: Workouts.cachedPhoto(it, 256) }?.let {
                    Image(it, item.name, Modifier.fillMaxWidth().height(154.dp).clip(RoundedCornerShape(14.dp)),
                        contentScale = ContentScale.Crop)
                }
                MapMetrics(item, details)
                if (item.segment) {
                    if (details == null && !failed) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                    if (failed) TextButton({ retry++ }) { Text("Не удалось загрузить сегмент · Повторить") }
                    if (record != null) {
                        Row(Modifier.fillMaxWidth().clickable(enabled = !busy, onClickLabel = "Открыть мою тренировку") {
                            openEffort(record)
                        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ResultBadge(ResultRow("", "", rank = 1), personalRecord = true)
                            Text("Мой рекорд", fontWeight = FontWeight.Medium)
                            Text(record.time, color = Color(0xFF167CF2))
                        }
                    }
                    if (leader != null) {
                        Row(Modifier.fillMaxWidth().clickable(enabled = !busy, onClickLabel = "Открыть тренировку лидера") {
                            openEffort(leader)
                        }.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Box(Modifier.width(42.dp), contentAlignment = Alignment.Center) {
                                Crown()
                            }
                            Text(details.recordLabel, fontWeight = FontWeight.Medium)
                            Text(listOfNotNull(leader.time, leader.person?.name).joinToString(" – "),
                                color = Color(0xFF167CF2), maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    } else if (details != null) Text("Нет доступного результата лидера", fontSize = 14.sp)
                }
                if (browser.selection.size > 1) {
                    val count = browser.selection.size
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton({ browser.select(browser.selection, (browser.index - 1).mod(count)) },
                            enabled = !busy) { Text("‹ Назад") }
                        Text("${browser.index + 1} из $count")
                        TextButton({ browser.select(browser.selection, (browser.index + 1) % count) },
                            enabled = !busy) { Text("Далее ›") }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                if (message.isNotEmpty()) Text(message, fontSize = 14.sp, lineHeight = 17.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (item.segment) Button(leaders, Modifier.weight(1f), enabled = !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFBE4300), contentColor = Color.White),
                        contentPadding = PaddingValues(6.dp)) {
                        Text(if (comparison.isEmpty()) "Таблица лидеров" else "Лидеры", fontSize = 14.sp)
                    }
                    if (comparison.isNotEmpty()) OutlinedButton({
                        state.layers += Layer.Comparison(item.id, item.sportName, comparison, record?.id)
                    }, Modifier.weight(1.12f), enabled = !busy, contentPadding = PaddingValues(5.dp)) {
                        Text("Сравнить", fontSize = 14.sp)
                    }
                    OutlinedButton(export, if (item.segment) Modifier.weight(1.23f) else Modifier.fillMaxWidth(),
                        enabled = !busy && (!item.segment || leader != null), contentPadding = PaddingValues(5.dp)) {
                        Text("Экспорт GPX")
                    }
                }
            }
        }
    }
    if (item.segment) card(sheet)
    else Dialog(onDismissRequest = { browser.select() }) { card(Modifier.fillMaxWidth()) }
}

@Composable
private fun MapMetrics(item: ExploreLine, details: MapSegment?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val sport = ExploreSport.entries.find { it.wire == item.sport && it != ExploreSport.ALL }
        Icon(painterResource(sportIcon(FeedParser.sports[item.sport].orEmpty())), sport?.label, Modifier.size(25.dp))
        val stats = listOfNotNull(
            String.format(Locale.getDefault(), "%.2f км", (details?.meters ?: item.meters) / 1000),
            (details?.grade ?: item.grade)?.let { String.format(Locale.getDefault(), "%.1f%%", it) },
            (details?.gain ?: item.gain)?.let { "↑ ${it.roundToInt()} м" })
        Text(stats.joinToString(" · "), Modifier.weight(1f), fontWeight = FontWeight.Medium, fontSize = 15.sp)
        if (details != null && details.elevations.size >= 2) ElevationPreview(details.elevations)
    }
    val counts = listOfNotNull(details?.athletes?.let { "Спортсменов — $it" },
        details?.attempts?.let { "Попыток — $it" })
    val caption = counts.joinToString(" · ").ifEmpty { item.description }
    if (caption.isNotBlank()) Text(caption, fontSize = 15.sp)
}

@Composable
private fun ElevationPreview(points: List<Point>) {
    Canvas(Modifier.size(72.dp, 26.dp)) {
        val low = points.minOf { it.value }
        val span = (points.maxOf { it.value } - low).coerceAtLeast(1.0)
        val distance = (points.last().meters - points.first().meters).coerceAtLeast(1.0)
        val path = Path()
        for ((i, point) in points.withIndex()) {
            val x = ((point.meters - points.first().meters) / distance).toFloat() * size.width
            val y = size.height - 2.dp.toPx() - ((point.value - low) / span).toFloat() * (size.height - 4.dp.toPx())
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        drawPath(path, Orange, style = Stroke(1.5.dp.toPx()))
        path.lineTo(size.width, size.height)
        path.lineTo(0f, size.height)
        path.close()
        drawPath(path, Color.Gray.copy(alpha = .30f))
    }
}
