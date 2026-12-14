package dev.stride.reader

import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlin.math.*

@Composable
internal fun SegmentHistory(rows: List<SegmentEffort>, selected: String, best: String?,
                            history: SegmentBoard, open: (SegmentEffort) -> Unit) {
    val list = rememberLazyListState()
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(bottom = 20.dp)) {
        if (rows.isNotEmpty()) item {
            HistoryPlot(rows, selected, best, open)
        }
        item { BoardStatus(history, rows.isEmpty(), rows.size) }
        itemsIndexed(rows, key = { _, row -> row.id }) { _, row ->
            Row(Modifier.fillMaxWidth().clickable { open(row) }.height(IntrinsicSize.Min),
                verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.width(4.dp).fillMaxHeight().background(if (row.id == selected) Orange else Color.Transparent))
                Row(Modifier.weight(1f).heightIn(min = 60.dp).padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(row.day.ifBlank { "—" }, Modifier.weight(1f), fontSize = 14.sp, lineHeight = 18.sp)
                    if (row.id == best) Box(Modifier.padding(end = 10.dp).size(8.dp).background(recordGold, CircleShape))
                    Column(horizontalAlignment = Alignment.End) {
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text(row.time, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                            Text(row.pace, fontSize = 14.sp)
                        }
                        val extra = listOfNotNull(row.watts?.let { "$it W" }, row.pulse?.let { "$it bpm" })
                        if (extra.isNotEmpty()) Text(extra.joinToString("   ·   "), fontSize = 13.sp,
                            color = Color.LightGray, lineHeight = 17.sp)
                    }
                    Spacer(Modifier.width(10.dp))
                    Chevron()
                }
            }
        }
    }
}

@Composable
private fun HistoryPlot(rows: List<SegmentEffort>, selected: String, best: String?, open: (SegmentEffort) -> Unit) {
    val low = rows.minOf { it.seconds }
    val high = rows.maxOf { it.seconds }
    val span = max(high - low, 1.0)
    Box(Modifier.fillMaxWidth().background(Color(0xFF0D0D0C)).padding(horizontal = 12.dp, vertical = 30.dp).height(168.dp)) {
        Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
            for (value in listOf(low, (low + high) / 2, high).distinct()) {
                Text(duration(value), fontSize = 11.sp, color = Color.LightGray)
            }
        }
        Canvas(Modifier.fillMaxSize().padding(start = 54.dp, top = 12.dp, bottom = 12.dp, end = 8.dp)
            .pointerInput(rows) {
                detectTapGestures { point ->
                    val i = ((1 - point.x / size.width) * rows.lastIndex).roundToInt().coerceIn(rows.indices)
                    open(rows[i])
                }
            }) {
            for (i in 0..2) drawLine(Color.DarkGray, Offset(0f, i * size.height / 2), Offset(size.width, i * size.height / 2))
            rows.forEachIndexed { index, row ->
                val x = size.width * (1f - index.toFloat() / rows.lastIndex.coerceAtLeast(1))
                val y = size.height * ((row.seconds - low) / span).toFloat()
                val color = when (row.id) {
                    selected -> Orange
                    best -> recordGold
                    else -> Color.LightGray
                }
                drawLine(color.copy(alpha = if (row.id == selected) .5f else .12f),
                    Offset(x, 0f), Offset(x, size.height), 1.dp.toPx())
                val point = Offset(x, y)
                if (row.id == selected) drawCircle(Orange.copy(alpha = .23f), 9.dp.toPx(), point)
                val radius = (size.width / rows.size / 3).coerceIn(1.5.dp.toPx(), 4.dp.toPx())
                drawCircle(color, radius, point, style = if (row.id == selected || row.id == best)
                    androidx.compose.ui.graphics.drawscope.Fill else Stroke(1.4.dp.toPx()))
            }
        }
    }
}

