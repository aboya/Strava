package dev.stride.reader.record

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.Orange
import dev.stride.reader.R
import java.util.Locale

// A sensor of speed shows its icon only: the speed itself is in the first row.
internal val RecordingState.hasSpeedSensor get() = SensorRole.BIKE_SPEED in connectedSensors || SensorRole.STRYD in connectedSensors
internal val RecordingState.hasSensorValues get() = power != null || cadence != null || heartRate != null || hasSpeedSensor

@Composable
internal fun RecordMetrics(state: RecordingState, compact: Boolean, modifier: Modifier = Modifier) {
    Surface(
        modifier
            .padding(if (compact) 8.dp else 12.dp)
            .then(if (compact) Modifier.widthIn(max = 460.dp) else Modifier.fillMaxWidth()),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
        shadowElevation = 3.dp
    ) {
        Column(
            Modifier.padding(horizontal = if (compact) 12.dp else 14.dp, vertical = if (compact) 6.dp else 10.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 2.dp else 4.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MetricItem(stringResource(R.string.time), formatRecordingClock(state.elapsedMs))
                MetricItem(stringResource(R.string.distance), stringResource(R.string.km_value, String.format(Locale.US, "%.2f", state.distanceMeters / 1000.0)))
                MetricItem(stringResource(R.string.speed), stringResource(R.string.speed_value, String.format(Locale.US, "%.1f", state.speedMps * 3.6)))
            }
            if (state.hasSensorValues) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        state.power?.let { pwr ->
                            Text(
                                stringResource(R.string.record_power, pwr),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Bold,
                                color = Orange
                            )
                        }
                        state.cadence?.let { cad ->
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp)
                            ) {
                                CrankIcon(Orange, Modifier.size(15.dp))
                                Text(
                                    "$cad",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Bold,
                                    color = Orange
                                )
                            }
                        }
                    }
                    state.heartRate?.let { hr ->
                        Text(
                            "♥ $hr",
                            style = MaterialTheme.typography.bodySmall,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFD32F2F)
                        )
                    }
                    if (state.hasSpeedSensor) {
                        SpeedometerIcon(Color(0xFFD32F2F), Modifier.size(16.dp))
                    }
                }
            }
            state.temperatureC?.let { temp ->
                Text(
                    stringResource(R.string.record_temperature, temp),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Medium,
                    color = Orange
                )
            }
            state.error?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

@Composable
private fun MetricItem(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    }
}

/** What the buttons of the record screen do. The screen asks for the permissions first where they are needed. */
internal class RecordActions(
    val mode: (RecordMode) -> Unit, val stadium: (StadiumLane) -> Unit, val autoLap: (AutoLap) -> Unit, val start: () -> Unit, val resumeLast: () -> Unit, val gps: () -> Unit,
    val pause: () -> Unit, val resume: () -> Unit, val stop: () -> Unit
)

@Composable
internal fun RecordControls(state: RecordingState, actions: RecordActions, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier.wrapContentWidth(), shape = RoundedCornerShape(30.dp), color = colors.surface.copy(alpha = 0.95f), shadowElevation = 4.dp) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val idle = state.phase == RecordingPhase.IDLE
            ModeButton(state.mode, idle, actions.mode)
            when (state.phase) {
                RecordingPhase.IDLE -> {
                    val hasLast = state.lastFile != null
                    RoundButton(actions.start, Orange, 46.dp) { PlayIcon(Color.White, Modifier.size(20.dp)) }
                    RoundButton(actions.resumeLast, if (hasLast) colors.secondaryContainer else colors.surfaceVariant.copy(alpha = 0.6f),
                        enabled = hasLast) {
                        ResumeLastIcon(if (hasLast) Orange else colors.onSurfaceVariant.copy(alpha = 0.38f), Modifier.size(22.dp))
                    }
                    RoundButton(actions.gps, if (state.gps) colors.secondaryContainer else colors.surfaceVariant) {
                        Icon(painterResource(if (state.gps) R.drawable.ic_gps else R.drawable.ic_gps_off),
                            contentDescription = stringResource(if (state.gps) R.string.record_gps_off else R.string.record_gps_on),
                            modifier = Modifier.size(22.dp), tint = if (state.gps) Orange else colors.onSurfaceVariant)
                    }
                }
                RecordingPhase.RECORDING -> {
                    RoundButton(actions.pause, colors.secondaryContainer, 46.dp) { PauseIcon(Orange, Modifier.size(20.dp)) }
                    StopButton(actions.stop)
                }
                RecordingPhase.PAUSED -> {
                    RoundButton(actions.resume, Orange, 46.dp) { PlayIcon(Color.White, Modifier.size(20.dp)) }
                    StopButton(actions.stop)
                }
            }
        }
    }
}

private val RecordMode.icon get() = when (this) {
    RecordMode.BIKE -> R.drawable.ic_ride
    RecordMode.RUN -> R.drawable.ic_run
    RecordMode.WALK -> R.drawable.ic_walk
    RecordMode.STADIUM -> R.drawable.ic_run_stadium
}

