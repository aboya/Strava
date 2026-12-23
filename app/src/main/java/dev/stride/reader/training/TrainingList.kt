package dev.stride.reader.training

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.athlete.profileError
import dev.stride.reader.settings.listMenuHeight
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.time.LocalDate
import java.time.YearMonth
import java.util.UUID

internal class TrainingResults(val filter: TrainingFilter, val debounce: Boolean = false,
                               private val workouts: WorkoutRepository = WorkoutRepository()) {
    val searchId = UUID.randomUUID().toString()
    val list = LazyListState()
    private val seen = hashSetOf<String>()
    private val dates = hashMapOf<String, LocalDate>()
    private var filteredLocally = false
    private val loaded = mutableStateListOf<Workout>()
    val rows by derivedStateOf { workouts.rows(loaded) }
    private var found by mutableStateOf<Int?>(null)
    // Without the workouts deleted since the search.
    val total get() = found?.minus(loaded.size - rows.size)
    var next by mutableStateOf<Int?>(1)
        private set
    var error by mutableStateOf<String?>(null)

    // The day of a row by the athlete's clock. Null for the sample rows.
    fun date(workout: Workout): LocalDate? = workout.id?.let(dates::get)

    // The month that starts with this row, while the list goes by date.
    fun monthStart(index: Int): YearMonth? {
        if (filter.order != TrainingOrder.DATE) return null
        val month = date(rows[index])?.let(YearMonth::from) ?: return null
        return month.takeIf { index == 0 || date(rows[index - 1])?.let(YearMonth::from) != month }
    }

    fun append(page: TrainingPage) {
        page.stats.forEach { stat ->
            stat.local?.let { dates[stat.id] = LocalDate.ofEpochDay(Math.floorDiv(it, 86_400L)) }
        }
        val added = page.rows.filter { row -> row.id?.let(seen::add) ?: true }
        loaded.addAll(added)
        filteredLocally = filteredLocally || page.filteredLocally
        next = page.next.takeIf { added.isNotEmpty() || page.filteredLocally }
        found = when {
            !filteredLocally -> page.total
            next == null -> loaded.size
            else -> null
        }
    }

    // The next page of the search. A typed query waits until the typing stops.
    suspend fun more(fetch: suspend (TrainingFilter, String, Int) -> TrainingPage) {
        val page = next ?: return
        if (error != null) return
        if (page == 1 && debounce) delay(350)
        guarded { append(fetch(filter, searchId, page)) }.onFailure { if (it !is LoginRequired) error = profileError(it) }
    }
}

internal class TrainingState(private val workouts: WorkoutRepository = WorkoutRepository()) {
    var results by mutableStateOf(TrainingResults(TrainingFilter(), workouts = workouts))
        private set
    var options by mutableStateOf<TrainingOptions?>(null)
    var optionsFailed by mutableStateOf(false)
    fun apply(filter: TrainingFilter) {
        if (filter != results.filter) results = TrainingResults(filter, filter.keywords != results.filter.keywords, workouts)
    }
    fun refresh() {
        results = TrainingResults(results.filter, workouts = workouts)
        options = null
        optionsFailed = false
    }

    suspend fun loadOptions(fetch: suspend () -> TrainingOptions) {
        if (options != null || optionsFailed) return
        guarded { options = fetch() }.onFailure { if (it !is LoginRequired) optionsFailed = true }
    }
}

private fun TimelineState.sampleTraining(filter: TrainingFilter): TrainingPage {
    val rows = store[FeedType.MINE].feed?.workouts.orEmpty().filter {
        (filter.sport.isEmpty() || it.sport == Sport.labels[filter.sport]) && it.title.contains(filter.keywords.trim(), true)
    }
    return TrainingPage(rows, rows.size, null)
}

