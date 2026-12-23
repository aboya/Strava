package dev.stride.reader.workout

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.ProfileNotice
import dev.stride.reader.athlete.ProfileSwitch
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

private val ru = Locale.forLanguageTag("ru")
private val shortDate = DateTimeFormatter.ofPattern("d MMM yy", ru)

@Composable
private fun PeriodMenu(periods: List<Period>, active: Half, span: Span, select: (Period) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    var year by remember(active) { mutableIntStateOf(active.year) }
    val years = periods.map { it.half.year }.distinct()
    val config = LocalConfiguration.current
    val height = minOf(config.screenHeightDp.dp * .8f, 388.dp, (years.size.coerceAtLeast(3) * 48 + 20).dp)
    val width = minOf(348.dp, config.screenWidthDp.dp - 32.dp)
    fun title(half: Half) = if (half.first) localized(R.string.half_year_first) else localized(R.string.half_year_second)
    Box {
        OutlinedButton(onClick = { year = active.year; expanded = true }) {
            Text("${active.year}  ·  ${title(active)}")
            Icon(Icons.Default.ArrowDropDown, stringResource(R.string.choose_period))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false },
            modifier = Modifier.width(width).heightIn(max = height)) {
            val initial = with(LocalDensity.current) { (48.dp * (years.indexOf(active.year) - 1).coerceAtLeast(0)).roundToPx() }
            Row(Modifier.fillMaxWidth().height(height - 16.dp)) {
                Column(Modifier.width(100.dp).verticalScroll(rememberScrollState(initial))) {
                    years.forEach { option ->
                        DropdownMenuItem(text = { Text(option.toString(), fontWeight = FontWeight.Bold,
                            color = if (year == option) Orange else LocalContentColor.current) },
                            modifier = Modifier.background(if (year == option) Orange.copy(.14f) else Color.Transparent),
                            onClick = { year = option })
                    }
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(MaterialTheme.colorScheme.outlineVariant))
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    periods.filter { it.half.year == year }.sortedBy { it.start }.forEach { period ->
                        DropdownMenuItem(text = {
                            Column {
                                Text(title(period.half), color = if (active == period.half) Orange else LocalContentColor.current)
                                val count = if (span == Span.MONTH)
                                    quantity(java.time.temporal.ChronoUnit.MONTHS.between(period.start, period.end) + 1,
                                        stringResource(R.string.month_one), stringResource(R.string.month_few), stringResource(R.string.month_many))
                                else quantity(java.time.temporal.ChronoUnit.WEEKS.between(period.start, period.end) + 1,
                                    stringResource(R.string.week_one), stringResource(R.string.week_few), stringResource(R.string.week_many))
                                Text(count,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                            }
                        }, onClick = { expanded = false; select(period) })
                    }
                }
            }
        }
    }
}

private fun IntervalChoice.title(): String =
    if (span == Span.MONTH) date.format(DateTimeFormatter.ofPattern("LLLL yyyy", ru))
    else shortDate.format(date) + " — " + shortDate.format(date.plusDays(6))

