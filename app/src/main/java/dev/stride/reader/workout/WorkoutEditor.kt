package dev.stride.reader.workout

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.settings.listMenuHeight
import kotlinx.coroutines.launch

internal val visibilityNames get() = mapOf(
    "everyone" to localized(R.string.all), "followers_only" to localized(R.string.followers), "only_me" to localized(R.string.only_me)
)
private val tagNames get() = mapOf(
    "Race" to localized(R.string.tag_competition), "Workout" to localized(R.string.workout), "LongRun" to localized(R.string.tag_long_run),
    "Commute" to localized(R.string.tag_commute), "Recovery" to localized(R.string.tag_recovery), "WithPet" to localized(R.string.tag_with_pet),
    "WithKid" to localized(R.string.tag_with_kid), "ForACause" to localized(R.string.tag_for_a_cause), "Competition" to localized(R.string.race)
)

private fun demoForm(item: Workout, previous: Changes?): EditForm {
    val sports = Sport.common.keys.toList()
    val initial = previous ?: Changes(item.title, item.description, "", "only_me", null, emptySet(),
        item.kind?.code ?: "Workout", shoeId = "")
    return EditForm(initial, visibilityNames.keys.toList(), sports,
        listOf("Race", "Workout", "Recovery").map { Tag(it, sports.toSet()) }, emptyList(),
        mapOf("" to localized(R.string.shoes_unspecified), "1" to "Tempo 2", "2" to "Trail 5"))
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkoutEditor(
    item: Workout, demo: Boolean, previous: Changes?,
    close: () -> Unit, saved: (Changes, String?, Boolean) -> Unit
) {
    val account = LocalAccount.current
    val scope = screenScope()
    val edit = retain("edit") { WorkoutEditState(item, if (demo) ({ demoForm(item, previous) }) else null, account.activities) }
    val context = LocalContext.current
    var discard by remember { mutableStateOf(false) }
    LoadOnce("form", edit.version) { edit.load() }
    val data = edit.form
    val value = edit.draft
    val changed = edit.changed
    val saving = edit.saving
    fun leave() {
        if (saving) return
        if (changed) discard = true else close()
    }
    BackHandler { leave() }
    if (discard) AlertDialog(
        onDismissRequest = { discard = false },
        title = { Text(stringResource(R.string.discard_question)) },
        confirmButton = { TextButton(onClick = close) { Text(stringResource(R.string.discard)) } },
        dismissButton = { TextButton(onClick = { discard = false }) { Text(stringResource(R.string.keep_editing)) } }
    )
    Surface(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
            BackButton(::leave)
            Text(stringResource(R.string.change), fontSize = 19.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            TextButton(enabled = changed && !saving && !value?.name.isNullOrBlank(), onClick = {
                scope.launch {
                    val sent = edit.save { form, media -> account.activities.sendMedia(context, item, form, media) } ?: return@launch
                    val initial = requireNotNull(data).initial
                    saved(sent, sent.shoeId?.let { if (it.isEmpty()) "" else data.shoes[it] }, sent.media != initial.media)
                }
            }) { Text(stringResource(R.string.save), fontWeight = FontWeight.Bold) }
        }
        HorizontalDivider()
        if (saving || data == null && edit.error == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        edit.uploading?.let { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), fontSize = 13.sp) }
        edit.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(16.dp))
            if (data == null) TextButton(onClick = { edit.reload() }) { Text(stringResource(R.string.retry)) }
        }
        if (data == null || value == null) return@Column
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (demo) Text(stringResource(R.string.demo_edit_note), fontSize = 14.sp)
            CompactTextField(value.name, { edit.draft = value.copy(name = it) }, stringResource(R.string.name),
                enabled = !saving, isError = value.name.isBlank())
            CompactTextField(value.description, { edit.draft = value.copy(description = it) }, stringResource(R.string.description),
                enabled = !saving, minLines = 3, maxLines = Int.MAX_VALUE)
            if (data.uploader != null) {
                MediaEditor(value.media, !saving, { edit.saving = it }) { entries ->
                    edit.error = null
                    edit.draft = edit.draft?.copy(media = entries)
                }
            }
            Choice(stringResource(R.string.sport), value.sport,
                AppGraph.of(context).sports.of(data.sports, value.sport, data.initial.sport), Sport.labels, !saving) { sport ->
                edit.draft = value.copy(sport = sport, tags = value.tags.filterTo(mutableSetOf()) { tag ->
                    data.tags.any { it.value == tag && sport in it.sports }
                })
            }
            if (value.sport in shoeSports) {
                val choices = data.shoes
                if (choices.keys.any { it.isNotBlank() }) {
                    Choice(stringResource(R.string.shoes), value.shoeId.orEmpty(), choices.keys.toList(), choices, !saving) {
                        edit.draft = value.copy(shoeId = it)
                    }
                } else {
                    val uri = LocalUriHandler.current
                    Column {
                        Text(stringResource(R.string.shoes), fontWeight = FontWeight.Bold)
                        Text(stringResource(R.string.shoes_none_in_form), fontSize = 14.sp)
                        TextButton(enabled = !saving, onClick = {
                            try {
                                uri.openUri("$ORIGIN/settings/gear")
                            } catch (_: IllegalArgumentException) {
                                edit.error = localized(R.string.gear_open_failed)
                            }
                        }) { Text(stringResource(R.string.gear_open_in_strava)) }
                    }
                }
            }
            Choice(stringResource(R.string.who_sees_workout), value.visibility, data.audiences, visibilityNames, !saving) {
                edit.draft = value.copy(visibility = it)
            }
            val tags = data.tags.filter { value.sport in it.sports }
            if (tags.isNotEmpty()) {
                Text(stringResource(R.string.tags), fontWeight = FontWeight.Bold)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    for ((tag) in tags) {
                        val checked = tag in value.tags
                        FilterChip(selected = checked, enabled = !saving, onClick = {
                            edit.draft = value.copy(tags = if (checked) value.tags - tag else value.tags + tag)
                        }, label = { Text(tagNames[tag] ?: tag) })
                    }
                }
            }
            Choice(stringResource(R.string.effort_rating), value.effort?.toString().orEmpty(),
                listOf("") + (1..10).map { it.toString() }, mapOf("" to stringResource(R.string.effort_unset)), !saving) {
                edit.draft = value.copy(effort = it.toIntOrNull())
            }
            Column {
                CompactTextField(value.note, { edit.draft = value.copy(note = it) }, stringResource(R.string.private_note),
                    enabled = !saving, minLines = 2, maxLines = Int.MAX_VALUE)
                Text(stringResource(R.string.private_note_hint), style = MaterialTheme.typography.bodySmall)
            }
        }
    }
        }
    }
}

@Composable
internal fun Choice(label: String, selected: String, options: List<String>, names: Map<String, String>,
                   enabled: Boolean, choose: (String) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled, shape = ButtonShape,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.weight(1f)) {
                Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text(names[selected] ?: selected, fontSize = 16.sp, color = MaterialTheme.colorScheme.onSurface)
            }
            Text("▾")
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = listMenuHeight())) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(names[option] ?: option) },
                    onClick = { expanded = false; choose(option) })
            }
        }
    }
}
