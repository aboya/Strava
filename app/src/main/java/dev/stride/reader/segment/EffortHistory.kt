package dev.stride.reader.segment

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.workout.TrendBlue
import dev.stride.reader.workout.drawSmoothCurve
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max
import kotlin.math.roundToInt

private val dayMonthFormat = DateTimeFormatter.ofPattern("d MMMM", Locale.forLanguageTag("ru"))

internal fun formatDayMonth(date: LocalDateTime): String = date.format(dayMonthFormat)

internal data class EffortHistoryItem(
    val id: String,
    val year: Int?,
    val dateLabel: String,
    val chartValue: Double,
    val trendValue: Double? = null,
    val primaryMetric: String,
    val secondaryMetric: String = "",
    val tertiaryMetric: String = "",
    val detailLine: String = "",
    val isCurrent: Boolean = false,
    val isBest: Boolean = false
)

internal interface EffortHistorySource<T> {
    val title: String
    val items: List<T>
    fun entry(item: T): EffortHistoryItem
    fun formatAxis(value: Double): String
    fun onOpen(item: T)
    fun onCompare(selected: List<T>)
}

internal class EffortSelection(private val max: Int = MAX_ATTEMPTS) {
    var ids by mutableStateOf(emptySet<String>())
        private set

    val active get() = ids.isNotEmpty()
    val canCompare get() = ids.size >= 2

    fun toggle(id: String) {
        if (id in ids) ids -= id
        else if (ids.size < max) ids += id
    }

    fun clear() {
        ids = emptySet()
    }

    fun <T> ordered(items: List<T>, idOf: (T) -> String): List<T> = items.filter { idOf(it) in ids }
}

private sealed interface HistoryListEntry<T> {
    data class YearHeader<T>(val year: Int, val count: Int) : HistoryListEntry<T>
    data class Row<T>(val item: T, val entry: EffortHistoryItem) : HistoryListEntry<T>
}

