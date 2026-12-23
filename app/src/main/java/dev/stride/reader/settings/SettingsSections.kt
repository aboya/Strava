package dev.stride.reader.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.ProfileSwitch

@Composable
internal fun DisplaySection(d: DisplaySettingsData, settings: AccountSettingsState) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(stringResource(R.string.display), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        DisplaySwitchRow(
            label = stringResource(R.string.units),
            options = listOf("meters" to stringResource(R.string.units_metric), "feet" to stringResource(R.string.units_imperial)),
            selected = d.measurementPreference
        ) { next ->
            settings.setDisplay("measurement_preference", next, d.copy(measurementPreference = next), localized(R.string.units_updated))
        }

        DisplaySwitchRow(
            label = stringResource(R.string.temperature),
            options = listOf(true to stringResource(R.string.celsius), false to stringResource(R.string.fahrenheit)),
            selected = d.temperatureShowMetric
        ) { next ->
            settings.setDisplay("temperature_show_metric", next, d.copy(temperatureShowMetric = next), localized(R.string.temperature_updated))
        }

        DisplaySwitchRow(
            label = stringResource(R.string.default_sport),
            options = listOf(0 to stringResource(R.string.cycling), 1 to stringResource(R.string.run)),
            selected = d.athleteType
        ) { next ->
            settings.setDisplay("athlete_type", next, d.copy(athleteType = next), localized(R.string.default_sport_updated))
        }

        DisplaySwitchRow(
            label = stringResource(R.string.feed_order),
            options = listOf(true to stringResource(R.string.feed_latest), false to stringResource(R.string.feed_personal)),
            selected = d.prioritizeRecentFeed
        ) { next ->
            settings.setDisplay("prioritize_recent_activities_feed", next, d.copy(prioritizeRecentFeed = next), localized(R.string.feed_order_updated))
        }
    }
}

@Composable
internal fun PrivacySection(priv: PrivacySettingsData, settings: AccountSettingsState, openAddresses: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(stringResource(R.string.privacy), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        priv.settings.forEach { setting ->
            DisplaySwitchRow(
                label = setting.title,
                options = setting.options.map { it.value to it.title },
                selected = setting.selectedValue
            ) { next -> settings.setPrivacy(setting, next) }
        }
        priv.mapVisibility?.let { MapPrivacy(it, settings, openAddresses) }
    }
}

@Composable
private fun ColumnScope.MapPrivacy(mv: MapVisibilitySettings, settings: AccountSettingsState, openAddresses: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val saving = settings.saving
    HorizontalDivider(Modifier.padding(top = 4.dp), color = colors.outlineVariant)
    Text(
        stringResource(R.string.map_visibility),
        modifier = Modifier.padding(top = 2.dp),
        fontSize = 13.sp,
        fontWeight = FontWeight.Bold,
        color = colors.primary
    )
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(8.dp))
            .toggleable(
                value = mv.hideAllMaps,
                enabled = !saving,
                role = Role.Switch
            ) { checked -> settings.hideAllMaps(checked) }
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 10.dp)) {
            Text(stringResource(R.string.hide_all_maps), fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(
                stringResource(R.string.hide_all_maps_note),
                fontSize = 11.sp,
                color = colors.onSurfaceVariant
            )
        }
        Switch(checked = mv.hideAllMaps, onCheckedChange = null, enabled = !saving)
    }

    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 2.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(colors.onSurface.copy(alpha = 0.07f))
            .clickable(enabled = !saving) { openAddresses() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            Text(stringResource(R.string.hidden_addresses), fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(
                if (mv.numPrivateLocations == 0) stringResource(R.string.hidden_addresses_empty)
                else stringResource(R.string.hidden_addresses_count, mv.numPrivateLocations),
                fontSize = 11.sp,
                color = colors.onSurfaceVariant
            )
        }
        Text(
            if (mv.numPrivateLocations == 0) stringResource(R.string.add) else stringResource(R.string.configure),
            fontSize = 13.sp,
            color = colors.primary,
            fontWeight = FontWeight.SemiBold
        )
    }
}

@Composable
internal fun EmailSection(e: EmailSettingsData, settings: AccountSettingsState) {
    val colors = MaterialTheme.colorScheme
    val saving = settings.saving
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp)) {
        Text(stringResource(R.string.email_notifications), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        e.groups.forEachIndexed { groupIdx, group ->
            if (groupIdx > 0) {
                HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant)
            }
            Text(
                group.title,
                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp),
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
                color = colors.primary
            )
            group.items.forEach { item ->
                Row(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 38.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .toggleable(
                            value = item.checked,
                            enabled = !saving,
                            role = if (item.isNewsletter) Role.Switch else Role.Checkbox
                        ) { checked -> settings.setEmail(item, checked) }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(item.label, Modifier.weight(1f).padding(end = 10.dp), fontSize = 13.sp, lineHeight = 17.sp)
                    if (item.isNewsletter) {
                        Switch(checked = item.checked, onCheckedChange = null, enabled = !saving)
                    } else {
                        Checkbox(checked = item.checked, onCheckedChange = null, enabled = !saving)
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> DisplaySwitchRow(
    label: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 2.dp))
        val idx = options.indexOfFirst { it.first == selected }.coerceAtLeast(0)
        ProfileSwitch(options.map { it.second }, idx) { chosen ->
            val value = options[chosen].first
            if (value != selected) onSelect(value)
        }
    }
}
