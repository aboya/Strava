package dev.stride.reader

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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.activity.ManualWorkoutDraft
import dev.stride.reader.activity.ManualWorkoutException
import dev.stride.reader.activity.ManualWorkoutForm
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
internal fun ManualWorkoutScreen(state: TimelineState, expired: () -> Unit) {
    // Outlives this screen: the message with «Открыть» shows after it closed.
    val scope = remember(state) { state.screens.entry(TimelineState.FEED).retained.scope }
    var reloadKey by retain("reloadKey") { mutableIntStateOf(0) }
    var form by retain("form") { mutableStateOf<ManualWorkoutForm?>(null) }
    var loadError by retain("loadError") { mutableStateOf<String?>(null) }
    var submitError by retain("submitError") { mutableStateOf<String?>(null) }
    var saving by retain("saving") { mutableStateOf(false) }

    var sport by rememberSaveable { mutableStateOf("Run") }
    var title by rememberSaveable { mutableStateOf("") }
    var hoursText by rememberSaveable { mutableStateOf("0") }
    var minutesText by rememberSaveable { mutableStateOf("") }
    var secondsText by rememberSaveable { mutableStateOf("0") }
    var distanceText by rememberSaveable { mutableStateOf("") }
    var date by rememberSaveable { mutableStateOf(LocalDate.now()) }
    var time by rememberSaveable { mutableStateOf(LocalTime.now().withSecond(0).withNano(0)) }
    var description by rememberSaveable { mutableStateOf("") }
    var visibility by rememberSaveable { mutableStateOf("everyone") }

    var showDatePicker by remember { mutableStateOf(false) }
    var showTimePicker by remember { mutableStateOf(false) }

    LoadOnce("form.load", reloadKey) {
        if (state.demo) {
            form = null
            loadError = null
            return@LoadOnce
        }
        loadError = null
        try {
            form = ActivityApi.manualWorkoutForm()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            expired()
        } catch (err: Exception) {
            loadError = when (err) {
                is ManualWorkoutException -> err.message
                is HttpFailure -> "Не удалось загрузить форму Strava (HTTP ${err.status})."
                else -> "Не удалось загрузить форму ручной тренировки."
            }
        }
    }

    LaunchedEffect(form) {
        val loaded = form ?: return@LaunchedEffect
        if (sport !in loaded.sports && loaded.sports.isNotEmpty()) sport = loaded.sports.first()
        if (loaded.audiences.isNotEmpty() && visibility !in loaded.audiences) visibility = loaded.defaultVisibility
    }

    val hours = hoursText.toIntOrNull() ?: 0
    val minutes = minutesText.toIntOrNull() ?: 0
    val seconds = secondsText.toIntOrNull() ?: 0
    val totalSeconds = hours * 3600 + minutes * 60 + seconds
    val parsedDistanceKm = parseDistanceKm(distanceText)
    val canSubmit = !saving && totalSeconds > 0 && parsedDistanceKm != null && (state.demo || form != null)

    fun leave() {
        if (!saving) state.pop()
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
                }) { Text("ОК") }
            },
            dismissButton = {
                TextButton(onClick = { showDatePicker = false }) { Text("Отмена") }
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
            title = { Text("Время начала") },
            text = { TimePicker(state = pickerState) },
            confirmButton = {
                TextButton(onClick = {
                    time = LocalTime.of(pickerState.hour, pickerState.minute)
                    showTimePicker = false
                }) { Text("ОК") }
            },
            dismissButton = {
                TextButton(onClick = { showTimePicker = false }) { Text("Отмена") }
            }
        )
    }

    val dateFormatter = remember { DateTimeFormatter.ofPattern("dd.MM.yyyy") }
    val timeFormatter = remember { DateTimeFormatter.ofPattern("HH:mm") }
    val sportOptions = form?.sports ?: Sport.common.keys.toList()
    val sportNames = remember(form) { form?.sportLabels.orEmpty() + Sport.labels }
    val audienceOptions = form?.audiences.orEmpty()
    val defaultTitle = ManualWorkoutParser.defaultTitleForSport(sport)

    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
                TopBar("Добавить вручную", ::leave) {
                    TextButton(
                        enabled = canSubmit,
                        onClick = {
                            val distKm = parsedDistanceKm ?: return@TextButton
                            if (totalSeconds <= 0 || saving) return@TextButton
                            if (state.demo) {
                                state.pop()
                                scope.launch {
                                    state.snackbar.showSnackbar("Пример: тренировка «${title.trim().ifEmpty { defaultTitle }}» создана")
                                }
                                return@TextButton
                            }
                            val activeForm = form ?: return@TextButton
                            saving = true
                            submitError = null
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
                                try {
                                    val activityId = ActivityApi.createManualWorkout(activeForm, draft)
                                    state.store.refreshInBackground(state.store[FeedType.MINE], expired, forceWeek = true)
                                    state.pop()
                                    val result = state.snackbar.showSnackbar(
                                        message = "Тренировка добавлена: $resolvedTitle",
                                        actionLabel = "Открыть",
                                        duration = SnackbarDuration.Short
                                    )
                                    if (result == SnackbarResult.ActionPerformed) {
                                        state.openCreatedActivity(
                                            activityId,
                                            resolvedTitle,
                                            Sport.labels[sport] ?: sport
                                        )
                                    }
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: LoginRequired) {
                                    expired()
                                } catch (err: Exception) {
                                    submitError = when (err) {
                                        is ManualWorkoutException -> err.message
                                        is HttpFailure -> if (err.status == 422) {
                                            "Strava отклонила значения. Проверьте дату, время и дистанцию."
                                        } else {
                                            "Ошибка Strava (HTTP ${err.status})."
                                        }
                                        else -> "Не удалось создать тренировку. Проверьте подключение."
                                    }
                                } finally {
                                    saving = false
                                }
                            }
                        }
                    ) {
                        Text("Создать", fontWeight = FontWeight.Bold)
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (saving || (!state.demo && form == null && loadError == null)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                }
                loadError?.let { msg ->
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(msg, color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f), fontSize = 13.sp)
                        TextButton(onClick = { reloadKey++ }, enabled = !saving) { Text("Повторить") }
                    }
                }
                submitError?.let { msg ->
                    Text(msg, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp), fontSize = 14.sp)
                }
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Text("Длительность", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DurationField(
                            value = hoursText,
                            onValueChange = { hoursText = it.filter(Char::isDigit).take(2) },
                            label = "Часы",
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
                            label = "Минуты",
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
                            label = "Секунды",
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
                        label = "Расстояние (км)",
                        placeholder = "Расстояние (км), например 5.0",
                        enabled = !saving,
                        isError = distanceText.isNotEmpty() && parsedDistanceKm == null,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next)
                    )
                    Choice("Вид спорта", sport, sportOptions, sportNames, !saving) {
                        sport = it
                    }
                    CompactTextField(
                        value = title,
                        onValueChange = { title = it },
                        label = "Название",
                        placeholder = defaultTitle,
                        enabled = !saving,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
                    )
                    Text("Начало тренировки", fontWeight = FontWeight.Bold, fontSize = 14.sp)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { showDatePicker = true },
                            enabled = !saving,
                            shape = ButtonShape,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Дата: ${date.format(dateFormatter)}", color = MaterialTheme.colorScheme.onSurface)
                        }
                        OutlinedButton(
                            onClick = { showTimePicker = true },
                            enabled = !saving,
                            shape = ButtonShape,
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Время: ${time.format(timeFormatter)}", color = MaterialTheme.colorScheme.onSurface)
                        }
                    }
                    if (audienceOptions.isNotEmpty()) {
                        Choice("Кто видит тренировку", visibility, audienceOptions, visibilityNames, !saving) {
                            visibility = it
                        }
                    }
                    CompactTextField(
                        value = description,
                        onValueChange = { description = it },
                        label = "Описание",
                        placeholder = "Описание (необязательно)",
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
