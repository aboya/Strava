package dev.stride.reader.settings

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.ProfileNotice
import kotlinx.coroutines.launch

@Composable
internal fun StravaSettingsScreen(state: TimelineState) {
    val account = LocalAccount.current
    val context = LocalContext.current
    val scope = screenScope()
    val snackbar = retain("snackbar") { SnackbarHostState() }
    val colors = MaterialTheme.colorScheme

    val settings = retain("settings") { AccountSettingsState(scope, { snackbar.showSnackbar(it) }, account.settings) }
    LoadOnce("load", settings.snapshot.version) { if (!state.demo) settings.load() }

    val saving = settings.saving
    val loading = settings.snapshot.loading
    var showLocationDialog by remember { mutableStateOf(false) }
    var showHideAddressDialog by remember { mutableStateOf(false) }

    val photoPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        settings.uploadAvatar { p ->
            account.settings.uploadAvatar(context.applicationContext, uri, p.athleteId, p.formToken, p.csrfToken)
        }
    }

    BackHandler(enabled = saving || showLocationDialog || showHideAddressDialog) {
        if (showLocationDialog && !saving) showLocationDialog = false
        else if (showHideAddressDialog && !saving) showHideAddressDialog = false
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            TopBar(stringResource(R.string.account_settings), { if (!saving) state.nav.pop() }) {
                if (!state.demo) {
                    IconButton(onClick = { settings.snapshot.reload() }, enabled = !loading && !saving) {
                        Icon(Icons.Default.Refresh, stringResource(R.string.refresh), tint = Orange)
                    }
                }
            }
            if (loading || saving) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            else HorizontalDivider(color = colors.outlineVariant)

            Box(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
                when {
                    state.demo -> ProfileNotice(stringResource(R.string.sign_in_for_account))
                    settings.snapshot.value == null && !settings.snapshot.failed -> Unit
                    settings.snapshot.value == null -> Column(
                        Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(stringResource(R.string.account_load_failed, settings.snapshot.failure?.message.orEmpty()), color = colors.error)
                        Button(
                            onClick = { settings.snapshot.reload() },
                            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                            shape = ButtonShape
                        ) { Text(stringResource(R.string.retry)) }
                    }
                    else -> {
                        val profile = settings.profile
                        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
                            if (profile != null) {
                                ProfileForm(profile, settings, { photoPicker.launch("image/*") }, { showLocationDialog = true })
                                settings.display?.let { SectionGap(); DisplaySection(it, settings) }
                                settings.privacy?.let { SectionGap(); PrivacySection(it, settings) { showHideAddressDialog = true } }
                                settings.email?.let { SectionGap(); EmailSection(it, settings) }
                            }
                        }
                    }
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }
        }
    }

    val currentMapVisibility = settings.privacy?.mapVisibility
    if (showHideAddressDialog && currentMapVisibility != null) {
        HideAddressDialog(
            path = currentMapVisibility.hideAddressPath,
            metric = settings.metric,
            onDismiss = { showHideAddressDialog = false },
            onCountChanged = settings::privateLocations
        )
    }

    val currentProfile = settings.profile
    if (showLocationDialog && currentProfile != null) {
        LocationPickerDialog(
            initialText = currentProfile.locationDisplay,
            enabled = !saving,
            onDismiss = { showLocationDialog = false },
            onSelect = { chosen ->
                showLocationDialog = false
                settings.setLocation(chosen)
            }
        )
    }
}

@Composable
private fun SectionGap() = HorizontalDivider(thickness = 6.dp, color = MaterialTheme.colorScheme.surfaceVariant)

internal fun settingsError(err: Throwable, fallback: String): String = when (err) {
    is HttpFailure -> StravaSettingsParser.parseErrorMessage(err.detail) ?: "$fallback (HTTP ${err.status})"
    is FormRejected -> "$fallback (${Failure.of(err).message})"
    else -> err.message?.takeIf { it.isNotBlank() } ?: fallback
}