@Composable
internal fun Leaderboards(page: Details, segment: Segment, filter: BoardFilter, change: (BoardFilter) -> Unit,
                          demo: Boolean, expired: () -> Unit, open: (SegmentEffort) -> Unit, athlete: (Person) -> Unit) {
    val board = remember(filter) { SegmentBoard() }
    LaunchedEffect(board, board.request) {
        board.load(false, expired) { index ->
            if (demo) sampleBoard(filter, segment.effort)
            else Workouts.leaderboard(page, segment, filter, index)
        }
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (choice in boardFilters) {
                val selected = choice == filter
                val color = if (selected) Orange else Color.LightGray
                Surface(selected = selected, onClick = { change(choice) }, shape = CircleShape,
                    border = BorderStroke(1.dp, if (selected) Orange else Color.Gray)) {
                    Text(choice.label, Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                        fontSize = 13.sp, lineHeight = 16.sp, color = color)
                }
            }
        }
        key(filter) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 20.dp)) {
                val rows = board.rows
                if (rows.isNotEmpty()) {
                    item { Winner(rows.first(), filter, demo, open, athlete) }
                    item {
                        Row(Modifier.fillMaxWidth().background(Color.Black).padding(horizontal = 14.dp, vertical = 12.dp)) {
                            Text("RANK", Modifier.width(54.dp), fontSize = 11.sp)
                            Text("ATHLETE", Modifier.weight(1f), fontSize = 11.sp)
                            Text("TIME, PACE", Modifier.padding(end = 16.dp), fontSize = 11.sp)
                        }
                    }
                }
                itemsIndexed(rows, key = { _, row -> row.id }) { index, row ->
                    val rank = row.rank ?: index + 1
                    Row(Modifier.fillMaxWidth().clickable { open(row) }.heightIn(min = 64.dp)
                        .padding(vertical = 8.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(44.dp), contentAlignment = Alignment.Center) {
                            if (rank == 1) Crown() else Text(rank.toString(), fontSize = 15.sp)
                        }
                        BoardAvatar(row.person, 36, demo, athlete)
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            Text(row.person?.name ?: "Спортсмен", maxLines = 2, overflow = TextOverflow.Ellipsis,
                                fontSize = 15.sp, lineHeight = 19.sp)
                            if (row.day.isNotBlank()) Text(row.day, fontSize = 12.sp, lineHeight = 16.sp, color = Color.LightGray)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(row.time, fontSize = 16.sp, lineHeight = 20.sp)
                            Text(row.pace, fontSize = 12.sp, lineHeight = 16.sp, color = Color.LightGray)
                        }
                        Spacer(Modifier.width(8.dp))
                        Chevron()
                    }
                    HorizontalDivider()
                }
                item {
                    BoardStatus(board, rows.isEmpty())
                    if (!board.loading && !board.failed && board.more && rows.isNotEmpty()) {
                        LaunchedEffect(board, rows.size) { board.request++ }
                    }
                }
            }
        }
    }
}

@Composable
private fun BoardAvatar(person: Person?, size: Int, demo: Boolean, athlete: (Person) -> Unit) {
    val shape = Modifier.size(size.dp).clip(CircleShape)
    // Most leaderboard rows come without a picture. Look it up only for rows on screen.
    if (person != null && person.avatar == null && !demo) LaunchedEffect(person.id) {
        try {
            Workouts.athleteAvatar(person)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the initials. An expired session is reported by the board itself.
        }
    }
    val url = person?.avatar ?: person?.let { Workouts.avatars[it.id]?.ifEmpty { null } }
    Avatar(person?.name ?: "?", url, if (person == null) shape else
        shape.clickable(onClickLabel = "Открыть профиль") { athlete(person) })
}

@Composable
private fun Crown() {
    Icon(painterResource(R.drawable.ic_crown), "Рекорд", Modifier.size(24.dp), tint = recordGold)
}

@Composable
private fun Winner(row: SegmentEffort, filter: BoardFilter, demo: Boolean, open: (SegmentEffort) -> Unit,
                   athlete: (Person) -> Unit) {
    Column(Modifier.fillMaxWidth().clickable { open(row) }.padding(vertical = 22.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.TopCenter) {
            Canvas(Modifier.size(176.dp, 94.dp)) {
                val unit = size.width / 176
                for (side in listOf(-1, 1)) for (i in -3..3) {
                    val angle = i * .22f
                    val direction = Offset(side * cos(angle), sin(angle))
                    val start = center + direction * (57 * unit)
                    drawLine(recordGold, start, start + direction * ((if (i % 2 == 0) 26 else 12) * unit),
                        2.dp.toPx(), StrokeCap.Round)
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                BoardAvatar(row.person, 50, demo, athlete)
                Text(row.time, Modifier.padding(top = 6.dp), fontSize = 32.sp, lineHeight = 38.sp)
            }
        }
        Text(when (filter) { BoardFilter.MEN -> "KOM"; BoardFilter.WOMEN -> "QOM"; else -> "CR" },
            fontSize = 12.sp, color = Color.LightGray)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Crown()
            Text(row.person?.name ?: "Спортсмен", Modifier.padding(start = 8.dp),
                fontSize = 17.sp, fontWeight = FontWeight.Bold)
        }
    }
}
