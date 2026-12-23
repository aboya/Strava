package dev.stride.reader.record

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.Orange
import dev.stride.reader.R
import dev.stride.reader.Route
import dev.stride.reader.TimelineState
import dev.stride.reader.TopBar
import dev.stride.reader.geoPoint
import dev.stride.reader.localized
import dev.stride.reader.map.RouteMap
import dev.stride.reader.map.rememberTileSource
import dev.stride.reader.upload.UploadUiState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

internal data class RunSplit(val lap: Int, val durationMs: Long)

internal fun FitSummary.activeRecords(): List<FitRecord> {
    if (timerEvents.isEmpty()) return records
    val timer = FitTimer()
    var next = 0
    var prev: Long? = null
    return records.map { point ->
        while (next < timerEvents.size && timerEvents[next].timeMs <= point.timestampMs) {
            val event = timerEvents[next++]
            timer.event(event.timeMs, event.start, prev)
        }
        prev = point.timestampMs
        point.copy(timestampMs = timer.value(point.timestampMs))
    }
}

internal fun computeRunSplits(records: List<FitRecord>, splitMeters: Double = 1000.0): List<RunSplit> {
    if (records.size < 2) return emptyList()
    val splits = mutableListOf<RunSplit>()
    var lapNum = 1
    var nextTarget = splitMeters
    var lapStartMs = records.first().timestampMs

    for (i in 1 until records.size) {
        val prev = records[i - 1]
        val curr = records[i]
        while (curr.distanceMeters >= nextTarget && curr.distanceMeters > prev.distanceMeters) {
            val frac = ((nextTarget - prev.distanceMeters) / (curr.distanceMeters - prev.distanceMeters))
                .coerceIn(0.0, 1.0)
            val crossMs = prev.timestampMs + ((curr.timestampMs - prev.timestampMs) * frac).toLong()
            splits.add(RunSplit(lapNum, (crossMs - lapStartMs).coerceAtLeast(0L)))
            lapNum++
            lapStartMs = crossMs
            nextTarget += splitMeters
        }
    }
    val totalDist = records.last().distanceMeters
    val lastMs = records.last().timestampMs
    val remDist = totalDist - (nextTarget - splitMeters)
    if (splits.isEmpty() || remDist >= 10.0) {
        splits.add(RunSplit(lapNum, (lastMs - lapStartMs).coerceAtLeast(0L)))
    }
    return splits
}

