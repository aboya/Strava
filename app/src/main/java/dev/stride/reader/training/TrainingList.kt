package dev.stride.reader.training

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.athlete.profileError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import java.util.UUID

internal class TrainingResults(val filter: TrainingFilter, val debounce: Boolean = false,
                               private val workouts: WorkoutRepository = WorkoutRepository()) {
    val searchId = UUID.randomUUID().toString()
    val list = LazyListState()
    private val seen = hashSetOf<String>()
    private var filteredLocally = false
    private val loaded = mutableStateListOf<Workout>()
    val rows by derivedStateOf { workouts.rows(loaded) }
    private var found by mutableStateOf<Int?>(null)
    // Without the workouts deleted since the search.
    val total get() = found?.minus(loaded.size - rows.size)
    var next by mutableStateOf<Int?>(1)
        private set
    var error by mutableStateOf<String?>(null)

    fun append(page: TrainingPage) {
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
    if (compact) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            RoundedSearch(filter.keywords, "Поиск тренировок", "Поиск тренировок", modifier = Modifier.weight(1f).padding(start = 12.dp)) {
                training.apply(filter.copy(keywords = it))
            }
            Box(Modifier.widthIn(max = 280.dp)) {
                TrainingSort(filter) { order ->
                    focus.clearFocus()
                    training.apply(filter.sortedBy(order))
                }
            }
        }
    } else {
        RoundedSearch(filter.keywords, "Поиск тренировок", "Поиск тренировок") {
            training.apply(filter.copy(keywords = it))
        }
        TrainingFilters(filter, training.options ?: TrainingOptions()) {
            focus.clearFocus()
            training.apply(it)
        }
        TrainingSort(filter) { order ->
            focus.clearFocus()
            training.apply(filter.sortedBy(order))
        }
    }
    if (training.optionsFailed) TextButton(onClick = { training.optionsFailed = false }) {
        Text("Не все фильтры загружены · Повторить")
    }
    val colors = MaterialTheme.colorScheme
    LazyColumn(Modifier.fillMaxSize().background(colors.surfaceVariant.copy(alpha = .38f)),
        state = results.list, verticalArrangement = Arrangement.spacedBy(6.dp),
        contentPadding = PaddingValues(start = 8.dp, top = 8.dp, end = 8.dp, bottom = if (bottomBar) 84.dp else 16.dp)) {
        if (compact) item(key = "filters") {
            TrainingFilters(filter, training.options ?: TrainingOptions()) {
                focus.clearFocus()
                training.apply(it)
            }
        }
        itemsIndexed(results.rows, key = { i, workout -> workout.id ?: "sample-$i" }) { _, workout ->
            TrainingCard(workout) {
                focus.clearFocus()
                state.nav.openWorkout(workout)
            }
        }
        item {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                when {
                    results.error != null -> TextButton(onClick = { results.error = null }) { Text("${results.error} · Повторить") }
                    results.next != null -> CircularProgressIndicator(Modifier.size(26.dp), color = Orange, strokeWidth = 3.dp)
                    results.rows.isEmpty() -> Text("Тренировок не найдено", color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TrainingCard(workout: Workout, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(14.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.clickable(onClickLabel = "Открыть тренировку", onClick = open)
            .padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(Modifier.size(36.dp).background(Orange.copy(alpha = .12f), CircleShape),
                    contentAlignment = Alignment.Center) {
                    Icon(painterResource(sportIcon(workout.sport)), null, Modifier.size(21.dp), tint = Orange)
                }
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(workout.sport, Modifier.weight(1f), fontSize = 13.sp, lineHeight = 17.sp,
                            color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(workout.date, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp)
                    }
                    Text(workout.title, fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            if (workout.metrics.isNotEmpty()) {
                FlowRow(Modifier.fillMaxWidth().padding(top = 7.dp), maxItemsInEachRow = 3,
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    workout.metrics.forEach { metric ->
                        Column(Modifier.weight(1f).widthIn(min = 80.dp)) {
                            Text(metric.label, color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 16.sp)
                            Text(metric.value, fontSize = 17.sp, lineHeight = 21.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TrainingSort(filter: TrainingFilter, select: (TrainingOrder) -> Unit) {
    val colors = MaterialTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp)) {
        val compact = maxWidth.value / LocalDensity.current.fontScale < 340
        Row(Modifier.fillMaxWidth().background(colors.onSurface.copy(alpha = .06f), RoundedCornerShape(12.dp))
            .padding(3.dp), verticalAlignment = Alignment.CenterVertically) {
            TrainingOrder.entries.forEach { order ->
                val active = filter.order == order
                val weight = when (order) {
                    TrainingOrder.DATE -> .8f
                    TrainingOrder.DISTANCE -> 1.4f
                    else -> 1f
                }
                val button = Modifier.weight(weight).then(if (active) Modifier.semantics {
                    stateDescription = if (filter.ascending) "По возрастанию" else "По убыванию"
                } else Modifier)
                Surface(selected = active, onClick = { select(order) }, modifier = button,
                    shape = RoundedCornerShape(9.dp),
                    color = if (active) colors.surface else androidx.compose.ui.graphics.Color.Transparent,
                    shadowElevation = if (active) 1.dp else 0.dp) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 34.dp),
                        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                        Text(order.label, fontSize = if (compact) 12.sp else 14.sp, lineHeight = 17.sp,
                            color = if (active) colors.onSurface else colors.onSurfaceVariant,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium)
                        if (active) Text(if (filter.ascending) "↑" else "↓", color = Orange,
                            fontSize = if (compact) 13.sp else 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
private fun TrainingCheck(label: String, checked: Boolean, change: () -> Unit) {
    Row(Modifier.toggleable(checked, role = Role.Checkbox, onValueChange = { change() })
        .heightIn(min = 36.dp).padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null, colors = CheckboxDefaults.colors(checkedColor = Orange))
        Text(label, Modifier.padding(start = 4.dp), fontSize = 14.sp, lineHeight = 18.sp,
            fontWeight = if (checked) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
private fun <T : Any> TrainingChoices(title: String, options: Map<T, String>, selected: T?, choose: (T?) -> Unit) {
    if (options.isEmpty()) return
    var expanded by remember { mutableStateOf(false) }
    Box {
        Row(Modifier.clickable { expanded = true }.heightIn(min = 36.dp).padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Text(options[selected] ?: title, Modifier.widthIn(max = 136.dp), fontSize = 14.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Medium,
                color = if (selected in options) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
            Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(16.dp))
        }
        val menuHeight = mainMenuMaxHeight(LocalConfiguration.current.screenHeightDp.dp)
        DropdownMenu(expanded, onDismissRequest = { expanded = false }, modifier = Modifier.heightIn(max = menuHeight)) {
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
    val quick = listOf("Run", "Ride")
    Row(Modifier.fillMaxWidth().padding(horizontal = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
            quick.forEach { id ->
                options.sports[id]?.let { label ->
                    val checked = filter.effectiveSport == id
                    TrainingCheck(label, checked) {
                        apply(filter.withSport(if (checked) "" else id, options))
                    }
                }
            }
            TrainingChoices("Ещё", options.sports - quick, filter.sport) { apply(filter.withSport(it.orEmpty(), options)) }
            TrainingChoices("Экипировка", options.gear(filter.sport), filter.gear) { apply(filter.withGear(it, options)) }
        }
        if (filter.filtered) {
            IconButton(onClick = { apply(filter.reset()) }, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.Close, "Сбросить фильтры", Modifier.size(18.dp))
            }
        }
    }
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 6.dp),
        verticalAlignment = Alignment.CenterVertically) {
        options.tags(filter.effectiveSport).forEach { (id, label) ->
            val selected = id in filter.tags
            TrainingCheck(label, selected) {
                apply(filter.copy(tags = if (selected) filter.tags - id else filter.tags + id))
            }
        }
        TrainingCheck("Приватные", filter.privateOnly) { apply(filter.copy(privateOnly = !filter.privateOnly)) }
        TrainingCheck("В помещении", filter.indoor) { apply(filter.copy(indoor = !filter.indoor)) }
    }
}
