package dev.stride.reader.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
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
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.ProfileNotice
import dev.stride.reader.club.sorted
import dev.stride.reader.map.sportName
import kotlinx.coroutines.launch

private sealed interface GearDialogState {
    data object AddBike : GearDialogState
    data class EditShoe(val shoe: ShoeGear?) : GearDialogState
    data class ConfirmDelete(val title: String, val isBike: Boolean, val id: String) : GearDialogState
}

@Composable
internal fun GearScreen(timeline: TimelineState) {
    val account = LocalAccount.current
    val scope = screenScope()
    val snackbar = retain("snackbar") { SnackbarHostState() }
    val colors = MaterialTheme.colorScheme

    val state = retain("state") { GearState({ snackbar.showSnackbar(it) }, account.gear) }
    val gear = state.gear
    val loading = state.lists.loading
    val busy = state.busy
    var showRetiredBikes by retain("showRetiredBikes") { mutableStateOf(false) }
    var showRetiredShoes by retain("showRetiredShoes") { mutableStateOf(false) }
    var dialog by retain("dialog") { mutableStateOf<GearDialogState?>(null) }

    LoadOnce("load", state.lists.version) { if (!timeline.demo) state.load() }

    fun change(message: String, block: suspend GearRequests.(GearData) -> Unit) {
        scope.launch { state.change(message, { dialog = null }, block) }
    }

    BackHandler(enabled = busy || dialog != null) {
        if (!busy && dialog != null) dialog = null
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            TopBar("Gear", { if (!busy) timeline.nav.pop() }) {
                if (!timeline.demo) {
                    IconButton(onClick = { state.lists.reload() }, enabled = !loading && !busy) {
                        Icon(Icons.Default.Refresh, stringResource(R.string.refresh), tint = Orange)
                    }
                }
            }
            if (loading || busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            else HorizontalDivider(color = colors.outlineVariant)

            Box(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
                when {
                    timeline.demo -> ProfileNotice(stringResource(R.string.sign_in_for_gear))
                    gear == null && !state.lists.failed -> Unit
                    state.lists.failed && gear == null -> Column(
                        Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(stringResource(R.string.gear_load_failed, state.lists.failure?.message.orEmpty()), color = colors.error)
                        Button(
                            onClick = { state.lists.reload() },
                            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                            shape = ButtonShape
                        ) { Text(stringResource(R.string.retry)) }
                    }
                    else -> {
                        val data = gear ?: return@Box
                        val distUnit = if (data.metric) stringResource(R.string.unit_km) else stringResource(R.string.unit_miles)
                        val activeBikes = data.bikes.filter { it.active }
                        val retiredBikes = data.bikes.filterNot { it.active }
                        val activeShoes = data.shoes.filter { it.active }
                        val retiredShoes = data.shoes.filterNot { it.active }

                        Column(
                            Modifier
                                .fillMaxSize()
                                .verticalScroll(rememberScrollState())
                                .padding(bottom = 24.dp)
                        ) {
                            GearSectionHeader(stringResource(R.string.bikes), R.drawable.ic_ride, !busy) {
                                dialog = GearDialogState.AddBike
                            }
                            if (activeBikes.isEmpty()) {
                                Text(
                                    stringResource(R.string.bikes_empty),
                                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                    color = colors.onSurfaceVariant,
                                    fontSize = 14.sp
                                )
                            } else {
                                activeBikes.forEachIndexed { idx, bike ->
                                    if (idx > 0) HorizontalDivider(Modifier.padding(start = 16.dp), color = colors.outlineVariant)
                                    BikeItemRow(
                                        bike = bike,
                                        distUnit = distUnit,
                                        enabled = !busy,
                                        onToggleRetire = {
                                            change(localized(R.string.bike_archived)) { setBikeRetired(it.csrfToken, bike.id, true) }
                                        },
                                        onDelete = {
                                            dialog = GearDialogState.ConfirmDelete(bike.name, isBike = true, id = bike.id)
                                        }
                                    )
                                }
                            }
                            if (retiredBikes.isNotEmpty()) {
                                ArchiveToggleRow(showRetiredBikes, retiredBikes.size, !busy) {
                                    showRetiredBikes = !showRetiredBikes
                                }
                                if (showRetiredBikes) {
                                    retiredBikes.forEach { bike ->
                                        HorizontalDivider(Modifier.padding(start = 16.dp), color = colors.outlineVariant)
                                        BikeItemRow(
                                            bike = bike,
                                            distUnit = distUnit,
                                            enabled = !busy,
                                            onToggleRetire = {
                                                change(localized(R.string.bike_restored)) { setBikeRetired(it.csrfToken, bike.id, false) }
                                            },
                                            onDelete = {
                                                dialog = GearDialogState.ConfirmDelete(bike.name, isBike = true, id = bike.id)
                                            }
                                        )
                                    }
                                }
                            }

                            HorizontalDivider(Modifier.padding(top = 4.dp), thickness = 6.dp, color = colors.surfaceVariant)

                            GearSectionHeader(stringResource(R.string.shoes), R.drawable.ic_shoe, !busy) {
                                dialog = GearDialogState.EditShoe(null)
                            }
                            if (activeShoes.isEmpty()) {
                                Text(
                                    stringResource(R.string.shoes_empty),
                                    Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                                    color = colors.onSurfaceVariant,
                                    fontSize = 14.sp
                                )
                            } else {
                                activeShoes.forEachIndexed { idx, shoe ->
                                    if (idx > 0) HorizontalDivider(Modifier.padding(start = 16.dp), color = colors.outlineVariant)
                                    ShoeItemRow(
                                        shoe = shoe,
                                        metric = data.metric,
                                        distUnit = distUnit,
                                        enabled = !busy,
                                        onEdit = { dialog = GearDialogState.EditShoe(shoe) },
                                        onToggleRetire = {
                                            change(localized(R.string.shoes_archived)) { setShoeRetired(it.athleteId, it.csrfToken, shoe.id, true) }
                                        },
                                        onDelete = {
                                            dialog = GearDialogState.ConfirmDelete(shoe.displayName, isBike = false, id = shoe.id)
                                        }
                                    )
                                }
                            }
                            if (retiredShoes.isNotEmpty()) {
                                ArchiveToggleRow(showRetiredShoes, retiredShoes.size, !busy) {
                                    showRetiredShoes = !showRetiredShoes
                                }
                                if (showRetiredShoes) {
                                    retiredShoes.forEach { shoe ->
                                        HorizontalDivider(Modifier.padding(start = 16.dp), color = colors.outlineVariant)
                                        ShoeItemRow(
                                            shoe = shoe,
                                            metric = data.metric,
                                            distUnit = distUnit,
                                            enabled = !busy,
                                            onEdit = { dialog = GearDialogState.EditShoe(shoe) },
                                            onToggleRetire = {
                                                change(localized(R.string.shoes_restored)) { setShoeRetired(it.athleteId, it.csrfToken, shoe.id, false) }
                                            },
                                            onDelete = {
                                                dialog = GearDialogState.ConfirmDelete(shoe.displayName, isBike = false, id = shoe.id)
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
            }
        }
    }

    val data = gear
    when (val currentDialog = dialog) {
        GearDialogState.AddBike -> if (data != null) {
            AddBikeDialog(
                metric = data.metric,
                availableSports = data.bikeDefaultSports,
                busy = busy,
                onDismiss = { if (!busy) dialog = null },
                onSubmit = { draft ->
                    change(localized(R.string.bike_added)) { createBike(it.csrfToken, draft) }
                }
            )
        }
        is GearDialogState.EditShoe -> if (data != null) {
            ShoeDialog(
                existing = currentDialog.shoe,
                metric = data.metric,
                availableSports = data.shoeDefaultSports,
                brands = data.brands,
                busy = busy,
                onDismiss = { if (!busy) dialog = null },
                onSubmit = { draft ->
                    val shoe = currentDialog.shoe
                    if (shoe == null) {
                        change(localized(R.string.shoes_added)) { createShoe(it.athleteId, it.csrfToken, draft) }
                    } else {
                        change(localized(R.string.shoes_updated)) { updateShoe(it.athleteId, it.csrfToken, shoe.id, draft) }
                    }
                }
            )
        }
        is GearDialogState.ConfirmDelete -> AlertDialog(
            onDismissRequest = { if (!busy) dialog = null },
            title = { Text(stringResource(R.string.delete_gear_question)) },
            text = { Text(stringResource(R.string.delete_gear_warning, currentDialog.title)) },
            dismissButton = {
                TextButton(onClick = { dialog = null }, enabled = !busy) { Text(stringResource(R.string.cancel)) }
            },
            confirmButton = {
                TextButton(
                    enabled = !busy,
                    onClick = {
                        if (currentDialog.isBike) {
                            change(localized(R.string.bike_deleted)) { deleteBike(it.csrfToken, currentDialog.id) }
                        } else {
                            change(localized(R.string.shoes_deleted)) { deleteShoe(it.athleteId, it.csrfToken, currentDialog.id) }
                        }
                    }
                ) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
            }
        )
        null -> Unit
    }
}

@Composable
private fun GearSectionHeader(title: String, iconRes: Int, enabled: Boolean, onAdd: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(painterResource(iconRes), null, Modifier.size(20.dp), tint = Orange)
        Spacer(Modifier.width(8.dp))
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        TextButton(
            onClick = onAdd,
            enabled = enabled,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)
        ) {
            Icon(Icons.Default.Add, null, Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text(stringResource(R.string.add), fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun ArchiveToggleRow(expanded: Boolean, count: Int, enabled: Boolean, onClick: () -> Unit) {
    Text(
        if (expanded) stringResource(R.string.archive_hide, count) else stringResource(R.string.archive_show, count),
        Modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = MaterialTheme.colorScheme.primary
    )
}

@Composable
private fun GearInlineAction(label: String, color: Color, enabled: Boolean, onClick: () -> Unit) {
    Text(
        label,
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 4.dp),
        fontSize = 12.sp,
        fontWeight = FontWeight.Medium,
        color = if (enabled) color else color.copy(alpha = 0.5f)
    )
}

@Composable
private fun BikeItemRow(
    bike: BikeGear,
    distUnit: String,
    enabled: Boolean,
    onToggleRetire: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                bike.name,
                Modifier.weight(1f).padding(end = 8.dp),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (bike.active) colors.onSurface else colors.onSurfaceVariant
            )
            Text("${bike.totalDistance} $distUnit", fontSize = 13.sp, color = colors.onSurfaceVariant)
        }
        val subtitle = listOfNotNull(
            bike.defaultSports.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = stringResource(R.string.default_prefix), transform = GearLabels::sportName),
            bike.description.takeIf { it.isNotBlank() }
        )
        if (subtitle.isNotEmpty()) {
            Text(
                subtitle.joinToString(" · "),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = if (bike.defaultSports.isNotEmpty()) colors.primary else colors.onSurfaceVariant
            )
        }
        Row(Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GearInlineAction(if (bike.active) stringResource(R.string.archive) else stringResource(R.string.restore), colors.onSurfaceVariant, enabled, onToggleRetire)
            GearInlineAction(stringResource(R.string.delete), colors.error, enabled, onDelete)
        }
    }
}

@Composable
private fun ShoeItemRow(
    shoe: ShoeGear,
    metric: Boolean,
    distUnit: String,
    enabled: Boolean,
    onEdit: () -> Unit,
    onToggleRetire: () -> Unit,
    onDelete: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                shoe.displayName,
                Modifier.weight(1f).padding(end = 8.dp),
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (shoe.active) colors.onSurface else colors.onSurfaceVariant
            )
            Text("${shoe.totalDistance} $distUnit", fontSize = 13.sp, color = colors.onSurfaceVariant)
        }
        if (shoe.defaultSports.isNotEmpty()) {
            Text(
                stringResource(R.string.default_prefix) + shoe.defaultSports.joinToString(", ", transform = GearLabels::sportName),
                fontSize = 12.sp,
                lineHeight = 16.sp,
                color = colors.primary
            )
        }
        val meta = listOfNotNull(
            shoe.notificationDistanceMeters?.let { stringResource(R.string.reminder, GearLabels.formatNotificationDistance(it, metric)) },
            shoe.description.takeIf { it.isNotBlank() }
        )
        if (meta.isNotEmpty()) {
            Text(meta.joinToString(" · "), fontSize = 12.sp, lineHeight = 16.sp, color = colors.onSurfaceVariant)
        }
        Row(Modifier.padding(top = 2.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            GearInlineAction(stringResource(R.string.change), colors.primary, enabled, onEdit)
            GearInlineAction(if (shoe.active) stringResource(R.string.archive) else stringResource(R.string.restore), colors.onSurfaceVariant, enabled, onToggleRetire)
            GearInlineAction(stringResource(R.string.delete), colors.error, enabled, onDelete)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SportTogglePills(
    availableSports: List<String>,
    selectedSports: Set<String>,
    enabled: Boolean,
    onToggle: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        availableSports.forEach { sport ->
            val checked = sport in selectedSports
            Box(
                Modifier
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (checked) Orange else colors.onSurface.copy(alpha = 0.08f))
                    .clickable(enabled = enabled) { onToggle(sport) }
                    .padding(horizontal = 10.dp, vertical = 6.dp)
            ) {
                Text(
                    GearLabels.sportName(sport),
                    fontSize = 12.sp,
                    fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (checked) Color.Black else colors.onSurface
                )
            }
        }
    }
}

@Composable
private fun AddBikeDialog(
    metric: Boolean,
    availableSports: List<String>,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (BikeDraft) -> Unit
) {
    val minWeight = if (metric) 2.3 else 5.0
    val maxWeight = if (metric) 68.7 else 151.4
    val weightUnit = if (metric) stringResource(R.string.unit_kg) else stringResource(R.string.unit_pounds)

    var name by remember { mutableStateOf("") }
    var frameType by remember { mutableStateOf("3") }
    var weightText by remember { mutableStateOf("") }
    var brand by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var notes by remember { mutableStateOf("") }
    var selectedSports by remember { mutableStateOf(emptySet<String>()) }
    var error by remember { mutableStateOf<String?>(null) }

    val frameOptions = remember { GearLabels.bikeFrameTypes.map { it.first.toString() to it.second } }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.add_bike)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactTextField(name, { name = it; error = null }, stringResource(R.string.name_field), enabled = !busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
                CompactPillDropdown(
                    options = frameOptions,
                    selected = frameType,
                    prefix = stringResource(R.string.frame_prefix),
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    onSelect = { frameType = it }
                )
                CompactTextField(
                    weightText,
                    { weightText = it.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' }; error = null },
                    stringResource(R.string.weight_field, weightUnit),
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next)
                )
                CompactTextField(brand, { brand = it }, stringResource(R.string.brand), enabled = !busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
                CompactTextField(model, { model = it }, stringResource(R.string.model), enabled = !busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
                CompactTextField(notes, { notes = it }, stringResource(R.string.notes), enabled = !busy, minLines = 2, maxLines = 4)

                Text(
                    stringResource(R.string.default_sport),
                    Modifier.padding(top = 4.dp, bottom = 2.dp),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SportTogglePills(availableSports, selectedSports, !busy) { sport ->
                    selectedSports = if (sport in selectedSports) selectedSports - sport else selectedSports + sport
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    val trimmedName = name.trim()
                    val weight = weightText.trim().replace(',', '.').toDoubleOrNull()
                    if (trimmedName.isEmpty()) {
                        error = localized(R.string.bike_name_required)
                        return@TextButton
                    }
                    if (weight == null || weight < minWeight || weight > maxWeight) {
                        error = localized(R.string.weight_between, minWeight, maxWeight, weightUnit)
                        return@TextButton
                    }
                    onSubmit(
                        BikeDraft(
                            name = trimmedName,
                            frameType = frameType.toIntOrNull() ?: 3,
                            weight = weight,
                            brandName = brand,
                            modelName = model,
                            notes = notes,
                            defaultSports = availableSports.filter { it in selectedSports }
                        )
                    )
                }
            ) { Text(stringResource(R.string.save)) }
        }
    )
}

@Composable
private fun ShoeDialog(
    existing: ShoeGear?,
    metric: Boolean,
    availableSports: List<String>,
    brands: List<String>,
    busy: Boolean,
    onDismiss: () -> Unit,
    onSubmit: (ShoeDraft) -> Unit
) {
    val notificationOptions = remember(metric, existing?.notificationDistanceMeters) {
        val base = GearLabels.shoeNotificationOptionsMeters(metric)
        val cur = existing?.notificationDistanceMeters
        val list = if (cur != null && cur !in base) (base + cur).sorted() else base
        list.map { it.toString() to GearLabels.formatNotificationDistance(it, metric) }
    }
    val defaultNotify = (if (metric) 650_000 else (400 * METERS_PER_MILE).toInt()).toString()

    var brand by remember { mutableStateOf(existing?.brandName.orEmpty()) }
    var model by remember { mutableStateOf(existing?.modelName.orEmpty()) }
    var nickname by remember { mutableStateOf(existing?.nickname.orEmpty()) }
    var description by remember { mutableStateOf(existing?.description.orEmpty()) }
    var notifyEnabled by remember { mutableStateOf(existing == null || existing.notificationDistanceMeters != null) }
    var notifyMeters by remember { mutableStateOf(existing?.notificationDistanceMeters?.toString() ?: defaultNotify) }
    var showBrandSuggestions by remember { mutableStateOf(false) }
    var showBrandPicker by remember { mutableStateOf(false) }
    var selectedSports by remember { mutableStateOf(existing?.defaultSports?.toSet().orEmpty()) }
    var error by remember { mutableStateOf<String?>(null) }

    val matchingBrands = remember(brand, brands) {
        val q = brand.trim()
        if (q.isEmpty()) brands
        else brands.filter { it.contains(q, ignoreCase = true) }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (existing == null) stringResource(R.string.add_shoes) else stringResource(R.string.edit_shoes)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                CompactTextField(
                    brand,
                    { brand = it; showBrandSuggestions = it.isNotBlank(); error = null },
                    stringResource(R.string.brand_field),
                    enabled = !busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next),
                    trailing = if (brands.isNotEmpty()) ({
                        IconButton(onClick = { showBrandPicker = true; showBrandSuggestions = false }, enabled = !busy) {
                            Icon(Icons.Default.ArrowDropDown, stringResource(R.string.choose_brand))
                        }
                    }) else null
                )
                if (showBrandSuggestions && matchingBrands.isNotEmpty()) {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 260.dp)
                    ) {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 260.dp)) {
                            items(matchingBrands) { b ->
                                Text(
                                    b,
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable(enabled = !busy) { brand = b; showBrandSuggestions = false }
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    fontSize = 14.sp
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                    }
                }
                CompactTextField(model, { model = it; error = null }, stringResource(R.string.shoe_model_field), enabled = !busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
                CompactTextField(nickname, { nickname = it }, stringResource(R.string.name_optional), enabled = !busy,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next))
                CompactTextField(description, { description = it }, stringResource(R.string.notes), enabled = !busy, minLines = 2, maxLines = 4)

                Row(Modifier.fillMaxWidth().padding(top = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.mileage_reminder), Modifier.weight(1f), fontSize = 13.sp)
                    Switch(checked = notifyEnabled, onCheckedChange = { notifyEnabled = it }, enabled = !busy)
                }
                if (notifyEnabled) {
                    CompactPillDropdown(
                        options = notificationOptions,
                        selected = notifyMeters,
                        prefix = stringResource(R.string.threshold_prefix),
                        enabled = !busy,
                        modifier = Modifier.fillMaxWidth(),
                        onSelect = { notifyMeters = it }
                    )
                }

                Text(
                    stringResource(R.string.default_sport),
                    Modifier.padding(top = 4.dp, bottom = 2.dp),
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                SportTogglePills(availableSports, selectedSports, !busy) { sport ->
                    selectedSports = if (sport in selectedSports) selectedSports - sport else selectedSports + sport
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp)) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text(stringResource(R.string.cancel)) }
        },
        confirmButton = {
            TextButton(
                enabled = !busy,
                onClick = {
                    val trimmedBrand = brand.trim()
                    val trimmedModel = model.trim()
                    if (trimmedBrand.isEmpty()) {
                        error = localized(R.string.brand_required)
                        return@TextButton
                    }
                    if (trimmedModel.isEmpty()) {
                        error = localized(R.string.shoe_model_required)
                        return@TextButton
                    }
                    onSubmit(
                        ShoeDraft(
                            brandName = trimmedBrand,
                            modelName = trimmedModel,
                            nickname = nickname,
                            description = description,
                            notificationDistanceMeters = if (notifyEnabled) notifyMeters.toIntOrNull() else null,
                            defaultSports = availableSports.filter { it in selectedSports }
                        )
                    )
                }
            ) { Text(stringResource(R.string.save)) }
        }
    )

    if (showBrandPicker) {
        BrandPickerDialog(
            brands = brands,
            selected = brand,
            onDismiss = { showBrandPicker = false },
            onSelect = { chosen ->
                brand = chosen
                showBrandSuggestions = false
                showBrandPicker = false
                error = null
            }
        )
    }
}

