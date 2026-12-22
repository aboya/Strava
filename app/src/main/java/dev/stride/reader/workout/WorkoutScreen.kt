package dev.stride.reader.workout

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.feed.SectionBlock
import dev.stride.reader.feed.Summary
import dev.stride.reader.feed.shareUrl
import dev.stride.reader.library.rememberGpxExport
import dev.stride.reader.library.saveAndOpenGpx
import dev.stride.reader.map.RouteMap
import dev.stride.reader.map.RouteTracks
import dev.stride.reader.map.rememberTileSource
import dev.stride.reader.segment.SegmentScreens
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// What the workout page opens over itself.
private sealed interface WorkoutPane {
    // Opened from the map in the feed: going back from the map returns to the feed.
    class Map(val direct: Boolean) : WorkoutPane
    class Of(val segment: Segment) : WorkoutPane
    data object Flyby : WorkoutPane
    data object Group : WorkoutPane
    data object Matched : WorkoutPane
    data object Results : WorkoutPane
    data object Edit : WorkoutPane
    data object Crop : WorkoutPane
    data object MapVisibility : WorkoutPane
    data object CreateSegment : WorkoutPane
}

@Composable
internal fun WorkoutMap(item: Workout, demo: Boolean, modifier: Modifier = Modifier) {
    val cfg = LocalConfiguration.current
    val maxHeight = mediaMaxHeight(cfg.screenHeightDp.dp, cfg.screenWidthDp.dp)
    @Composable
    fun MapBody(content: @Composable (Modifier) -> Unit) {
        if (maxHeight == androidx.compose.ui.unit.Dp.Unspecified) {
            content(modifier.fillMaxWidth().aspectRatio(400f / 210f))
        } else {
            BoxWithConstraints(modifier.fillMaxWidth()) {
                content(Modifier.fillMaxWidth().height(minOf(maxWidth * (210f / 400f), maxHeight)))
            }
        }
    }
    if (demo) {
        if (item.mine) MapBody { size -> Image(painterResource(dev.stride.reader.ui.R.drawable.sample_route), "Пример маршрута", size, contentScale = ContentScale.Crop) }
        return
    }
    val url = (if (isSystemInDarkTheme()) item.darkMapUrl else null) ?: item.mapUrl ?: return
    var image by remember(url) { mutableStateOf(Images.cachedMap(url)) }
    LaunchedEffect(url) {
        if (image != null) return@LaunchedEffect
        try {
            image = Images.map(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A missing preview must not prevent reading the activity.
        }
    }
    image?.let { bmp -> MapBody { size -> Image(bmp, "Маршрут", size, contentScale = ContentScale.Crop) } }
}

internal const val DETAIL_MAP_HEIGHT = 260
internal const val DETAIL_PROGRESS_HEIGHT = 4

@Composable
internal fun WorkoutScreen(
    item: Workout,
    mapFirst: Boolean,
    demo: Boolean,
    demoChanges: Changes?,
    busy: Boolean,
    like: () -> Unit,
    likers: () -> Unit,
    comments: () -> Unit,
    back: () -> Unit,
    timeline: TimelineState,
    fresh: (Workout) -> Unit,
    saved: (Workout, Changes) -> Unit
) {
    val account = LocalAccount.current
    var attempt by retain("attempt") { mutableIntStateOf(0) }
    val version = timeline.workouts.version(item)
    val load = retain("load", attempt, version) { DetailLoad(account.activities) }
    val scope = screenScope()
    val snackbar = retain("snackbar") { SnackbarHostState() }
    val panes = retain("panes") { Panes<WorkoutPane>(scope, if (mapFirst) WorkoutPane.Map(direct = true) else null) }
    val states = paneStates(panes)
    val actions = retain("actions") { WorkoutActions(scope, demo, { snackbar.showSnackbar(it) }, { attempt++ }, account.activities) }
    fun retrySection(block: suspend () -> Unit) {
        scope.launch { guarded { block() } }
    }
    var editMenuOpen by remember { mutableStateOf(false) }
    var moreMenuOpen by remember { mutableStateOf(false) }
    var showReport by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    var showAdjustElevation by remember { mutableStateOf(false) }
    val actionBusy = actions.busy
    val context = LocalContext.current
    val scroll = rememberLazyListState()
    var showDeviceSplits by rememberSaveable(item.id) { mutableStateOf(true) }
    var retry by retain("retry") { mutableIntStateOf(0) }
    val lapSelection = retain("laps", attempt, retry) { SplitSelection() }
    val kmSelection = retain("kilometers", attempt, retry) { SplitSelection() }
    LoadOnce("page", load) {
        val id = item.id
        if (!demo && id != null) timeline.pages.started(id)
        try {
            guarded {
                if (demo) load.demo(item) else load.load(item, { page ->
                    if (timeline.workouts.version(item) == version) fresh(page)
                })
            }
        } finally {
            if (!demo && id != null) timeline.pages.finished(id, load.failed)
        }
    }

    val activity = timeline.workouts.current(load.page?.workout ?: item) ?: return
    val page = load.page?.copy(workout = activity)
    val failed = load.failed
    val exportGpx = rememberGpxExport({ scope.launch { snackbar.showSnackbar(it) } }) {
        val currentPage = page ?: return@rememberGpxExport
        actions.exportGpx(currentPage, activity.title, context::saveAndOpenGpx)
    }
    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        actions.addMedia {
            account.activities.addMedia(activity, { existing ->
                uris.distinct().filter { uri -> existing.none { it.local == uri.toString() } }.map { context.pickedMedia(it) }
            }) { form, media, index, total ->
                snackbar.showSnackbar("Загрузка $index из $total")
                account.activities.sendMedia(context, activity, form, media)
            }
        }
    }
    val hasEfforts = activity.hasEfforts
    val measured = load.measured
    val profile = measured?.profile
    val deviceSplits = measured?.device.orEmpty()
    val route = load.route
    val hasRoute = page?.hasRoute ?: item.hasMapPreview
    val best = load.best
    val loaded = WorkoutResults(best?.getOrNull().orEmpty(), page?.segments.orEmpty(), if (activity.challenge != null) 1 else 0,
        loading = hasEfforts && !demo && page != null && best == null, failed = best?.isFailure == true)
    val retryBest = { if (page != null) retrySection { load.loadBest(page) } }
    val streams = profile?.streams
    var enriched by remember(loaded, streams) { mutableStateOf<WorkoutResults?>(null) }
    LaunchedEffect(loaded, streams) {
        if (streams != null && (loaded.segments.isNotEmpty() || loaded.best.isNotEmpty())) enriched = withContext(Dispatchers.Default) {
            loaded.copy(segments = loaded.segments.map { it.withMeasurements(streams) },
                best = loaded.best.map { it.withMeasurements(streams) })
        }
    }
    val results = enriched ?: loaded
    val source = if (route != null) rememberTileSource() else null
    val mapReady = demo && page?.hasRoute == true || source != null
    val mapMissing = load.routeFailed || !hasRoute && (failed || page != null)
    // Without a track the activity opened from its map shows the details instead.
    LaunchedEffect(mapMissing, mapReady) {
        if (mapMissing && !mapReady) panes.open.filterIsInstance<WorkoutPane.Map>().forEach(panes::close)
    }
    val pane = panes.open.lastOrNull { pane ->
        when (pane) {
            is WorkoutPane.Map -> !mapMissing || mapReady
            is WorkoutPane.Of -> page != null
            WorkoutPane.Matched -> page?.matched != null
            else -> true
        }
    }
    if (pane != null) {
        fun close() = panes.close(pane)
        // The page changed on the website: closes the form and loads the page again.
        fun reload(message: String) {
            close()
            if (!demo) attempt++
            scope.launch { snackbar.showSnackbar(message) }
        }
        states.Show(panes, pane) {
            when (pane) {
                is WorkoutPane.Map -> {
                    BackHandler { if (pane.direct) back() else close() }
                    // No header: the map takes the whole screen and the system back gesture closes it.
                    Overlay {
                        if (mapReady) RouteTracks(route, source, profile, activity.usesShoes)
                        else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Orange, strokeWidth = 3.dp)
                        }
                    }
                }
                WorkoutPane.Flyby -> FlybyScreen(activity, timeline, ::close)
                WorkoutPane.Group -> CompanionList(
                    activityId = activity.id,
                    sport = activity.sport,
                    date = activity.date,
                    headers = page?.streams,
                    people = page?.companions.orEmpty(),
                    demo = demo,
                    athlete = timeline.nav::openAthlete,
                    workout = timeline.nav::openLinkedWorkout,
                    close = ::close
                )
                is WorkoutPane.Of -> if (page != null) SegmentScreens(pane.segment, page, profile, route, timeline, close = ::close)
                WorkoutPane.Matched -> page?.matched?.let { matched ->
                    MatchedRunsScreen(matched, page, profile, route, timeline, ::close)
                }
                WorkoutPane.Results -> MaterialTheme(colorScheme = WorkoutColors) {
                    ResultsScreen(results, retryBest, { panes.open(WorkoutPane.Of(it)) }, rememberLazyListState(), ::close)
                }
                WorkoutPane.Edit -> WorkoutEditor(activity, demo, demoChanges, ::close) { changes, shoe, mediaChanged ->
                    val updated = activity.copy(
                        title = changes.name.trim(), description = changes.description,
                        photos = if (!mediaChanged) activity.photos else activity.photos.filter { photo ->
                            changes.media.any { it.id == photo.mediaId }
                        },
                        sport = Sport.labels[changes.sport] ?: changes.sport, sportCode = changes.sport,
                        gear = if (changes.sport in shoeSports) shoe ?: activity.gear else if (activity.usesShoes) "" else activity.gear,
                        race = changes.race
                    )
                    load.page = page?.copy(workout = updated)
                    saved(updated.copy(metrics = item.metrics), changes)
                    close()
                    if (!demo) attempt++
                }
                WorkoutPane.Crop -> CropActivityScreen(activity, demo, { reload("Тренировка обрезана") }, ::close)
                WorkoutPane.MapVisibility -> EditMapVisibilityScreen(activity, demo,
                    { reload("Видимость карты обновлена") }, ::close)
                WorkoutPane.CreateSegment -> CreateSegmentScreen(activity, page?.streams?.token, demo, { segId ->
                    reload(if (segId != null) "Сегмент создан (#$segId)" else "Сегмент создан")
                }, ::close)
            }
        }
        return
    }
    if (showAdjustElevation) {
        val isCorrected = actions.elevationSource(page) == "lookup"
        AlertDialog(
            onDismissRequest = { if (!actionBusy) showAdjustElevation = false },
            title = { Text("Коррекция высоты") },
            text = {
                Text(
                    if (isCorrected) {
                        "Высота скорректирована по карте высот. Можно вернуть исходные данные устройства."
                    } else {
                        "Пересчитать высоту по карте высот вместо данных устройства."
                    }
                )
            },
            confirmButton = {
                TextButton(
                    enabled = !actionBusy,
                    onClick = { actions.swapElevation(activity, page) { showAdjustElevation = false } }
                ) { Text(if (isCorrected) "Отменить коррекцию" else "Корректировать") }
            },
            dismissButton = {
                TextButton(enabled = !actionBusy, onClick = { showAdjustElevation = false }) { Text("Отмена") }
            }
        )
    }
    if (confirmDelete) {
        AlertDialog(
            onDismissRequest = { if (!actionBusy) confirmDelete = false },
            title = { Text("Удалить тренировку?") },
            text = { Text("Вы сможете восстановить её в Strava в течение 30 дней.") },
            confirmButton = {
                TextButton(
                    enabled = !actionBusy,
                    onClick = {
                        actions.delete(activity, page, { confirmDelete = false }) {
                            timeline.remove(activity)
                            back()
                        }
                    }
                ) { Text("Удалить", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(enabled = !actionBusy, onClick = { confirmDelete = false }) { Text("Отмена") }
            }
        )
    }
    if (showReport) {
        ReportActivityDialog(
            activityId = activity.id,
            csrfToken = page?.streams?.token,
            demo = demo,
            onDismiss = { showReport = false },
            onSent = { message ->
                showReport = false
                scope.launch { snackbar.showSnackbar(message) }
            }
        )
    }
    BackHandler(onBack = back)
    val dark = WorkoutColors
    val cfg = LocalConfiguration.current
    val landscape = isCompactLandscape(cfg)
    val contentMaxWidth = if (landscape) 860.dp else 680.dp
    val mapHeight = detailMapHeight(cfg.screenHeightDp.dp, cfg.screenWidthDp.dp)
    MaterialTheme(colorScheme = dark) {
        Surface(Modifier.fillMaxSize()) {
            Box(contentAlignment = Alignment.BottomCenter) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(Modifier.widthIn(max = contentMaxWidth).fillMaxWidth().heightIn(min = if (landscape) 48.dp else 52.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        BackButton(back)
                        Text(activity.sport, fontWeight = FontWeight.Bold, fontSize = 19.sp,
                            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (activity.id != null && !demo) {
                            IconButton(onClick = {
                                context.shareUrl(activityUrl(activity.activityId), "Поделиться тренировкой") {
                                    scope.launch { snackbar.showSnackbar("Не удалось открыть окно отправки") }
                                }
                            }) {
                                Icon(Icons.Default.Share, "Поделиться")
                            }
                        }
                        if (page?.editable == true) {
                            Box {
                                IconButton(enabled = !busy && !actionBusy, onClick = { editMenuOpen = true }) {
                                    Icon(Icons.Default.Edit, "Редактировать")
                                }
                                DropdownMenu(expanded = editMenuOpen, onDismissRequest = { editMenuOpen = false }) {
                                    DropdownMenuItem(
                                        text = { Text("Add Media") },
                                        onClick = {
                                            editMenuOpen = false
                                            mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo))
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Edit Activity") },
                                        onClick = {
                                            editMenuOpen = false
                                            panes.open(WorkoutPane.Edit)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Crop Activity") },
                                        enabled = hasRoute,
                                        onClick = {
                                            editMenuOpen = false
                                            panes.open(WorkoutPane.Crop)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Edit Map Visibility") },
                                        enabled = hasRoute,
                                        onClick = {
                                            editMenuOpen = false
                                            panes.open(WorkoutPane.MapVisibility)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Create Segment") },
                                        enabled = hasRoute,
                                        onClick = {
                                            editMenuOpen = false
                                            panes.open(WorkoutPane.CreateSegment)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Adjust Elevation") },
                                        enabled = demo || page?.elevationSource != null,
                                        onClick = {
                                            editMenuOpen = false
                                            showAdjustElevation = true
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Refresh") },
                                        onClick = {
                                            editMenuOpen = false
                                            actions.refreshAchievements(activity, page)
                                        }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Delete Activity", color = MaterialTheme.colorScheme.error) },
                                        onClick = {
                                            editMenuOpen = false
                                            confirmDelete = true
                                        }
                                    )
                                }
                            }
                        }
                        if (page != null && activity.id != null) {
                            Box {
                                IconButton(enabled = !busy && !actionBusy, onClick = { moreMenuOpen = true }) {
                                    Icon(Icons.Default.MoreVert, "Ещё")
                                }
                                DropdownMenu(expanded = moreMenuOpen, onDismissRequest = { moreMenuOpen = false }) {
                                    if (page.hasRoute && !demo) {
                                        DropdownMenuItem(
                                            text = { Text("Экспорт GPX") },
                                            onClick = {
                                                moreMenuOpen = false
                                                exportGpx()
                                            }
                                        )
                                    }
                                    DropdownMenuItem(
                                        text = { Text("Жалоба") },
                                        onClick = {
                                            moreMenuOpen = false
                                            showReport = true
                                        }
                                    )
                                }
                            }
                        }
                    }
                    Box(Modifier.fillMaxWidth().height(DETAIL_PROGRESS_HEIGHT.dp)) {
                        if (page == null && !failed || busy || actionBusy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                    }
                    LazyColumn(Modifier.widthIn(max = contentMaxWidth).fillMaxWidth(), state = scroll,
                        contentPadding = PaddingValues(bottom = 24.dp)) {
                        if (failed) item {
                            TextButton(onClick = { attempt++ }, modifier = Modifier.fillMaxWidth()) {
                                Text("Не удалось обновить детали. Повторить")
                            }
                        }
                        item(key = "summary") {
                            Summary(activity, profile, page == null && !failed, busy, like, likers, comments, timeline.author(activity), timeline.nav::openAthlete,
                                page?.companions.orEmpty(), { index ->
                                    timeline.nav.layers += Layer.Photos(activity.photos, index, emptyMap(), activityId = activity.id)
                                }, { panes.open(WorkoutPane.Flyby) }) { panes.open(WorkoutPane.Group) }
                        }
                        // Lap means replace the streams without a notice.
                        val failure = measured?.error
                        if (failure == "HTTP 403") item {
                            Text("Strava не предоставила доступ к измерениям этой тренировки.",
                                Modifier.padding(16.dp), fontSize = 14.sp, color = dark.onSurfaceVariant)
                        } else if (failure != null) item {
                            TextButton(onClick = {
                                retry++
                                retrySection { load.loadMeasurements(activity) }
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text("Графики · $failure. Повторить")
                            }
                        }
                        val data = profile
                        if (data != null) {
                            val onFoot = activity.usesShoes
                            // Keep the table stable while device laps are still pending. Charts can render immediately.
                            if (onFoot && !measured.splitsPending && (data.splits.isNotEmpty() || deviceSplits.isNotEmpty())) item(key = "splits") {
                                val canSwitch = data.splits.isNotEmpty() && deviceSplits.isNotEmpty()
                                val useDevice = deviceSplits.isNotEmpty() && (showDeviceSplits || data.splits.isEmpty())
                                val byLap = data.byLap || useDevice
                                SectionBlock {
                                    Splits(if (useDevice) deviceSplits else data.splits, byLap, canSwitch,
                                        if (byLap) lapSelection else kmSelection) { showDeviceSplits = !showDeviceSplits }
                                }
                            }
                            if (data.heart.isNotEmpty()) item(key = "heart") { SectionBlock { Graph(data, Channel.HEART, deviceSplits) } }
                            if (data.power.isNotEmpty()) item(key = "power") { SectionBlock { Graph(data, Channel.POWER, deviceSplits) } }
                            if (onFoot && data.pace.isNotEmpty()) item(key = "pace") { SectionBlock { Graph(data, Channel.PACE, deviceSplits) } }
                        }
                        if (measured == null) {
                            item(key = "loading") {
                                Box(Modifier.fillMaxWidth().height(100.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
                                }
                            }
                        }
                        page?.matched?.let { matched ->
                            item(key = "matched") {
                                MatchedRunsSummary(matched, activity.id) { panes.open(WorkoutPane.Matched) }
                            }
                        }
                        if (page != null && (hasEfforts || results.segments.isNotEmpty() || results.challenges > 0)) {
                            item(key = "results") {
                                ResultsSummary(results, retryBest, { panes.open(WorkoutPane.Of(it)) }) { panes.open(WorkoutPane.Results) }
                            }
                        }
                        if (hasRoute) item(key = "route") {
                            Box(Modifier.fillMaxWidth().height(mapHeight), contentAlignment = Alignment.Center) {
                                when {
                                    demo || source != null -> RouteMap(route, source, { panes.open(WorkoutPane.Map(direct = false)) }, Modifier.fillMaxSize())
                                    load.routeFailed -> {
                                        WorkoutMap(activity, demo)
                                        Button(onClick = { retrySection { load.loadRoute(activity) } }, modifier = Modifier.align(Alignment.BottomCenter)) {
                                            Text("Трек недоступен · Повторить")
                                        }
                                    }
                                    else -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                                }
                            }
                        }
                    }
                }
                SnackbarHost(snackbar)
            }
        }
    }
}

internal val visibilityNames = mapOf(
    "everyone" to "Все", "followers_only" to "Подписчики", "only_me" to "Только я"
)
private val tagNames = mapOf(
    "Race" to "Соревнование", "Workout" to "Тренировка", "LongRun" to "Длинный бег",
    "Commute" to "Поездка на работу", "Recovery" to "Восстановление", "WithPet" to "С питомцем",
    "WithKid" to "С ребёнком", "ForACause" to "Благотворительность", "Competition" to "Гонка"
)

private fun demoForm(item: Workout, previous: Changes?): EditForm {
    val sports = Sport.common.keys.toList()
    val initial = previous ?: Changes(item.title, item.description, "", "only_me", null, emptySet(),
        item.kind?.code ?: "Workout", shoeId = "")
    return EditForm(initial, visibilityNames.keys.toList(), sports,
        listOf("Race", "Workout", "Recovery").map { Tag(it, sports.toSet()) }, emptyList(),
        mapOf("" to "Не указаны", "1" to "Tempo 2", "2" to "Trail 5"))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkoutEditor(
    item: Workout, demo: Boolean, previous: Changes?,
    close: () -> Unit, saved: (Changes, String?, Boolean) -> Unit
) {
    val account = LocalAccount.current
    val scope = screenScope()
    val edit = retain("edit") { WorkoutEditState(item, if (demo) ({ demoForm(item, previous) }) else null, account.activities) }
    val context = LocalContext.current
    var discard by remember { mutableStateOf(false) }
    LoadOnce("form", edit.version) { edit.load() }
    val data = edit.form
    val value = edit.draft
    val changed = edit.changed
    val saving = edit.saving
    fun leave() {
        if (saving) return
        if (changed) discard = true else close()
    }
    BackHandler { leave() }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text("Отменить изменения?") },
        confirmButton = { TextButton(onClick = close) { Text("Не сохранять") } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text("Продолжить") } }
    )
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            BackButton(::leave)
            Text("Изменить", fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(enabled = changed && !saving && !value?.name.isNullOrBlank(), onClick = {
                scope.launch {
                    val sent = edit.save { form, media -> account.activities.sendMedia(context, item, form, media) } ?: return@launch
                    val initial = requireNotNull(data).initial
                    saved(sent, sent.shoeId?.let { if (it.isEmpty()) "" else data.shoes[it] }, sent.media != initial.media)
                }
            }) { Text("Сохранить", fontWeight = FontWeight.Bold) }
        }
        HorizontalDivider()
        if (saving || data == null && edit.error == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        edit.uploading?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontSize = 13.sp) }
        edit.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            if (data == null) TextButton(onClick = { edit.reload() }) { Text("Повторить") }
        }
        if (data == null || value == null) return@Column
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (demo) Text("Пример. Изменения видны только в демоленте.", fontSize = 14.sp)
            CompactTextField(value.name, { edit.draft = value.copy(name = it) }, "Название",
                enabled = !saving, isError = value.name.isBlank())
            CompactTextField(value.description, { edit.draft = value.copy(description = it) }, "Описание",
                enabled = !saving, minLines = 3, maxLines = Int.MAX_VALUE)
            if (data.uploader != null) {
                MediaEditor(value.media, !saving, { edit.saving = it }) { entries ->
                    edit.error = null
                    edit.draft = edit.draft?.copy(media = entries)
                }
            }
            Choice("Вид спорта", value.sport, data.sports, Sport.labels, !saving) { sport ->
                edit.draft = value.copy(sport = sport, tags = value.tags.filterTo(mutableSetOf()) { tag ->
                    data.tags.any { it.value == tag && sport in it.sports }
                })
            }
            if (value.sport in shoeSports) {
                val choices = data.shoes
                if (choices.keys.any { it.isNotBlank() }) {
                    Choice("Кроссовки", value.shoeId.orEmpty(), choices.keys.toList(), choices, !saving) {
                        edit.draft = value.copy(shoeId = it)
                    }
                } else {
                    val uri = LocalUriHandler.current
                    Column {
                        Text("Кроссовки", fontWeight = FontWeight.Bold)
                        Text("В форме Strava нет доступных пар.", fontSize = 14.sp)
                        TextButton(enabled = !saving, onClick = {
                            try {
                                uri.openUri("$ORIGIN/settings/gear")
                            } catch (_: IllegalArgumentException) {
                                edit.error = "Не удалось открыть снаряжение Strava."
                            }
                        }) { Text("Открыть снаряжение в Strava") }
                    }
                }
            }
            Choice("Кто видит тренировку", value.visibility, data.audiences, visibilityNames, !saving) {
                edit.draft = value.copy(visibility = it)
            }
            val tags = data.tags.filter { value.sport in it.sports }
            if (tags.isNotEmpty()) {
                Text("Метки", fontWeight = FontWeight.Bold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((tag) in tags) {
                        val checked = tag in value.tags
                        FilterChip(selected = checked, enabled = !saving, onClick = {
                            edit.draft = value.copy(tags = if (checked) value.tags - tag else value.tags + tag)
                        }, label = { Text(tagNames[tag] ?: tag) })
                    }
                }
            }
            Choice("Оценка усилий", value.effort?.toString().orEmpty(),
                listOf("") + (1..10).map { it.toString() }, mapOf("" to "Не указана"), !saving) {
                edit.draft = value.copy(effort = it.toIntOrNull())
            }
            Column {
                CompactTextField(value.note, { edit.draft = value.copy(note = it) }, "Личная заметка",
                    enabled = !saving, minLines = 2, maxLines = Int.MAX_VALUE)
                Text("Видна только вам", style = MaterialTheme.typography.bodySmall)
            }
        }
    }
        }
    }
}

