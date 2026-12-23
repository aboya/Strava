package dev.stride.reader.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R

@Composable
internal fun CompactPillDropdown(
    options: List<Pair<String, String>>,
    selected: String,
    prefix: String = "",
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val label = options.firstOrNull { it.first == selected }?.second ?: selected.ifBlank { options.first().second }
    Box(modifier.padding(vertical = 4.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 38.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(colors.onSurface.copy(alpha = 0.07f))
                .clickable(enabled = enabled) { expanded = true }
                .padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "$prefix$label",
                Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                fontSize = 14.sp,
                color = if (enabled) colors.onSurface else colors.onSurface.copy(alpha = 0.5f)
            )
            Icon(Icons.Default.ArrowDropDown, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
        }
        DropdownMenu(expanded, { expanded = false },
            modifier = Modifier.heightIn(max = listMenuHeight())) {
            options.forEach { (value, text) ->
                DropdownMenuItem(
                    text = { Text(text, color = if (value == selected) Orange else colors.onSurface) },
                    trailingIcon = { if (value == selected) Icon(Icons.Default.Check, null, tint = Orange) },
                    onClick = { expanded = false; onSelect(value) }
                )
            }
        }
    }
}

@Composable
internal fun LocationPickerDialog(
    initialText: String,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onSelect: (LocationSuggestion?) -> Unit
) {
    val account = LocalAccount.current
    val search = remember { PlaceSearch(initialText, localized(R.string.location_search_failed)) { account.settings.searchLocations(it) } }
    LaunchedEffect(search.query) { search.run() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.location)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                RoundedSearch(search.query, stringResource(R.string.city_search), stringResource(R.string.city_or_country), modifier = Modifier.fillMaxWidth()) {
                    search.query = it
                }
                if (search.searching) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                search.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp) }
                Column(Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState())) {
                    search.results.take(8).forEach { suggestion ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = enabled) { onSelect(suggestion) }
                                .padding(horizontal = 8.dp, vertical = 9.dp)
                        ) {
                            Text(suggestion.displayLabel, fontWeight = FontWeight.Medium, fontSize = 14.sp)
                        }
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    }
                    if (search.nothingFound) {
                        Text(stringResource(R.string.nothing_found), Modifier.padding(8.dp), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { onSelect(null) }, enabled = enabled) {
                Text(stringResource(R.string.clear), color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.close)) }
        }
    )
}