@Composable
internal fun OverviewTab(profile: AthleteOverview, layer: Layer.Athlete, state: TimelineState,
                         external: () -> Unit) {
    val account = LocalAccount.current
    val graph = layer.graph
    var request by retain("interval.request") {
        mutableStateOf(graph?.takeIf { profile.missingWindow(it) != null }?.choice)
    }
    var failed by retain("interval.failed") { mutableStateOf<IntervalChoice?>(null) }
    LoadOnce("interval", request) {
        val choice = request ?: return@LoadOnce
        failed = null
        guarded {
            val current = requireNotNull(layer.graph)
            val result = if (choice == current.choice) current else account.athletes.interval(layer.person, current, choice)
            layer.graph = result
            profile.missingWindow(result)?.let { missing ->
                val adjacent = account.athletes.interval(layer.person, result, missing)
                layer.graph = layer.graph?.withBarsFrom(adjacent)
            }
        }.onFailure { failure ->
            if (failure !is LoginRequired) {
                failed = choice
            }
        }
        request = null
    }
    val workouts = graph?.workouts?.let(state.workouts::rows).orEmpty()
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
        item {
            profile.info.bio?.let { Text(it, Modifier.padding(16.dp)) }
        }
        if (graph == null) item { ProfileNotice(stringResource(R.string.graph_unavailable)) }
        else {
            item {
                val choice = graph.choice
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val periods = remember(profile, choice.span) { profile.periods(choice.span) }
                    PeriodMenu(periods, choice.half, choice.span) { period ->
                        if (period.half != choice.half) request = profile.select(choice, period.end)
                    }
                    Text(choice.title(), fontSize = 17.sp, fontWeight = FontWeight.Medium)
                    Text(graph.totals.joinToString("   ·   "), fontSize = 19.sp, fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center)
                    IntervalBars(graph, request?.date ?: choice.date) { date ->
                        if (date != choice.date) request = profile.select(choice, date)
                    }
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        ProfileSwitch(GraphMetric.entries.map { it.label }, choice.metric.ordinal) {
                            val metric = GraphMetric.entries[it]
                            if (metric != choice.metric) request = choice.copy(metric = metric)
                        }
                        ProfileSwitch(Span.entries.map { it.label }, choice.span.ordinal) {
                            val span = Span.entries[it]
                            if (span != choice.span) request = profile.switchSpan(choice, span)
                        }
                    }
                    if (request != null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                    if (failed != null) TextButton(onClick = { request = failed }) {
                        Text(stringResource(R.string.period_failed_retry))
                    }
                    if (workouts.isEmpty()) ProfileNotice(stringResource(R.string.period_empty))
                    else Text(stringResource(R.string.workouts_count, workouts.size), Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        fontWeight = FontWeight.Bold)
                }
            }
            itemsIndexed(workouts, key = { index, item -> item.id ?: "card-$index" }) { _, workout ->
                HorizontalDivider(thickness = 6.dp, color = Color.Black)
                TimelineCard(workout, state) { map -> state.nav.layers += Layer.Detail(workout, mapFirst = map) }
            }
        }
        item { TextButton(onClick = external, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.open_in_strava)) } }
    }
}

@Composable
private fun IntervalBars(graph: Graph, selected: LocalDate, choose: (LocalDate) -> Unit) {
    val bars = graph.visible
    val plot = remember(graph) { graph.plot() }
    val ticks = plot.ticks
    val axisColor = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth()) {
        Column(Modifier.height(154.dp).padding(end = 5.dp), verticalArrangement = if (ticks.size == 1) Arrangement.Bottom else Arrangement.SpaceBetween,
            horizontalAlignment = Alignment.End) {
            ticks.forEach { Text(it, fontSize = 10.sp, lineHeight = 14.sp, color = axisColor) }
        }
        Column(Modifier.weight(1f).padding(top = 7.dp)) {
            Box(Modifier.fillMaxWidth().height(140.dp)) {
                Column(Modifier.fillMaxSize(), verticalArrangement = if (ticks.size == 1) Arrangement.Bottom else Arrangement.SpaceBetween) {
                    ticks.forEach { HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant) }
                }
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.Bottom) {
                    bars.forEach { bar ->
                        val active = bar.date == selected
                        val label = graph.choice.copy(date = bar.date).title()
                        Box(Modifier.weight(1f).fillMaxHeight().semantics { contentDescription = label }
                            .clickable(onClickLabel = stringResource(R.string.show_workouts)) { choose(bar.date) }
                            .padding(horizontal = if (bars.size > 12) 0.7.dp else 3.dp),
                            contentAlignment = Alignment.BottomCenter) {
                            val brush = if (active) Brush.verticalGradient(listOf(Orange, Color(0xFFD74700)))
                                else Brush.verticalGradient(listOf(Color(0xFF40C3FF), Color(0xFF0076A7)))
                            Box(Modifier.fillMaxWidth().heightIn(min = if (active) 4.dp else 1.dp)
                                .fillMaxHeight((bar.value / plot.limit).toFloat().coerceIn(0f, 1f)).background(brush))
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                val stride = if (bars.size > 12) 5 else 1
                bars.filterIndexed { i, _ -> i % stride == 0 }.forEach {
                    Text(it.date.format(DateTimeFormatter.ofPattern(if (stride == 1) "LLL" else "dd.MM", ru)),
                        fontSize = 10.sp, color = axisColor)
                }
            }
        }
    }
}
