package dev.stride.reader.feed

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs

private fun weekTime(seconds: Long): String = when {
    seconds >= 3600 -> localized(R.string.hours_minutes, seconds / 3600, seconds / 60 % 60)
    seconds >= 60 -> localized(R.string.minutes_seconds, seconds / 60, seconds % 60)
    else -> localized(R.string.seconds_value, seconds)
}

// The reference displays completed hundredths of a kilometre, including in the comparison.
internal fun weekDistance(meters: Double) = localized(R.string.km_value, String.format(Locale.ROOT, "%.2f", (meters / 10).toLong() / 100.0))
private val shortDate = DateTimeFormatter.ofPattern("dd.MM")
private val streakWeekdays get() = listOf(localized(R.string.monday_short), localized(R.string.tuesday_short), localized(R.string.wednesday_short), localized(R.string.thursday_short), localized(R.string.friday_short), localized(R.string.saturday_short), localized(R.string.sunday_short))

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun WeeklyCard(tab: FeedTab, stats: AthleteStats?, onDayClick: (StreakDay) -> Unit, reload: () -> Unit) {
    var now by remember { mutableStateOf(ZonedDateTime.now()) }
    val history = tab.week
    LaunchedEffect(history) {
        while (true) {
            now = ZonedDateTime.now()
            delay(60_000)
        }
    }
    val window = WeekWindow(now)
    LaunchedEffect(window.monday, now.zone) {
        if (history != null && !history.covers(window) && !tab.refreshing) reload()
    }
    val data = history?.takeIf { it.covers(window) }
    val pager = rememberPagerState(initialPage = tab.weekPage.coerceIn(0, 1)) { 2 }
    val scope = rememberCoroutineScope()
    LaunchedEffect(pager.settledPage) { tab.weekPage = pager.settledPage }
    val density = LocalDensity.current
    var cardHeight by remember { mutableStateOf(0.dp) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().background(colors.surface).padding(top = 12.dp, bottom = 8.dp)) {
        HorizontalPager(pager, Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) { page ->
            when (page) {
                0 -> WeeklySummaryPage(
                    tab = tab,
                    window = window,
                    data = data,
                    reload = reload,
                    modifier = Modifier.fillMaxWidth().onSizeChanged { size ->
                        val height = with(density) { size.height.toDp() }
                        if (height > cardHeight) cardHeight = height
                    }
                )
                else -> WeeklyStreakPage(
                    window = window,
                    data = data,
                    stats = stats,
                    failed = tab.weekFailed,
                    onDayClick = onDayClick,
                    reload = reload,
                    modifier = Modifier.fillMaxWidth().heightIn(min = if (cardHeight > 0.dp) cardHeight else 132.dp)
                )
            }
        }
        Spacer(Modifier.height(6.dp))
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically
        ) {
            repeat(2) { index ->
                val active = pager.currentPage == index
                Box(
                    Modifier
                        .clip(CircleShape)
                        .clickable { scope.launch { pager.animateScrollToPage(index) } }
                        .padding(4.dp)
                ) {
                    Box(
                        Modifier
                            .size(7.dp)
                            .background(if (active) colors.onSurface else colors.onSurfaceVariant.copy(alpha = 0.35f), CircleShape)
                    )
                }
            }
        }
    }
}

