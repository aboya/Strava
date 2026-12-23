package dev.stride.reader.segment

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.library.GpxButton
import dev.stride.reader.map.RouteMap
import dev.stride.reader.map.rememberTileSource
import dev.stride.reader.workout.ResultBadge
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

internal val recordGold = Color(0xFFFFBC19)
internal val boardFilters = listOf(BoardFilter.ALL, BoardFilter.MEN, BoardFilter.WOMEN)
private enum class SegmentView(@StringRes private val titleText: Int) {
    DETAIL(R.string.segment_tab), ANALYSIS(R.string.analyze_effort), HISTORY(R.string.your_results), LEADERS(R.string.leaderboards), MAP(R.string.segment_tab),
    PICK(R.string.attempt_choice), REPLAY(R.string.analyze_effort);

    val title get() = localized(titleText)
}

internal class SegmentBoard {
    var rows by mutableStateOf(emptyList<SegmentEffort>())
    var more by mutableStateOf(true)
    var loading by mutableStateOf(false)
    var failure by mutableStateOf<Failure?>(null)
    val failed get() = failure != null
    var total by mutableStateOf<Int?>(null)
    var personalRank by mutableStateOf<Int?>(null)
    var record by mutableStateOf<SegmentEffort?>(null)
    val incomplete get() = !more && (total ?: rows.size) > rows.size
    var request by mutableIntStateOf(1)
    var page = 1

    suspend fun load(all: Boolean, fetch: suspend (Int) -> SegmentPage) {
        loading = true
        failure = null
        try {
            guarded {
                while (more) {
                    val next = fetch(page)
                    val combined = (rows + next.rows).distinctBy { it.id }
                    total = next.total ?: total
                    personalRank = next.personalRank ?: personalRank
                    record = next.record ?: record
                    val added = combined.size > rows.size
                    rows = combined
                    more = next.more && added && combined.size < (total ?: Int.MAX_VALUE)
                    page++
                    if (!all) break
                }
            }.onFailure { error ->
                if (error !is LoginRequired) failure = Failure.of(error)
            }
        } finally {
            loading = false
        }
    }
}

@Composable
internal fun BoardStatus(board: SegmentBoard, empty: Boolean, shown: Int = board.rows.size) {
    when {
        board.loading -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        board.failed -> RetryButton(stringResource(R.string.results_partial_failed), board.failure, Modifier.fillMaxWidth()) {
            board.request++
        }
        board.incomplete && shown < (board.total ?: 0) ->
            Text(stringResource(R.string.results_provided, shown, board.total ?: shown), Modifier.padding(16.dp),
                fontSize = 13.sp, color = Color.LightGray)
        empty && !board.more -> Text(stringResource(R.string.results_empty), Modifier.padding(16.dp))
    }
}

