package dev.stride.reader.segment

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.Avatar
import dev.stride.reader.feed.AthleteName
import kotlinx.coroutines.CancellationException
import kotlin.math.*

@Composable
internal fun SegmentHistory(rows: List<SegmentEffort>, selected: String, best: String?,
                            history: SegmentBoard, open: (SegmentEffort) -> Unit,
                            compare: ((List<SegmentEffort>) -> Unit)? = null) {
    val source = remember(rows, selected, best, open, compare) {
        object : EffortHistorySource<SegmentEffort> {
            override val title = "Your Results"
            override val items = rows
            override fun entry(item: SegmentEffort) = EffortHistoryItem(
                id = item.id,
                year = item.start?.year,
                dateLabel = item.start?.let(::formatDayMonth) ?: item.day.ifBlank { "—" },
                chartValue = item.seconds,
                primaryMetric = item.time,
                secondaryMetric = item.pace,
                detailLine = listOfNotNull(item.watts?.let { "$it W" }, item.pulse?.let { "$it bpm" })
                    .joinToString("   ·   "),
                isCurrent = item.id == selected,
                isBest = item.id == best
            )
            override fun formatAxis(value: Double) = duration(value)
            override fun onOpen(item: SegmentEffort) = open(item)
            override fun onCompare(selected: List<SegmentEffort>) {
                compare?.invoke(selected)
            }
        }
    }
    EffortHistoryView(source, allowCompare = compare != null) {
        BoardStatus(history, rows.isEmpty(), rows.size)
    }
}

