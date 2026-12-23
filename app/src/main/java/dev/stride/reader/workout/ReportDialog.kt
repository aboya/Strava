package dev.stride.reader.workout

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.launch

@Composable
internal fun ReportActivityDialog(
    activityId: String?,
    csrfToken: String?,
    demo: Boolean,
    onDismiss: () -> Unit,
    onSent: (String) -> Unit
) {
    val account = LocalAccount.current
    val report = remember(activityId) { ReportState(activityId, csrfToken, demo, account.activities) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(report, report.version) { report.load() }
    val current = report.question
    val selected = report.selected
    val sending = report.sending
    val hasNext = report.hasNext

    MaterialTheme(colorScheme = WorkoutColors) {
        Dialog(onDismissRequest = { if (!sending) onDismiss() }) {
            Surface(
                Modifier.fillMaxWidth().widthIn(max = 420.dp),
                shape = RoundedCornerShape(20.dp),
                color = Color(0xFF1D1D1B),
                tonalElevation = 6.dp
            ) {
                Column(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 16.dp, bottom = 12.dp)) {
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.report_header),
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                                letterSpacing = 0.8.sp,
                                color = Orange
                            )
                            if (report.step > 1) {
                                Text(
                                    stringResource(R.string.step, report.step),
                                    fontSize = 11.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            current?.title ?: stringResource(R.string.report_title),
                            fontSize = 18.sp,
                            lineHeight = 23.sp,
                            fontWeight = FontWeight.Bold
                        )
                        current?.subtitle?.let { sub ->
                            Text(
                                sub,
                                fontSize = 13.sp,
                                lineHeight = 17.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 4.dp)
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    when {
                        report.loadError != null -> Column(Modifier.padding(20.dp)) {
                            Text(report.loadError.orEmpty(), color = MaterialTheme.colorScheme.error)
                            Spacer(Modifier.height(8.dp))
                            TextButton(onClick = { report.reload() }) { Text(stringResource(R.string.retry), color = Orange) }
                        }
                        current == null -> Box(
                            Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 28.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                        }
                        else -> {
                            val question = current
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .heightIn(max = 360.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                question.choices.forEach { choice ->
                                    val isSelected = selected?.key == choice.key
                                    Row(
                                        Modifier
                                            .fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(if (isSelected) Orange.copy(alpha = 0.14f) else Color(0xFF262624))
                                            .border(
                                                1.dp,
                                                if (isSelected) Orange.copy(alpha = 0.65f) else Color.Transparent,
                                                RoundedCornerShape(12.dp)
                                            )
                                            .clickable(enabled = !sending) { report.choose(choice) }
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Box(
                                            Modifier
                                                .size(20.dp)
                                                .border(
                                                    2.dp,
                                                    if (isSelected) Orange else MaterialTheme.colorScheme.onSurfaceVariant,
                                                    CircleShape
                                                )
                                                .padding(4.dp)
                                        ) {
                                            if (isSelected) Box(Modifier.fillMaxSize().background(Orange, CircleShape))
                                        }
                                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                            Text(
                                                choice.text,
                                                fontSize = 14.sp,
                                                lineHeight = 19.sp,
                                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal
                                            )
                                            val note = choice.description?.takeIf { isSelected } ?: choice.subtext
                                            if (!note.isNullOrBlank()) {
                                                Text(
                                                    note,
                                                    fontSize = 12.sp,
                                                    lineHeight = 16.sp,
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    modifier = Modifier.padding(top = 3.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            if (sending) {
                                LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 12.dp), color = Orange)
                            }
                            report.sendError?.let { err ->
                                Text(
                                    err,
                                    color = MaterialTheme.colorScheme.error,
                                    fontSize = 13.sp,
                                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                                )
                            }
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TextButton(
                            enabled = !sending,
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                            onClick = { if (!report.back()) onDismiss() }
                        ) { Text(if (report.step > 1) stringResource(R.string.back) else stringResource(R.string.cancel)) }
                        if (current != null && report.loadError == null) {
                            Spacer(Modifier.width(6.dp))
                            Button(
                                enabled = !sending && selected != null,
                                shape = RoundedCornerShape(10.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = Orange,
                                    contentColor = Color.Black,
                                    disabledContainerColor = Orange.copy(alpha = 0.28f),
                                    disabledContentColor = Color.White.copy(alpha = 0.5f)
                                ),
                                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                onClick = {
                                    if (hasNext) report.next()
                                    else scope.launch { if (report.send()) onSent(localized(R.string.report_sent)) }
                                }
                            ) { Text(if (hasNext) stringResource(R.string.next_step) else stringResource(R.string.send), fontWeight = FontWeight.SemiBold) }
                        }
                    }
                }
            }
        }
    }
}
