package dev.stride.reader.workout

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.activity.ManualWorkoutDraft
import dev.stride.reader.activity.ManualWorkoutParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ManualWorkoutScreen(state: TimelineState) {
    val account = LocalAccount.current
    // Outlives this screen: the message with «Открыть» shows after it closed.
    val scope = remember(state) { state.nav.screens.entry(Navigator.FEED).retained.scope }
    val workout = retain("workout") { ManualWorkoutState(account.activities) }
    val form = workout.form
    val saving = workout.saving

    var sport by rememberSaveable { mutableStateOf("Run") }
    var title by rememberSaveable { mutableStateOf("") }
    var hoursText by rememberSaveable { mutableStateOf("0") }
    var minutesText by rememberSaveable { mutableStateOf("") }
    var secondsText by rememberSaveable { mutableStateOf("0") }
    var distanceText by rememberSaveable { mutableStateOf("") }
    var date by rememberSaveable { mutableStateOf(LocalDate.now()) }
    var time by rememberSaveable { mutableStateOf(LocalTime.now().withSecond(0).withNano(0)) }
    var description by rememberSaveable { mutableStateOf("") }
    var chosenVisibility by rememberSaveable { mutableStateOf<String?>(null) }
    val visibility = form?.visibilityFor(chosenVisibility).orEmpty()

    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }

    LoadOnce("form.load", workout.version) { if (!state.demo) workout.load() }

    LaunchedEffect(form) {
        val loaded = form ?: return@LaunchedEffect
        if (sport !in loaded.sports && loaded.sports.isNotEmpty()) sport = loaded.sports.first()
    }

    val hours = hoursText.toIntOrNull() ?: 0
    val minutes = minutesText.toIntOrNull() ?: 0
    val seconds = secondsText.toIntOrNull() ?: 0
    val totalSeconds = hours * 3600 + minutes * 60 + seconds
    val parsedDistanceKm = parseDistanceKm(distanceText)
    val canSubmit = !saving && totalSeconds > 0 && parsedDistanceKm != null && (state.demo || form != null)

    fun leave() {
        if (!saving) state.nav.pop()
    }

    BackHandler { leave() }

    if (showDatePicker) {
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
        )
        DatePickerDialog(
            onDismissRequest = { showDatePicker = false },
            confirmButton = {
                TextButton(onClick = {
                    pickerState.selectedDateMillis?.let { ms ->
                        date = Instant.ofEpochMilli(ms).atZone(ZoneOffset.UTC).toLocalDate()
                    }
                    showDatePicker = false
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text(stringResource(R.string.cancel)) }
            }
        ) {
            DatePicker(state = pickerState)
        }
    }

    if (showTimePicker) {
        val pickerState = rememberTimePickerState(
            initialHour = time.hour,
            initialMinute = time.minute,
            is24Hour = true
        )
        AlertDialog(
            onDismissRequest = { showTimePicker = false },
            title = { Text(stringResource(R.string.start_time)) },
            text = { TimePicker(state = pickerState) },
            confirmButton = {
                TextButton(onClick = {
                    time = LocalTime.of(pickerState.hour, pickerState.minute)
                    showTimePicker = false
                }) { Text(stringResource(R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) { Text(stringResource(R.string.cancel)) }
            }
        )
    }

    val dateFormatter = remember { DateTimeFormatter.ofPattern("dd.MM.yyyy") }
    val timeFormatter = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val sportOptions = form?.sports ?: Sport.common.keys.toList()
    val favoriteSports = AppGraph.of(LocalContext.current).sports
    val sportNames = remember(form) { form?.sportLabels.orEmpty() + Sport.labels }
    val audienceOptions = form?.audiences.orEmpty()
    val defaultTitle = ManualWorkoutParser.defaultTitleForSport(sport)

    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
                TopBar(stringResource(R.string.add_manually), ::leave) {
                    TextButton(
                        enabled = canSubmit,
                        onClick = {
                            val distKm = parsedDistanceKm ?: return@TextButton
                            if (totalSeconds <= 0 || saving) return@TextButton
                            if (state.demo) {
                                state.nav.pop()
                                scope.launch {
                                    state.snackbar.showSnackbar(localized(R.string.demo_workout_created, title.trim().ifEmpty { defaultTitle }))
                                }
                                return@TextButton
                            }
                            val resolvedTitle = title.trim().ifEmpty { defaultTitle }
                            val draft = ManualWorkoutDraft(
                                title = resolvedTitle,
                                sport = sport,
                                date = date,
                                time = time,
                                hours = hours,
                                minutes = minutes,
                                seconds = seconds,
                                distanceKm = distKm,
                                description = description,
                                visibility = visibility
                            )
                            scope.launch {
                                val activityId = workout.create(draft) ?: return@launch
                                state.store.refreshInBackground(state.store[FeedType.MINE], forceWeek = true)
                                state.nav.pop()
                                val result = state.snackbar.showSnackbar(
                                    message = localized(R.string.workout_added, resolvedTitle),
                                    actionLabel = localized(R.string.open),
                                    duration = SnackbarDuration.Short
                                )
                                if (result == SnackbarResult.ActionPerformed) {
                                    state.nav.openCreatedActivity(activityId, resolvedTitle, Sport.labels[sport] ?: sport)
                                }
                            }
                        }
                    ) {
                        Text(stringResource(R.string.create), fontWeight = FontWeight.Bold)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (saving || (!state.demo && form == null && workout.loadError == null)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                }
                workout.loadError?.let { msg ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(msg, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f), fontSize = 13.sp)
                        TextButton(onClick = { workout.reload() }, enabled = !saving) { Text(stringResource(R.string.retry)) }
                    }
                }
                workout.submitError?.let { msg ->
                    Text(msg, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 14.sp)
                }
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text(stringResource(R.string.duration), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DurationField(
                            value = hoursText,
                            onValueChange = { hoursText = it.filter(Char::isDigit).take(2) },
                            label = stringResource(R.string.hours),
                            placeholder = "0",
                            enabled = !saving,
                            isError = totalSeconds <= 0,
                            imeAction = ImeAction.Next,
                            modifier = Modifier.weight(1f)
                        )
                        DurationField(
                            value = minutesText,
                            onValueChange = {
                                val digits = it.filter(Char::isDigit).take(2)
                                if (digits.isEmpty() || (digits.toIntOrNull() ?: 60) <= 59) {
                                    minutesText = digits
                                }
                            },
                            label = stringResource(R.string.minutes),
                            placeholder = "0",
                            enabled = !saving,
                            isError = totalSeconds <= 0,
                            imeAction = ImeAction.Next,
                            modifier = Modifier.weight(1f)
                        )
                        DurationField(
                            value = secondsText,
                            onValueChange = {
                                val digits = it.filter(Char::isDigit).take(2)
                                if (digits.isEmpty() || (digits.toIntOrNull() ?: 60) <= 59) {
                                    secondsText = digits
                                }
                            },
                            label = stringResource(R.string.seconds),
                            placeholder = "0",
                            enabled = !saving,
                            isError = totalSeconds <= 0,
                            imeAction = ImeAction.Next,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    CompactTextField(
                        value = distanceText,
                        onValueChange = { distanceText = sanitizeDecimalInput(it) },
                        label = stringResource(R.string.distance_km),
                        placeholder = stringResource(R.string.distance_km_example),
                        enabled = !saving,
                        isError = distanceText.isNotEmpty() && parsedDistanceKm == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next)
                    )
                    Choice(stringResource(R.string.sport), sport, favoriteSports.of(sportOptions, sport), sportNames, !saving) {
                        sport = it
                    }
                    CompactTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = stringResource(R.string.name),
                        placeholder = defaultTitle,
                        enabled = !saving,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                    )
                    Text(stringResource(R.string.workout_start), fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { showDatePicker = true },
                            enabled = !saving,
                            shape = ButtonShape,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.date_value, date.format(dateFormatter)), color = MaterialTheme.colorScheme.onSurface)
                        }
                        OutlinedButton(
                            onClick = { showTimePicker = true },
                            enabled = !saving,
                            shape = ButtonShape,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text(stringResource(R.string.time_value, time.format(timeFormatter)), color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                    if (audienceOptions.isNotEmpty()) {
                        Choice(stringResource(R.string.who_sees_workout), visibility, audienceOptions, visibilityNames, !saving) {
                            chosenVisibility = it
                        }
                    }
                    CompactTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = stringResource(R.string.description),
                        placeholder = stringResource(R.string.description_optional),
                        enabled = !saving,
                        minLines = 2,
                        maxLines = Int.MAX_VALUE
                    )
                }
            }
        }
    }
}

@Composable
private fun DurationField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    placeholder: String,
    enabled: Boolean,
    isError: Boolean,
    imeAction: ImeAction,
    modifier: Modifier = Modifier
) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp))
        CompactTextField(
            value = value,
            onValueChange = onValueChange,
            label = label,
            placeholder = placeholder,
            enabled = enabled,
            isError = isError,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = imeAction)
        )
    }
}

internal fun sanitizeDecimalInput(raw: String): String {
    val normalized = raw.replace(',', '.')
    var dotSeen = false
    val out = StringBuilder(normalized.length)
    for (ch in normalized) {
        if (ch.isDigit()) {
            out.append(ch)
        } else if (ch == '.' && !dotSeen) {
            dotSeen = true
            out.append(ch)
        }
    }
    return out.toString()
}

internal fun parseDistanceKm(raw: String): Double? {
    val normalized = raw.trim().replace(',', '.')
    if (normalized.isEmpty()) return null
    return normalized.toDoubleOrNull()?.takeIf { it >= 0.0 && !it.isNaN() && !it.isInfinite() }
}
