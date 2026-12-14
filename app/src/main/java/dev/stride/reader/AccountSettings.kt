package dev.stride.reader

import android.util.Patterns
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun SettingsButton(session: Session) {
    var show by remember { mutableStateOf(false) }
    IconButton(onClick = { show = true }) {
        Icon(Icons.Default.Settings, "Настройки")
    }
    if (show) AccountSettings(session) { show = false }
}

@Composable
internal fun AccountSettings(session: Session, close: () -> Unit) {
    val scope = rememberCoroutineScope()
    val mapStore = rememberMapStore()
    var maps by remember { mutableStateOf(MapSettings()) }
    var useMapy by remember { mutableStateOf(false) }
    var mapKey by remember { mutableStateOf("") }
    var removeKey by remember { mutableStateOf(false) }
    var mapReadFailed by remember { mutableStateOf(false) }
    var accountReadFailed by remember { mutableStateOf(false) }
    var email by remember { mutableStateOf("") }
    var savedEmail by remember { mutableStateOf("") }
    var savedPassword by remember { mutableStateOf(false) }
    var password by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(true) }
    var reset by remember { mutableStateOf(false) }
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
        busy = false
    }

    fun applyChanges() {
        val changeAccount = !reset && (email.trim() != savedEmail || password.isNotEmpty())
        val changeMap = !reset && (removeKey || mapKey.isNotEmpty() || useMapy != maps.enabled)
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
                }
            }.onSuccess {
                password = ""
                mapKey = ""
                close()
                if (reset || changeAccount) session.accountChanged(reset)
            }.onFailure {
                error = "Не удалось изменить данные на телефоне."
                busy = false
            }
        }
    }

    AlertDialog(
        shape = RoundedCornerShape(16.dp),
        containerColor = MaterialTheme.colorScheme.surface,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = { if (!busy) close() },
        title = { Text(if (reset) "Удалить данные входа?" else "Настройки", fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (reset) {
                    Text("Email и пароль будут удалены с этого телефона. Приложение завершит сеанс.")
                } else {
                    Text("Вход в Strava", style = MaterialTheme.typography.titleMedium)
                    if (accountReadFailed) {
                        Text("Не удалось прочитать данные входа. Удалите их и сохраните заново.",
                            color = MaterialTheme.colorScheme.error)
                    }
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = email, onValueChange = { email = it; error = "" },
                        label = { Text("Email Strava") }, singleLine = true, enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next)
                    )
                    OutlinedTextField(
                        modifier = Modifier.fillMaxWidth(),
                        value = password, onValueChange = { password = it; error = "" },
                        label = { Text(if (keepPassword) "Новый пароль" else "Пароль") },
                        placeholder = { if (keepPassword) Text("Оставить сохранённый") },
                        singleLine = true, enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)
                    )
                    Text(if (keepPassword) "Оставьте поле пустым, чтобы сохранить текущий пароль."
                        else "Данные хранятся на этом телефоне в зашифрованном виде.",
                        style = MaterialTheme.typography.bodySmall)
                    if (savedEmail.isNotEmpty() || accountReadFailed) {
                        TextButton(onClick = { reset = true; error = "" }, enabled = !busy) {
                            Text("Удалить данные входа", color = MaterialTheme.colorScheme.error)
                        }
                    }
                    HorizontalDivider()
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
                        OutlinedTextField(
                            modifier = Modifier.fillMaxWidth(),
                            value = mapKey, onValueChange = { mapKey = it.trim(); error = "" },
                            label = { Text("API-ключ Mapy.com") },
                            placeholder = { if (maps.hasKey) Text("Оставить сохранённый") },
                            singleLine = true, enabled = !busy,
                            visualTransformation = PasswordVisualTransformation(),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)
                        )
                    }
                    Text(when {
                        removeKey -> "При сохранении ключ будет удалён."
                        mapReadFailed -> "Не удалось прочитать ключ. Введите его заново."
                        maps.hasKey && mapKey.isEmpty() -> "Ключ сохранён. Для замены введите новый."
                        else -> "Для Mapy.com нужен ключ проекта."
                    } + if (useMapy) "" else " Сейчас выбрана OpenStreetMap.",
                        style = MaterialTheme.typography.bodySmall)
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
                }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (error.isNotEmpty()) Text(error, color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            Button(enabled = !busy, onClick = { applyChanges() }, shape = ButtonShape,
                colors = ButtonDefaults.buttonColors(
                    containerColor = if (reset) MaterialTheme.colorScheme.error else Orange,
                    contentColor = Color.White
                )) {
                Text(if (reset) "Удалить" else "Сохранить", fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = {
            TextButton(enabled = !busy, onClick = { if (reset) reset = false else close() }) { Text("Отмена") }
        }
    )
}
