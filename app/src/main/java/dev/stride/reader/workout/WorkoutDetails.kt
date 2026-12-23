package dev.stride.reader.workout

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.feed.SectionBlock
import dev.stride.reader.map.RouteMap

// The two tables of splits keep their own choice of rows.
internal class SplitChoices(val laps: SplitSelection = SplitSelection(), val kilometers: SplitSelection = SplitSelection())

/** Measurements of the workout: the table of splits and the charts. */
internal fun LazyListScope.measurements(view: WorkoutView, selections: SplitChoices, showDevice: Boolean, switchSplits: () -> Unit, retry: () -> Unit) {
    val measured = view.load.measured
    val deviceSplits = measured?.device.orEmpty()
    // Lap means replace the streams without a notice.
    val failure = measured?.error
    if (failure == "HTTP 403") item {
        Text(stringResource(R.string.measurements_denied),
            Modifier.padding(16.dp), fontSize = 14.sp, color = WorkoutColors.onSurfaceVariant)
    } else if (failure != null) item {
        TextButton(onClick = retry, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.charts_failed_retry, failure))
        }
    }
    val data = view.profile
    if (data != null) {
        val onFoot = view.activity.usesShoes
        // Keep the table stable while device laps are still pending. Charts can render immediately.
        if (onFoot && measured?.splitsPending != true && (data.splits.isNotEmpty() || deviceSplits.isNotEmpty())) item(key = "splits") {
            val canSwitch = data.splits.isNotEmpty() && deviceSplits.isNotEmpty()
            val useDevice = deviceSplits.isNotEmpty() && (showDevice || data.splits.isEmpty())
            val byLap = data.byLap || useDevice
            SectionBlock {
                Splits(if (useDevice) deviceSplits else data.splits, byLap, canSwitch,
                    if (byLap) selections.laps else selections.kilometers, switchSplits)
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
}

@Composable
internal fun WorkoutRoute(view: WorkoutView, modifier: Modifier, retry: () -> Unit) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        when {
            view.demo || view.tiles != null -> RouteMap(view.load.route, view.tiles, { view.panes.open(WorkoutPane.Map(direct = false)) }, Modifier.fillMaxSize())
            view.load.routeFailed -> {
                WorkoutMap(view.activity, view.demo)
                Button(onClick = retry, modifier = Modifier.align(Alignment.BottomCenter)) {
                    Text(stringResource(R.string.track_failed_retry))
                }
            }
            else -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        }
    }
}
