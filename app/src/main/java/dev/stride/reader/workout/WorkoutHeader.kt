package dev.stride.reader.workout

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.feed.shareUrl

internal enum class WorkoutDialog { ELEVATION, DELETE, REPORT }

/** The sport and the menus of the workout page. */
@Composable
internal fun WorkoutHeader(
    view: WorkoutView, enabled: Boolean, modifier: Modifier, back: () -> Unit, notify: (String) -> Unit, ask: (WorkoutDialog) -> Unit,
    addMedia: () -> Unit, refresh: () -> Unit, exportGpx: () -> Unit
) {
    val context = LocalContext.current
    val activity = view.activity
    val page = view.page
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        BackButton(back)
        Text(activity.sport, fontWeight = FontWeight.Bold, fontSize = 19.sp,
            modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (activity.id != null && !view.demo) {
            IconButton(onClick = {
                context.shareUrl(activityUrl(activity.activityId), localized(R.string.share_workout)) { notify(localized(R.string.share_failed)) }
            }) {
                Icon(Icons.Default.Share, stringResource(R.string.share))
            }
        }
        if (page?.editable == true) MenuButton(Icons.Default.Edit, stringResource(R.string.edit), enabled) { item ->
            val onMap = view.hasRoute
            item("Add Media", action = addMedia)
            item("Edit Activity") { view.panes.open(WorkoutPane.Edit) }
            item("Crop Activity", enabled = onMap) { view.panes.open(WorkoutPane.Crop) }
            item("Edit Map Visibility", enabled = onMap) { view.panes.open(WorkoutPane.MapVisibility) }
            item("Create Segment", enabled = onMap) { view.panes.open(WorkoutPane.CreateSegment) }
            item("Adjust Elevation", enabled = view.demo || page.elevationSource != null) { ask(WorkoutDialog.ELEVATION) }
            item("Refresh", action = refresh)
            item("Delete Activity", danger = true) { ask(WorkoutDialog.DELETE) }
        }
        if (page != null && activity.id != null) MenuButton(Icons.Default.MoreVert, stringResource(R.string.more), enabled) { item ->
            if (page.hasRoute && !view.demo) item(stringResource(R.string.export_gpx), action = exportGpx)
            item(stringResource(R.string.report)) { ask(WorkoutDialog.REPORT) }
        }
    }
}

internal class MenuScope(private val close: () -> Unit) {
    @Composable
    operator fun invoke(text: String, enabled: Boolean = true, danger: Boolean = false, action: () -> Unit) = DropdownMenuItem(
        text = { Text(text, color = if (danger) MaterialTheme.colorScheme.error else Color.Unspecified) },
        enabled = enabled,
        onClick = { close(); action() }
    )
}

@Composable
private fun MenuButton(icon: ImageVector, label: String, enabled: Boolean, items: @Composable (item: MenuScope) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton(enabled = enabled, onClick = { open = true }) { Icon(icon, label) }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) { items(MenuScope { open = false }) }
    }
}

@Composable
internal fun WorkoutDialogs(
    dialog: WorkoutDialog?, view: WorkoutView, actions: WorkoutActions, close: () -> Unit, deleted: () -> Unit, notify: (String) -> Unit
) {
    val activity = view.activity
    val page = view.page
    when (dialog) {
        null -> Unit
        WorkoutDialog.ELEVATION -> ElevationDialog(activity, page, actions, close)
        WorkoutDialog.DELETE -> DeleteDialog(activity, page, actions, close, deleted)
        WorkoutDialog.REPORT -> ReportActivityDialog(activity.id, page?.streams?.token, view.demo, close) { message ->
            close()
            notify(message)
        }
    }
}

@Composable
private fun ElevationDialog(activity: Workout, page: ActivityPage?, actions: WorkoutActions, close: () -> Unit) {
    val isCorrected = actions.elevationSource(page) == "lookup"
    AlertDialog(
        onDismissRequest = { if (!actions.busy) close() },
        title = { Text(stringResource(R.string.elevation_correction)) },
        text = {
            Text(
                if (isCorrected) {
                    stringResource(R.string.elevation_corrected_text)
                } else {
                    stringResource(R.string.elevation_correct_text)
                }
            )
        },
        confirmButton = {
            TextButton(
                enabled = !actions.busy,
                onClick = { actions.swapElevation(activity, page, close) }
            ) { Text(if (isCorrected) stringResource(R.string.elevation_revert) else stringResource(R.string.elevation_correct)) }
        },
        dismissButton = {
            TextButton(enabled = !actions.busy, onClick = close) { Text(stringResource(R.string.cancel)) }
        }
    )
}

@Composable
private fun DeleteDialog(activity: Workout, page: ActivityPage?, actions: WorkoutActions, close: () -> Unit, deleted: () -> Unit) {
    AlertDialog(
        onDismissRequest = { if (!actions.busy) close() },
        title = { Text(stringResource(R.string.delete_workout_question)) },
        text = { Text(stringResource(R.string.delete_workout_note)) },
        confirmButton = {
            TextButton(
                enabled = !actions.busy,
                onClick = {
                    actions.delete(activity, page, close, deleted)
                }
            ) { Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = {
            TextButton(enabled = !actions.busy, onClick = close) { Text(stringResource(R.string.cancel)) }
        }
    )
}
