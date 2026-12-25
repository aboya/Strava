package dev.stride.reader.settings

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.vpncore.catalog.VpnField
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException

/** [close] gets whether the VPN is on after saving, or null when nothing was saved. */
@Composable
internal fun VpnSettingsScreen(api: VpnRequests, close: (Boolean?) -> Unit) {
    val scope = rememberCoroutineScope()
    val state = remember(api) { VpnSettingsState(scope, api) }
    LaunchedEffect(state) { state.load() }
    BackHandler { close(null) }
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            TopBar(stringResource(R.string.vpn_set_up), { close(null) }) {
                TextButton(enabled = !state.busy, onClick = { state.save { close(it) } }) {
                    Text(stringResource(R.string.save), color = colors.primary, fontWeight = FontWeight.Bold)
                }
            }
            if (state.busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            else HorizontalDivider(color = colors.outlineVariant)
            if (state.message.isNotEmpty()) Text(state.message,
                Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(16.dp),
                color = if (state.failed) colors.error else colors.onSurface)
            Column(Modifier.widthIn(max = 680.dp).fillMaxWidth().imePadding().verticalScroll(rememberScrollState()).padding(16.dp)) {
                CheckRow(stringResource(R.string.use_vpn), state.enabled, !state.busy, state::enable)
                Text(stringResource(R.string.vpn_kind), Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleMedium)
                CompactPillDropdown(state.kinds.map { it.id to it.label }, state.kind.id, enabled = !state.busy, onSelect = state::choose)
                state.kind.description?.let { Note(it) }
                val values = state.settings
                state.fields.forEach { field -> key(state.kind.id, field.key) { VpnFieldInput(field, state) } }
                state.kind.details(values).forEach { Note(it) }
                state.kind.warnings(values).forEach { Note(it, error = true) }
                OutlinedButton(onClick = state::check, enabled = !state.busy, modifier = Modifier.padding(top = 12.dp)) {
                    Text(stringResource(R.string.vpn_check))
                }
                Note(stringResource(R.string.vpn_encrypted))
            }
        }
    }
}

@Composable
private fun VpnFieldInput(field: VpnField, state: VpnSettingsState) {
    val value = state.settings[field.key]
    val enabled = !state.busy
    when (field) {
        is VpnField.Text -> CompactTextField(value, { state.edit(field, it) }, field.label, enabled = enabled,
            placeholder = if (field.hint.isEmpty()) field.label else "${field.label}: ${field.hint}",
            visualTransformation = if (field.secret) PasswordVisualTransformation() else VisualTransformation.None,
            keyboardOptions = KeyboardOptions(autoCorrect = false, imeAction = ImeAction.Next, keyboardType = when {
                field.secret -> KeyboardType.Password
                field.uri -> KeyboardType.Uri
                else -> KeyboardType.Text
            }))
        is VpnField.Number -> {
            Text(field.label, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
            CompactTextField(value, { state.edit(field, it.filter(Char::isDigit).take(5)) }, field.label, enabled = enabled,
                isError = !state.fits(field, value),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Next))
        }
        is VpnField.Toggle -> {
            val on = state.settings.bool(field.key, field.defaultValue)
            CheckRow(field.label, on, enabled) { state.edit(field, it.toString()) }
            if (!on) field.offWarning?.let { Note(it, error = true) }
        }
        is VpnField.File -> FileInput(field, state)
        is VpnField.Choice -> {
            Text(field.label, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.bodyMedium)
            if (field.multiple) {
                val chosen = state.settings.list(field.key)
                field.options.forEach { option ->
                    CheckRow(option.label, option.value in chosen, enabled) { state.toggle(field, option.value) }
                }
            } else CompactPillDropdown(field.options.map { it.value to it.label }, value, enabled = enabled) { state.edit(field, it) }
        }
    }
    field.note?.let { Note(it) }
}

@Composable
private fun FileInput(field: VpnField.File, state: VpnSettingsState) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            guarded { withContext(Dispatchers.IO) { context.readDocument(uri, field.maxBytes) } }
                .onSuccess { (name, text) -> state.pick(field, name, text) }
                .onFailure { state.unreadable() }
        }
    }
    // Providers give .ovpn and .conf files all sorts of types.
    OutlinedButton(onClick = { picker.launch(arrayOf("*/*")) }, enabled = !state.busy, modifier = Modifier.padding(top = 8.dp)) {
        Text(stringResource(R.string.vpn_pick_file, field.label))
    }
}

/** The name and the text of a picked file. One byte over [maxBytes] is enough to refuse it. */
private fun Context.readDocument(uri: Uri, maxBytes: Int): Pair<String, String> {
    val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
        ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
    val stream = contentResolver.openInputStream(uri) ?: throw IOException("no stream")
    val bytes = stream.use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (out.size() <= maxBytes) {
            val read = input.read(buffer)
            if (read < 0) break
            out.write(buffer, 0, read)
        }
        out.toByteArray()
    }
    return name to String(bytes, Charsets.UTF_8)
}

@Composable
private fun CheckRow(label: String, checked: Boolean, enabled: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(checked, enabled = enabled, role = Role.Checkbox, onValueChange = change),
        verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null, enabled = enabled)
        Spacer(Modifier.width(12.dp))
        Text(label, style = MaterialTheme.typography.bodyLarge)
    }
}

@Composable
private fun Note(text: String, error: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Text(text, Modifier.padding(top = 4.dp), style = MaterialTheme.typography.bodySmall,
        color = if (error) colors.error else colors.onSurfaceVariant)
}
