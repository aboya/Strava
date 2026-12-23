package dev.stride.reader.training

import android.os.SystemClock
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.LocalDate
import java.time.YearMonth

internal val monthNames get() = listOf(localized(R.string.january), localized(R.string.february), localized(R.string.march), localized(R.string.april), localized(R.string.may), localized(R.string.june), localized(R.string.july), localized(R.string.august),
    localized(R.string.september), localized(R.string.october), localized(R.string.november), localized(R.string.december))
internal val weekdays get() = listOf(localized(R.string.monday_short), localized(R.string.tuesday_short), localized(R.string.wednesday_short), localized(R.string.thursday_short), localized(R.string.friday_short), localized(R.string.saturday_short), localized(R.string.sunday_short))

// The shown year or month and the years loaded in this run. Kept in memory only.
internal class CalendarState(private val offline: Boolean, private val workouts: WorkoutRepository = WorkoutRepository(),
                             private val fetch: suspend (Int) -> CalendarYear = { error("offline") }) {
    var month by mutableStateOf(YearMonth.now())
        private set
    // The year is shown first, a month opens from it.
    var monthOpen by mutableStateOf(false)
        private set
    private val years = mutableStateMapOf<Int, CalendarYear>()
    var loading by mutableStateOf(false)
        private set
    var failed by mutableStateOf(false)
        private set
    // A change asks the open year again.
    var version by mutableIntStateOf(0)
        private set
    private val checked = mutableMapOf<Int, Long>()
    private var request = 0

    fun move(months: Long) {
        month = month.plusMonths(months)
        failed = false
    }

    fun open(target: YearMonth) {
        if (target.year != month.year) failed = false
        month = target
        monthOpen = true
    }

    fun closeMonth() {
        monthOpen = false
    }

    // The current year.
    fun home() {
        monthOpen = false
        month = YearMonth.now()
        failed = false
    }

    fun reload() {
        checked.remove(month.year)
        failed = false
        version++
    }

    fun year(year: Int): CalendarYear? = years[year]?.let(workouts::project)

    fun show(data: CalendarYear) {
        years[data.year] = data
    }

    // An edit or deletion is shown at once, and the open year is asked again. The race mark follows ActivityStore.
    fun changed(id: String) {
        val touched = years.filterValues { year -> year.days.values.any { day -> day.any { it.id == id } } }.keys
        if (touched.isEmpty()) return
        checked -= touched
        version++
    }

    // Past years change only by edits and load once. The current year is asked again after a minute.
    suspend fun load(year: Int) {
        if (offline) return
        val at = checked[year]
        if (at != null && (year < YearMonth.now().year || SystemClock.elapsedRealtime() - at < 60_000)) return
        val token = ++request
        loading = true
        failed = false
        try {
            val data = fetch(year)
            if (request != token) return
            years[year] = data
            checked[year] = SystemClock.elapsedRealtime()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            // Reported by the client.
        } catch (failure: Exception) {
            if (token == request) failed = true
            Debug.log("Календарь $year: ${Debug.failure(failure)}")
        } finally {
            if (token == request) loading = false
        }
    }

    fun clear() {
        request++
        years.clear()
        checked.clear()
        home()
        loading = false
    }
}

@Composable
internal fun CalendarPage(calendar: CalendarState, open: (CalendarEntry, LocalDate) -> Unit,
                          compact: Boolean = false, bottomBar: Boolean = true) {
    val account = LocalAccount.current
    val month = calendar.month
    LaunchedEffect(month.year, calendar.version) { calendar.load(month.year) }
    BackHandler(enabled = calendar.monthOpen) { calendar.closeMonth() }
    val loaded = calendar.year(month.year)
    // Marks only from ActivityStore, read again when it changes. The old marks stay meanwhile.
    val revision by account.facts.changes.collectAsState()
    var races by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(loaded, revision) {
        val ids = loaded?.days?.values.orEmpty().flatten().map { it.id }
        races = try {
            account.facts.races(ids)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Debug.log("Отметки гонок: ${Debug.failure(e)}")
            races
        }
    }
    val data = remember(loaded, races) { loaded?.marked(races) }
    val bottom = PaddingValues(bottom = if (bottomBar) 84.dp else 16.dp)
    Column(Modifier.fillMaxSize()) {
        CalendarBar(calendar, compact)
        if (calendar.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        if (calendar.failed) TextButton(onClick = calendar::reload, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.calendar_failed_retry))
        }
        if (calendar.monthOpen) key(month) { MonthPage(month, data, calendar.loading, compact, bottom, open) }
        else key(month.year) { YearPage(month.year, data, compact, bottom, calendar::open) }
    }
}

