package dev.stride.reader.record

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import dev.stride.reader.R
import dev.stride.reader.isCompactLandscape
import dev.stride.reader.localized
import dev.stride.reader.map.locate
import dev.stride.reader.optional

@Composable
internal fun RecordScreen(modifier: Modifier = Modifier, bottomBar: Boolean = true) {
    val context = LocalContext.current
    val state by TrackRecorder.state.collectAsState()
    LaunchedEffect(Unit) {
        TrackRecorder.loadStadium(context)
        TrackRecorder.refreshLastFile(context)
        if (state.gps && state.currentLocation == null) firstLocation(context)
    }

    // The service brings the fixes and the sensors itself while it records.
    val scope = rememberCoroutineScope()
    val idle = state.phase == RecordingPhase.IDLE
    val preview = remember(context) { RecordingPreview(context) }
    DisposableEffect(preview, idle) {
        if (idle) preview.start(scope)
        onDispose { if (idle) preview.stop() }
    }
    val locating = idle && state.gps
    DisposableEffect(preview, locating) {
        if (locating) preview.startGps()
        onDispose { if (locating) preview.stopGps() }
    }

    val permitted = rememberRecordingPermissions(context)
    val actions = remember(context, permitted) {
        RecordActions(
            mode = TrackRecorder::setMode,
            stadium = { TrackRecorder.setStadium(context, it) },
            autoLap = { TrackRecorder.setAutoLap(context, it) },
            start = {
                val gps = TrackRecorder.state.value.gps
                permitted(gps) { TrackRecorder.state.value.let { TrackRecorder.start(context, it.sport, gps, it.lane) } }
            },
            // The file decides whether it goes on with GPS.
            resumeLast = { permitted(true) { TrackRecorder.resumeLast(context) } },
            gps = TrackRecorder::toggleGps,
            pause = { TrackRecorder.pause(context) },
            resume = { TrackRecorder.resume(context) },
            stop = { TrackRecorder.stop(context) }
        )
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val compact = isCompactLandscape(maxWidth, maxHeight)
        RecordMap(state, Modifier.fillMaxSize())
        RecordMetrics(state, compact, Modifier.align(if (compact) Alignment.TopStart else Alignment.TopCenter))
        // Above the bottom bar of the feed when it is shown.
        Row(
            Modifier.align(Alignment.BottomCenter).padding(horizontal = 8.dp).padding(bottom = if (bottomBar) 72.dp else 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            state.lane?.let { StadiumPicker(it, state.autoLap, idle, actions, Modifier.weight(1f, fill = false)) }
            RecordControls(state, actions)
        }
    }
}

private fun granted(context: Context, permission: String) =
    ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

// Shows the cursor at once from what the phone already knows.
private suspend fun firstLocation(context: Context) {
    if (!granted(context, Manifest.permission.ACCESS_COARSE_LOCATION)) return
    optional("Место на карте записи") {
        locate(context, fine = granted(context, Manifest.permission.ACCESS_FINE_LOCATION)) { point ->
            TrackRecorder.update { if (it.currentLocation == null) it.copy(currentLocation = point) else it }
        }
    }
}

/** Runs an action once the permissions of a recording are there, asking for the missing ones first. */
@Composable
private fun rememberRecordingPermissions(context: Context): (gps: Boolean, action: () -> Unit) -> Unit {
    var pending by remember { mutableStateOf<(() -> Unit)?>(null) }
    var pendingGps by remember { mutableStateOf(true) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        // The others are optional: the recording goes on without them.
        if (!pendingGps || granted(context, Manifest.permission.ACCESS_FINE_LOCATION)) pending?.invoke()
        else TrackRecorder.update { it.copy(error = localized(R.string.precise_location_required)) }
        pending = null
    }
    return remember(context, launcher) {
        { gps, action ->
            val missing = missingPermissions(Build.VERSION.SDK_INT, SensorStore(context).all().isNotEmpty(), gps) { granted(context, it) }
            if (missing.isEmpty()) action()
            else {
                pending = action
                pendingGps = gps
                launcher.launch(missing.toTypedArray())
            }
        }
    }
}
