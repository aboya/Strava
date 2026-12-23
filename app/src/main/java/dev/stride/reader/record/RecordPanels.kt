package dev.stride.reader.record

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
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
    val sport: () -> Unit, val start: () -> Unit, val resumeLast: () -> Unit, val gps: () -> Unit,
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
            RoundButton({ if (idle) actions.sport() }, if (idle) colors.secondaryContainer else colors.surfaceVariant) {
                Icon(painterResource(state.sport.icon), contentDescription = state.sport.label, modifier = Modifier.size(22.dp), tint = Orange)
            }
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

private val WorkoutSport.icon get() = when (this) {
    WorkoutSport.BIKE -> R.drawable.ic_ride
    WorkoutSport.RUN -> R.drawable.ic_run
    WorkoutSport.WALK -> R.drawable.ic_walk
}

@Composable
private fun StopButton(onClick: () -> Unit) =
    RoundButton(onClick, MaterialTheme.colorScheme.error, 46.dp) { StopIcon(Color.White, Modifier.size(18.dp)) }

@Composable
private fun RoundButton(onClick: () -> Unit, color: Color, size: Dp = 42.dp, enabled: Boolean = true, icon: @Composable () -> Unit) =
    Surface(onClick = onClick, enabled = enabled, shape = CircleShape, color = color, modifier = Modifier.size(size)) {
        Box(contentAlignment = Alignment.Center) { icon() }
    }
