package dev.stride.reader.record

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.core.content.ContextCompat
import dev.stride.reader.CompactTextField
import dev.stride.reader.R
import dev.stride.reader.TopBar
import dev.stride.reader.localized

@Composable
internal fun SensorsScreen(close: () -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { SensorStore(context) }
    val ble = remember(context) { BleSensorManager(context) }
    DisposableEffect(ble) {
        onDispose { ble.stopScan() }
    }

    var saved by remember { mutableStateOf(SensorRole.entries.associateWith { store.get(it) }) }
    var wheelText by remember { mutableStateOf(store.wheelCircumferenceMm().toString()) }
    var scanningRole by remember { mutableStateOf<SensorRole?>(null) }
    val scanned = remember { mutableStateListOf<ScannedBleDevice>() }
    var scanError by remember { mutableStateOf("") }

    fun refreshSaved() {
        saved = SensorRole.entries.associateWith { store.get(it) }
    }

    fun hasBlePermissions(): Boolean {
        val required = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return required.all {
            ContextCompat.checkSelfPermission(context, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    fun beginScan(role: SensorRole) {
        scanned.clear()
        scanError = ""
        val ok = ble.startScan(role) { dev ->
            val idx = scanned.indexOfFirst { it.address == dev.address }
            if (idx >= 0) scanned[idx] = dev else scanned.add(dev)
            scanned.sortWith(compareByDescending<ScannedBleDevice> { it.matchesRole }.thenByDescending { it.rssi })
        }
        if (!ok) scanError = localized(R.string.enable_bluetooth)
    }

    var pendingRole by remember { mutableStateOf<SensorRole?>(null) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        val role = pendingRole
        pendingRole = null
        if (role != null && hasBlePermissions()) {
            scanningRole = role
            beginScan(role)
        } else if (role != null) {
            scanError = localized(R.string.bluetooth_denied)
        }
    }

    fun requestScan(role: SensorRole) {
        if (hasBlePermissions()) {
            scanningRole = role
            beginScan(role)
        } else {
            pendingRole = role
            val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
            }
            permLauncher.launch(perms)
        }
    }

    BackHandler { close() }
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            TopBar(stringResource(R.string.ble_sensors), close) {}
            HorizontalDivider(color = colors.outlineVariant)
            if (scanError.isNotEmpty()) {
                Text(scanError, Modifier.padding(16.dp), color = colors.error)
            }
            Column(
                Modifier.widthIn(max = 680.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SensorRole.entries.forEach { role ->
                    val bound = saved[role]
                    Card(
                        Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = colors.surfaceVariant.copy(alpha = 0.45f))
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(role.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            Text(
                                bound?.let { "${it.name} (${it.address})" } ?: stringResource(R.string.not_chosen),
                                style = MaterialTheme.typography.bodySmall,
                                color = colors.onSurfaceVariant
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedButton(onClick = { requestScan(role) }) {
                                    Text(if (bound == null) stringResource(R.string.find) else stringResource(R.string.replace))
                                }
                                if (bound != null) {
                                    TextButton(onClick = {
                                        store.remove(role)
                                        refreshSaved()
                                        // Pick up the change in an ongoing recording without a stop.
                                        TrackRecorder.reloadSettings(context)
                                    }) { Text(stringResource(R.string.delete), color = colors.error) }
                                }
                            }
                            if (role == SensorRole.BIKE_SPEED) {
                                CompactTextField(
                                    value = wheelText,
                                    onValueChange = { raw ->
                                        val digits = raw.filter(Char::isDigit).take(4)
                                        wheelText = digits
                                        digits.toIntOrNull()?.takeIf { it in 500..3500 }?.let {
                                            store.setWheelCircumferenceMm(it)
                                        }
                                    },
                                    label = stringResource(R.string.wheel_circumference),
                                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number)
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    scanningRole?.let { role ->
        Dialog(onDismissRequest = {
            ble.stopScan()
            scanningRole = null
        }) {
            Surface(shape = MaterialTheme.shapes.large) {
                Column(Modifier.padding(16.dp).fillMaxWidth().heightIn(max = 420.dp)) {
                    Text(role.label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.choose_ble_device), style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Spacer(Modifier.height(8.dp))
                    if (scanned.isEmpty()) {
                        Text(stringResource(R.string.searching_devices), Modifier.padding(vertical = 24.dp), color = colors.onSurfaceVariant)
                    } else {
                        LazyColumn(Modifier.weight(1f, fill = false)) {
                            items(scanned, key = { it.address }) { dev ->
                                Row(
                                    Modifier.fillMaxWidth().clickable {
                                        store.save(role, dev.address, dev.name, dev.randomAddress)
                                        refreshSaved()
                                        // Pick up the new sensor in an ongoing recording without a stop.
                                        TrackRecorder.reloadSettings(context)
                                        ble.stopScan()
                                        scanningRole = null
                                    }.padding(vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            dev.name,
                                            fontWeight = if (dev.matchesRole) FontWeight.Bold else FontWeight.Medium
                                        )
                                        val details = buildList {
                                            add(dev.address)
                                            if (dev.servicesLabel.isNotEmpty()) add(dev.servicesLabel)
                                            else if (dev.matchesRole) add(stringResource(R.string.compatible))
                                        }.joinToString(" · ")
                                        Text(
                                            details,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = if (dev.matchesRole) colors.primary else colors.onSurfaceVariant
                                        )
                                    }
                                    Text("${dev.rssi} dBm", style = MaterialTheme.typography.bodySmall)
                                }
                                HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        TextButton(onClick = {
                            ble.stopScan()
                            scanningRole = null
                        }) { Text(stringResource(R.string.close)) }
                    }
                }
            }
        }
    }
}