@Composable
private fun CalendarBar(calendar: CalendarState, compact: Boolean) {
    val month = calendar.month
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().heightIn(min = if (compact) 44.dp else 48.dp).padding(end = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (calendar.monthOpen) {
            val back = stringResource(R.string.back_to_year, month.year.toString())
            Row(Modifier.clip(RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = calendar::closeMonth)
                .heightIn(min = 44.dp).padding(start = 10.dp, end = 12.dp)
                .clearAndSetSemantics { contentDescription = back }, verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, null, Modifier.size(24.dp), tint = colors.primary)
                Text(month.year.toString(), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = colors.primary)
            }
        }
        Text(if (calendar.monthOpen) monthNames[month.monthValue - 1] else month.year.toString(),
            Modifier.weight(1f).padding(start = if (calendar.monthOpen) 0.dp else 16.dp),
            fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        val step = if (calendar.monthOpen) 1L else 12L
        IconButton(onClick = { calendar.move(-step) }) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowLeft, tint = colors.primary,
                contentDescription = stringResource(if (calendar.monthOpen) R.string.previous_month else R.string.previous_year))
        }
        IconButton(onClick = { calendar.move(step) }) {
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, tint = colors.primary,
                contentDescription = stringResource(if (calendar.monthOpen) R.string.next_month else R.string.next_year))
        }
    }
}

@Composable
private fun YearPage(year: Int, data: CalendarYear?, compact: Boolean, padding: PaddingValues, open: (YearMonth) -> Unit) {
    val columns = if (compact) 6 else 3
    LazyColumn(Modifier.fillMaxSize(), contentPadding = padding, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item(key = "totals") {
            Totals(listOf(
                Total(data?.activeDays, R.string.active_day_one, R.string.active_day_few, R.string.active_day_many),
                Total(data?.longestStreak, R.string.streak_day_one, R.string.streak_day_few, R.string.streak_day_many),
                Total(data?.races, R.string.race_one, R.string.race_few, R.string.race_many)))
        }
        items((1..12).chunked(columns), key = { it.first() }) { months ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                months.forEach { MonthTile(YearMonth.of(year, it), data, Modifier.weight(1f), open) }
            }
        }
        item(key = "legend") { Legend(data?.days?.values.orEmpty().flatten()) }
    }
}

