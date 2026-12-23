package dev.stride.reader.settings

import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.stride.reader.*
import dev.stride.reader.R

@Composable
internal fun HideAddressDialog(
    path: String,
    metric: Boolean,
    onDismiss: () -> Unit,
    onCountChanged: (Int) -> Unit
) {
    val account = LocalAccount.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val state = remember { HideAddressState(scope, path, onCountChanged, account.settings) }
    val search = state.search
    val busy = state.busy
    val loading = state.loading

    var confirmDelete by remember { mutableStateOf<PrivateLocationItem?>(null) }
    var confirmReposition by remember { mutableStateOf<PrivateLocationItem?>(null) }

    LaunchedEffect(state.version) { state.load() }
    LaunchedEffect(search.query, state.chosen, state.data?.athleteLat, state.data?.athleteLng) { state.find() }

    Dialog(
        onDismissRequest = { if (!busy) onDismiss() },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .fillMaxHeight(0.88f)
                .padding(12.dp),
            shape = RoundedCornerShape(18.dp),
            color = colors.surface
        ) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 16.dp, end = 6.dp, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        stringResource(R.string.hidden_addresses),
                        Modifier.weight(1f),
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    IconButton(onClick = { state.reload() }, enabled = !loading && !busy) {
                        Icon(Icons.Default.Refresh, stringResource(R.string.refresh), tint = Orange)
                    }
                    TextButton(onClick = onDismiss, enabled = !busy) {
                        Text(stringResource(R.string.close))
                    }
                }
                if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                else HorizontalDivider(color = colors.outlineVariant)

                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    val loaded = state.data
                    if (state.loadError != null && loaded == null) {
                        Text(requireNotNull(state.loadError), color = colors.error, fontSize = 13.sp)
                        Button(
                            onClick = { state.reload() },
                            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                            shape = ButtonShape
                        ) { Text(stringResource(R.string.retry)) }
                    } else if (loaded != null) {
                        Text(
                            stringResource(R.string.hidden_addresses_note),
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariant
                        )

                        RoundedSearch(
                            query = search.query,
                            label = stringResource(R.string.address_search),
                            placeholder = stringResource(R.string.address_hint),
                            modifier = Modifier.fillMaxWidth(),
                            edit = state::type
                        )
                        if (search.searching) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                        search.error?.let { Text(it, color = colors.error, fontSize = 12.sp) }

                        if (state.chosen == null && search.results.isNotEmpty()) {
                            Surface(
                                shape = RoundedCornerShape(12.dp),
                                tonalElevation = 2.dp,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column {
                                    search.results.take(6).forEachIndexed { idx, suggestion ->
                                        if (idx > 0) HorizontalDivider(color = colors.outlineVariant)
                                        Text(
                                            suggestion.displayLabel,
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clickable(enabled = !busy) {
                                                    state.choose(suggestion)
                                                }
                                                .padding(horizontal = 12.dp, vertical = 10.dp),
                                            fontSize = 13.sp
                                        )
                                    }
                                }
                            }
                        } else if (state.chosen == null && search.nothingFound) {
                            Text(stringResource(R.string.nothing_found), fontSize = 12.sp, color = colors.onSurfaceVariant)
                        }

                        val radiusOptions = loaded.radiiOptions.map {
                            it.meters.toString() to StravaSettingsParser.formatPrivacyRadius(it.meters, metric)
                        }
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CompactPillDropdown(
                                options = radiusOptions,
                                selected = state.radius.toString(),
                                prefix = stringResource(R.string.radius_prefix),
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                                onSelect = { chosen -> chosen.toIntOrNull()?.let { state.radius = it } }
                            )
                            Button(
                                onClick = state::add,
                                enabled = !busy && state.chosen != null,
                                colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                                shape = ButtonShape
                            ) { Text(stringResource(R.string.add)) }
                        }

                        state.error?.let { Text(it, color = colors.error, fontSize = 13.sp) }
                        state.message?.let { Text(it, color = colors.primary, fontSize = 13.sp) }

                        HorizontalDivider(color = colors.outlineVariant)
                        Text(
                            stringResource(R.string.your_addresses, loaded.privateLocations.size),
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold,
                            color = colors.primary
                        )

                        if (loaded.privateLocations.isEmpty()) {
                            Text(stringResource(R.string.hidden_addresses_empty), fontSize = 13.sp, color = colors.onSurfaceVariant)
                        } else {
                            loaded.privateLocations.forEach { item ->
                                PrivateLocationCard(
                                    item = item,
                                    metric = metric,
                                    enabled = !busy,
                                    onReposition = { confirmReposition = item },
                                    onDelete = { confirmDelete = item }
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    val deleting = confirmDelete
    if (deleting != null) {
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text(stringResource(R.string.delete_address_question)) },
            text = {
                Text(
                    if (state.data?.isAthleteUnder18 == true) {
                        stringResource(R.string.delete_address_warning, deleting.address)
                    } else {
                        stringResource(R.string.delete_address_confirm, deleting.address)
                    }
                )
            },
            dismissButton = {
                TextButton(onClick = { confirmDelete = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmDelete = null
                    state.delete(deleting)
                }) { Text(stringResource(R.string.delete), color = colors.error) }
            }
        )
    }

    val repositioning = confirmReposition
    if (repositioning != null) {
        AlertDialog(
            onDismissRequest = { confirmReposition = null },
            title = { Text(stringResource(R.string.move_zone_question)) },
            text = {
                Text(stringResource(R.string.move_zone_warning, repositioning.address))
            },
            dismissButton = {
                TextButton(onClick = { confirmReposition = null }) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                TextButton(onClick = {
                    confirmReposition = null
                    state.reposition(repositioning)
                }) { Text(stringResource(R.string.move_zone)) }
            }
        )
    }
}

@Composable
private fun PrivateLocationCard(
    item: PrivateLocationItem,
    metric: Boolean,
    enabled: Boolean,
    onReposition: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var preview by remember(item.mapUrl) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(item.mapUrl) {
        preview = item.mapUrl?.let { url -> optional("Карта скрытого адреса") { Images.map(url) } }
    }
    Surface(
        shape = RoundedCornerShape(14.dp),
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            preview?.let { bmp ->
                Image(
                    bmp,
                    item.address,
                    Modifier.fillMaxWidth().height(120.dp).clip(RoundedCornerShape(10.dp)),
                    contentScale = ContentScale.Crop
                )
            }
            Text(item.address, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            item.radiusMeters?.let { meters ->
                Text(
                    stringResource(R.string.hidden_radius, StravaSettingsParser.formatPrivacyRadius(meters, metric)),
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariant
                )
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(
                    onClick = onReposition,
                    enabled = enabled && !item.repositionRateLimited,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(
                        if (item.repositionRateLimited) stringResource(R.string.move_unavailable) else stringResource(R.string.move_zone),
                        fontSize = 13.sp
                    )
                }
                TextButton(
                    onClick = onDelete,
                    enabled = enabled,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) {
                    Text(stringResource(R.string.delete), color = colors.error, fontSize = 13.sp)
                }
            }
        }
    }
}
