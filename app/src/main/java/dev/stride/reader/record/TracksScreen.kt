package dev.stride.reader.record

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.Orange
import dev.stride.reader.Profile
import dev.stride.reader.R
import dev.stride.reader.Route
import dev.stride.reader.Tab
import dev.stride.reader.TimelineState
import dev.stride.reader.TopBar
import dev.stride.reader.activity.ActivityEditorStreams
import dev.stride.reader.geoPoint
import dev.stride.reader.localized
import dev.stride.reader.map.HighlightBlue
import dev.stride.reader.map.RouteTracks
import dev.stride.reader.map.TrackCharts
import dev.stride.reader.map.rememberTileSource
import dev.stride.reader.screenScope
import dev.stride.reader.upload.UploadUiState
import dev.stride.reader.workout.CropContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun TracksScreen(timeline: TimelineState) {
    val context = LocalContext.current
    val scope = screenScope()
    val onBack = timeline.nav::pop
    var files by remember { mutableStateOf<List<FitFileRef>>(emptyList()) }
    var loadingList by remember { mutableStateOf(true) }
    var selectedRef by remember { mutableStateOf<FitFileRef?>(null) }
    var selectedSummary by remember { mutableStateOf<FitSummary?>(null) }
    var selectedProfile by remember { mutableStateOf<Profile?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    var resumeTarget by remember { mutableStateOf<FitFileRef?>(null) }
    // The crop form over a finished track; its summary is frozen while the form is open.
    var cropRef by remember { mutableStateOf<FitFileRef?>(null) }
    var cropSummary by remember { mutableStateOf<FitSummary?>(null) }
    var cropSaving by remember { mutableStateOf(false) }
    var cropError by remember { mutableStateOf<String?>(null) }
    val recordingState by TrackRecorder.state.collectAsState()
    val shown = files.filter { it.uploadKey !in timeline.trackDeletion.hidden }
    val deletion = remember(context) {
        val app = context.applicationContext
        object : TrackDeletion.Files {
            override suspend fun busy(ref: FitFileRef) = TrackRecorder.uses(app, ref)
            override suspend fun delete(ref: FitFileRef) = TrackRecorder.delete(app, ref)
        }
    }
    fun startUpload(ref: FitFileRef) = timeline.uploads.start(ref.uploadFile(context))

    LaunchedEffect(Unit) {
        loadingList = true
        files = withContext(Dispatchers.IO) { FitStorage.listFiles(context, limit = 100) }
        loadingList = false
    }

    LaunchedEffect(selectedRef) {
        val ref = selectedRef ?: run {
            selectedSummary = null
            selectedProfile = null
            loadError = null
            return@LaunchedEffect
        }
        loadError = null
        selectedSummary = null
        selectedProfile = null
        runCatching {
            withContext(Dispatchers.IO) {
                FitStorage.openForAppend(context, ref).use { handle ->
                    FitReader.read(handle.channel, ref.displayName)
                }
            }
        }.onSuccess { summary ->
            selectedSummary = summary
            // The map does not wait for the charts.
            selectedProfile = withContext(Dispatchers.Default) { summary.profile() }
        }.onFailure { err ->
            if (err is CancellationException) throw err
            loadError = err.message ?: localized(R.string.fit_read_failed)
        }
    }

    BackHandler {
        when {
            cropRef != null -> { if (!cropSaving) cropRef = null }
            selectedRef != null -> selectedRef = null
            else -> onBack()
        }
    }

    resumeTarget?.let { ref ->
        AlertDialog(
            onDismissRequest = { resumeTarget = null },
            title = { Text(stringResource(R.string.resume_recording)) },
            text = { Text(stringResource(R.string.resume_recording_confirm)) },
            confirmButton = {
                TextButton(onClick = {
                    resumeTarget = null
                    TrackRecorder.resumeFile(context, ref)
                    // Show the live recorder.
                    timeline.nav.pop()
                    timeline.nav.tab = Tab.RECORD
                }) { Text(stringResource(R.string.resume_recording)) }
            },
            dismissButton = {
                TextButton(onClick = { resumeTarget = null }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Surface(Modifier.fillMaxSize().padding(innerPadding)) {
            val activeRef = selectedRef
            val croppingRef = cropRef
            val croppingSummary = cropSummary
            if (croppingRef != null && croppingSummary != null) {
                CropContent(
                    streams = remember(croppingSummary) { fitEditorStreams(croppingSummary) },
                    error = cropError,
                    loading = false,
                    saving = cropSaving,
                    isRunPace = croppingSummary.sport != WorkoutSport.BIKE,
                    onRetry = {},
                    onBack = { if (!cropSaving) cropRef = null },
                    onCrop = { start, end ->
                        scope.launch {
                            cropSaving = true
                            cropError = null
                            try {
                                TrackRecorder.crop(context, croppingRef, start, end)
                                files = withContext(Dispatchers.IO) { FitStorage.listFiles(context, limit = 100) }
                                // MediaStore gives the replaced file a new URI, the name stays.
                                selectedRef = files.find { it.displayName == croppingRef.displayName }
                                cropRef = null
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                cropError = e.message ?: localized(R.string.crop_failed)
                            } finally {
                                cropSaving = false
                            }
                        }
                    }
                )
            } else if (activeRef != null) {
                TrackDetailContent(
                    ref = activeRef,
                    summary = selectedSummary,
                    profile = selectedProfile,
                    error = loadError,
                    uploadState = timeline.uploads[activeRef.uploadKey],
                    onBack = { selectedRef = null },
                    onUpload = { startUpload(activeRef) },
                    onShare = { FitStorage.share(context, activeRef) },
                    onCrop = selectedSummary?.takeIf { it.records.size >= 2 }?.let { summary ->
                        { cropError = null; cropSummary = summary; cropRef = activeRef }
                    }
                )
            } else {
                Column(Modifier.fillMaxSize()) {
                    TopBar("Tracks", onBack) {}
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    when {
                        loadingList -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Orange)
                        }
                        shown.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                            Text(
                                stringResource(R.string.tracks_empty),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        else -> {
                            val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
                            LazyColumn(Modifier.fillMaxSize()) {
                                items(shown, key = { it.uploadKey }) { ref ->
                                    val upState = timeline.uploads[ref.uploadKey]
                                    SwipeToDelete(
                                        enabled = upState !is UploadUiState.Uploading,
                                        onDelete = { timeline.trackDeletion.delete(ref, deletion) }
                                    ) {
                                        Row(
                                            Modifier.fillMaxWidth()
                                                .clickable { selectedRef = ref }
                                                .padding(horizontal = 16.dp, vertical = 12.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Icon(
                                                painterResource(R.drawable.ic_folded_map),
                                                contentDescription = null,
                                                modifier = Modifier.size(24.dp),
                                                tint = Orange
                                            )
                                            Spacer(Modifier.width(12.dp))
                                            Column(Modifier.weight(1f)) {
                                                Text(
                                                    ref.displayName,
                                                    fontWeight = FontWeight.Medium,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                                Text(
                                                    stringResource(R.string.track_date_size, dateFmt.format(Date(ref.modifiedMs)), (ref.sizeBytes / 1024).coerceAtLeast(1)),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                                )
                                                when (upState) {
                                                    is UploadUiState.Uploaded -> Text(
                                                        stringResource(R.string.track_uploaded, upState.activityId),
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = Orange,
                                                        maxLines = 1,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    is UploadUiState.Failed -> Text(
                                                        upState.message,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.error,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                    else -> Unit
                                                }
                                            }
                                            IconButton(
                                                onClick = { resumeTarget = ref },
                                                enabled = recordingState.phase == RecordingPhase.IDLE && upState !is UploadUiState.Uploading
                                            ) {
                                                Icon(
                                                    Icons.Default.PlayArrow,
                                                    contentDescription = stringResource(R.string.resume_recording),
                                                    tint = Orange
                                                )
                                            }
                                            UploadIconButton(upState, onClick = { startUpload(ref) })
                                            IconButton(onClick = { FitStorage.share(context, ref) }) {
                                                Icon(Icons.Default.Share, contentDescription = stringResource(R.string.share_fit))
                                            }
                                        }
                                    }
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun UploadIconButton(state: UploadUiState, onClick: () -> Unit) {
    IconButton(
        onClick = onClick,
        enabled = state !is UploadUiState.Uploading
    ) {
        if (state is UploadUiState.Uploading) {
            CircularProgressIndicator(
                modifier = Modifier.size(20.dp),
                strokeWidth = 2.dp,
                color = Orange
            )
        } else {
            Icon(
                painterResource(R.drawable.ic_upload),
                contentDescription = stringResource(R.string.upload_to_strava),
                tint = if (state is UploadUiState.Uploaded) Orange else LocalContentColor.current
            )
        }
    }
}

@Composable
private fun TrackDetailContent(
    ref: FitFileRef,
    summary: FitSummary?,
    profile: Profile?,
    error: String?,
    uploadState: UploadUiState,
    onBack: () -> Unit,
    onUpload: () -> Unit,
    onShare: () -> Unit,
    onCrop: (() -> Unit)?
) {
    val tileSource = rememberTileSource()
    Column(Modifier.fillMaxSize()) {
        TopBar(summary?.sport?.label ?: ref.displayName, onBack) {
            if (onCrop != null) {
                IconButton(onClick = onCrop, enabled = uploadState !is UploadUiState.Uploading) {
                    Icon(Icons.Default.Edit, contentDescription = stringResource(R.string.crop_workout))
                }
            }
            UploadIconButton(uploadState, onClick = onUpload)
            IconButton(onClick = onShare) {
                Icon(Icons.Default.Share, contentDescription = stringResource(R.string.share_fit))
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when {
                error != null -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(error, color = MaterialTheme.colorScheme.error)
                }
                summary == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Orange)
                }
                summary.records.size < 2 -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.track_too_short), color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                else -> {
                    // The charts find a place on the map by the index of its record.
                    val mapPoints = remember(summary) {
                        summary.records.mapIndexedNotNull { i, r -> if (r.hasPosition) geoPoint(r.lat, r.lon).copy(index = i) else null }
                    }
                    // The laps are cut when the recording is finished; the screen only shows them.
                    val laps = if (summary.sport == WorkoutSport.RUN) summary.laps else emptyList()
                    var selected by remember(summary) { mutableStateOf<Int?>(null) }
                    val highlight = remember(summary, selected) {
                        selected?.let { lapPath(summary.records, laps[it]).map { (lat, lon) -> geoPoint(lat, lon) } }
                            ?.takeIf { it.size >= 2 }?.let { Route(listOf(it)) }
                    }
                    var panelOpen by rememberSaveable { mutableStateOf(true) }
                    var zoomToLap by rememberSaveable { mutableStateOf(false) }
                    var panelSize by remember { mutableStateOf(IntSize.Zero) }
                    var cardHeight by remember { mutableIntStateOf(0) }
                    val density = LocalDensity.current.density.toDouble()
                    val onFoot = summary.sport != WorkoutSport.BIKE
                    val top = with(LocalDensity.current) { cardHeight.toDp() }

                    @Composable
                    fun Stats(modifier: Modifier) = TrackStatsCard(
                        summary = summary,
                        modifier = modifier.onSizeChanged { cardHeight = it.height }.padding(10.dp).fillMaxWidth()
                    )

                    @Composable
                    fun Laps(modifier: Modifier, zoom: Boolean?) {
                        if (laps.isNotEmpty()) LapsPanel(laps, selected, onSelect = { selected = it },
                            open = panelOpen, onOpen = { panelOpen = it },
                            zoom = zoom, onZoom = { zoomToLap = it },
                            onSize = { panelSize = it }, modifier = modifier)
                    }

                    if (mapPoints.size >= 2) {
                        val route = remember(mapPoints) { Route(listOf(mapPoints)) }
                        RouteTracks(
                            route = route,
                            source = tileSource,
                            profile = profile,
                            onFoot = onFoot,
                            highlight = highlight,
                            focusRoute = highlight.takeIf { zoomToLap },
                            focusAreas = lapAreas(panelOpen, panelSize.width / density, panelSize.height / density, cardHeight / density),
                            controlsTop = top
                        ) {
                            Stats(Modifier.align(Alignment.TopCenter))
                            // Open charts leave less height: the laps scroll below the card.
                            Laps(Modifier.align(Alignment.BottomStart).padding(top = top), zoomToLap)
                        }
                    } else Column(Modifier.fillMaxSize()) {
                        // A recording without GPS has only its numbers. There is nothing to zoom.
                        Stats(Modifier)
                        if (profile != null) TrackCharts(profile, onFoot)
                        Box(Modifier.weight(1f).fillMaxWidth()) { Laps(Modifier.align(Alignment.BottomStart), null) }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrackStatsCard(summary: FitSummary, modifier: Modifier = Modifier) {
    val recs = summary.records
    val durationMs = summary.timerMs
    val distKm = summary.totalDistanceMeters / 1000.0
    val avgSpeedMps = if (durationMs > 0) summary.totalDistanceMeters / (durationMs / 1000.0) else 0.0
    val hrs = recs.mapNotNull { it.heartRate }
    val pwrs = recs.mapNotNull { it.power }
    val cads = recs.mapNotNull { it.cadence }
    val temps = recs.mapNotNull { it.temperatureC }
    val hums = recs.mapNotNull { it.stryd?.humidity }
    // Running and walking record one foot's cadence; show steps per minute. Cycling keeps crank rpm as is.
    val cadenceFactor = if (summary.sport == WorkoutSport.BIKE) 1 else 2

    Surface(
        modifier,
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.93f),
        shadowElevation = 3.dp
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                StatCell(stringResource(R.string.time), formatTrackClock(durationMs))
                StatCell(stringResource(R.string.distance), stringResource(R.string.km_value, String.format(Locale.US, "%.2f", distKm)))
                if (summary.sport == WorkoutSport.RUN) {
                    val paceSec = if (avgSpeedMps > 0.1) (1000.0 / avgSpeedMps).roundToInt() else 0
                    StatCell(stringResource(R.string.pace), if (paceSec > 0) String.format(Locale.US, "%d:%02d", paceSec / 60, paceSec % 60) else "—")
                } else {
                    StatCell(stringResource(R.string.average_speed_short), stringResource(R.string.speed_value, String.format(Locale.US, "%.1f", avgSpeedMps * 3.6)))
                }
                StatCell(stringResource(R.string.ascent), stringResource(R.string.ascent_value, summary.totalAscentMeters.roundToInt()))
            }
            val extras = buildList {
                if (hrs.isNotEmpty()) add("♥ ${hrs.average().roundToInt()} / ${hrs.max()}")
                if (pwrs.isNotEmpty()) add(stringResource(R.string.power_average_max, pwrs.average().roundToInt(), pwrs.max()))
                if (cads.isNotEmpty()) add("↻ ${(cads.average() * cadenceFactor).roundToInt()}")
                if (temps.isNotEmpty()) add("🌡 ${temps.average().roundToInt()}°C")
                if (hums.isNotEmpty()) add("💧 ${hums.average().roundToInt()}%")
            }
            if (extras.isNotEmpty()) {
                Text(
                    extras.joinToString("  ·  "),
                    style = MaterialTheme.typography.bodySmall,
                    color = Orange,
                    fontWeight = FontWeight.Medium
                )
            }
        }
    }
}

@Composable
private fun StatCell(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
    }
}

/** The laps of the file: a tap on one marks it on the map, the icon puts the panel away behind the left edge. */
@Composable
private fun LapsPanel(laps: List<FitLap>, selected: Int?, onSelect: (Int?) -> Unit, open: Boolean, onOpen: (Boolean) -> Unit,
                      zoom: Boolean?, onZoom: (Boolean) -> Unit, onSize: (IntSize) -> Unit, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.BottomStart) {
        AnimatedVisibility(open, enter = slideInHorizontally { -it } + fadeIn(), exit = slideOutHorizontally { -it } + fadeOut()) {
            LapsTable(laps, selected, onSelect, zoom, onZoom, onCollapse = { onOpen(false) },
                Modifier.onSizeChanged(onSize).padding(start = 10.dp))
        }
        AnimatedVisibility(!open, enter = slideInHorizontally { -it } + fadeIn(), exit = slideOutHorizontally { -it } + fadeOut()) {
            val label = stringResource(R.string.splits_expand)
            Surface(
                onClick = { onOpen(true) },
                // The edge also belongs to the system gesture "back".
                modifier = Modifier.padding(bottom = 36.dp).systemGestureExclusion().size(width = 40.dp, height = 60.dp)
                    .draggable(rememberDraggableState { if (it > 0) onOpen(true) }, Orientation.Horizontal)
                    .semantics { contentDescription = label },
                shape = RoundedCornerShape(topEnd = 14.dp, bottomEnd = 14.dp),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.94f),
                shadowElevation = 3.dp
            ) {
                Box(contentAlignment = Alignment.Center) {
                    SidePanelIcon(if (selected != null) HighlightBlue else Orange, opens = true, Modifier.size(22.dp))
                }
            }
        }
    }
}

@Composable
private fun LapsTable(laps: List<FitLap>, selected: Int?, onSelect: (Int?) -> Unit,
                      zoom: Boolean?, onZoom: (Boolean) -> Unit, onCollapse: () -> Unit, modifier: Modifier) {
    val rowHeight = 28.dp
    val hasHeart = laps.any { it.heartRate != null }
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    @Composable
    fun RowScope.Cell(text: String, weight: Float, header: Boolean = false, end: Boolean = true) = Text(
        text, Modifier.weight(weight), maxLines = 1, textAlign = if (end) TextAlign.End else TextAlign.Start,
        fontSize = if (header) 11.sp else 13.sp, fontWeight = if (header) FontWeight.Bold else FontWeight.Medium,
        color = if (header) muted else LocalContentColor.current
    )
    Surface(
        modifier = modifier.width(if (hasHeart) 184.dp else 156.dp),
        // The panel stands on the lower edge of the map.
        shape = RoundedCornerShape(topStart = 12.dp, topEnd = 12.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        shadowElevation = 3.dp
    ) {
        Column(Modifier.padding(bottom = 6.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.splits), Modifier.weight(1f), fontSize = 13.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                if (zoom != null) {
                    val zoomLabel = stringResource(R.string.splits_zoom)
                    IconToggleButton(zoom, onZoom, Modifier.size(36.dp, 40.dp).semantics { contentDescription = zoomLabel }) {
                        Box(Modifier.size(28.dp).background(if (zoom) Orange else Color.Transparent, CircleShape), contentAlignment = Alignment.Center) {
                            FocusIcon(if (zoom) Color.White else Orange, Modifier.size(20.dp))
                        }
                    }
                }
                val label = stringResource(R.string.splits_collapse)
                IconButton(onCollapse, Modifier.size(40.dp).semantics { contentDescription = label }) {
                    SidePanelIcon(Orange, opens = false, Modifier.size(22.dp))
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).padding(bottom = 4.dp)) {
                Cell(stringResource(R.string.lap), 1f, header = true, end = false)
                Cell(stringResource(R.string.time), 1.3f, header = true)
                if (hasHeart) Cell(stringResource(R.string.heart_rate), 1.2f, header = true)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            // 12 laps are visible, the rest scrolls.
            LazyColumn(Modifier.fillMaxWidth().heightIn(max = rowHeight * 12)) {
                itemsIndexed(laps) { index, lap ->
                    val marked = index == selected
                    Row(
                        Modifier.fillMaxWidth().height(rowHeight)
                            .background(if (marked) HighlightBlue.copy(alpha = 0.28f) else Color.Transparent)
                            .selectable(marked) { onSelect(if (marked) null else index) }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Cell("${index + 1}", 1f, end = false)
                        Cell(formatSplitClock(lap.timerMs), 1.3f)
                        if (hasHeart) Cell(lap.heartRate?.toString() ?: "—", 1.2f)
                    }
                }
            }
        }
    }
}

/** A row that a swipe to the right deletes, as in a mail client. */
@Composable
private fun SwipeToDelete(enabled: Boolean, onDelete: () -> Unit, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val shift = remember { Animatable(0f) }
    var width by remember { mutableIntStateOf(0) }
    val delete by rememberUpdatedState(onDelete)
    LaunchedEffect(enabled) { if (!enabled) shift.snapTo(0f) }
    Box(
        Modifier.fillMaxWidth().onSizeChanged { width = it.width }
            .semantics {
                if (enabled) customActions = listOf(CustomAccessibilityAction(localized(R.string.delete)) { delete(); true })
            }
            .draggable(rememberDraggableState { dx ->
                scope.launch { shift.snapTo((shift.value + dx).coerceIn(0f, width.toFloat())) }
            }, Orientation.Horizontal, enabled = enabled, onDragStopped = { velocity ->
                if (shift.value > width * 0.35f && velocity > -1800f || shift.value > 0f && velocity > 1800f) {
                    shift.animateTo(width.toFloat())
                    delete()
                } else shift.animateTo(0f)
            })
    ) {
        if (shift.value > 0f) {
            Row(
                Modifier.matchParentSize().background(Color(0xFFB3261E)).padding(horizontal = 20.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Default.Delete, null, tint = Color.White)
                Text(stringResource(R.string.delete), Modifier.padding(start = 8.dp), color = Color.White)
            }
        }
        Box(Modifier.offset { IntOffset(shift.value.roundToInt(), 0) }.background(MaterialTheme.colorScheme.surface)) { content() }
    }
}

/** The streams the crop form reads, built from a finished FIT file, index-aligned with its records. */
private fun fitEditorStreams(summary: FitSummary): ActivityEditorStreams {
    val recs = summary.records
    val startMs = recs.firstOrNull()?.timestampMs ?: 0L
    val points = recs.mapIndexed { i, r -> if (r.hasPosition) geoPoint(r.lat, r.lon).copy(index = i) else null }
    val route = points.filterNotNull().takeIf { it.size >= 2 }?.let { Route(listOf(it)) }
    return ActivityEditorStreams(
        route = route,
        points = points,
        time = recs.map { ((it.timestampMs - startMs) / 1000L).toInt() },
        distance = recs.map { it.distanceMeters },
        speedKmh = recs.map { it.speedMps * 3.6 },
        altitude = recs.map { it.altitudeMeters },
        heartrate = recs.map { it.heartRate }
    )
}

private fun formatTrackClock(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    val h = sec / 3600L
    val m = (sec % 3600L) / 60L
    val s = sec % 60L
    return String.format(Locale.US, "%02d:%02d:%02d", h, m, s)
}

private fun formatSplitClock(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    val h = sec / 3600L
    val m = (sec % 3600L) / 60L
    val s = sec % 60L
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
    else String.format(Locale.US, "%d:%02d", m, s)
}
