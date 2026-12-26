package dev.stride.reader.settings

import android.util.Patterns
import android.view.Window
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.map.MapSettings
import dev.stride.reader.map.rememberMapStore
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
    IconButton(onClick = open) { Icon(Icons.Default.Settings, stringResource(R.string.settings)) }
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
    var savedFullTracking by remember { mutableStateOf(true) }
    var fullTracking by remember { mutableStateOf(true) }
    val favoriteSports = AppGraph.of(context).sports
    var sports by remember { mutableStateOf(favoriteSports.codes) }
    val training = session.timeline.training
    // The website knows more sports than the application. Without its list the known ones are offered.
    if (session.screen == Screen.FEED) LaunchedEffect(training) {
        training.loadOptions { session.timeline.account.activities.trainingOptions() }
    }
    var email by remember { mutableStateOf("") }
    var savedEmail by remember { mutableStateOf("") }
    var savedPassword by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var reset by remember { mutableStateOf(false) }
    var openSensors by remember { mutableStateOf(false) }
    var openVpn by remember { mutableStateOf(false) }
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
            }
        runCatching { withContext(Dispatchers.IO) { sensorStore.gpsPollSeconds() } }
            .onSuccess {
                savedGpsPollSeconds = it
                gpsPollText = it.toString()
            }
        runCatching { withContext(Dispatchers.IO) { sensorStore.fullTracking() } }
            .onSuccess {
                savedFullTracking = it
                fullTracking = it
            }
        busy = false
    }

    // After the loading above: coming back must not read the form again over what is typed.
    if (openSensors) {
        dev.stride.reader.record.SensorsScreen { openSensors = false }
        return
    }
    if (openVpn) {
        VpnSettingsScreen(AppGraph.of(context).vpn) { enabled ->
            enabled?.let { savedConfig = savedConfig.copy(vpnEnabled = it) }
            openVpn = false
        }
        return
    }

    fun applyChanges() {
        val changeAccount = !reset && (email.trim() != savedEmail || password.isNotEmpty())
        val changeMap = !reset && (removeKey || mapKey.isNotEmpty() || useMapy != maps.enabled)
        val parsedTimeout = parseTimeoutSeconds(timeoutText)
        val changeNetwork = !reset && timeoutText.trim() != savedConfig.timeoutSeconds.toString()
        val parsedGpsPoll = parseGpsPollSeconds(gpsPollText)
        val changeGpsPoll = !reset && gpsPollText.trim() != savedGpsPollSeconds.toString()
        val changeFullTracking = !reset && fullTracking != savedFullTracking
        if (changeAccount && !Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()) {
            error = localized(R.string.check_email)
            return
        }
        if (changeAccount && password.isEmpty() && !keepPassword && savedPassword) {
            error = localized(R.string.new_address_password)
            return
        }
        if (changeMap && useMapy && !maps.hasKey && mapKey.isEmpty()) {
            error = localized(R.string.mapy_key_required)
            return
        }
        if (changeMap && mapKey.any { it !in '!'..'~' }) {
            error = localized(R.string.mapy_key_invalid)
            return
        }
        if (changeNetwork && parsedTimeout == null) {
            error = localized(R.string.timeout_range, MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS)
            return
        }
        if (changeGpsPoll && parsedGpsPoll == null) {
            error = localized(R.string.gps_interval_range, MIN_GPS_POLL_SECONDS, MAX_GPS_POLL_SECONDS)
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
                        val next = networkStore.readConfig().copy(timeoutSeconds = parsedTimeout)
                        networkStore.saveConfig(next)
                        HttpTransport.configure(next)
                    }
                    if (changeGpsPoll && parsedGpsPoll != null) {
                        sensorStore.setGpsPollSeconds(parsedGpsPoll)
                    }
                    if (changeFullTracking) sensorStore.setFullTracking(fullTracking)
                }
            }.onSuccess {
                password = ""
                mapKey = ""
                if (changeGpsPoll || changeFullTracking) TrackRecorder.reloadSettings(context)
                if (!reset && sports != favoriteSports.codes) favoriteSports.save(sports)
                close()
                if (reset || changeAccount) session.accountChanged(reset)
            }.onFailure {
                error = localized(R.string.phone_data_failed)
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
            TopBar(if (reset) stringResource(R.string.sign_in_data) else stringResource(R.string.settings), ::back) {
                TextButton(enabled = !busy, onClick = ::applyChanges) {
                    Text(if (reset) stringResource(R.string.delete) else stringResource(R.string.save),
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
                    Text(stringResource(R.string.delete_sign_in_question), style = MaterialTheme.typography.titleMedium)
                    Text(stringResource(R.string.delete_sign_in_warning),
                        Modifier.padding(vertical = 8.dp))
                    TextButton(onClick = ::back, enabled = !busy) { Text(stringResource(R.string.cancel)) }
                    return@Column
                }
                Text(stringResource(R.string.sign_in_title), style = MaterialTheme.typography.titleMedium)
                if (accountReadFailed) {
                    Text(stringResource(R.string.sign_in_data_unreadable), color = colors.error)
                }
                CompactTextField(email, { email = it; error = "" }, "Email Strava", enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next))
                val secret = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)
                CompactTextField(password, { password = it; error = "" }, if (keepPassword) stringResource(R.string.new_password) else stringResource(R.string.password),
                    enabled = !busy, visualTransformation = PasswordVisualTransformation(), keyboardOptions = secret)
                Text(if (keepPassword) stringResource(R.string.password_keep_hint)
                    else stringResource(R.string.data_encrypted),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (savedEmail.isNotEmpty() || accountReadFailed) {
                    TextButton(onClick = { reset = true; error = "" }, enabled = !busy) {
                        Text(stringResource(R.string.delete_sign_in), color = colors.error)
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
                    Text(stringResource(R.string.use_mapy), style = MaterialTheme.typography.titleMedium)
                }
                if (!removeKey) {
                    CompactTextField(mapKey, { mapKey = it.trim(); error = "" }, stringResource(R.string.mapy_key),
                        enabled = !busy, visualTransformation = PasswordVisualTransformation(), keyboardOptions = secret)
                }
                Text(when {
                    removeKey -> stringResource(R.string.key_will_be_deleted)
                    mapReadFailed -> stringResource(R.string.key_unreadable)
                    maps.hasKey && mapKey.isEmpty() -> stringResource(R.string.key_saved)
                    else -> stringResource(R.string.mapy_key_needed)
                } + if (useMapy) "" else stringResource(R.string.openstreetmap_selected),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                if (maps.hasKey || mapReadFailed) {
                    TextButton(onClick = {
                        removeKey = !removeKey
                        useMapy = !removeKey && maps.enabled
                        mapKey = ""
                        error = ""
                    }, enabled = !busy) {
                        Text(if (removeKey) stringResource(R.string.restore_key) else stringResource(R.string.delete_mapy_key))
                    }
                }
                HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant)
                Text(stringResource(R.string.favorite_sports), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                FavoriteSportsField(training.options?.sports ?: Sport.labels, sports, !busy) { sports = it; error = "" }
                Text(stringResource(R.string.favorite_sports_note), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                HorizontalDivider(Modifier.padding(top = 12.dp), color = colors.outlineVariant)
                Text(stringResource(R.string.request_timeout), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                CompactTextField(timeoutText, { timeoutText = it.filter(Char::isDigit).take(3); error = "" },
                    stringResource(R.string.timeout_seconds), enabled = !busy,
                    isError = timeoutText.isNotEmpty() && parseTimeoutSeconds(timeoutText) == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done))
                Text(stringResource(R.string.timeout_note, MIN_TIMEOUT_SECONDS, MAX_TIMEOUT_SECONDS, DEFAULT_TIMEOUT_SECONDS) +
                    stringResource(R.string.timeout_advice),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                HorizontalDivider(Modifier.padding(top = 12.dp), color = colors.outlineVariant)
                Text(stringResource(R.string.vpn), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                Text(if (!savedConfig.vpnEnabled) stringResource(R.string.vpn_off)
                    else VpnTransport.status.message.ifEmpty { stringResource(R.string.vpn_on) },
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                OutlinedButton(onClick = { openVpn = true }, enabled = !busy, modifier = Modifier.padding(top = 8.dp)) {
                    Text(stringResource(R.string.vpn_set_up))
                }
                HorizontalDivider(Modifier.padding(top = 12.dp), color = colors.outlineVariant)
                Text(stringResource(R.string.track_recording), Modifier.padding(top = 12.dp), style = MaterialTheme.typography.titleMedium)
                CompactTextField(
                    gpsPollText,
                    { gpsPollText = it.filter(Char::isDigit).take(2); error = "" },
                    stringResource(R.string.gps_poll_seconds),
                    enabled = !busy,
                    isError = gpsPollText.isNotEmpty() && parseGpsPollSeconds(gpsPollText) == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done)
                )
                Text(
                    stringResource(R.string.timeout_note, MIN_GPS_POLL_SECONDS, MAX_GPS_POLL_SECONDS, DEFAULT_GPS_POLL_SECONDS) +
                        stringResource(R.string.gps_poll_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant
                )
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .toggleable(fullTracking, enabled = !busy, role = Role.Checkbox) { fullTracking = it; error = "" },
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(fullTracking, onCheckedChange = null, enabled = !busy)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(R.string.full_tracking))
                }
                Text(stringResource(R.string.full_tracking_note), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                OutlinedButton(
                    onClick = { openSensors = true },
                    enabled = !busy,
                    modifier = Modifier.padding(top = 8.dp)
                ) {
                    Text(stringResource(R.string.setup_ble_sensors))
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
                        Text(stringResource(R.string.sign_out))
                    }
                }
            }
        }
    }
}