@Composable
private fun WeeklySummaryPage(
    tab: FeedTab,
    window: WeekWindow,
    data: WeekHistory?,
    reload: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sports = tab.weekSports
    val current = data?.let { window.totals(it.rows, sports) }
    val delta = current?.minus(window.totals(data.rows, sports, last = true))
    val colors = MaterialTheme.colorScheme
    Column(modifier.padding(horizontal = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.my_week), fontWeight = FontWeight.Bold, fontSize = 19.sp, lineHeight = 23.sp)
                Text("${shortDate.format(window.monday)} — ${shortDate.format(window.now)}", fontSize = 12.sp,
                    lineHeight = 16.sp, color = colors.onSurfaceVariant)
            }
            WeekSport.entries.forEach { sport ->
                val selected = sport in sports
                IconToggleButton(selected, onCheckedChange = {
                    tab.weekSports = if (it) sports + sport else sports - sport
                }) {
                    Box(Modifier.size(36.dp).background(if (selected) Orange else colors.surfaceVariant, CircleShape),
                        contentAlignment = Alignment.Center) {
                        Icon(painterResource(sport.icon), sport.label, Modifier.size(22.dp),
                            tint = if (selected) Color.White else colors.onSurfaceVariant)
                    }
                }
            }
        }
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            @Composable fun RowScope.stat(weight: Float, label: String, value: String?, change: Long?, format: (Long) -> String) {
                Column(Modifier.weight(weight)) {
                    Text(label, fontSize = 13.sp, lineHeight = 18.sp, color = colors.onSurfaceVariant)
                    Text(value ?: "—", fontSize = 18.sp, lineHeight = 25.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    val diff = when {
                        change == null -> "—"
                        change == 0L -> "= " + format(0)
                        change > 0 -> "▲ " + format(change)
                        else -> "▼ " + format(abs(change))
                    }
                    Text(diff, Modifier.background(colors.surfaceVariant, RoundedCornerShape(4.dp))
                        .padding(horizontal = 5.dp, vertical = 2.dp), color = colors.onSurfaceVariant,
                        fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
            stat(.95f, stringResource(R.string.tab_workouts), current?.count?.toString(), delta?.count?.toLong()) { it.toString() }
            stat(1.16f, stringResource(R.string.moving), current?.let { weekTime(it.seconds) }, delta?.seconds, ::weekTime)
            stat(1.1f, stringResource(R.string.distance), current?.let { weekDistance(it.meters) }, delta?.meters?.div(10)?.toLong()) {
                weekDistance(it * 10.0)
            }
        }
        if (tab.weekFailed) {
            TextButton(onClick = reload) { Text(stringResource(R.string.week_refresh_failed_retry)) }
        } else {
            Text(stringResource(R.string.week_comparison_note), Modifier.padding(top = 10.dp),
                color = colors.onSurfaceVariant, fontSize = 11.sp, lineHeight = 15.sp)
        }
    }
}

@Composable
private fun WeeklyStreakPage(
    window: WeekWindow,
    data: WeekHistory?,
    stats: AthleteStats?,
    failed: Boolean,
    onDayClick: (StreakDay) -> Unit,
    reload: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val summary = streakSummary(stats)
    val days = remember(window.monday, window.now.toLocalDate(), data) {
        window.streakDays(data?.rows.orEmpty())
    }
    Column(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.Center) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.widthIn(min = 56.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                val countText = summary.weeks?.toString() ?: "—"
                val countSize = when {
                    countText.length >= 4 -> 12.sp
                    countText.length == 3 -> 15.sp
                    else -> 18.sp
                }
                Box(Modifier.size(width = 48.dp, height = 54.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        painterResource(R.drawable.ic_streak_flame),
                        contentDescription = null,
                        modifier = Modifier.fillMaxSize(),
                        tint = if (summary.active) Orange else colors.outlineVariant
                    )
                    Text(
                        countText,
                        modifier = Modifier.padding(top = 12.dp),
                        color = if (summary.active) Color(0xFF18181D) else colors.onSurfaceVariant,
                        fontSize = countSize,
                        lineHeight = countSize,
                        fontWeight = FontWeight.ExtraBold,
                        letterSpacing = (-0.5).sp,
                        maxLines = 1,
                        softWrap = false
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    summary.label,
                    color = if (summary.active) Orange else colors.onSurfaceVariant,
                    fontSize = 13.sp,
                    lineHeight = 16.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1
                )
            }
            Spacer(Modifier.width(10.dp))
            BoxWithConstraints(Modifier.weight(1f)) {
                val circle = minOf(34.dp, (maxWidth - 12.dp) / 7)
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    days.forEachIndexed { index, day ->
                        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                streakWeekdays[index],
                                color = colors.onSurfaceVariant,
                                fontSize = 13.sp,
                                lineHeight = 17.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1
                            )
                            Spacer(Modifier.height(10.dp))
                            val icon = day.icon
                            if (icon != null) {
                                Box(
                                    Modifier
                                        .size(circle)
                                        .clip(CircleShape)
                                        .background(colors.onSurface, CircleShape)
                                        .clickable(onClickLabel = stringResource(R.string.open_workout_of_day, streakWeekdays[index])) {
                                            onDayClick(day)
                                        },
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        painterResource(icon.drawable),
                                        contentDescription = null,
                                        modifier = Modifier.size(circle * 0.64f),
                                        tint = colors.surface
                                    )
                                }
                            } else {
                                val borderColor = if (day.isToday) colors.onSurfaceVariant else colors.outline.copy(alpha = 0.45f)
                                val numberColor = if (day.isFuture || day.isToday) colors.onSurface else colors.onSurfaceVariant
                                Box(
                                    Modifier.size(circle).border(1.5.dp, borderColor, CircleShape),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Text(
                                        day.date.dayOfMonth.toString(),
                                        color = numberColor,
                                        fontSize = 14.sp,
                                        lineHeight = 16.sp,
                                        fontWeight = FontWeight.Medium,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        if (failed) {
            TextButton(onClick = reload) { Text(stringResource(R.string.week_refresh_failed_retry)) }
        }
    }
}

// Single-curve frame step: matches a single tween exactly when remaining is exact,
// and smoothly absorbs height estimate updates mid-flight without restarting or jerking.
internal fun smoothScrollStep(remaining: Float, progressPrev: Float, progressNow: Float): Float {
    val remPrev = 1f - progressPrev
    val remNow = 1f - progressNow
    return if (remPrev > 1e-4f) remaining * (1f - remNow / remPrev) else remaining
}

// Single continuous fast smooth scroll to a feed item.
internal suspend fun LazyListState.smoothScrollFastTo(index: Int) {
    if (index < 0) return
    scroll {
        val initial = layoutInfo.visibleItemsInfo
        if (initial.isEmpty()) return@scroll
        val initialAway = when {
            index > initial.last().index -> index - initial.last().index
            index < initial.first().index -> initial.first().index - index
            else -> 1
        }
        val durationSec = (0.22f + 0.036f * initialAway).coerceIn(0.24f, 0.46f)
        var startNanos = -1L
        var lastNanos = -1L
        var progressPrev = 0f
        var lastSpeed = 0f
        while (true) {
            val frameNanos = withFrameNanos { it }
            if (startNanos < 0L) {
                startNanos = frameNanos
                lastNanos = frameNanos
                continue
            }
            val dt = ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.05f)
            lastNanos = frameNanos
            val visible = layoutInfo.visibleItemsInfo
            if (visible.isEmpty()) break
            val spacing = layoutInfo.mainAxisItemSpacing
            val hit = visible.firstOrNull { it.index == index }
            val remaining = if (hit != null) {
                hit.offset.toFloat()
            } else {
                // Exclude the header card (index 0) from average card height so the estimate is accurate from frame 0.
                val sample = visible.filter { it.index > 0 }.ifEmpty { visible }
                val avg = sample.sumOf { it.size + spacing }.toFloat() / sample.size
                if (index > visible.last().index) {
                    val last = visible.last()
                    last.offset + last.size + spacing + (index - last.index - 1) * avg
                } else {
                    val first = visible.first()
                    first.offset - (first.index - index) * avg
                }
            }
            if (hit != null && abs(remaining) < 1f) break
            var elapsed = (frameNanos - startNanos) / 1_000_000_000f
            val holdTime = durationSec * 0.65f
            val step = if (hit == null && elapsed > holdTime) {
                startNanos = frameNanos - (holdTime * 1_000_000_000L).toLong()
                elapsed = holdTime
                val minSpeed = (layoutInfo.viewportSize.height * 2.5f).coerceAtLeast(1500f)
                val speed = maxOf(abs(lastSpeed), minSpeed)
                (if (remaining >= 0f) speed else -speed) * dt
            } else {
                val u = (elapsed / durationSec).coerceIn(0f, 1f)
                val progressNow = FastOutSlowInEasing.transform(u)
                smoothScrollStep(remaining, progressPrev, progressNow).also { progressPrev = progressNow }
            }
            val consumed = scrollBy(step)
            lastSpeed = consumed / dt
            if (abs(step) > 0.5f && abs(consumed) < 0.5f) break
            if (hit != null && elapsed >= durationSec) break
        }
    }
}
