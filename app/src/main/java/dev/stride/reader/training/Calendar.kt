package dev.stride.reader.training

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CancellationException
import java.io.StringReader
import java.time.LocalDate
import java.time.YearMonth

private val monthNames = listOf("Январь", "Февраль", "Март", "Апрель", "Май", "Июнь", "Июль", "Август",
    "Сентябрь", "Октябрь", "Ноябрь", "Декабрь")
private val weekdays = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")

// The shown month and the years loaded in this run. Kept in memory only.
internal class CalendarState(private val offline: Boolean, private val workouts: WorkoutRepository = WorkoutRepository(),
                             private val fetch: suspend (Int) -> CalendarYear = { error("offline") }) {
    var month by mutableStateOf(YearMonth.now())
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
        month = YearMonth.now()
        failed = false
        loading = false
    }
}

@Composable
internal fun CalendarPage(calendar: CalendarState, open: (CalendarEntry, LocalDate) -> Unit,
                          compact: Boolean = false, bottomBar: Boolean = true) {
    val account = LocalAccount.current
    val month = calendar.month
    LaunchedEffect(month.year, calendar.version) { calendar.load(month.year) }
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
    val days = remember(data, month) { data?.days.orEmpty().filterKeys { YearMonth.from(it) == month } }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().heightIn(min = if (compact) 44.dp else 52.dp).padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Step("«", "Предыдущий год") { calendar.move(-12) }
            Step("‹", "Предыдущий месяц") { calendar.move(-1) }
            Text("${monthNames[month.monthValue - 1]} ${month.year}", Modifier.weight(1f), textAlign = TextAlign.Center,
                fontSize = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1)
            Step("›", "Следующий месяц") { calendar.move(1) }
            Step("»", "Следующий год") { calendar.move(12) }
        }
        if (calendar.loading) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        if (calendar.failed) TextButton(onClick = calendar::reload, modifier = Modifier.fillMaxWidth()) {
            Text("Не удалось загрузить календарь. Повторить")
        }
        val entries = days.flatMap { (date, list) -> list.map { date to it } }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = if (bottomBar) 84.dp else 16.dp)) {
            item(key = "grid") { MonthGrid(month, days, compact, open) }
            if (data != null && entries.isEmpty() && !calendar.loading) item(key = "empty") {
                Text("В этом месяце тренировок нет.", Modifier.padding(16.dp), color = colors.onSurfaceVariant)
            }
            itemsIndexed(entries, key = { i, (date, entry) -> "$date ${entry.id} $i" }) { _, (date, entry) ->
                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open(entry, date) }
                    .padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${date.dayOfMonth} ${weekdays[date.dayOfWeek.value - 1].lowercase()}", Modifier.width(54.dp),
                        fontSize = 13.sp, color = colors.onSurfaceVariant)
                    Icon(painterResource(sportIcon(entry.sport)), entry.sport, Modifier.size(20.dp))
                    Text(entry.name, Modifier.weight(1f).padding(start = 10.dp), fontSize = 15.sp,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                    if (entry.race) Icon(painterResource(R.drawable.ic_race), "Гонка", Modifier.size(18.dp), tint = Orange)
                }
            }
        }
    }
}

@Composable
private fun Step(symbol: String, label: String, move: () -> Unit) {
    IconButton(onClick = move, modifier = Modifier.semantics { contentDescription = label }) {
        Text(symbol, fontSize = 24.sp, color = Orange, fontWeight = FontWeight.Bold)
    }
}

// Weeks start on Monday. Days of the neighbouring months stay empty.
@Composable
private fun MonthGrid(month: YearMonth, days: Map<LocalDate, List<CalendarEntry>>, compact: Boolean = false, open: (CalendarEntry, LocalDate) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val today = LocalDate.now()
    val lead = month.atDay(1).dayOfWeek.value - 1
    val flags = mapOf("race" to InlineTextContent(Placeholder(1.35.em, 1.15.em, PlaceholderVerticalAlign.TextCenter)) {
        Icon(painterResource(R.drawable.ic_race), null, Modifier.fillMaxSize(), tint = Orange)
    })
    val length = month.lengthOfMonth()
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Row(Modifier.fillMaxWidth()) {
            weekdays.forEach {
                Text(it, Modifier.weight(1f).padding(vertical = 6.dp), textAlign = TextAlign.Center,
                    fontSize = 12.sp, color = colors.onSurfaceVariant)
            }
        }
        for (week in 0 until (lead + length + 6) / 7) {
            Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min)) {
                for (column in 0 until 7) {
                    val day = week * 7 + column - lead + 1
                    Column(Modifier.weight(1f).fillMaxHeight().heightIn(min = if (compact) 38.dp else 60.dp)
                        .border(.5.dp, colors.outlineVariant).padding(2.dp)) {
                        if (day !in 1..length) return@Column
                        val date = month.atDay(day)
                        Text(day.toString(), Modifier.padding(start = 2.dp), fontSize = 12.sp, lineHeight = 15.sp,
                            color = if (date == today) Orange else colors.onSurfaceVariant,
                            fontWeight = if (date == today) FontWeight.Bold else null)
                        days[date].orEmpty().forEach { entry ->
                            Text(buildAnnotatedString {
                                if (entry.race) appendInlineContent("race", "Гонка ")
                                append(entry.name)
                            }, Modifier.fillMaxWidth().padding(top = 2.dp)
                                .background(Orange.copy(alpha = .16f), RoundedCornerShape(3.dp))
                                .clickable { open(entry, date) }.padding(horizontal = 2.dp, vertical = 1.dp),
                                inlineContent = flags, fontSize = 9.sp, lineHeight = 11.sp, maxLines = 3, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
