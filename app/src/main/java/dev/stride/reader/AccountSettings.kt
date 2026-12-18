package dev.stride.reader

import android.util.Patterns
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.stride.reader.record.DEFAULT_GPS_POLL_SECONDS
import dev.stride.reader.record.MAX_GPS_POLL_SECONDS
import dev.stride.reader.record.MIN_GPS_POLL_SECONDS
import dev.stride.reader.record.SensorStore
import dev.stride.reader.record.TrackRecorder
import dev.stride.reader.record.parseGpsPollSeconds
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun SettingsButton(open: () -> Unit) {
    IconButton(onClick = open) { Icon(Icons.Default.Settings, "Настройки") }
}

@Composable
internal fun AccountSettings(session: Session, window: Window, close: () -> Unit) {
    DisposableEffect(window) {
        val secure = window.attributes.flags and FLAG_SECURE != 0
        window.addFlags(FLAG_SECURE)
        onDispose { if (!secure) window.clearFlags(FLAG_SECURE) }
    }
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val mapStore = rememberMapStore()
    val networkStore = remember(context) { NetworkSettings(context) }
    val sensorStore = remember(context) { SensorStore(context) }
    var maps by remember { mutableStateOf(MapSettings()) }
    var useMapy by remember { mutableStateOf(false) }
    var mapKey by remember { mutableStateOf("") }
    var removeKey by remember { mutableStateOf(false) }
    var mapReadFailed by remember { mutableStateOf(false) }
    var accountReadFailed by remember { mutableStateOf(false) }
    var savedConfig by remember { mutableStateOf(NetworkConfig()) }
    var timeoutText by remember { mutableStateOf(DEFAULT_TIMEOUT_SECONDS.toString()) }
    var savedGpsPollSeconds by remember { mutableIntStateOf(DEFAULT_GPS_POLL_SECONDS) }
    var gpsPollText by remember { mutableStateOf(DEFAULT_GPS_POLL_SECONDS.toString()) }
    var vpnEnabled by remember { mutableStateOf(false) }
    var vpnSource by remember { mutableStateOf(VpnSourceOption.DEFAULT) }
    var email by remember { mutableStateOf("") }
    var savedEmail by remember { mutableStateOf("") }
    var savedPassword by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var reset by remember { mutableStateOf(false) }
    var openSensors by remember { mutableStateOf(false) }
    if (openSensors) {
        dev.stride.reader.record.SensorsScreen { openSensors = false }
        return
    }
    val keepPassword = savedPassword && email.trim().equals(savedEmail, ignoreCase = true)

    LaunchedEffect(Unit) {
        runCatching { withContext(Dispatchers.IO) { session.accounts.read() } }
            .onSuccess {
                savedEmail = it?.email.orEmpty()
                email = savedEmail
                savedPassword = !it?.password.isNullOrEmpty()
            }
            .onFailure { accountReadFailed = true }
        runCatching { withContext(Dispatchers.IO) { MapSettings(mapStore.read()) } }
            .onSuccess {
                maps = it
                useMapy = it.enabled
            }
            .onFailure { mapReadFailed = true }
        runCatching { withContext(Dispatchers.IO) { networkStore.readConfig() } }
            .onSuccess {
                savedConfig = it
                timeoutText = it.timeoutSeconds.toString()
                vpnEnabled = it.vpnEnabled
                vpnSource = it.vpnSource
            }
        runCatching { withContext(Dispatchers.IO) { sensorStore.gpsPollSeconds() } }
            .onSuccess {
                savedGpsPollSeconds = it
                gpsPollText = it.toString()
            }
        busy = false
    }

    fun applyChanges() {
        val changeAccount = !reset && (email.trim() != savedEmail || password.isNotEmpty())
        val changeMap = !reset && (removeKey || mapKey.isNotEmpty() || useMapy != maps.enabled)
        val parsedTimeout = parseTimeoutSeconds(timeoutText)
        val changeNetwork = !reset && (
            timeoutText.trim() != savedConfig.timeoutSeconds.toString() ||
            vpnEnabled != savedConfig.vpnEnabled ||
            vpnSource != savedConfig.vpnSource
        )
        val parsedGpsPoll = parseGpsPollSeconds(gpsPollText)
        val changeGpsPoll = !reset && gpsPollText.trim() != savedGpsPollSeconds.toString()
        if (changeAccount && !Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()) {
            error = "Проверьте адрес электронной почты."
            return
        }
        if (changeAccount && password.isEmpty() && !keepPassword && savedPassword) {
            error = "Введите пароль для нового адреса."
            return
        }
        if (changeMap && useMapy && !maps.hasKey && mapKey.isEmpty()) {
            error = "Введите API-ключ, чтобы включить Mapy.com."
            return
        }
        if (changeMap && mapKey.any { it !in '!'..'~' }) {
            error = "Проверьте API-ключ Mapy.com. В нём не должно быть пробелов и кириллицы."
            return
        }
        if (changeNetwork && parsedTimeout == null) {
            error = "Введите таймаут от $MIN_TIMEOUT_SECONDS до $MAX_TIMEOUT_SECONDS секунд."
            return
        }
        if (changeGpsPoll && parsedGpsPoll == null) {
            error = "Введите интервал GPS от $MIN_GPS_POLL_SECONDS до $MAX_GPS_POLL_SECONDS секунд."
            return
        }
        busy = true
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    if (reset) session.accounts.delete()
                    else if (changeAccount) {
                        val old = session.accounts.read() ?: Account("", "")
                        session.accounts.save(old.updated(email.trim(), password))
                    }
                    if (changeMap) {
                        val record = maps.updated(useMapy, mapKey, removeKey).record
                        if (record == null) mapStore.delete() else mapStore.save(record)
                    }
                    if (changeNetwork && parsedTimeout != null) {
                        val next = NetworkConfig(parsedTimeout, vpnEnabled, vpnSource)
                        networkStore.saveConfig(next)
                        HttpTransport.configure(next)
                    }
                    if (changeGpsPoll && parsedGpsPoll != null) {
                        sensorStore.setGpsPollSeconds(parsedGpsPoll)
                    }
                }
            }.onSuccess {
                password = ""
                mapKey = ""
                if (changeGpsPoll) TrackRecorder.reloadSettings(context)
                close()
                if (reset || changeAccount) session.accountChanged(reset)
            }.onFailure {
                error = "Не удалось изменить данные на телефоне."
                busy = false
            }
        }
    }

    fun back() {
        if (busy) return
        if (reset) {
            reset = false
            error = ""
        } else close()
    }
    BackHandler { back() }
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            TopBar(if (reset) "Данные входа" else "Настройки", ::back) {
                TextButton(enabled = !busy, onClick = ::applyChanges) {
                    Text(if (reset) "Удалить" else "Сохранить",
                        color = if (reset) colors.error else colors.primary, fontWeight = FontWeight.Bold)
                }
            }
            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            else HorizontalDivider(color = colors.outlineVariant)
            if (error.isNotEmpty()) Text(error, Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(16.dp),
                color = colors.error)
            Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().verticalScroll(rememberScrollState())
                .padding(16.dp)) {
                if (reset) {
                    Text("Удалить данные входа?", style = MaterialTheme.typography.titleMedium)
                    Text("Email и пароль будут удалены с этого телефона. Приложение завершит сеанс.",
                        Modifier.padding(vertical = 8.dp))
                    TextButton(onClick = ::back, enabled = !busy) { Text("Отмена") }
                    return@Column
                }
                Text("Вход в Strava", style = MaterialTheme.typography.titleMedium)
                if (accountReadFailed) {
                    Text("Не удалось прочитать данные входа. Удалите их и сохраните заново.", color = colors.error)
                }
                CompactTextField(email, { email = it; error = "" }, "Email Strava", enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next))
                val secret = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)
                CompactTextField(password, { password = it; error = "" }, if (keepPassword) "Новый пароль" else "Пароль",
                    enabled = !busy, visualTransformation = PasswordVisualTransformation(), keyboardOptions = secret)
                Text(if (keepPassword) "Оставьте поле пустым, чтобы сохранить текущий пароль."
                    else "Данные хранятся на этом телефоне в зашифрованном виде.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (savedEmail.isNotEmpty() || accountReadFailed) {
                    TextButton(onClick = { reset = true; error = "" }, enabled = !busy) {
                        Text("Удалить данные входа", color = colors.error)
                    }
                }
                HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(useMapy, enabled = !busy && !removeKey, role = Role.Checkbox) {
                        useMapy = it
                        error = ""
                    }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(useMapy, onCheckedChange = null, enabled = !busy && !removeKey)
                    Spacer(Modifier.width(12.dp))
                    Text("Использовать Mapy.com", style = MaterialTheme.typography.titleMedium)
                }
                if (!removeKey) {
                    CompactTextField(mapKey, { mapKey = it.trim(); error = "" }, "API-ключ Mapy.com",
                        enabled = !busy, visualTransformation = PasswordVisualTransformation(), keyboardOptions = secret)
                }
                Text(when {
                    removeKey -> "При сохранении ключ будет удалён."
                    mapReadFailed -> "Не удалось прочитать ключ. Введите его заново."
                    maps.hasKey && mapKey.isEmpty() -> "Ключ сохранён. Для замены введите новый."
                    else -> "Для Mapy.com нужен ключ проекта."
                } + if (useMapy) "" else " Сейчас выбрана OpenStreetMap.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (maps.hasKey || mapReadFailed) {
                    TextButton(onClick = {
                        removeKey = !removeKey
                        useMapy = !removeKey && maps.enabled
                        mapKey = ""
                        error = ""
                    }, enabled = !busy) {
                        Text(if (removeKey) "Вернуть ключ" else "Удалить ключ Mapy.com")
                    }
                }
                HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant)
                Text("Таймаут запросов", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                CompactTextField(timeoutText, { timeoutText = it.filter(Char::isDigit).take(3); error = "" },
                    "Таймаут (секунды)", enabled = !busy,
                    isError = timeoutText.isNotEmpty() && parseTimeoutSeconds(timeoutText) == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done))
                Text("От $MIN_TIMEOUT_SECONDS до $MAX_TIMEOUT_SECONDS сек (по умолчанию $DEFAULT_TIMEOUT_SECONDS). " +
                    "Увеличьте, если детали сегмента или тренировки не успевают загрузиться.",
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                HorizontalDivider(Modifier.padding(top = 12.dp), color = colors.outlineVariant)
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(vpnEnabled, enabled = !busy, role = Role.Checkbox) {
                        vpnEnabled = it
                        error = ""
                    }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(vpnEnabled, onCheckedChange = null, enabled = !busy)
                    Spacer(Modifier.width(12.dp))
                    Text("Включить VPN (списки GitHub)", style = MaterialTheme.typography.titleMedium)
                }
                if (vpnEnabled) {
                    VpnSourceOption.entries.forEach { option ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 40.dp)
                            .selectable(selected = vpnSource == option, enabled = !busy, role = Role.RadioButton) {
                                vpnSource = option
                                error = ""
                            }, verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = vpnSource == option, onClick = null, enabled = !busy)
                            Spacer(Modifier.width(8.dp))
                            Text(option.label, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
                val vpnNote = when {
                    !vpnEnabled -> "Запросы идут напрямую с устройства."
                    VpnTransport.status.message.isNotEmpty() -> VpnTransport.status.message
                    else -> "Трафик API идёт через встроенный туннель NativeVpn по публичным спискам GitHub."
                }
                Text(vpnNote, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                HorizontalDivider(Modifier.padding(top = 12.dp), color = colors.outlineVariant)
                Text("Запись трека", Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                CompactTextField(
                    gpsPollText,
                    { gpsPollText = it.filter(Char::isDigit).take(2); error = "" },
                    "Опрос GPS (секунды)",
                    enabled = !busy,
                    isError = gpsPollText.isNotEmpty() && parseGpsPollSeconds(gpsPollText) == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done)
                )
                Text(
                    "От $MIN_GPS_POLL_SECONDS до $MAX_GPS_POLL_SECONDS сек (по умолчанию $DEFAULT_GPS_POLL_SECONDS). " +
                        "GPS опрашивается с этим интервалом, после чего фильтр решает, записывать ли точку.",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
                OutlinedButton(
                    onClick = { openSensors = true },
                    enabled = !busy,
                    modifier = Modifier.padding(top = 8.dp)
                ) {
                    Text("Настроить BLE-датчики")
                }
                if (session.screen == Screen.FEED) {
                    HorizontalDivider(Modifier.padding(top = 16.dp), color = colors.outlineVariant)
                    OutlinedButton(
                        onClick = { close(); session.logout() },
                        enabled = !busy,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.error),
                        modifier = Modifier.padding(top = 12.dp)
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ExitToApp, null)
                        Spacer(Modifier.width(8.dp))
                        Text("Выйти")
                    }
                }
            }
        }
    }
}