@Composable
private fun ModeButton(mode: RecordMode, enabled: Boolean, onSelect: (RecordMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    Box {
        RoundButton({ expanded = enabled }, if (enabled) colors.secondaryContainer else colors.surfaceVariant) {
            Icon(painterResource(mode.icon), contentDescription = mode.label, modifier = Modifier.size(22.dp), tint = Orange)
        }
        DropdownMenu(expanded && enabled, { expanded = false }) {
            for (option in RecordMode.entries) DropdownMenuItem(
                text = { Text(option.label, fontWeight = if (option == mode) FontWeight.Bold else null) },
                leadingIcon = { Icon(painterResource(option.icon), contentDescription = null, modifier = Modifier.size(22.dp), tint = Orange) },
                onClick = {
                    expanded = false
                    onSelect(option)
                }
            )
        }
    }
}

/**
 * The stadium and the lane of a run on a stadium. Opens the laps, the stadiums and the lanes of the one pressed beside
 * them. While recording ([idle] is false) the stadium stays, the lane and the laps may be changed.
 */
@Composable
internal fun StadiumPicker(selected: StadiumLane, autoLap: AutoLap, idle: Boolean, actions: RecordActions, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    Box(modifier) {
        Surface(onClick = { expanded = true }, shape = RoundedCornerShape(30.dp), color = colors.surface.copy(alpha = 0.95f), shadowElevation = 4.dp) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(selected.type.label, style = MaterialTheme.typography.labelLarge, maxLines = 1)
                LaneIcon(selected.lane, Orange)
            }
        }
        DropdownMenu(expanded, { expanded = false }) {
            var type by remember { mutableStateOf(selected.type) }
            Text(stringResource(R.string.record_autolap), Modifier.padding(horizontal = 12.dp), style = MaterialTheme.typography.labelMedium,
                color = colors.onSurfaceVariant)
            Row(Modifier.width(STADIUMS_WIDTH + LANES_WIDTH).padding(horizontal = 8.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for (option in AutoLap.entries) Surface(onClick = { actions.autoLap(option) }, Modifier.weight(1f), shape = RoundedCornerShape(16.dp),
                    color = if (option == autoLap) colors.secondaryContainer else colors.surfaceVariant.copy(alpha = 0.5f)) {
                    Text(autoLapLabel(option), Modifier.padding(vertical = 7.dp), style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (option == autoLap) FontWeight.Bold else null, textAlign = TextAlign.Center, maxLines = 1)
                }
            }
            HorizontalDivider()
            // Both lists scroll on their own, so the lanes stay beside the stadium pressed.
            val scroll = rememberScrollState(with(LocalDensity.current) { (PICKER_ROW * (selected.type.ordinal - 2).coerceAtLeast(0)).roundToPx() })
            Row(Modifier.height(PICKER_ROW * 8)) {
                Column(Modifier.width(STADIUMS_WIDTH).fillMaxHeight().verticalScroll(scroll)) {
                    for (option in StadiumType.entries) PickerRow(option == type, idle || option == selected.type, { type = option }) {
                        Column {
                            Text(option.label, style = MaterialTheme.typography.bodyMedium, fontWeight = if (option == type) FontWeight.Bold else null, maxLines = 1)
                            Text(stringResource(R.string.record_stadium_shape, short(option.straight),
                                if (option.doubleBend) short(option.innerRadius) + "/" + short(option.bigRadius) else short(option.innerRadius)),
                                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
                VerticalDivider(Modifier.fillMaxHeight())
                Column(Modifier.width(LANES_WIDTH).fillMaxHeight().verticalScroll(rememberScrollState())) {
                    for (number in 1..type.lanes) {
                        val lane = StadiumLane(type, number)
                        PickerRow(lane == selected, true, {
                            expanded = false
                            actions.stadium(lane)
                        }) {
                            LaneIcon(number, if (lane == selected) Orange else colors.onSurface)
                            Text(stringResource(R.string.meters_value, short(lane.lapMeters)), style = MaterialTheme.typography.bodyMedium,
                                color = colors.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
            }
        }
    }
}

private val PICKER_ROW = 44.dp
private val STADIUMS_WIDTH = 168.dp
private val LANES_WIDTH = 132.dp

private fun short(meters: Double) = String.format(Locale.US, "%.1f", meters).removeSuffix(".0")

@Composable
private fun autoLapLabel(option: AutoLap) = when (option) {
    AutoLap.LAP -> stringResource(R.string.record_autolap_lap)
    AutoLap.KM -> stringResource(R.string.km_value, "1")
    AutoLap.M1600 -> stringResource(R.string.meters_value, "1600")
}

/** The oval of a stadium with the number of the lane in its field. */
@Composable
private fun LaneIcon(number: Int, color: Color) {
    val label = stringResource(R.string.record_lane, number.toString())
    val oval = RoundedCornerShape(50)
    Box(
        Modifier.size(40.dp, 24.dp).border(1.5.dp, color, oval).padding(3.5.dp).border(1.dp, color.copy(alpha = 0.6f), oval)
            .clearAndSetSemantics { contentDescription = label },
        contentAlignment = Alignment.Center
    ) {
        Text(number.toString(), color = color, fontSize = 11.sp, lineHeight = 11.sp, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun PickerRow(selected: Boolean, enabled: Boolean, onClick: () -> Unit, content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxWidth().height(PICKER_ROW).background(if (selected) MaterialTheme.colorScheme.secondaryContainer else Color.Transparent)
            .clickable(enabled = enabled, onClick = onClick).alpha(if (enabled) 1f else 0.4f).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
        content = content
    )
}

@Composable
private fun StopButton(onClick: () -> Unit) =
    RoundButton(onClick, MaterialTheme.colorScheme.error, 46.dp) { StopIcon(Color.White, Modifier.size(18.dp)) }

@Composable
private fun RoundButton(onClick: () -> Unit, color: Color, size: Dp = 42.dp, enabled: Boolean = true, icon: @Composable () -> Unit) =
    Surface(onClick = onClick, enabled = enabled, shape = CircleShape, color = color, modifier = Modifier.size(size)) {
        Box(contentAlignment = Alignment.Center) { icon() }
    }
