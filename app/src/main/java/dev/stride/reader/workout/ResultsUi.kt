package dev.stride.reader.workout

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.feed.SectionBlock
import dev.stride.reader.segment.SegmentStar

private val gold = Color(0xFFFFBC19)
private val silver = Color(0xFF98A3A6)

@Composable
internal fun ResultBadge(row: ResultRow, personalRecord: Boolean = false) {
    Box(Modifier.size(42.dp), contentAlignment = Alignment.Center) {
        when {
            row.crown -> Icon(painterResource(R.drawable.ic_crown), stringResource(R.string.segment_record), Modifier.size(28.dp), tint = gold)
            row.rank != null -> {
                val color = when (row.rank) {
                    1 -> gold
                    3 -> Color(0xFFC68960)
                    else -> silver
                }
                Canvas(Modifier.size(26.dp)) {
                    val u = size.width / 24
                    val line = 1.8f * u
                    drawRect(color, Offset(3*u, 2*u), androidx.compose.ui.geometry.Size(18*u, 5*u), style = Stroke(line))
                    drawLine(color, Offset(3*u, 7*u), Offset(9*u, 13*u), line, StrokeCap.Round)
                    drawLine(color, Offset(21*u, 7*u), Offset(15*u, 13*u), line, StrokeCap.Round)
                    drawCircle(color, 7.4f*u, Offset(12*u, 15.5f*u))
                }
                Text(if (personalRecord) "PR" else row.rank.toString(), Modifier.padding(top = 8.dp), color = WorkoutColors.surface,
                    fontWeight = FontWeight.Bold, fontSize = 11.sp, lineHeight = 12.sp)
            }
            else -> Icon(painterResource(R.drawable.ic_shoe), null, Modifier.size(24.dp), tint = Color(0xFF858581))
        }
    }
}

@Composable
internal fun ResultLine(row: ResultRow, preview: Boolean = false, open: (() -> Unit)? = null,
                        compare: (() -> Unit)? = null) {
    val action = if (open == null) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.open_segment), onClick = open)
    Row(Modifier.fillMaxWidth().then(action).padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        ResultBadge(row)
        Column(Modifier.weight(1f).padding(start = 12.dp, end = 6.dp)) {
            Text(row.title, fontSize = 16.sp, lineHeight = 21.sp)
            if (row.values.isNotBlank()) Text(row.values, fontSize = 14.sp, lineHeight = 19.sp)
            if (!preview && row.note.isNotBlank()) Text(row.note, fontSize = 14.sp, lineHeight = 19.sp)
        }
        row.segment?.let { SegmentStar(it.id, row.starred) }
        if (compare != null) OutlinedButton(onClick = compare, contentPadding = PaddingValues(horizontal = 10.dp)) {
            Text(stringResource(R.string.compare), fontSize = 13.sp)
        }
    }
}

@Composable
private fun ResultStatus(results: WorkoutResults, retry: () -> Unit) {
    if (results.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
    if (results.failed) TextButton(onClick = retry) { Text(stringResource(R.string.best_efforts_failed_retry)) }
}

@Composable
internal fun ResultsSummary(results: WorkoutResults, retry: () -> Unit, segment: (Segment) -> Unit, open: () -> Unit) {
    Column(Modifier.clickable(onClickLabel = stringResource(R.string.all_results), onClick = open)) {
        SectionBlock {
            Text("Results", Modifier.padding(vertical = 8.dp), fontSize = 22.sp, fontWeight = FontWeight.Bold)
            val known = !results.loading && !results.failed
            val counts = listOf("Best Efforts" to results.best.size.takeIf { known },
                "Segments" to results.segments.size, "Achievements" to results.achievements.takeIf { known },
                "Challenges" to results.challenges)
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                val columns = if (maxWidth >= 480.dp) 4 else 2
                Column(Modifier.fillMaxWidth()) {
                    for (pair in counts.chunked(columns)) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
                            for ((label, count) in pair) Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                                Text(label, fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                Text(count?.toString() ?: "—", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
            ResultStatus(results, retry)
            results.highlights.forEach { row ->
                ResultLine(row, preview = true, open = row.segment?.let { { segment(it) } })
            }
            Text("View All Results", Modifier.align(Alignment.End).padding(top = 20.dp, bottom = 10.dp),
                color = Orange, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun ResultHeader(title: String, count: Int?) {
    Row(Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(count?.toString() ?: "—", fontSize = 16.sp)
    }
}

@Composable
internal fun ResultsScreen(results: WorkoutResults, retry: () -> Unit, segment: (Segment) -> Unit,
                           scroll: androidx.compose.foundation.lazy.LazyListState, back: () -> Unit) {
    BackHandler(onBack = back)
    val landscape = isCompactLandscape(LocalConfiguration.current)
    val maxWidthLimit = if (landscape) 860.dp else 680.dp
    Surface(Modifier.fillMaxSize()) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.widthIn(max = maxWidthLimit).fillMaxWidth().heightIn(min = if (landscape) 48.dp else 52.dp),
                verticalAlignment = Alignment.CenterVertically) {
                BackButton(back)
                Text("Results", fontWeight = FontWeight.Bold, fontSize = 20.sp)
            }
            LazyColumn(Modifier.widthIn(max = maxWidthLimit).fillMaxWidth(), state = scroll, contentPadding = PaddingValues(bottom = 24.dp)) {
                item {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        val known = !results.failed && !results.loading
                        ResultHeader("Best Efforts", results.best.size.takeIf { known })
                        ResultStatus(results, retry)
                        if (known && results.best.isEmpty()) Text(stringResource(R.string.results_empty))
                    }
                }
                items(results.best) { Box(Modifier.padding(horizontal = 16.dp)) { ResultLine(it) } }
                item {
                    HorizontalDivider(Modifier.padding(top = 18.dp), thickness = 6.dp, color = Color(0xFF080808))
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        ResultHeader("Segments", results.segments.size)
                        if (results.segments.isEmpty()) Text(stringResource(R.string.segments_unavailable))
                    }
                }
                items(results.segments) { row ->
                    Box(Modifier.padding(horizontal = 16.dp)) {
                        ResultLine(row, open = row.segment?.let { { segment(it) } })
                    }
                }
            }
        }
    }
}