@Composable
internal fun TracksScreen(timeline: TimelineState) {
    val context = LocalContext.current
    val onBack = timeline.nav::pop
    var files by remember { mutableStateOf<List<FitFileRef>>(emptyList()) }
    var loadingList by remember { mutableStateOf(true) }
    var selectedRef by remember { mutableStateOf<FitFileRef?>(null) }
    var selectedSummary by remember { mutableStateOf<FitSummary?>(null) }
    var loadError by remember { mutableStateOf<String?>(null) }
    fun startUpload(ref: FitFileRef) = timeline.uploads.start(ref.uploadFile(context))

    LaunchedEffect(Unit) {
        loadingList = true
        files = withContext(Dispatchers.IO) { FitStorage.listFiles(context, limit = 100) }
        loadingList = false
    }

    LaunchedEffect(selectedRef) {
        val ref = selectedRef ?: run {
            selectedSummary = null
            loadError = null
            return@LaunchedEffect
        }
        loadError = null
        selectedSummary = null
        runCatching {
            withContext(Dispatchers.IO) {
                FitStorage.openForAppend(context, ref).use { handle ->
                    FitReader.read(handle.channel, ref.displayName)
                }
            }
        }.onSuccess { summary ->
            selectedSummary = summary
        }.onFailure { err ->
            if (err is CancellationException) throw err
            loadError = err.message ?: localized(R.string.fit_read_failed)
        }
    }

    BackHandler {
        if (selectedRef != null) selectedRef = null else onBack()
    }

    Scaffold(modifier = Modifier.fillMaxSize()) { innerPadding ->
        Surface(Modifier.fillMaxSize().padding(innerPadding)) {
            val activeRef = selectedRef
            if (activeRef != null) {
                TrackDetailContent(
                    ref = activeRef,
                    summary = selectedSummary,
                    error = loadError,
                    uploadState = timeline.uploads[activeRef.uploadKey],
                    onBack = { selectedRef = null },
                    onUpload = { startUpload(activeRef) },
                    onShare = { FitStorage.share(context, activeRef) }
                )
            } else {
                Column(Modifier.fillMaxSize()) {
                    TopBar("Tracks", onBack) {}
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    when {
                        loadingList -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Orange)
                        }
                        files.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
                            Text(
                                stringResource(R.string.tracks_empty),
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        else -> {
                            val dateFmt = remember { SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.getDefault()) }
                            LazyColumn(Modifier.fillMaxSize()) {
                                items(files, key = { it.uploadKey }) { ref ->
                                    val upState = timeline.uploads[ref.uploadKey]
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
                                        UploadIconButton(upState, onClick = { startUpload(ref) })
                                        IconButton(onClick = { FitStorage.share(context, ref) }) {
                                            Icon(Icons.Default.Share, contentDescription = stringResource(R.string.share_fit))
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
    error: String?,
    uploadState: UploadUiState,
    onBack: () -> Unit,
    onUpload: () -> Unit,
    onShare: () -> Unit
) {
    val tileSource = rememberTileSource()
    Column(Modifier.fillMaxSize()) {
        TopBar(summary?.sport?.label ?: ref.displayName, onBack) {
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
                    val mapPoints = remember(summary) { summary.records.filter { it.hasPosition }.map { geoPoint(it.lat, it.lon) } }
                    val route = remember(mapPoints) { Route(listOf(mapPoints)) }
                    val splits = remember(summary) {
                        if (summary.sport == WorkoutSport.RUN && summary.totalDistanceMeters > 0) computeRunSplits(summary.activeRecords()) else emptyList()
                    }
                    // A recording without GPS has only its numbers.
                    if (mapPoints.size >= 2) RouteMap(
                        route = route,
                        source = tileSource,
                        expand = null,
                        modifier = Modifier.fillMaxSize(),
                        rotatable = true
                    )

                    // Top statistics overlay
                    TrackStatsCard(
                        summary = summary,
                        modifier = Modifier.align(Alignment.TopCenter).padding(10.dp).fillMaxWidth()
                    )

                    // Bottom-left splits overlay for Running (12 rows visible, smooth scroll if more)
                    if (summary.sport == WorkoutSport.RUN && splits.isNotEmpty()) {
                        RunSplitsOverlay(
                            splits = splits,
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(start = 10.dp, bottom = 36.dp)
                        )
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
                if (cads.isNotEmpty()) add("↻ ${cads.average().roundToInt()}")
                if (temps.isNotEmpty()) add("🌡 ${temps.average().roundToInt()}°C")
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

@Composable
private fun RunSplitsOverlay(splits: List<RunSplit>, modifier: Modifier = Modifier) {
    val rowHeight = 22.dp
    val headerHeight = 24.dp
    val maxListHeight = rowHeight * 12
    Surface(
        modifier = modifier.width(142.dp),
        shape = RoundedCornerShape(12.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        shadowElevation = 3.dp
    ) {
        Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp)) {
            Row(
                Modifier.fillMaxWidth().height(headerHeight),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.lap), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(stringResource(R.string.time), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f))
            LazyColumn(
                Modifier.fillMaxWidth().heightIn(max = maxListHeight)
            ) {
                items(splits, key = { it.lap }) { split ->
                    Row(
                        Modifier.fillMaxWidth().height(rowHeight),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("${split.lap}", fontSize = 12.sp, fontWeight = FontWeight.Medium)
                        Text(formatSplitClock(split.durationMs), fontSize = 12.sp)
                    }
                }
            }
        }
    }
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