@Composable
private fun BrandPickerDialog(
    brands: List<String>,
    selected: String,
    onDismiss: () -> Unit,
    onSelect: (String) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(query, brands) {
        val q = query.trim()
        if (q.isEmpty()) brands else brands.filter { it.contains(q, ignoreCase = true) }
    }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            modifier = Modifier
                .widthIn(max = 560.dp)
                .fillMaxWidth()
                .fillMaxHeight(0.90f)
                .padding(horizontal = 12.dp, vertical = 12.dp),
            shape = RoundedCornerShape(18.dp),
            color = MaterialTheme.colorScheme.surface
        ) {
            Column(Modifier.fillMaxSize().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.shoe_brands, filtered.size),
                        Modifier.weight(1f),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold
                    )
                    TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
                }
                RoundedSearch(query, stringResource(R.string.brand_search), stringResource(R.string.brand_name), modifier = Modifier.fillMaxWidth()) {
                    query = it
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
                    items(filtered) { item ->
                        val isSelected = item.equals(selected.trim(), ignoreCase = true)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onSelect(item) }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                item,
                                Modifier.weight(1f),
                                fontSize = 14.sp,
                                color = if (isSelected) Orange else MaterialTheme.colorScheme.onSurface,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                            )
                            if (isSelected) Icon(Icons.Default.Check, null, Modifier.size(18.dp), tint = Orange)
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                }
            }
        }
    }
}