internal fun <T> groupHistoryByYear(items: List<T>, entryOf: (T) -> EffortHistoryItem): List<Pair<Int?, List<Pair<T, EffortHistoryItem>>>> {
    val pairs = items.map { it to entryOf(it) }
    val groups = mutableListOf<Pair<Int?, MutableList<Pair<T, EffortHistoryItem>>>>()
    for (pair in pairs) {
        val year = pair.second.year
        val last = groups.lastOrNull()
        if (last != null && last.first == year) last.second += pair
        else groups += year to mutableListOf(pair)
    }
    return groups
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun <T> EffortHistoryView(
    source: EffortHistorySource<T>,
    allowCompare: Boolean = true,
    status: @Composable () -> Unit = {}
) {
    val items = source.items
    val entries = remember(items, source) { items.map { it to source.entry(it) } }
    val listRows = remember(entries) {
        buildList<HistoryListEntry<T>> {
            val groups = groupHistoryByYear(items, source::entry)
            val showYears = groups.any { it.first != null }
            for ((year, group) in groups) {
                if (showYears && year != null) add(HistoryListEntry.YearHeader(year, group.size))
                for ((item, entry) in group) add(HistoryListEntry.Row(item, entry))
            }
        }
    }
    val selection = remember(source.title) { EffortSelection(MAX_ATTEMPTS) }
    val selecting = allowCompare && selection.active
    BackHandler(enabled = selecting) { selection.clear() }
    val chosen = selection.ordered(items) { source.entry(it).id }
    val listState = rememberLazyListState()

    Column(Modifier.fillMaxSize()) {
        if (selecting) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.chosen_of, chosen.size, MAX_ATTEMPTS), Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                TextButton(selection::clear) { Text(stringResource(R.string.cancel)) }
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = listState, contentPadding = PaddingValues(bottom = 20.dp)) {
            if (entries.isNotEmpty()) {
                item(key = "plot") {
                    EffortHistoryPlot(entries, selection.ids, source::formatAxis) { item, entry ->
                        if (selecting) selection.toggle(entry.id) else source.onOpen(item)
                    }
                }
            }
            item(key = "status") { status() }
            items(listRows, key = { row ->
                when (row) {
                    is HistoryListEntry.YearHeader -> "year-${row.year}-${row.count}"
                    is HistoryListEntry.Row -> "item-${row.entry.id}"
                }
            }) { row ->
                when (row) {
                    is HistoryListEntry.YearHeader -> {
                        Row(Modifier.fillMaxWidth().background(Color.Black).padding(horizontal = 16.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(row.year.toString(), Modifier.weight(1f), fontSize = 14.sp,
                                fontWeight = FontWeight.Bold, color = Color.LightGray)
                            Text(row.count.toString(), fontSize = 14.sp, color = Color.LightGray)
                        }
                    }
                    is HistoryListEntry.Row -> {
                        val entry = row.entry
                        val marked = allowCompare && entry.id in selection.ids
                        Row(
                            Modifier.fillMaxWidth()
                                .background(if (marked) Orange.copy(alpha = .17f) else Color.Transparent)
                                .semantics { if (selecting) selected = marked }
                                .combinedClickable(
                                    onClick = { if (selecting) selection.toggle(entry.id) else source.onOpen(row.item) },
                                    onLongClickLabel = if (allowCompare) stringResource(R.string.choose_to_compare) else null,
                                    onLongClick = if (allowCompare) ({ selection.toggle(entry.id) }) else null
                                )
                                .height(IntrinsicSize.Min),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(Modifier.width(4.dp).fillMaxHeight()
                                .background(if (entry.isCurrent) Orange else Color.Transparent))
                            Row(Modifier.weight(1f).heightIn(min = 60.dp).padding(horizontal = 12.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text(entry.dateLabel.ifBlank { "—" }, Modifier.weight(1f),
                                    fontSize = 15.sp, lineHeight = 19.sp)
                                if (entry.isBest) {
                                    Box(Modifier.padding(end = 10.dp).size(8.dp).background(recordGold, CircleShape))
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp),
                                        verticalAlignment = Alignment.CenterVertically) {
                                        Text(entry.primaryMetric, fontWeight = FontWeight.SemiBold, fontSize = 15.sp)
                                        if (entry.secondaryMetric.isNotBlank()) {
                                            Text(entry.secondaryMetric, fontSize = 14.sp, color = Color.LightGray)
                                        }
                                        if (entry.tertiaryMetric.isNotBlank()) {
                                            Text(entry.tertiaryMetric, fontSize = 14.sp, color = Color.LightGray)
                                        }
                                    }
                                    if (entry.detailLine.isNotBlank()) {
                                        Text(entry.detailLine, fontSize = 13.sp,
                                            color = Color.LightGray, lineHeight = 17.sp)
                                    }
                                }
                                Spacer(Modifier.width(10.dp))
                                if (!selecting) {
                                    Chevron()
                                } else {
                                    Box(
                                        Modifier.size(20.dp)
                                            .background(if (marked) Orange else Color.Transparent, CircleShape)
                                            .border(1.dp, if (marked) Orange else Color.Gray, CircleShape),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        if (marked) Icon(Icons.Default.Check, stringResource(R.string.chosen), Modifier.size(16.dp), tint = Color.White)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        if (selecting && selection.canCompare) {
            Surface(shadowElevation = 6.dp, tonalElevation = 4.dp) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.Center) {
                    Button(
                        onClick = {
                            val selectedItems = chosen
                            selection.clear()
                            source.onCompare(selectedItems)
                        },
                        shape = ButtonShape,
                        colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                        contentPadding = PaddingValues(horizontal = 28.dp, vertical = 10.dp)
                    ) {
                        Text("Compare", fontWeight = FontWeight.Bold, fontSize = 15.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> EffortHistoryPlot(
    rows: List<Pair<T, EffortHistoryItem>>,
    selectedIds: Set<String>,
    formatAxis: (Double) -> String,
    tap: (T, EffortHistoryItem) -> Unit
) {
    val allValues = rows.flatMap { (_, e) -> listOfNotNull(e.chartValue, e.trendValue) }
    val low = allValues.minOf { it }
    val high = allValues.maxOf { it }
    val span = max(high - low, 1.0)
    Box(Modifier.fillMaxWidth().background(Color(0xFF0D0D0C)).padding(horizontal = 12.dp, vertical = 26.dp).height(172.dp)) {
        Column(Modifier.fillMaxHeight(), verticalArrangement = Arrangement.SpaceBetween) {
            for (value in listOf(low, (low + high) / 2, high).distinct()) {
                Text(formatAxis(value), fontSize = 11.sp, color = Color.LightGray)
            }
        }
        Canvas(Modifier.fillMaxSize().padding(start = 60.dp, top = 12.dp, bottom = 12.dp, end = 8.dp)
            .pointerInput(rows, selectedIds) {
                detectTapGestures { point ->
                    val i = ((1 - point.x / size.width) * rows.lastIndex).roundToInt().coerceIn(rows.indices)
                    val (item, entry) = rows[i]
                    tap(item, entry)
                }
            }) {
            val gridColor = Color(0xFF2B2B29)
            for (i in 0..2) {
                drawLine(gridColor, Offset(0f, i * size.height / 2), Offset(size.width, i * size.height / 2), 1.dp.toPx())
            }
            fun xOf(index: Int) = size.width * (1f - index.toFloat() / rows.lastIndex.coerceAtLeast(1))
            fun yOf(value: Double) = size.height * ((value - low) / span).toFloat()

            // Vertical guide lines per point.
            rows.forEachIndexed { index, (_, entry) ->
                val x = xOf(index)
                val isMarked = entry.id in selectedIds
                val lineColor = when {
                    isMarked || entry.isCurrent -> Orange.copy(alpha = if (isMarked) .8f else .55f)
                    else -> Color.LightGray.copy(alpha = .12f)
                }
                drawLine(lineColor, Offset(x, 0f), Offset(x, size.height),
                    if (isMarked || entry.isCurrent) 1.5.dp.toPx() else 1.dp.toPx())
            }

            // Optional smooth blue trend line (chronological left to right).
            val trendPoints = rows.indices.reversed().mapNotNull { index ->
                rows[index].second.trendValue?.let { Offset(xOf(index), yOf(it)) }
            }
            if (trendPoints.size >= 2) {
                drawSmoothCurve(trendPoints, TrendBlue.copy(alpha = .75f), 2.dp.toPx())
            }

            // Effort points.
            val radius = (size.width / rows.size / 3).coerceIn(2.dp.toPx(), 4.2.dp.toPx())
            rows.forEachIndexed { index, (_, entry) ->
                val point = Offset(xOf(index), yOf(entry.chartValue))
                val isMarked = entry.id in selectedIds
                val color = when {
                    isMarked || entry.isCurrent -> Orange
                    entry.isBest -> recordGold
                    else -> Color.LightGray
                }
                if (isMarked || entry.isCurrent) {
                    drawCircle(Orange.copy(alpha = .24f), 9.dp.toPx(), point)
                }
                val filled = isMarked || entry.isCurrent || entry.isBest || (trendPoints.size >= 2 && index < 3)
                drawCircle(color, radius, point, style = if (filled) Fill else Stroke(1.4.dp.toPx()))
            }
        }
    }
}