// A month of the year view: one small square per day.
@Composable
private fun MonthTile(month: YearMonth, data: CalendarYear?, modifier: Modifier, open: (YearMonth) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val days = remember(data, month) { data?.month(month).orEmpty() }
    val count = days.values.sumOf { it.size }
    val palette = sportPalette()
    val empty = colors.onSurface.copy(alpha = .08f)
    val race = colors.onSurface
    val name = monthNames[month.monthValue - 1]
    val label = "$name, " + quantity(count.toLong(), stringResource(R.string.workout_one), stringResource(R.string.workout_few), stringResource(R.string.workout_many))
    Surface(onClick = { open(month) }, modifier = modifier.semantics { contentDescription = label },
        shape = RoundedCornerShape(14.dp), color = colors.surface,
        border = if (month == YearMonth.now()) BorderStroke(2.dp, colors.primary) else null) {
        Column(Modifier.clearAndSetSemantics {}.padding(horizontal = 9.dp, vertical = 8.dp)) {
            Row(Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                Text(name, Modifier.weight(1f), fontSize = 13.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (data != null) Text(count.toString(), fontSize = 13.sp, lineHeight = 16.sp, color = colors.onSurfaceVariant)
            }
            Canvas(Modifier.fillMaxWidth().height(96.dp)) {
                val gap = 2.5.dp.toPx()
                val cell = Size((size.width - gap * 6) / 7, (size.height - gap * 5) / 6)
                val lead = month.atDay(1).dayOfWeek.value - 1
                for (day in 1..month.lengthOfMonth()) {
                    val entries = days[month.atDay(day)].orEmpty()
                    val entry = entries.main()
                    // Another sport of the same day takes the right half.
                    val second = entries.firstOrNull { entry != null && it.family != entry.family }
                    val slot = lead + day - 1
                    val place = Offset(slot % 7 * (cell.width + gap), slot / 7 * (cell.height + gap))
                    val corner = CornerRadius(3.dp.toPx())
                    drawRoundRect(when {
                        entry == null -> empty
                        entry.race -> race
                        else -> palette.of(entry.family).fill
                    }, place, cell, corner)
                    if (second != null) clipRect(left = place.x + cell.width / 2) {
                        drawRoundRect(palette.of(second.family).fill, place, cell, corner)
                    }
                }
            }
        }
    }
}

@Composable
private fun MonthPage(month: YearMonth, data: CalendarYear?, loading: Boolean, compact: Boolean, padding: PaddingValues,
                      open: (CalendarEntry, LocalDate) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val days = remember(data, month) { data?.month(month).orEmpty() }
    // The newest first, as in the list of workouts.
    val entries = remember(days) { days.toSortedMap(reverseOrder()).flatMap { (date, list) -> list.asReversed().map { date to it } } }
    val list = rememberLazyListState()
    val scope = rememberCoroutineScope()
    LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = padding) {
        item(key = "grid") {
            Column {
                Totals(listOf(
                    Total(entries.size.takeIf { data != null }, R.string.workout_one, R.string.workout_few, R.string.workout_many),
                    Total(days.size.takeIf { data != null }, R.string.active_day_one, R.string.active_day_few, R.string.active_day_many),
                    Total(entries.count { it.second.race }.takeIf { data != null }, R.string.race_one, R.string.race_few, R.string.race_many)))
                MonthGrid(month, days, compact) { date, day ->
                    // One workout opens at once, several are shown in the list. The grid is item 0.
                    if (day.size == 1) open(day.single(), date)
                    else scope.launch { list.animateScrollToItem(1 + entries.indexOfFirst { it.first == date }) }
                }
                Legend(entries.map { it.second })
                HorizontalDivider(color = colors.outlineVariant)
            }
        }
        if (data != null && entries.isEmpty() && !loading) item(key = "empty") {
            Text(stringResource(R.string.calendar_empty), Modifier.padding(16.dp), color = colors.onSurfaceVariant)
        }
        itemsIndexed(entries, key = { i, (date, entry) -> "$date ${entry.id} $i" }) { i, (date, entry) ->
            JournalRow(date.takeIf { i == 0 || entries[i - 1].first != date }, entry.family, entry.sport, entry.name,
                entry.sport, entry.race) { open(entry, date) }
        }
    }
}

