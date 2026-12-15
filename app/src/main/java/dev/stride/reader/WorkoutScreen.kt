package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val WorkoutColors = darkColorScheme(surface = Color(0xFF141412), onSurface = Color.White,
    onSurfaceVariant = Color(0xFFE0E0DF), outlineVariant = Color(0xFF333332),
    primary = Orange, secondaryContainer = Color(0xFF422718))

@Composable
internal fun WorkoutMap(item: Workout, demo: Boolean, modifier: Modifier = Modifier) {
    val size = modifier.fillMaxWidth().aspectRatio(400f / 210f)
    if (demo) {
        if (item.mine) Image(painterResource(R.drawable.sample_route), "Пример маршрута", size)
        return
    }
    val url = (if (isSystemInDarkTheme()) item.darkMapUrl else null) ?: item.mapUrl ?: return
    var image by remember(url) { mutableStateOf(Workouts.cachedMap(url)) }
    LaunchedEffect(url) {
        if (image != null) return@LaunchedEffect
        try {
            image = Workouts.map(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A missing preview must not prevent reading the activity.
        }
    }
    image?.let { Image(it, "Маршрут", size, contentScale = ContentScale.Crop) }
}

internal val Workout.hasEfforts get() = sport in setOf("Бег", "Трейл", "VirtualRun", "Велосипед", "Велотренажёр")

internal data class Measurements(val profile: Profile?, val device: List<Split> = emptyList(), val error: String? = null)

internal const val DETAIL_MAP_HEIGHT = 260
internal const val DETAIL_PROGRESS_HEIGHT = 4
internal fun detailReady(measured: Measurements?, results: WorkoutResults, enriched: Boolean) =
    measured != null && !results.loading && (measured.profile?.streams == null || enriched)

// Publish one table once we know whether the device laps or the kilometre splits will be used.
internal suspend fun measurements(page: Details): Measurements {
    val activity = page.workout
    var error: String? = null
    val profile = try {
        ActivityApi.profile(activity, page.streams, keepStreams = page.segments.isNotEmpty() ||
            page.hasRoute || activity.hasEfforts || page.showLaps)
    } catch (e: CancellationException) {
        throw e
    } catch (failure: Exception) {
        error = when (failure) {
            is HttpFailure -> "HTTP ${failure.status}"
            is LoginRequired -> "Требуется вход"
            is java.io.IOException -> "Ошибка сети"
            else -> "Неизвестный формат данных"
        }
        null
    }
    val laps = if (page.showLaps && (activity.usesShoes || profile == null)) {
        try {
            ActivityApi.laps(page, profile?.streams)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    } else null
    return if (profile == null && laps != null) Measurements(laps)
        else Measurements(profile, laps?.splits.orEmpty(), error)
}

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
    expired: () -> Unit,
    back: () -> Unit,
    timeline: TimelineState,
    fresh: (Workout) -> Unit,
    saved: (Workout, Changes) -> Unit
) {
    var details by remember { mutableStateOf<Details?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf(false) }
    var showingResults by remember { mutableStateOf(false) }
    val resultsScroll = rememberLazyListState()
    var segment by remember { mutableStateOf<Segment?>(null) }
    var showingGroup by remember { mutableStateOf(false) }
    var showingFlyby by remember(item.id) { mutableStateOf(false) }
    var resultAttempt by remember { mutableIntStateOf(0) }
    val scroll = rememberLazyListState()
    var showDeviceSplits by rememberSaveable(item.id) { mutableStateOf(true) }
    var retry by remember { mutableIntStateOf(0) }
    val lapSelection = remember(item.id, attempt, retry) { SplitSelection() }
    val kmSelection = remember(item.id, attempt, retry) { SplitSelection() }
    LaunchedEffect(attempt) {
        failed = false
        try {
            details = if (demo) Details(item, item.mine, segments = if (item.mine) sampleSegments() else emptyList(),
                companions = if (item.mine)
                demoPeople.map { CompanionAthlete(it.name, it.avatar, it.id) } else emptyList(), hasRoute = item.mine)
            else ActivityApi.details(item).also { fresh(it.workout) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            failed = true
        }
    }

    val activity = details?.workout?.copy(kudos = item.kudos, comments = item.comments, liked = item.liked,
        canLike = item.canLike, thread = item.thread) ?: item
    val hasEfforts = activity.hasEfforts
    val page = details
    var measured by remember(page?.streams, page != null, retry) { mutableStateOf<Measurements?>(null) }
    LaunchedEffect(page?.streams, page != null, retry) {
        if (page == null) return@LaunchedEffect
        measured = if (demo) {
            val data = if (item.mine) sampleProfile() else null
            Measurements(data, data?.let { sampleLaps(it) }.orEmpty())
        } else measurements(page)
    }
    val profile = measured?.profile
    val deviceSplits = measured?.device.orEmpty()
    var route by remember(page?.workout?.id) { mutableStateOf<Route?>(null) }
    var routeFailed by remember { mutableStateOf(false) }
    var routeAttempt by remember { mutableIntStateOf(0) }
    var fullMap by remember { mutableStateOf(mapFirst) }
    // Opened from the map in the feed: going back from the map returns to the feed.
    var direct by remember { mutableStateOf(mapFirst) }
    LaunchedEffect(page?.hasRoute, page?.streams, routeAttempt) {
        if (page == null || !page.hasRoute || demo || route != null) return@LaunchedEffect
        routeFailed = false
        try {
            route = ActivityApi.route(page)
            routeFailed = route == null
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            routeFailed = true
        }
    }
    var rawResults by remember(page?.streams, page != null, resultAttempt) {
        val best = if (demo && item.mine) listOf(ResultRow("1K", "2:44    2:45 /km", range = 442..492)) else emptyList()
        mutableStateOf(WorkoutResults(best, page?.segments.orEmpty(), if (activity.challenge != null) 1 else 0,
            loading = hasEfforts && !demo && page != null))
    }
    LaunchedEffect(page?.streams, page != null, resultAttempt) {
        if (page == null || !rawResults.loading) return@LaunchedEffect
        rawResults = try {
            rawResults.copy(best = ActivityApi.bestEfforts(page), loading = false)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            expired()
            return@LaunchedEffect
        } catch (_: Exception) {
            rawResults.copy(loading = false, failed = true)
        }
    }
    val streams = profile?.streams
    val loaded = rawResults
    var enriched by remember(loaded, streams) { mutableStateOf<WorkoutResults?>(null) }
    LaunchedEffect(loaded, streams) {
        if (streams != null && !loaded.loading) enriched = withContext(Dispatchers.Default) {
            loaded.copy(segments = loaded.segments.map { it.withMeasurements(streams) },
                best = loaded.best.map { it.withMeasurements(streams) })
        }
    }
    val results = enriched ?: loaded
    val ready = detailReady(measured, loaded, enriched != null)
    val source = if (route != null) rememberTileSource() else null
    val mapReady = demo && page?.hasRoute == true || source != null
    val mapMissing = failed || page != null && (!page.hasRoute || routeFailed)
    // Without a track the activity opened from its map shows the details instead.
    LaunchedEffect(mapMissing, mapReady) {
        if (mapMissing && !mapReady) {
            fullMap = false
            direct = false
        }
    }
    if (fullMap && !(mapMissing && !mapReady)) {
        BackHandler { if (direct) back() else fullMap = false }
        // No header: the map takes the whole screen and the system back gesture closes it.
        Overlay {
            if (mapReady) RouteTracks(route, source, profile, activity.usesShoes)
            else Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Orange, strokeWidth = 3.dp)
            }
        }
        return
    }
    if (showingFlyby) {
        FlybyScreen(activity, timeline) { showingFlyby = false }
        return
    }
    if (showingGroup) {
        CompanionList(page?.companions.orEmpty(), timeline::openAthlete) { showingGroup = false }
        return
    }
    val selected = segment
    if (selected != null && page != null) {
        SegmentScreens(selected, page, profile, route, timeline, expired) { segment = null }
        return
    }
    if (showingResults) {
        MaterialTheme(colorScheme = WorkoutColors) {
            ResultsScreen(results, { resultAttempt++ }, { segment = it }, resultsScroll) { showingResults = false }
        }
        return
    }
    if (editing) {
        WorkoutEditor(activity, demo, demoChanges, expired, { editing = false }) { changes, shoe ->
            val updated = activity.copy(
                title = changes.name.trim(), description = changes.description,
                sport = FeedParser.sports[changes.sport] ?: changes.sport,
                gear = if (changes.sport in shoeSports) shoe ?: activity.gear else if (activity.usesShoes) "" else activity.gear
            )
            details = page?.copy(workout = updated)
            saved(updated.copy(metrics = item.metrics), changes)
            editing = false
            if (!demo) attempt++
        }
        return
    }
    BackHandler(onBack = back)
    val dark = WorkoutColors
    MaterialTheme(colorScheme = dark) {
        Surface(Modifier.fillMaxSize()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().heightIn(min = 52.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    BackButton(back)
                    Text(activity.sport, fontWeight = FontWeight.Bold, fontSize = 19.sp,
                        modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (details?.editable == true) {
                        IconButton(enabled = !busy, onClick = { editing = true }) { Icon(Icons.Default.Edit, "Редактировать") }
                    }
                }
                Box(Modifier.fillMaxWidth().height(DETAIL_PROGRESS_HEIGHT.dp)) {
                    if (details == null && !failed || busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                }
                LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxWidth(), state = scroll,
                    contentPadding = PaddingValues(bottom = 24.dp)) {
                    if (failed) item {
                        TextButton(onClick = { attempt++ }, modifier = Modifier.fillMaxWidth()) {
                            Text("Не удалось обновить детали. Повторить")
                        }
                    }
                    item(key = "summary") {
                        Summary(activity, profile, page == null && !failed, busy, like, likers, comments, timeline.author(activity), timeline::openAthlete,
                            page?.companions.orEmpty(), { index ->
                                timeline.layers += Layer.Photos(activity.photos, index, emptyMap())
                            }, { showingFlyby = true }) { showingGroup = true }
                    }
                    // Lap means replace the streams without a notice.
                    val failure = measured?.error
                    if (failure == "HTTP 403") item {
                        Text("Strava не предоставила доступ к измерениям этой тренировки.",
                            Modifier.padding(16.dp), fontSize = 14.sp, color = dark.onSurfaceVariant)
                    } else if (failure != null) item {
                        TextButton(onClick = { retry++ }, modifier = Modifier.fillMaxWidth()) {
                            Text("Графики · $failure. Повторить")
                        }
                    }
                    val data = profile
                    if (data != null) {
                        val onFoot = activity.usesShoes
                        if (onFoot && (data.splits.isNotEmpty() || deviceSplits.isNotEmpty())) item(key = "splits") {
                            val canSwitch = data.splits.isNotEmpty() && deviceSplits.isNotEmpty()
                            val useDevice = deviceSplits.isNotEmpty() && (showDeviceSplits || data.splits.isEmpty())
                            val byLap = data.byLap || useDevice
                            Section {
                                Splits(if (useDevice) deviceSplits else data.splits, byLap, canSwitch,
                                    if (byLap) lapSelection else kmSelection) { showDeviceSplits = !showDeviceSplits }
                            }
                        }
                        if (data.heart.isNotEmpty()) item(key = "heart") { Section { Graph(data, Channel.HEART) } }
                        if (data.power.isNotEmpty()) item(key = "power") { Section { Graph(data, Channel.POWER) } }
                        if (onFoot && data.pace.isNotEmpty()) item(key = "pace") { Section { Graph(data, Channel.PACE) } }
                    }
                    if (page != null && !ready) {
                        item(key = "loading") {
                            Box(Modifier.fillMaxWidth().height(100.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
                            }
                        }
                        return@LazyColumn
                    }
                    if (page != null && (hasEfforts || results.segments.isNotEmpty() || results.challenges > 0)) {
                        item(key = "results") {
                            ResultsSummary(results, { resultAttempt++ }, { segment = it }) { showingResults = true }
                        }
                    }
                    if (page?.hasRoute == true) item(key = "route") {
                        Box(Modifier.fillMaxWidth().height(DETAIL_MAP_HEIGHT.dp), contentAlignment = Alignment.Center) {
                            when {
                                demo || source != null -> RouteMap(route, source, { fullMap = true }, Modifier.fillMaxSize())
                                routeFailed -> {
                                    WorkoutMap(activity, demo)
                                    Button(onClick = { routeAttempt++ }, modifier = Modifier.align(Alignment.BottomCenter)) {
                                        Text("Трек недоступен · Повторить")
                                    }
                                }
                                else -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                            }
                        }
                    }
                }
            }
        }
    }
}

private val visibilityNames = mapOf(
    "everyone" to "Все", "followers_only" to "Подписчики", "only_me" to "Только я"
)
private val tagNames = mapOf(
    "Race" to "Соревнование", "Workout" to "Тренировка", "LongRun" to "Длинный бег",
    "Commute" to "Поездка на работу", "Recovery" to "Восстановление", "WithPet" to "С питомцем",
    "WithKid" to "С ребёнком", "ForACause" to "Благотворительность", "Competition" to "Гонка"
)

private fun demoForm(item: Workout, previous: Changes?): EditForm {
    val sports = FeedParser.sports.keys.toList()
    val initial = previous ?: Changes(item.title, item.description, "", "only_me", null, emptySet(),
        FeedParser.sports.entries.firstOrNull { it.value == item.sport }?.key ?: "Workout", shoeId = "")
    return EditForm(initial, visibilityNames.keys.toList(), sports,
        listOf("Race", "Workout", "Recovery").map { Tag(it, sports.toSet()) }, emptyList(),
        mapOf("" to "Не указаны", "1" to "Tempo 2", "2" to "Trail 5"))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkoutEditor(
    item: Workout, demo: Boolean, previous: Changes?, expired: () -> Unit,
    close: () -> Unit, saved: (Changes, String?) -> Unit
) {
    val scope = rememberCoroutineScope()
    var request by remember { mutableIntStateOf(0) }
    var form by remember { mutableStateOf<EditForm?>(null) }
    var draft by remember { mutableStateOf<Changes?>(null) }
    var saving by remember { mutableStateOf(false) }
    var discard by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(request) {
        error = null
        try {
            val result = if (demo) demoForm(item, previous) else ActivityApi.editor(item)
            form = result
            draft = result.initial
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            error = "Не удалось открыть форму редактирования."
        }
    }
    val data = form
    val value = draft
    val changed = value != data?.initial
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
    Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            BackButton(::leave)
            Text("Изменить", fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(enabled = changed && !saving && !value?.name.isNullOrBlank(), onClick = {
                if (saving || data == null || value == null) return@TextButton
                saving = true
                error = null
                scope.launch {
                    try {
                        if (!demo) ActivityApi.save(item, data, value)
                        saved(value, value.shoeId?.let { if (it.isEmpty()) "" else data.shoes[it] })
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: LoginRequired) {
                        error = "Сессия истекла. Скопируйте изменения перед повторным входом."
                    } catch (_: Exception) {
                        error = "Strava не подтвердила сохранение. Проверьте подключение и повторите."
                    } finally {
                        saving = false
                    }
                }
            }) { Text("Сохранить", fontWeight = FontWeight.Bold) }
        }
        HorizontalDivider()
        if (saving || data == null && error == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            if (data == null) TextButton(onClick = { request++ }) { Text("Повторить") }
        }
        if (data == null || value == null) return@Column
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (demo) Text("Пример. Изменения видны только в демоленте.", fontSize = 14.sp)
            CompactTextField(value.name, { draft = value.copy(name = it) }, "Название",
                enabled = !saving, isError = value.name.isBlank())
            CompactTextField(value.description, { draft = value.copy(description = it) }, "Описание",
                enabled = !saving, minLines = 3, maxLines = Int.MAX_VALUE)
            Choice("Вид спорта", value.sport, data.sports, FeedParser.sports, !saving) { sport ->
                draft = value.copy(sport = sport, tags = value.tags.filterTo(mutableSetOf()) { tag ->
                    data.tags.any { it.value == tag && sport in it.sports }
                })
            }
            if (value.sport in shoeSports) {
                val choices = data.shoes
                if (choices.keys.any { it.isNotBlank() }) {
                    Choice("Кроссовки", value.shoeId.orEmpty(), choices.keys.toList(), choices, !saving) {
                        draft = value.copy(shoeId = it)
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
                                error = "Не удалось открыть снаряжение Strava."
                            }
                        }) { Text("Открыть снаряжение в Strava") }
                    }
                }
            }
            Choice("Кто видит тренировку", value.visibility, data.audiences, visibilityNames, !saving) {
                draft = value.copy(visibility = it)
            }
            val tags = data.tags.filter { value.sport in it.sports }
            if (tags.isNotEmpty()) {
                Text("Метки", fontWeight = FontWeight.Bold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((tag) in tags) {
                        val checked = tag in value.tags
                        FilterChip(selected = checked, enabled = !saving, onClick = {
                            draft = value.copy(tags = if (checked) value.tags - tag else value.tags + tag)
                        }, label = { Text(tagNames[tag] ?: tag) })
                    }
                }
            }
            Choice("Оценка усилий", value.effort?.toString().orEmpty(),
                listOf("") + (1..10).map { it.toString() }, mapOf("" to "Не указана"), !saving) {
                draft = value.copy(effort = it.toIntOrNull())
            }
            Column {
                CompactTextField(value.note, { draft = value.copy(note = it) }, "Личная заметка",
                    enabled = !saving, minLines = 2, maxLines = Int.MAX_VALUE)
                Text("Видна только вам", style = MaterialTheme.typography.bodySmall)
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
