package dev.stride.reader.map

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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.library.rememberGpxExport
import dev.stride.reader.library.saveAndOpenGpx
import dev.stride.reader.segment.Crown
import dev.stride.reader.segment.Leaderboards
import dev.stride.reader.segment.SegmentStar
import dev.stride.reader.segment.withPersonalResult
import dev.stride.reader.workout.ResultBadge
import dev.stride.reader.workout.remotePhoto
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
        if (manual && !found) snackbar.showSnackbar(localized(R.string.check_location_enabled))
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (granted(coarse)) request++
        else scope.launch { snackbar.showSnackbar(localized(R.string.location_denied)) }
    }
    MapButton(stringResource(R.string.my_location), onClick = {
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
internal fun MapsScreen(state: TimelineState, library: Layer.SegmentMap? = null) {
    val account = LocalAccount.current
    val browser = if (library == null) rememberMapBrowser(state.store) else retain("browser", library) {
        MapBrowser(state.store, MapViewState(mode = ExploreMode.SEGMENTS)).apply { this.library = library }
    }
    val snackbar = retain("snackbar") { SnackbarHostState() }
    var board by retain("board") { mutableStateOf<ExploreLine?>(null) }
    LoadOnce("home", browser) {
        if (library != null) return@LoadOnce
        guarded {
            browser.home = account.maps.home()
        }.onFailure { failure ->
            if (failure !is LoginRequired) {
                if (browser.position.value == null) snackbar.showSnackbar(localized(R.string.start_area_unavailable))
            }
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
    RouteMap(null, source, null, Modifier.fillMaxSize(), rotatable = true, state = browser,
        overlay = { camera, width, height, project -> ExploreLayers(browser, camera, width, height, project) }) {
        LocationButton(browser, snackbar)
        MapButton(if (browser.heat) stringResource(R.string.heatmap_off) else stringResource(R.string.heatmap_on),
            if (browser.heat) Orange else null, { browser.heat = !browser.heat }) {
            HeatIcon(browser.heat)
        }
    }
    Row(Modifier.fillMaxWidth().padding(10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        MapButton(stringResource(R.string.back), onClick = { if (browser.selected != null) browser.select() else state.nav.pop() }) {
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
    val account = LocalAccount.current
    val collection = map.collection
    var retry by remember { mutableIntStateOf(0) }
    var failure by remember(retry) { mutableStateOf<String?>(null) }
    var loading by remember(retry) { mutableStateOf(true) }
    LaunchedEffect(map, retry) {
        guarded {
            if (map.restored && !collection.complete) {
                collection.rows = loadSegmentList(collection.tab, fetch = account.segments::saved)
                check(map.segmentId == null || map.single != null) { localized(R.string.segment_not_listed) }
                collection.complete = true
            }
            snapshotFlow { map.rows }.collect { rows ->
                loading = true
                loadSegmentTracks(rows.filter { it.id !in collection.tracks }, fetch = account.segments::mapSegment, publish = { row, data, error ->
                    if (error == null && data != null) collection.tracks[row.id] = data
                    else failure = error
                })
                loading = false
                if (map.single != null) {
                    val lines = browser.savedLines.orEmpty()
                    if (lines.isNotEmpty() && browser.selected == null) browser.select(lines)
                }
            }
        }.onFailure {
            if (it !is LoginRequired) {
                failure = detailError(it)
                loading = false
            }
        }
    }
    val lines = browser.savedLines.orEmpty()
    val count = lines.size
    val visible = if (browser.sport == ExploreSport.ALL) count else lines.count { it.sport == browser.sport.wire }
    val error = failure ?: collection.error.takeIf { map.single == null }
    val pending = loading || failure == null && map.single == null && !collection.complete && collection.error == null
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
                pending -> stringResource(R.string.count_of, count, map.rows.size)
                error != null -> stringResource(R.string.count_retry, count, map.rows.size)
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
    val account = LocalAccount.current
    var filter by retain("leaders.filter", item) { mutableStateOf(BoardFilter.ALL) }
    var opening by retain("leaders.opening", item) { mutableStateOf(false) }
    val scope = screenScope()
    Overlay {
        TopBar(item.name, back)
        Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
            if (opening) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            Leaderboards(filter, { filter = it }, state, { row ->
                if (!opening) scope.launch {
                    opening = true
                    try {
                        action(localized(R.string.workout_open_failed), { scope.launch { state.snackbar.showSnackbar(it) } }) {
                            account.mapCards.effortWorkout(item, row, state.store.ownerId)
                        }?.let(state.nav::openLinkedWorkout)
                    } finally {
                        opening = false
                    }
                }
            }, item.id, item.sportName, browser.details?.viewer ?: state.store.ownerId, browser.details?.record) { page ->
                val result = account.segments.mapBoard(item, filter, page)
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

@Composable
private fun MapPopup(browser: MapBrowser, item: ExploreLine, state: TimelineState, sheet: Modifier,
                     leaders: () -> Unit) {
    val account = LocalAccount.current
    val context = LocalContext.current
    val scope = screenScope()
    val popup = retain("popup", item) { MapPopupState(scope, browser, item, state.store.ownerId, account.mapCards) }
    val details = popup.details
    val leader = details?.leader
    val record = details?.record
    val comparison = withPersonalResult(record, listOfNotNull(leader))
    val busy = popup.busy
    LaunchedEffect(details?.hasPersonalResult, record) { popup.loadRecord() }
    LaunchedEffect(popup.attempt) { popup.loadSegment() }
    fun openEffort(row: SegmentEffort) = popup.open(row, state.nav::openLinkedWorkout)
    val export = rememberGpxExport({ popup.message = it }) { popup.export(context::saveAndOpenGpx) }
    @Composable fun card(modifier: Modifier) {
        Surface(modifier, shape = RoundedCornerShape(22.dp), shadowElevation = 8.dp) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(item.name, Modifier.weight(1f), fontSize = 19.sp, lineHeight = 22.sp,
                        fontWeight = FontWeight.SemiBold, maxLines = 3, overflow = TextOverflow.Ellipsis)
                    if (item.segment) SegmentStar(item.id, details?.starred)
                    IconButton({ browser.select() }, Modifier.size(38.dp), enabled = !busy) {
                        Icon(Icons.Default.Close, stringResource(R.string.close))
                    }
                }
                if (!item.segment) item.photo?.let { remotePhoto(it, 1024) ?: Images.cachedPhoto(it, 256) }?.let {
                    Image(it, item.name, Modifier.fillMaxWidth().height(154.dp).clip(RoundedCornerShape(14.dp)),
                        contentScale = ContentScale.Crop)
                }
                MapMetrics(item, details)
                if (item.segment) {
                    if (popup.loadingSegment) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                    popup.segmentFailure?.let { RetryButton(stringResource(R.string.segment_load_failed), it, retry = popup::retrySegment) }
                    if (record != null) {
                        Row(Modifier.fillMaxWidth().clickable(enabled = !busy, onClickLabel = stringResource(R.string.open_my_workout)) {
                            openEffort(record)
                        }, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ResultBadge(ResultRow("", "", rank = 1), personalRecord = true)
                            Text(stringResource(R.string.my_record), fontWeight = FontWeight.Medium)
                            Text(record.time, color = Color(0xFF167CF2))
                        }
                    }
                    if (leader != null) {
                        Row(Modifier.fillMaxWidth().clickable(enabled = !busy, onClickLabel = stringResource(R.string.open_leader_workout)) {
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
                    } else if (details != null) Text(stringResource(R.string.leader_result_missing), fontSize = 14.sp)
                }
                if (browser.selection.size > 1) {
                    val count = browser.selection.size
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween) {
                        TextButton({ browser.select(browser.selection, (browser.index - 1).mod(count)) },
                            enabled = !busy) { Text(stringResource(R.string.previous)) }
                        Text(stringResource(R.string.count_of, browser.index + 1, count))
                        TextButton({ browser.select(browser.selection, (browser.index + 1) % count) },
                            enabled = !busy) { Text(stringResource(R.string.next)) }
                    }
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                if (popup.message.isNotEmpty()) Text(popup.message, fontSize = 14.sp, lineHeight = 17.sp)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (item.segment) Button(leaders, Modifier.weight(1f), enabled = !busy,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFBE4300), contentColor = Color.White),
                        contentPadding = PaddingValues(6.dp)) {
                        Text(if (comparison.isEmpty()) stringResource(R.string.leaderboard) else stringResource(R.string.leaders), fontSize = 14.sp)
                    }
                    if (comparison.isNotEmpty()) OutlinedButton({
                        state.nav.layers += Layer.Comparison(item.id, item.sportName, comparison, record?.id)
                    }, Modifier.weight(1.12f), enabled = !busy, contentPadding = PaddingValues(5.dp)) {
                        Text(stringResource(R.string.compare), fontSize = 14.sp)
                    }
                    OutlinedButton(export, if (item.segment) Modifier.weight(1.23f) else Modifier.fillMaxWidth(),
                        enabled = !busy && (!item.segment || leader != null), contentPadding = PaddingValues(5.dp)) {
                        Text(stringResource(R.string.export_gpx))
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
        Icon(painterResource(sportIcon(Sport.labels[item.sport].orEmpty())), sport?.label, Modifier.size(25.dp))
        val stats = listOfNotNull(
            stringResource(R.string.km_value, String.format(Locale.getDefault(), "%.2f", (details?.meters ?: item.meters) / 1000)),
            (details?.grade ?: item.grade)?.let { String.format(Locale.getDefault(), "%.1f%%", it) },
            (details?.gain ?: item.gain)?.let { stringResource(R.string.climb_value, it.roundToInt()) })
        Text(stats.joinToString(" · "), Modifier.weight(1f), fontWeight = FontWeight.Medium, fontSize = 15.sp)
        if (details != null && details.elevations.size >= 2) ElevationPreview(details.elevations)
    }
    val counts = listOfNotNull(details?.athletes?.let { stringResource(R.string.athletes_count, it) },
        details?.attempts?.let { stringResource(R.string.attempts_count, it) })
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
