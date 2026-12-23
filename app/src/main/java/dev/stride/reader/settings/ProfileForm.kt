package dev.stride.reader.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.Avatar
import java.time.Year

private val monthLabels get() = listOf(
    "" to localized(R.string.month),
    "1" to localized(R.string.january_short), "2" to localized(R.string.february_short), "3" to localized(R.string.march_short), "4" to localized(R.string.april_short),
    "5" to localized(R.string.may), "6" to localized(R.string.june_short), "7" to localized(R.string.july_short), "8" to localized(R.string.august_short),
    "9" to localized(R.string.september_short), "10" to localized(R.string.october_short), "11" to localized(R.string.november_short), "12" to localized(R.string.december_short)
)

private val genderOptions get() = listOf(
    "" to localized(R.string.gender_unset),
    "man" to localized(R.string.gender_man),
    "woman" to localized(R.string.gender_woman),
    "nonbinary" to localized(R.string.gender_nonbinary),
    "prefer_not_say" to localized(R.string.gender_unsaid)
)

@Composable
internal fun ProfileForm(p: ProfileSettingsData, settings: AccountSettingsState, pickPhoto: () -> Unit, pickPlace: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val saving = settings.saving
    val form = settings.form
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(stringResource(R.string.profile), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        Row(
            Modifier.fillMaxWidth().padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Avatar("${p.firstName} ${p.lastName}".trim(), p.avatarUrl, Modifier.size(48.dp), fontSize = 16.sp)
            Text(stringResource(R.string.profile_photo), Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.Medium)
            TextButton(
                onClick = { pickPhoto() },
                enabled = !saving,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
            ) { Text(stringResource(R.string.change), fontSize = 13.sp) }
            if (!p.avatarUrl.isNullOrBlank()) {
                TextButton(
                    onClick = settings::removeAvatar,
                    enabled = !saving,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                ) { Text(stringResource(R.string.delete), color = colors.error, fontSize = 13.sp) }
            }
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CompactTextField(
                form.firstName,
                { value -> settings.edit { it.copy(firstName = value) } },
                stringResource(R.string.first_name),
                modifier = Modifier.weight(1f),
                enabled = !saving,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
            )
            CompactTextField(
                form.lastName,
                { value -> settings.edit { it.copy(lastName = value) } },
                stringResource(R.string.last_name),
                modifier = Modifier.weight(1f),
                enabled = !saving,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Next)
            )
        }

        Text(stringResource(R.string.birth_date), fontSize = 12.sp, color = colors.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 2.dp))
        BirthdaySelectorRow(
            day = form.birthDay,
            month = form.birthMonth,
            year = form.birthYear,
            enabled = !saving,
            onDay = { value -> settings.edit { it.copy(birthDay = value) } },
            onMonth = { value -> settings.edit { it.copy(birthMonth = value) } },
            onYear = { value -> settings.edit { it.copy(birthYear = value) } }
        )

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            CompactPillDropdown(
                options = genderOptions.filter { it.first.isNotEmpty() || form.gender.isEmpty() },
                selected = form.gender,
                prefix = stringResource(R.string.gender_prefix),
                enabled = !saving,
                modifier = Modifier.weight(1.3f),
                onSelect = { value -> settings.edit { it.copy(gender = value) } }
            )
            CompactTextField(
                form.weight,
                { value ->
                    settings.edit { it.copy(weight = value.filter { ch -> ch.isDigit() || ch == '.' || ch == ',' }) }
                },
                stringResource(R.string.weight_label, p.weightLabel),
                modifier = Modifier.weight(0.9f),
                enabled = !saving,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Next)
            )
        }

        Row(
            Modifier
                .fillMaxWidth()
                .padding(vertical = 4.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(colors.onSurface.copy(alpha = 0.07f))
                .clickable(enabled = !saving) { pickPlace() }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f).padding(end = 8.dp)) {
                Text(
                    p.locationDisplay.ifBlank { stringResource(R.string.location_unset) },
                    fontSize = 14.sp,
                    color = if (p.locationDisplay.isBlank()) colors.onSurfaceVariant else colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (p.timezone.isNotBlank()) {
                    Text(
                        if (p.isUpdatingZone) stringResource(R.string.time_zone_updating) else p.timezone,
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariant
                    )
                }
            }
            Text(stringResource(R.string.change), fontSize = 13.sp, color = colors.primary, fontWeight = FontWeight.SemiBold)
        }

        CompactTextField(
            form.username,
            { value -> settings.edit { it.copy(username = value) } },
            stringResource(R.string.profile_link),
            enabled = !saving,
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done)
        )
        if (form.username.isNotBlank()) {
            Text(
                "$ORIGIN/athletes/${form.username.trim()}",
                fontSize = 11.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(start = 4.dp)
            )
        }

        settings.formProblem?.let {
            Text(it, color = colors.error, fontSize = 13.sp)
        }

        Button(
            onClick = settings::saveProfile,
            enabled = !saving,
            modifier = Modifier.fillMaxWidth().padding(top = 4.dp).heightIn(min = 42.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
            shape = ButtonShape
        ) { Text(stringResource(R.string.save_profile), fontWeight = FontWeight.Bold) }
    }
}

@Composable
private fun BirthdaySelectorRow(
    day: String,
    month: String,
    year: String,
    enabled: Boolean,
    onDay: (String) -> Unit,
    onMonth: (String) -> Unit,
    onYear: (String) -> Unit
) {
    val maxYear = remember { Year.now().value - 13 }
    val yearOptions = remember(maxYear) {
        listOf("" to localized(R.string.year)) + (maxYear downTo (maxYear - 110)).map { it.toString() to it.toString() }
    }
    val dayOptions = remember {
        listOf("" to localized(R.string.day)) + (1..31).map { it.toString() to it.toString() }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        CompactPillDropdown(dayOptions, day, enabled = enabled, modifier = Modifier.weight(0.85f), onSelect = onDay)
        CompactPillDropdown(monthLabels, month, enabled = enabled, modifier = Modifier.weight(1.1f), onSelect = onMonth)
        CompactPillDropdown(yearOptions, year, enabled = enabled, modifier = Modifier.weight(1f), onSelect = onYear)
    }
}
