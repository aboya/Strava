package dev.stride.reader

import android.util.Patterns
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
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
        Icon(Icons.Default.Settings, "Настройки входа")
    }
    if (show) AccountSettings(session) { show = false }
}

@Composable
private fun AccountSettings(session: Session, close: () -> Unit) {
    val scope = rememberCoroutineScope()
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
            .onFailure { error = "Не удалось открыть хранилище. Удалите старые данные и сохраните заново." }
        busy = false
    }

    fun applyChanges() {
        if (!reset && !Patterns.EMAIL_ADDRESS.matcher(email.trim()).matches()) {
            error = "Проверьте адрес электронной почты."
            return
        }
        if (!reset && password.isEmpty() && !keepPassword && savedPassword) {
            error = "Введите пароль для нового адреса."
            return
        }
        busy = true
        scope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    if (reset) session.accounts.delete()
                    else {
                        val old = session.accounts.read() ?: Account("", "")
                        session.accounts.save(old.updated(email.trim(), password))
                    }
                }
            }.onSuccess {
                password = ""
                close()
                session.accountChanged(reset)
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
        title = { Text(if (reset) "Удалить данные входа?" else "Настройки входа", fontWeight = FontWeight.Bold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                if (reset) {
                    Text("Email и пароль будут удалены с этого телефона. Приложение завершит сеанс.")
                } else {
                    OutlinedTextField(
                        value = email, onValueChange = { email = it; error = "" },
                        label = { Text("Email Strava") }, singleLine = true, enabled = !busy,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, imeAction = ImeAction.Next)
                    )
                    OutlinedTextField(
                        value = password, onValueChange = { password = it; error = "" },
                        label = { Text(if (keepPassword) "Новый пароль" else "Пароль") },
                        placeholder = { if (keepPassword) Text("Оставить сохранённый") },
                        singleLine = true, enabled = !busy,
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Done)
                    )
                    Text(if (keepPassword) "Пароль сохранён. Оставьте поле пустым, чтобы его не менять."
                        else "Данные хранятся на этом телефоне в зашифрованном виде.",
                        style = MaterialTheme.typography.bodyMedium)
                    if (savedEmail.isNotEmpty() || error.isNotEmpty()) {
                        TextButton(onClick = { reset = true; error = "" }, enabled = !busy) {
                            Text("Удалить данные входа", color = MaterialTheme.colorScheme.error)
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