@Composable
internal fun Leaderboards(page: ActivityPage, segment: Segment, filter: BoardFilter, change: (BoardFilter) -> Unit,
                          timeline: TimelineState, open: (SegmentEffort) -> Unit,
                          viewer: String?, record: SegmentEffort?) {
    val account = LocalAccount.current
    Leaderboards(filter, change, timeline, open, segment.id, page.workout.sport, viewer, record) { index ->
        if (timeline.demo) sampleBoard(filter, segment.effort)
        else account.segments.leaderboard(page, segment, filter, index)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun Leaderboards(filter: BoardFilter, change: (BoardFilter) -> Unit,
                          timeline: TimelineState, open: (SegmentEffort) -> Unit,
                          segmentId: String, sport: String, viewer: String?, record: SegmentEffort?,
                          fetch: suspend (Int) -> SegmentPage) {
    val demo = timeline.demo
    val board = retain("leaders.board", segmentId, filter) { SegmentBoard() }
    val selection = retain("leaders.selection", board) { BoardSelection() }
    val selecting = selection.ids.isNotEmpty()
    BackHandler(enabled = selecting) { selection.clear() }
    val mine = board.personalResult(filter, viewer, record)
    val chosen = selection.ordered(board.rows)
    val together = withPersonalResult(mine, chosen)
    fun compare(rows: List<SegmentEffort>) {
        timeline.nav.layers += Layer.Comparison(segmentId, sport, rows, mine?.id)
    }
    fun tap(row: SegmentEffort) {
        if (selecting) selection.toggle(row) else open(row)
    }
    fun avatar(row: SegmentEffort, person: Person) {
        if (selecting) selection.toggle(row) else timeline.nav.openAthlete(person)
    }
    LoadOnce("leaders", board, board.request) {
        board.load(false, fetch)
    }
    Column(Modifier.fillMaxSize()) {
        if (selecting) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.chosen_of, chosen.size, MAX_BOARD_ROWS), Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                TextButton(selection::clear) { Text(stringResource(R.string.cancel)) }
            }
        } else Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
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
            LazyColumn(Modifier.weight(1f).fillMaxWidth(), contentPadding = PaddingValues(bottom = 20.dp)) {
                val rows = board.rows
                if (rows.isNotEmpty()) {
                    item {
                        val first = rows.first()
                        Winner(first, filter, demo, { tap(first) }, { avatar(first, it) }, { selection.toggle(first) })
                    }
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
                    val marked = row.id in selection.ids
                    Row(Modifier.fillMaxWidth().background(if (marked) Orange.copy(alpha = .17f) else Color.Transparent)
                        .semantics { if (selecting) selected = marked }
                        .combinedClickable(onClick = { tap(row) }, onLongClickLabel = stringResource(R.string.highlight),
                            onLongClick = { selection.toggle(row) }).heightIn(min = 64.dp)
                        .padding(vertical = 8.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.width(44.dp), contentAlignment = Alignment.Center) {
                            if (rank == 1) Crown() else Text(rank.toString(), fontSize = 15.sp)
                        }
                        BoardAvatar(row.person, 36, demo, { avatar(row, it) }, { selection.toggle(row) })
                        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                            AthleteName(row.person?.name ?: stringResource(R.string.athlete), 15.sp, maxLines = 2)
                            if (row.day.isNotBlank()) Text(row.day, fontSize = 12.sp, lineHeight = 16.sp, color = Color.LightGray)
                        }
                        Column(horizontalAlignment = Alignment.End) {
                            Text(row.time, fontSize = 16.sp, lineHeight = 20.sp)
                            Text(row.pace, fontSize = 12.sp, lineHeight = 16.sp, color = Color.LightGray)
                        }
                        Spacer(Modifier.width(8.dp))
                        if (!selecting) Chevron()
                        else Box(Modifier.size(20.dp).background(if (marked) Orange else Color.Transparent, CircleShape)
                            .border(1.dp, if (marked) Orange else Color.Gray, CircleShape), contentAlignment = Alignment.Center) {
                            if (marked) Icon(Icons.Default.Check, stringResource(R.string.chosen), Modifier.size(16.dp), tint = Color.White)
                        }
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
        if (together.isNotEmpty() || chosen.size >= 2) {
            Surface(shadowElevation = 6.dp, tonalElevation = 4.dp) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally)) {
                    if (together.isNotEmpty()) OutlinedButton({ compare(together) }, contentPadding = PaddingValues(12.dp)) {
                        Text(stringResource(R.string.compare_with_me))
                    }
                    if (chosen.size >= 2) Button({ compare(chosen) }, contentPadding = PaddingValues(12.dp)) {
                        Text(stringResource(R.string.compare))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun BoardAvatar(person: Person?, size: Int, demo: Boolean, athlete: (Person) -> Unit, select: () -> Unit) {
    val account = LocalAccount.current
    val shape = Modifier.size(size.dp).clip(CircleShape)
    // Most leaderboard rows come without a picture. Look it up only for rows on screen.
    if (person != null && person.avatar == null && !demo) LaunchedEffect(person.id) {
        try {
            account.avatars.load(person)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Keep the initials. An expired session is reported by the board itself.
        }
    }
    val url = person?.avatar ?: person?.let { account.avatars[it.id]?.ifEmpty { null } }
    Avatar(person?.name ?: "?", url, if (person == null) shape else
        shape.combinedClickable(onClick = { athlete(person) }, onLongClick = select))
}

@Composable
internal fun Crown() {
    Icon(painterResource(R.drawable.ic_crown), stringResource(R.string.record), Modifier.size(24.dp), tint = recordGold)
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Winner(row: SegmentEffort, filter: BoardFilter, demo: Boolean, open: () -> Unit,
                   athlete: (Person) -> Unit, select: () -> Unit) {
    Column(Modifier.fillMaxWidth().combinedClickable(onClick = open, onLongClick = select).padding(vertical = 22.dp),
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
                BoardAvatar(row.person, 50, demo, athlete, select)
                Text(row.time, Modifier.padding(top = 6.dp), fontSize = 32.sp, lineHeight = 38.sp)
            }
        }
        Text(when (filter) { BoardFilter.MEN -> "KOM"; BoardFilter.WOMEN -> "QOM"; else -> "CR" },
            fontSize = 12.sp, color = Color.LightGray)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Crown()
            AthleteName(row.person?.name ?: stringResource(R.string.athlete), 17.sp,
                Modifier.padding(start = 8.dp), weight = FontWeight.Bold)
        }
    }
}