// Weeks start on Monday. Days of the neighbouring months stay empty.
@Composable
private fun MonthGrid(month: YearMonth, days: Map<LocalDate, List<CalendarEntry>>, compact: Boolean,
                      choose: (LocalDate, List<CalendarEntry>) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val today = LocalDate.now()
    val lead = month.atDay(1).dayOfWeek.value - 1
    val length = month.lengthOfMonth()
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            weekdays.forEach {
                Text(it.lowercase(), Modifier.weight(1f).padding(bottom = 2.dp), textAlign = TextAlign.Center,
                    fontSize = 12.sp, color = colors.onSurfaceVariant)
            }
        }
        for (week in 0 until (lead + length + 6) / 7) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                for (column in 0 until 7) {
                    val day = week * 7 + column - lead + 1
                    if (day !in 1..length) Spacer(Modifier.weight(1f)) else {
                        val date = month.atDay(day)
                        DayCell(date, days[date].orEmpty(), today, compact, Modifier.weight(1f)) { choose(date, it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun DayCell(date: LocalDate, entries: List<CalendarEntry>, today: LocalDate, compact: Boolean, modifier: Modifier,
                    choose: (List<CalendarEntry>) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val palette = sportPalette()
    val shape = RoundedCornerShape(12.dp)
    val entry = entries.main()
    val fill = when {
        entry == null -> if (date < today) colors.onSurface.copy(alpha = .08f) else colors.surface
        entry.race -> colors.onSurface
        else -> palette.of(entry.family).fill
    }
    val ink = when {
        entry == null -> if (date == today) colors.primary else colors.onSurfaceVariant
        entry.race -> colors.surface
        else -> palette.of(entry.family).ink
    }
    val label = calendarDate(date) + entries.joinToString("") { ", " + it.name }
    // The ring of today keeps a gap to the colour of the day.
    val ring = if (date == today) Modifier.border(2.dp, colors.primary, shape).padding(4.dp) else Modifier
    val inner = if (date == today) RoundedCornerShape(8.dp) else shape
    Box(modifier.heightIn(min = if (compact) 42.dp else 52.dp).clip(shape)
        .then(if (entry == null) Modifier else Modifier.clickable(role = Role.Button) { choose(entries) })
        .clearAndSetSemantics { contentDescription = label }.then(ring), propagateMinConstraints = true) {
        Box(Modifier.background(fill, inner)) {
            Text(date.dayOfMonth.toString(), Modifier.padding(start = if (date == today) 4.dp else 7.dp, top = if (date == today) 1.dp else 4.dp),
                fontSize = 13.sp, lineHeight = 16.sp, color = ink, fontWeight = if (entry == null && date != today) null else FontWeight.Bold)
            if (entry != null) Icon(painterResource(if (entry.race) R.drawable.ic_race else sportIcon(entry.sport)), null,
                Modifier.align(Alignment.BottomStart).padding(start = if (date == today) 4.dp else 6.dp, bottom = if (date == today) 2.dp else 5.dp)
                    .size(if (compact) 15.dp else 19.dp), tint = ink)
            val more = entries.filter { it !== entry }
            if (more.isNotEmpty()) {
                val other = more.first()
                val badge = palette.of(other.family)
                Box(Modifier.align(Alignment.BottomEnd).padding(if (date == today) 2.dp else 4.dp).size(if (compact) 16.dp else 19.dp)
                    // The same sport twice needs an edge around the badge.
                    .background(badge.fill, RoundedCornerShape(6.dp)).border(1.dp, ink.copy(alpha = .5f), RoundedCornerShape(6.dp)),
                    contentAlignment = Alignment.Center) {
                    if (more.size == 1) Icon(painterResource(sportIcon(other.sport)), null, Modifier.size(if (compact) 11.dp else 13.dp), tint = badge.ink)
                    else Text("+${more.size}", fontSize = 10.sp, lineHeight = 12.sp, fontWeight = FontWeight.Bold, color = badge.ink)
                }
            }
        }
    }
}

private class Total(val value: Int?, @StringRes val one: Int, @StringRes val few: Int, @StringRes val many: Int)

@Composable
private fun Totals(totals: List<Total>) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        totals.forEach { total ->
            val words = quantity((total.value ?: 0).toLong(), stringResource(total.one), stringResource(total.few), stringResource(total.many))
            Column(Modifier.weight(1f).semantics(mergeDescendants = true) {}) {
                Text(total.value?.toString() ?: "–", fontSize = 26.sp, lineHeight = 30.sp, fontWeight = FontWeight.ExtraBold)
                Text(words.substringAfter(' '), fontSize = 12.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

// Only what the shown days have.
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Legend(entries: List<CalendarEntry>) {
    if (entries.isEmpty()) return
    val palette = sportPalette()
    val colors = MaterialTheme.colorScheme
    val families = entries.map { it.family }.toSet()
    FlowRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        SportFamily.entries.filter { it in families }.forEach { LegendItem(palette.of(it).fill, it.title) }
        if (entries.any { it.race }) LegendItem(colors.onSurface, stringResource(R.string.race))
    }
}

@Composable
private fun LegendItem(color: Color, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(Modifier.size(9.dp).background(color, RoundedCornerShape(2.dp)))
        Text(label, fontSize = 12.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

internal val CalendarEntry.family get() = Sport.of(sport)?.family ?: SportFamily.OTHER

// The workout that gives a day its colour.
private fun List<CalendarEntry>.main() = firstOrNull { it.race } ?: firstOrNull()

private val SportFamily.title @Composable get() = when (this) {
    SportFamily.RUN -> Sport.RUN.label
    SportFamily.RIDE -> Sport.RIDE.label
    SportFamily.WALK -> Sport.WALK.label
    SportFamily.SWIM -> Sport.SWIM.label
    SportFamily.OTHER -> stringResource(R.string.other_sports)
}