@Composable
internal fun Choice(label: String, selected: String, options: List<String>, names: Map<String, String>,
                   enabled: Boolean, choose: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, shape = ButtonShape,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(names[selected] ?: selected, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface)
            }
            Text("▾")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = 360.dp)) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(names[option] ?: option) },
                    onClick = { expanded = false; choose(option) })
            }
        }
    }
}

@Composable
private fun ReportActivityDialog(
    activityId: String?,
    csrfToken: String?,
    demo: Boolean,
    onDismiss: () -> Unit,
    onSent: (String) -> Unit
) {
    val account = LocalAccount.current
    val report = remember(activityId) { ReportState(activityId, csrfToken, demo, account.activities) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(report, report.version) { report.load() }
    val current = report.question
    val selected = report.selected
    val sending = report.sending
    val hasNext = report.hasNext

    MaterialTheme(colorScheme = WorkoutColors) {
        Dialog(onDismissRequest = { if (!sending) onDismiss() }) {
            Surface(
                Modifier.fillMaxWidth().widthIn(max = 420.dp),
                shape = RoundedCornerShape(20.dp),
                color = Color(0xFF1D1D1B),
                tonalElevation = 6.dp
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                "ЖАЛОБА",
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp,
                                color = Orange
                            )
                            if (report.step > 1) {
                                Text(
                                    "Шаг ${report.step}",
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            current?.title ?: "Жалоба на тренировку",
                            fontSize = 18.sp,
                            lineHeight = 23.sp,
                            fontWeight = FontWeight.Bold
                        )
                        current?.subtitle?.let { sub ->
                            Text(
                                sub,
                                fontSize = 13.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    when {
                        report.loadError != null -> Column(Modifier.padding(20.dp)) {
                            Text(report.loadError.orEmpty(), color = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = { report.reload() }) { Text("Повторить", color = Orange) }
                        }
                        current == null -> Box(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 28.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                        }
                        else -> {
                            val question = current
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 360.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                question.choices.forEach { choice ->
                                    val isSelected = selected?.key == choice.key
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (isSelected) Orange.copy(alpha = 0.14f) else Color(0xFF262624))
                                            .border(
                                                1.dp,
                                                if (isSelected) Orange.copy(alpha = 0.65f) else Color.Transparent,
                                                RoundedCornerShape(12.dp)
                                            )
                                            .clickable(enabled = !sending) { report.choose(choice) }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            Modifier
                                                .size(20.dp)
                                                .border(
                                                    2.dp,
                                                    if (isSelected) Orange else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    CircleShape
                                                )
                                                .padding(4.dp)
                                        ) {
                                            if (isSelected) Box(Modifier.fillMaxSize().background(Orange, CircleShape))
                                        }
                                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                            Text(
                                                choice.text,
                                                fontSize = 14.sp,
                                                lineHeight = 19.sp,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                                            )
                                            val note = choice.description?.takeIf { isSelected } ?: choice.subtext
                                            if (!note.isNullOrBlank()) {
                                                Text(
                                                    note,
                                                    fontSize = 12.sp,
                                                    lineHeight = 16.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(top = 3.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (sending) {
                                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 12.dp), color = Orange)
                            }
                            report.sendError?.let { err ->
                                Text(
                                    err,
                                    color = MaterialTheme.colorScheme.error,
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            enabled = !sending,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            onClick = { if (!report.back()) onDismiss() }
                        ) { Text(if (report.step > 1) "Назад" else "Отмена") }
                        if (current != null && report.loadError == null) {
                            Spacer(Modifier.width(6.dp))
                            Button(
                                enabled = !sending && selected != null,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Orange,
                                    contentColor = Color.Black,
                                    disabledContainerColor = Orange.copy(alpha = 0.28f),
                                    disabledContentColor = Color.White.copy(alpha = 0.5f)
                                ),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                onClick = {
                                    if (hasNext) report.next()
                                    else scope.launch { if (report.send()) onSent("Жалоба отправлена") }
                                }
                            ) { Text(if (hasNext) "Далее" else "Отправить", fontWeight = FontWeight.SemiBold) }
                        }
                    }
                }
            }
        }
    }
}