@Composable
internal fun TrainingList(state: TimelineState, compact: Boolean = false, bottomBar: Boolean = true) {
    val account = LocalAccount.current
    val training = state.training
    val results = training.results
    val filter = results.filter
    val focus = LocalFocusManager.current
    LaunchedEffect(training.options, training.optionsFailed) {
        training.loadOptions { if (state.demo) TrainingOptions() else account.activities.trainingOptions() }
    }
    val nearEnd by remember(results) {
        derivedStateOf {
            val last = results.list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            results.rows.isEmpty() || last >= results.rows.size - 4
        }
    }
    LaunchedEffect(results, results.next, results.error, nearEnd) {
        if (nearEnd) results.more { filter, searchId, page ->
            if (state.demo) state.sampleTraining(filter) else account.activities.training(filter, searchId, page)
        }
    }
    val filters: @Composable () -> Unit = {
        TrainingFilters(filter, training.options ?: TrainingOptions()) {
            focus.clearFocus()
            training.apply(it)
        }
    }
    val sort: @Composable () -> Unit = {
        TrainingSort(filter) { order ->
            focus.clearFocus()
            training.apply(filter.sortedBy(order))
        }
    }
    if (compact) {
        Row(Modifier.fillMaxWidth().padding(end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            RoundedSearch(filter.keywords, stringResource(R.string.workouts_search), stringResource(R.string.workouts_search), modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                training.apply(filter.copy(keywords = it))
            }
            sort()
        }
    } else {
        RoundedSearch(filter.keywords, stringResource(R.string.workouts_search), stringResource(R.string.workouts_search)) {
            training.apply(filter.copy(keywords = it))
        }
        filters()
    }
    if (training.optionsFailed) TextButton(onClick = { training.optionsFailed = false }) {
        Text(stringResource(R.string.filters_failed_retry))
    }
    val colors = MaterialTheme.colorScheme
    if (!compact) {
        // The month of the first visible row stays above the list.
        val month by remember(results) {
            derivedStateOf {
                results.rows.getOrNull(results.list.firstVisibleItemIndex)?.takeIf { filter.order == TrainingOrder.DATE }
                    ?.let(results::date)?.let(YearMonth::from)
            }
        }
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(month?.let(::monthTitle) ?: stringResource(R.string.workouts_all), Modifier.weight(1f),
                fontSize = 17.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            sort()
        }
        HorizontalDivider(color = colors.outlineVariant)
    }
    LazyColumn(Modifier.fillMaxSize(), state = results.list,
        contentPadding = PaddingValues(bottom = if (bottomBar) 84.dp else 16.dp)) {
        if (compact) item(key = "filters") { filters() }
        itemsIndexed(results.rows, key = { i, workout -> workout.id ?: "sample-$i" }) { i, workout ->
            val start = results.monthStart(i)
            val date = results.date(workout)
            Column {
                if (start != null && (i > 0 || compact)) Text(monthTitle(start),
                    Modifier.padding(start = 16.dp, top = 18.dp, end = 16.dp, bottom = 6.dp), fontSize = 17.sp, fontWeight = FontWeight.Bold)
                val distance = workout.stat(MetricLabel.DISTANCE).takeIf { (workout.stats.distanceMeters ?: 0.0) > 0 }
                val time = workout.stats.movingSeconds?.let { duration(it.toDouble()) }
                val byDate = filter.order == TrainingOrder.DATE
                JournalRow(date.takeIf { !byDate || i == 0 || results.date(results.rows[i - 1]) != date },
                    workout.kind?.family ?: SportFamily.OTHER, workout.sport, workout.title, journalNote(workout), workout.race == true,
                    month = !byDate, value = distance ?: time, extra = time.takeIf { distance != null }) {
                    focus.clearFocus()
                    state.nav.openWorkout(workout)
                }
            }
        }
        item {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                when {
                    results.error != null -> TextButton(onClick = { results.error = null }) { Text(stringResource(R.string.failure_retry, results.error.orEmpty())) }
                    results.next != null -> CircularProgressIndicator(Modifier.size(26.dp), color = Orange, strokeWidth = 3.dp)
                    results.rows.isEmpty() -> Text(stringResource(R.string.workouts_not_found), color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

private fun monthTitle(month: YearMonth) = "${monthNames[month.monthValue - 1]} ${month.year}"

@Composable
private fun TrainingSort(filter: TrainingFilter, select: (TrainingOrder) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    val direction = stringResource(if (filter.ascending) R.string.ascending else R.string.descending)
    val label = stringResource(R.string.workouts_sort)
    val arrow = if (filter.ascending) "↑" else "↓"
    Box {
        TextButton(onClick = { expanded = true }, contentPadding = PaddingValues(horizontal = 8.dp),
            modifier = Modifier.semantics { contentDescription = "$label: ${filter.order.label}, $direction" }) {
            Text("${filter.order.label} $arrow", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = colors.primary)
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
            TrainingOrder.entries.forEach { order ->
                val active = order == filter.order
                // The chosen order again turns the list around.
                DropdownMenuItem(text = {
                    Text(order.label, fontWeight = if (active) FontWeight.Bold else null, color = if (active) colors.primary else colors.onSurface)
                }, trailingIcon = if (active) ({ Text(arrow, color = colors.primary, fontWeight = FontWeight.Bold) }) else null, onClick = {
                    expanded = false
                    select(order)
                })
            }
        }
    }
}

// A filter in the row under the search. With [menu] it opens a list, otherwise it switches.
@Composable
private fun TrainingChip(label: String, active: Boolean, menu: Boolean = false, click: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(selected = active, onClick = click, shape = RoundedCornerShape(18.dp),
        color = if (active) colors.secondaryContainer else colors.surface,
        contentColor = if (active) colors.primary else colors.onSurface,
        border = BorderStroke(1.dp, if (active) colors.primary else colors.outlineVariant)) {
        Row(Modifier.heightIn(min = 36.dp).padding(start = 12.dp, end = if (menu) 8.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, Modifier.widthIn(max = 150.dp), fontSize = 14.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (menu) Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(16.dp))
        }
    }
}

@Composable
private fun <T : Any> TrainingChoices(title: String, options: Map<T, String>, selected: T?, choose: (T?) -> Unit) {
    if (options.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Box {
        TrainingChip(options[selected] ?: title, selected in options, menu = true) { expanded = true }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = listMenuHeight())) {
            options.forEach { (id, label) ->
                DropdownMenuItem(text = { Text(label) }, leadingIcon = {
                    Checkbox(selected == id, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = Orange))
                }, onClick = {
                    expanded = false
                    choose(if (selected == id) null else id)
                })
            }
        }
    }
}

@Composable
private fun TrainingFilters(filter: TrainingFilter, options: TrainingOptions, apply: (TrainingFilter) -> Unit) {
    val favorites = AppGraph.of(LocalContext.current).sports
    val shown = favorites.of(options.sports.keys.toList(), filter.effectiveSport)
    val sports = options.sports.filterKeys(shown::contains)
    val quick = listOf("Run", "Ride")
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            quick.forEach { id ->
                sports[id]?.let { label ->
                    val checked = filter.effectiveSport == id
                    TrainingChip(label, checked) { apply(filter.withSport(if (checked) "" else id, options)) }
                }
            }
            TrainingChoices(stringResource(R.string.more), sports - quick, filter.sport) { apply(filter.withSport(it.orEmpty(), options)) }
            TrainingChoices(stringResource(R.string.gear), options.gear(filter.sport), filter.gear) { apply(filter.withGear(it, options)) }
            TrainingTags(filter, options, apply)
        }
        if (filter.filtered) {
            IconButton(onClick = { apply(filter.reset()) }) {
                Icon(Icons.Default.Close, stringResource(R.string.reset_filters), Modifier.size(18.dp))
            }
        }
    }
}

// Several can be chosen at once, so the menu stays open.
@Composable
private fun TrainingTags(filter: TrainingFilter, options: TrainingOptions, apply: (TrainingFilter) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val tags = options.tags(filter.effectiveSport)
    val hidden = stringResource(R.string.private_plural)
    val indoor = stringResource(R.string.indoor)
    val chosen = filter.tags.mapNotNull(tags::get) + listOfNotNull(hidden.takeIf { filter.privateOnly }, indoor.takeIf { filter.indoor })
    val title = stringResource(R.string.tags)
    Box {
        TrainingChip(when (chosen.size) {
            0 -> title
            1 -> chosen.single()
            else -> "$title: ${chosen.size}"
        }, chosen.isNotEmpty(), menu = true) { expanded = true }
        DropdownMenu(expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = listMenuHeight())) {
            tags.forEach { (id, label) ->
                val selected = id in filter.tags
                TagItem(label, selected) { apply(filter.copy(tags = if (selected) filter.tags - id else filter.tags + id)) }
            }
            TagItem(hidden, filter.privateOnly) { apply(filter.copy(privateOnly = !filter.privateOnly)) }
            TagItem(indoor, filter.indoor) { apply(filter.copy(indoor = !filter.indoor)) }
        }
    }
}

@Composable
private fun TagItem(label: String, checked: Boolean, change: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, leadingIcon = {
        Checkbox(checked, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = Orange))
    }, onClick = change)
}
