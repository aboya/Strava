package dev.stride.reader.workout

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.feed.Summary
import dev.stride.reader.library.rememberGpxExport
import dev.stride.reader.library.saveAndOpenGpx
import dev.stride.reader.map.rememberTileSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    var dialog by remember { mutableStateOf<WorkoutDialog?>(null) }
    fun notify(message: String) {
        scope.launch { snackbar.showSnackbar(message) }
    }
    val context = LocalContext.current
    val scroll = rememberLazyListState()
    var showDeviceSplits by rememberSaveable(item.id) { mutableStateOf(true) }
    var retry by retain("retry") { mutableIntStateOf(0) }
    val selections = retain("splits", attempt, retry) { SplitChoices() }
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
    val exportGpx = rememberGpxExport(::notify) {
        val currentPage = page ?: return@rememberGpxExport
        actions.exportGpx(currentPage, activity.title, context::saveAndOpenGpx)
    }
    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        actions.addMedia {
            account.activities.addMedia(activity, { existing ->
                uris.distinct().filter { uri -> existing.none { it.local == uri.toString() } }.map { context.pickedMedia(it) }
            }) { form, media, index, total ->
                snackbar.showSnackbar(localized(R.string.uploading_of, index, total))
                account.activities.sendMedia(context, activity, form, media)
            }
        }
    }
    val hasEfforts = activity.hasEfforts
    val profile = load.measured?.profile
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
    val view = WorkoutView(activity, page, load, results, hasRoute, source, demo, panes)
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
        states.Show(panes, pane) {
            WorkoutPaneContent(pane, view, timeline, demoChanges, back, ::close, retryBest, reload = { message ->
                close()
                if (!demo) attempt++
                notify(message)
            }) { changes, shoe, mediaChanged ->
                val updated = activity.edited(changes, shoe, mediaChanged)
                load.page = page?.copy(workout = updated)
                saved(updated.copy(metrics = item.metrics), changes)
                close()
                if (!demo) attempt++
            }
        }
        return
    }
    WorkoutDialogs(dialog, view, actions, { dialog = null }, {
        timeline.remove(activity)
        back()
    }, ::notify)
    BackHandler(onBack = back)
    val cfg = LocalConfiguration.current
    val landscape = isCompactLandscape(cfg)
    val contentMaxWidth = if (landscape) 860.dp else 680.dp
    val mapHeight = detailMapHeight(cfg.screenHeightDp.dp, cfg.screenWidthDp.dp)
    MaterialTheme(colorScheme = WorkoutColors) {
        Surface(Modifier.fillMaxSize()) {
            Box(contentAlignment = Alignment.BottomCenter) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    WorkoutHeader(view, !busy && !actions.busy, Modifier.widthIn(max = contentMaxWidth).heightIn(min = if (landscape) 48.dp else 52.dp),
                        back, ::notify, { dialog = it },
                        addMedia = { mediaPicker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                        refresh = { actions.refreshAchievements(activity, page) }, exportGpx = exportGpx)
                    Box(Modifier.fillMaxWidth().height(DETAIL_PROGRESS_HEIGHT.dp)) {
                        if (page == null && !failed || busy || actions.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                    }
                    LazyColumn(Modifier.widthIn(max = contentMaxWidth).fillMaxWidth(), state = scroll,
                        contentPadding = PaddingValues(bottom = 24.dp)) {
                        if (failed) item {
                            TextButton(onClick = { attempt++ }, modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.details_failed_retry))
                            }
                        }
                        item(key = "summary") {
                            Summary(activity, profile, page == null && !failed, busy, like, likers, comments, timeline.author(activity), timeline.nav::openAthlete,
                                page?.companions.orEmpty(), { index ->
                                    timeline.nav.layers += Layer.Photos(activity.photos, index, emptyMap(), activityId = activity.id)
                                }, { panes.open(WorkoutPane.Flyby) }) { panes.open(WorkoutPane.Group) }
                        }
                        measurements(view, selections, showDeviceSplits, { showDeviceSplits = !showDeviceSplits }) {
                            retry++
                            retrySection { load.loadMeasurements(activity) }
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
                            WorkoutRoute(view, Modifier.height(mapHeight)) { retrySection { load.loadRoute(activity) } }
                        }
                    }
                }
                SnackbarHost(snackbar)
            }
        }
    }
}