@Composable
internal fun SegmentScreens(segment: Segment, page: ActivityPage, profile: Profile?, route: Route?, timeline: TimelineState,
                            comparison: Layer.Comparison? = null, close: () -> Unit) {
    val account = LocalAccount.current
    val demo = timeline.demo
    var screen by retain("segment.screen") { mutableStateOf(if (comparison == null) SegmentView.DETAIL else SegmentView.ANALYSIS) }
    var analysisReturn by retain("segment.analysisReturn") { mutableStateOf(SegmentView.DETAIL) }
    var filter by retain("segment.filter") { mutableStateOf(BoardFilter.ALL) }
    val scroll = rememberScrollState()
    var overview by retain("segment.overview") { mutableStateOf<SegmentOverview?>(null) }
    val activity = page.workout
    val current = segment.effort
    val path = overview?.route ?: remember(route, current.range) { current.range?.let { route?.section(it) } }
    val tiles = if (path != null) rememberTileSource() else null
    val trace = remember(profile, current.range) { profile?.streams?.section(current.range) }
    val attempt = remember(trace, current, activity.id, activity.date) {
        current.copy(activityId = activity.id ?: current.activityId, date = current.date.ifBlank { activity.date },
            pulse = current.pulse ?: trace?.pulse, watts = current.watts ?: trace?.watts?.takeUnless { trace.estimated })
    }
    val history = retain("segment.history") { SegmentBoard() }
    var needHistory by retain("segment.needHistory") { mutableStateOf(comparison == null) }
    LoadOnce("segment.history", history.request, needHistory) {
        if (!demo && overview == null) {
            try {
                overview = account.segments.overview(segment)
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                return@LoadOnce
            } catch (_: Exception) {
                // The workout still has a segment map, metrics and a personal results table.
            }
        }
        if (!needHistory) return@LoadOnce
        history.load(true) { index ->
            if (demo) sampleBoard(BoardFilter.MINE, attempt)
            else account.segments.personalPage(page, segment, overview, index)
        }
    }
    val rows = remember(history.rows, attempt, overview) {
        val own = if (activity.mine) page.segments.mapNotNull { row ->
            row.segment?.takeIf { it.id == segment.id }?.effort?.copy(activityId = activity.id)
        } else emptyList()
        val available = history.rows + own + overview?.recent.orEmpty() + listOfNotNull(overview?.record)
        personalResults(available, attempt, activity.mine)
    }
    val selected = rows.find { it.id == attempt.id } ?: attempt
    val best = overview?.record ?: rows.minByOrNull { it.seconds }
    val count = overview?.count ?: history.total
    val prior = remember(rows, selected) { previousBest(rows, selected) }
    val confirmed = prior?.id == overview?.record?.id || !history.incomplete || rows.size >= (count ?: Int.MAX_VALUE)
    val analysis = retain("segment.analysis") { AnalysisState().apply { order = comparison?.attempts } }
    var pickTab by retain("segment.pickTab") { mutableIntStateOf(0) }
    var pickFilter by retain("segment.pickFilter") { mutableStateOf(BoardFilter.ALL) }
    val slots = analysis.attempts(selected, prior?.takeIf { !history.more })
    val viewer = overview?.viewer ?: timeline.store.ownerId ?: activity.athleteId?.takeIf { activity.mine }
    fun attempt(row: SegmentEffort): Attempt {
        val person = row.person
        val mine = when {
            row.id == selected.id -> activity.mine
            row.id == comparison?.personalId -> true
            person != null -> person.id == viewer
            else -> comparison == null || row !in comparison.attempts
        }
        // Own attempts are named by their workout. Another workout page arrives with its trace.
        val loaded = if (row.id == selected.id) activity else analysis.pages[row.id]?.workout
        val title = loaded?.title
        val label = when {
            !mine && comparison != null && person != null -> person.name
            (mine || row.id == selected.id) && !title.isNullOrBlank() -> title
            row.id == selected.id -> localized(R.string.chosen_effort)
            row.id == prior?.id && mine -> if (confirmed) localized(R.string.previous_best) else localized(R.string.best_earlier)
            !mine && person != null -> person.name
            else -> localized(R.string.your_attempt)
        }
        val (name, avatar) = when {
            person != null -> person.name to person.avatar
            row.id == selected.id || activity.mine -> activity.author to activity.avatar
            else -> localized(R.string.tab_you) to null
        }
        val record = mine && (row.id == comparison?.personalId ||
            row.id == best?.id && (overview?.record != null || !history.more))
        // Leaderboards usually omit the picture. The athlete or workout page fills it in.
        val picture = avatar ?: person?.let { account.avatars[it.id]?.ifEmpty { null } } ?: loaded?.avatar
        return Attempt(row, label, name, picture, mine, record)
    }
    fun pick(row: SegmentEffort) {
        val list = slots.toMutableList()
        val index = analysis.replacing
        if (list.none { it.id == row.id }) {
            if (index < list.size) list[index] = row else if (list.size < MAX_ATTEMPTS) list += row
        }
        analysis.order = list
        screen = SegmentView.ANALYSIS
    }
    val snackbar = retain("segment.snackbar") { SnackbarHostState() }
    val scope = screenScope()
    var opening by retain("segment.opening") { mutableStateOf(false) }
    fun open(row: SegmentEffort, personal: Boolean = screen == SegmentView.HISTORY) {
        if (opening) return
        scope.launch {
            opening = true
            try {
                guarded {
                    val id = account.segments.effortActivity(row)
                    val target = row.workout(id, activity.sport, personal)
                    timeline.nav.openLinkedWorkout(when {
                        id == activity.id || demo && id == selected.activityId -> activity
                        demo -> target.copy(title = "Круг по парку", metrics = listOf(Metric(localized(R.string.time), row.time),
                            Metric(localized(R.string.pace), row.pace), Metric(localized(R.string.distance), segment.distance)))
                        else -> target
                    })
                }.onFailure { failure ->
                    if (failure !is LoginRequired) {
                        snackbar.showSnackbar(localized(R.string.workout_open_error, Failure.of(failure).message))
                    }
                }
            } finally {
                opening = false
            }
        }
    }
    fun back() {
        when (screen) {
            SegmentView.DETAIL -> close()
            SegmentView.ANALYSIS -> if (comparison != null) close() else screen = analysisReturn
            SegmentView.PICK, SegmentView.REPLAY -> screen = SegmentView.ANALYSIS
            else -> screen = SegmentView.DETAIL
        }
    }
    BackHandler { back() }
    if (screen == SegmentView.REPLAY && path != null) {
        // Own attempts from the history follow the compared ones in the side list.
        val own = rows.filter { row -> attempt(row).mine }
        AttemptReplay(segment.id, page, activity.sport, analysis, slots.map(::attempt), own.map(::attempt), tiles,
            ::back) { open(it.effort, it.mine) }
        return
    }
    Overlay {
        val context = LocalContext.current
        TopBar(screen.title, ::back) {
            if (screen == SegmentView.ANALYSIS && !demo) {
                EffortExportButton(segment, slots, page, analysis, snackbar)
            }
            if (screen == SegmentView.DETAIL && !demo) IconButton(onClick = {
                val intent = Intent(Intent.ACTION_SEND).setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, "$ORIGIN/segments/${segment.id}")
                context.startActivity(Intent.createChooser(intent, null))
            }) { Icon(Icons.Default.Share, stringResource(R.string.share_segment)) }
        }
        if (opening) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        val landscape = isCompactLandscape(LocalConfiguration.current)
        Box(Modifier.widthIn(max = if (landscape) 860.dp else 680.dp).fillMaxSize()) {
            when (screen) {
                SegmentView.DETAIL -> {
                    @Composable
                    fun SegmentDetailMap(mapModifier: Modifier) {
                        Box(mapModifier) {
                            if (demo || path != null && tiles != null) {
                                RouteMap(path, tiles, { screen = SegmentView.MAP }, Modifier.fillMaxSize())
                            } else SegmentMap(segment.map, Modifier.fillMaxSize())
                            overview?.stars?.let { count ->
                                val initial = overview?.starred
                                val active = LocalSegmentStars.current.value(segment.id, initial)
                                val delta = if (initial == null || initial == active) 0 else if (active == true) 1 else -1
                                Row(Modifier.align(Alignment.BottomStart).padding(start = 12.dp, bottom = 40.dp)
                                    .background(Color.Black.copy(alpha = .8f), androidx.compose.foundation.shape.RoundedCornerShape(8.dp))
                                    .padding(horizontal = 6.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Default.Star, stringResource(R.string.starred_by), Modifier.size(22.dp), tint = Orange)
                                    Text((count + delta).coerceAtLeast(0).toString(), Modifier.padding(start = 4.dp), fontSize = 12.sp)
                                }
                            }
                        }
                    }

                    @Composable
                    fun SegmentDetailDetails() {
                        SegmentInfo(overview?.segment ?: segment, activity, trace,
                            overview?.starred ?: page.segments.firstOrNull { it.segment?.id == segment.id }?.starred)
                        HorizontalDivider(thickness = 4.dp, color = Color.Black)
                        Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            SegmentSymbol(false)
                            Column(Modifier.weight(1f).padding(start = 8.dp)) {
                                Text(selected.time, fontSize = 16.sp)
                                Text(selected.day, fontSize = 12.sp, lineHeight = 16.sp)
                            }
                            ResultBadge(ResultRow("", "", rank = 1), personalRecord = true)
                            Column(Modifier.weight(1.3f)) {
                                Text(if (history.more && overview?.record == null) stringResource(R.string.best_loaded) else "Personal Record", fontSize = 15.sp)
                                Text(best?.let { listOf(it.time, it.day).filter(String::isNotBlank).joinToString(" · ") } ?: "—",
                                    fontSize = 12.sp, lineHeight = 16.sp)
                            }
                        }
                        val estimate = trace?.watts?.takeIf { trace.estimated && selected.watts == null }
                        val stats = listOfNotNull(selected.stats().ifBlank { null }, estimate?.let { "≈ $it W" }).joinToString(", ")
                        SegmentLink("Analyze Effort", stats, true) {
                            analysisReturn = SegmentView.DETAIL
                            screen = SegmentView.ANALYSIS
                        }
                        val efforts = count?.coerceAtLeast(rows.size)?.toString() ?: "${rows.size}${if (history.more) "+" else ""}"
                        SegmentLink("Your Results", "$efforts Efforts", false) {
                            screen = SegmentView.HISTORY
                        }
                        if (!history.incomplete) BoardStatus(history, false)
                        HorizontalDivider(thickness = 4.dp, color = Color.Black)
                        Text("All Leaderboards", Modifier.fillMaxWidth().clickable {
                            filter = BoardFilter.ALL
                            screen = SegmentView.LEADERS
                        }.padding(16.dp), fontWeight = FontWeight.Bold, fontSize = 21.sp)
                        boardFilters.forEach { choice ->
                            Row(Modifier.fillMaxWidth().clickable {
                                filter = choice
                                screen = SegmentView.LEADERS
                            }.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text(when (choice) {
                                    BoardFilter.MEN -> "All-Time (Men)"
                                    BoardFilter.WOMEN -> "All-Time (Women)"
                                    else -> "All-Time"
                                }, Modifier.weight(1f))
                                Chevron()
                            }
                        }
                        Spacer(Modifier.height(20.dp))
                    }

                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val mapWidth = minOf(maxWidth * 0.44f, 360.dp)
                        if (isCompactLandscape(maxWidth, maxHeight)) {
                            Row(Modifier.fillMaxSize()) {
                                SegmentDetailMap(Modifier.width(mapWidth).fillMaxHeight())
                                VerticalDivider(color = Color.Black)
                                Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(scroll)) {
                                    SegmentDetailDetails()
                                }
                            }
                        } else {
                            Column(Modifier.fillMaxWidth().verticalScroll(scroll)) {
                                SegmentDetailMap(Modifier.fillMaxWidth().aspectRatio(1.5f))
                                SegmentDetailDetails()
                            }
                        }
                    }
                }
                SegmentView.MAP -> RouteMap(path, tiles, null, Modifier.fillMaxSize(), rotatable = true)
                SegmentView.ANALYSIS -> SegmentAnalysis(analysis, slots.map(::attempt), selected, trace, !history.more,
                    history, page, profile, path, tiles, demo, segment.id,
                    replace = { index ->
                        needHistory = true
                        analysis.replacing = index
                        pickTab = if (slots.getOrNull(index)?.let(::attempt)?.mine == false) 1 else 0
                        screen = SegmentView.PICK
                    },
                    reorder = { analysis.order = it },
                    remove = { row -> if (slots.size > 2) analysis.order = slots.filter { it.id != row.id } },
                    open = { open(it.effort, it.mine) },
                    expand = if (demo || path == null || tiles == null) null else ({
                        needHistory = true
                        screen = SegmentView.REPLAY
                    }))
                SegmentView.PICK -> Column(Modifier.fillMaxSize()) {
                    TabRow(pickTab) {
                        listOf(stringResource(R.string.my_attempts), stringResource(R.string.leaders)).forEachIndexed { index, title ->
                            Tab(pickTab == index, onClick = { pickTab = index }, text = { Text(title, maxLines = 1) },
                                selectedContentColor = Orange, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                    if (pickTab == 0) SegmentHistory(rows, slots.getOrNull(analysis.replacing)?.id.orEmpty(), best?.id,
                        history, ::pick)
                    else Leaderboards(page, overview?.segment ?: segment, pickFilter, { pickFilter = it },
                        timeline, ::pick, viewer, overview?.record ?: best?.takeIf { !history.more })
                }
                // The replay needs the segment path. Without it the analysis stays open.
                SegmentView.REPLAY -> LaunchedEffect(Unit) { screen = SegmentView.ANALYSIS }
                SegmentView.HISTORY -> SegmentHistory(rows, current.id, best?.id, history, { open(it) }) { chosen ->
                    analysis.order = chosen
                    analysisReturn = SegmentView.HISTORY
                    screen = SegmentView.ANALYSIS
                }
                SegmentView.LEADERS -> Leaderboards(page, overview?.segment ?: segment, filter, { filter = it },
                    timeline, { open(it, viewer != null && it.person?.id == viewer) }, viewer,
                    overview?.record ?: best?.takeIf { !history.more })
            }
            SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun EffortExportButton(segment: Segment, slots: List<SegmentEffort>, page: ActivityPage, analysis: AnalysisState,
                               snackbar: SnackbarHostState) {
    val account = LocalAccount.current
    val scope = rememberCoroutineScope()
    GpxButton(segment.name, stringResource(R.string.first_attempt_track_failed),
        { scope.launch { snackbar.showSnackbar(it) } }, enabled = slots.isNotEmpty()) {
        val first = slots.first()
        account.activities.effortGpx(segment.id, first, analysis.pages[first.id] ?: page)
    }
}

@Composable
private fun SegmentMap(url: String?, modifier: Modifier) {
    var attempt by remember { mutableIntStateOf(0) }
    var failed by remember(url) { mutableStateOf(false) }
    var image by remember(url) { mutableStateOf(url?.let(Images::cachedMap)) }
    LaunchedEffect(url, attempt) {
        if (url == null || image != null) return@LaunchedEffect
        failed = false
        try {
            image = Images.map(url)
            failed = image == null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    Box(modifier.background(Color(0xFF232322)), contentAlignment = Alignment.Center) {
        val bitmap = image
        when {
            bitmap != null -> Image(bitmap, stringResource(R.string.segment_map), Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            url == null -> Text(stringResource(R.string.segment_map_unavailable), color = Color.LightGray)
            failed -> TextButton({ attempt++ }) { Text(stringResource(R.string.map_reload)) }
            else -> CircularProgressIndicator()
        }
    }
}

@Composable
private fun SegmentInfo(segment: Segment, activity: Workout, trace: SegmentTrace?, starred: Boolean?) {
    Column(Modifier.padding(16.dp)) {
        Text("Segment", fontSize = 14.sp, color = Color.LightGray)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(segment.name, Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold, lineHeight = 27.sp)
            SegmentStar(segment.id, starred)
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Column {
                SegmentMetricLabel("Sport")
                Icon(painterResource(if (activity.usesShoes) R.drawable.ic_shoe else sportIcon(activity.sport)),
                    activity.sport, Modifier.size(24.dp))
            }
            val distance = segment.distance.ifBlank { trace?.meters?.toInt()?.let { "$it m" }.orEmpty() }
            for ((label, value) in listOf("Distance" to distance, "Elevation Gain" to segment.gain, "Grade" to segment.grade)) {
                Column(Modifier.weight(if (label == "Elevation Gain") 1.25f else 1f)) {
                    SegmentMetricLabel(label)
                    Text(value.ifBlank { "—" }, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}

@Composable
private fun SegmentMetricLabel(label: String) {
    Text(label, fontSize = 11.sp, color = Color.LightGray, lineHeight = 16.sp)
}

@Composable
internal fun Chevron() {
    Canvas(Modifier.size(16.dp)) {
        val u = size.width / 16
        drawPath(Path().apply { moveTo(5*u, 2*u); lineTo(11*u, 8*u); lineTo(5*u, 14*u) },
            Color.LightGray, style = Stroke(1.2.dp.toPx()))
    }
}

@Composable
private fun SegmentSymbol(wave: Boolean) {
    Canvas(Modifier.size(26.dp)) {
        val u = size.width / 24
        val stroke = Stroke(1.7.dp.toPx())
        if (wave) {
            drawPath(Path().apply {
                moveTo(u, 9*u); lineTo(6*u, 9*u); lineTo(10*u, 3*u); lineTo(14*u, 14*u)
                lineTo(17*u, 9*u); lineTo(23*u, 9*u)
                moveTo(u, 15*u); lineTo(7*u, 15*u); lineTo(11*u, 21*u); lineTo(15*u, 16*u); lineTo(23*u, 16*u)
            }, Color.White, style = stroke)
        } else {
            drawCircle(Color.White, 10*u, style = stroke)
            drawLine(Color.White, center, Offset(12*u, 5*u), stroke.width)
            drawLine(Color.White, center, Offset(17*u, 16*u), stroke.width)
        }
    }
}

@Composable
private fun SegmentLink(title: String, subtitle: String, analysis: Boolean, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (analysis) SegmentSymbol(true) else Canvas(Modifier.size(26.dp)) {
            drawRect(Color.White, style = Stroke(1.5.dp.toPx()))
            for (i in 1..3) drawLine(Color.White, Offset(size.width * .15f, size.height * i / 4),
                Offset(size.width * .85f, size.height * i / 4), 1.5.dp.toPx())
        }
        Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
            Text(title, fontWeight = FontWeight.Bold, fontSize = 15.sp)
            if (subtitle.isNotBlank()) Text(subtitle, fontSize = 13.sp, lineHeight = 18.sp)
        }
        Chevron()
    }
}
