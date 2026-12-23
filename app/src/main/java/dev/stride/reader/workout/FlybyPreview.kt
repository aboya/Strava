package dev.stride.reader.workout

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.Avatar

@Composable
internal fun FlybyPreview(workout: Workout, color: Color, dismiss: () -> Unit,
                          profile: () -> Unit, details: () -> Unit) {
    Dialog(onDismissRequest = dismiss) {
        Surface(shape = RoundedCornerShape(24.dp), color = Color(0xFF202021)) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(20.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Avatar(workout.author, workout.avatar, Modifier.size(56.dp).clip(CircleShape)
                        .border(2.dp, color, CircleShape).clickable(role = Role.Button, onClick = profile)
                        .semantics { contentDescription = localized(R.string.open_profile) })
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(workout.author, fontWeight = FontWeight.Bold, maxLines = 2,
                            overflow = TextOverflow.Ellipsis, fontSize = 17.sp)
                        if (workout.sport.isNotBlank()) Text(workout.sport, fontSize = 13.sp, color = Color.LightGray)
                    }
                    IconButton(onClick = dismiss) { Icon(Icons.Default.Close, stringResource(R.string.close_summary)) }
                }
                Text(workout.title, Modifier.padding(top = 16.dp), fontWeight = FontWeight.SemiBold, fontSize = 19.sp)
                if (workout.date.isNotBlank()) Text(workout.date, color = Color.LightGray, fontSize = 13.sp)
                if (workout.metrics.isNotEmpty()) {
                    HorizontalDivider(Modifier.padding(vertical = 14.dp))
                    Row {
                        for (metric in workout.metrics) Column(Modifier.weight(1f)) {
                            Text(metric.label, color = Color.LightGray, fontSize = 12.sp)
                            Text(metric.value, fontSize = 17.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
                Button(onClick = details, modifier = Modifier.padding(top = 20.dp).fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White)) {
                    Text(stringResource(R.string.open_workout), fontWeight = FontWeight.Bold)
                }
            }
        }
    }
}
