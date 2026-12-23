package dev.stride.reader.workout

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonObject
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.feed.SectionBlock
import dev.stride.reader.map.rememberTileSource
import dev.stride.reader.segment.AnalysisState
import dev.stride.reader.segment.Attempt
import dev.stride.reader.segment.EffortHistoryItem
import dev.stride.reader.segment.EffortHistorySource
import dev.stride.reader.segment.EffortHistoryView
import dev.stride.reader.segment.MAX_ATTEMPTS
import dev.stride.reader.segment.SegmentAnalysis
import dev.stride.reader.segment.formatDayMonth
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import kotlin.math.max

internal val TrendBlue = Color(0xFF4285F4)

@Composable
internal fun MatchedRunsSummary(matched: MatchedRuns, currentId: String?, open: () -> Unit) {
    val current = matched.current(currentId)
    val trendLabel = when {
        matched.trendDirection > 0 -> "Trending Faster"
        matched.trendDirection < 0 -> "Trending Slower"
        else -> "Steady Pace"
    }
    Column(Modifier.clickable(onClickLabel = stringResource(R.string.matched_runs), onClick = open)) {
        SectionBlock {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.padding(end = 14.dp)) {
                    Text("Matched Runs", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                    Text(trendLabel, Modifier.padding(top = 8.dp), fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(10.dp))
                    Text("This Run", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(current?.paceText ?: "—", fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
                MatchedMiniChart(matched, current?.activityId,
                    Modifier.weight(1f).height(126.dp).padding(top = 4.dp))
            }
            Text("View ${matched.count} Matched Runs",
                Modifier.align(Alignment.End).padding(top = 20.dp, bottom = 10.dp),
                color = Orange, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        }
    }
}

@Composable
private fun MatchedMiniChart(matched: MatchedRuns, currentId: String?, modifier: Modifier) {
    // Show up to the 6 most recent runs ending at the current run, chronologically left to right.
    val chrono = matched.efforts.asReversed()
    val currentPos = chrono.indexOfFirst { it.activityId == currentId }.takeIf { it >= 0 } ?: chrono.lastIndex
    val windowEnd = (currentPos + 1).coerceAtLeast(minOf(chrono.size, 5))
    val windowStart = (windowEnd - 6).coerceAtLeast(0)
    val points = chrono.subList(windowStart, windowEnd)
    val values = points.map { it.paceSeconds } + points.mapNotNull { it.trendSpeed?.let { s -> 1000.0 / s } }
    val low = values.minOrNull() ?: return
    val high = values.maxOrNull() ?: return
    val span = max(high - low, 1.0)
    Canvas(modifier) {
        val padY = 10.dp.toPx()
        val usableH = (size.height - padY * 2).coerceAtLeast(1f)
        fun yOf(paceSec: Double) = padY + usableH * ((paceSec - low) / span).toFloat()
        fun xOf(index: Int) = if (points.size <= 1) size.width else size.width * index / points.lastIndex

        // Frame matching the Strava Matched Runs card, stretched wide across the available space.
        val grid = Color(0xFF444442)
        drawLine(grid, Offset(0f, 0f), Offset(size.width, 0f), 1.dp.toPx())
        drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height), 1.dp.toPx())
        points.forEachIndexed { i, effort ->
            val x = xOf(i)
            val isCurrent = effort.activityId == currentId
            drawLine(if (isCurrent) Orange else grid, Offset(x, 0f), Offset(x, size.height),
                if (isCurrent) 2.dp.toPx() else 1.dp.toPx())
        }

        // Smooth blue trend curve.
        val trendOffsets = points.mapIndexedNotNull { i, e ->
            e.trendSpeed?.takeIf { it > 0 }?.let { Offset(xOf(i), yOf(1000.0 / it)) }
        }
        if (trendOffsets.size >= 2) {
            drawSmoothCurve(trendOffsets, TrendBlue, 2.2.dp.toPx())
        }

        // Effort dots on top of grid and trend.
        points.forEachIndexed { i, effort ->
            val center = Offset(xOf(i), yOf(effort.paceSeconds))
            val isCurrent = effort.activityId == currentId
            if (isCurrent) {
                drawCircle(Orange, 5.dp.toPx(), center)
            } else {
                drawCircle(Color(0xFF6B6B68), 3.4.dp.toPx(), center)
            }
        }
    }
}

internal fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSmoothCurve(
    points: List<Offset>, color: Color, widthPx: Float
) {
    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
        for (i in 0 until points.lastIndex) {
            val p0 = points[(i - 1).coerceAtLeast(0)]
            val p1 = points[i]
            val p2 = points[i + 1]
            val p3 = points[(i + 2).coerceAtMost(points.lastIndex)]
            val c1 = Offset(p1.x + (p2.x - p0.x) / 6f, p1.y + (p2.y - p0.y) / 6f)
            val c2 = Offset(p2.x - (p3.x - p1.x) / 6f, p2.y - (p3.y - p1.y) / 6f)
            cubicTo(c1.x, c1.y, c2.x, c2.y, p2.x, p2.y)
        }
    }
    drawPath(path, color, style = Stroke(widthPx, cap = StrokeCap.Round))
}

private enum class MatchedView(@StringRes private val titleText: Int) {
    HISTORY(R.string.matched_runs_tab), ANALYSIS(R.string.analyze_effort), PICK(R.string.run_choice);

    val title get() = localized(titleText)
}

@Composable
internal fun MatchedRunsScreen(
    matched: MatchedRuns, page: ActivityPage, profile: Profile?, route: Route?,
    timeline: TimelineState, close: () -> Unit
) {
    val activity = page.workout
    val demo = timeline.demo
    var screen by retain("matched.screen") { mutableStateOf(MatchedView.HISTORY) }
    val analysis = retain("matched.analysis") { AnalysisState() }
    val fastestId = remember(matched) { matched.fastest()?.activityId }
    val currentId = activity.id ?: matched.efforts.firstOrNull()?.activityId
    val currentEffort = remember(matched, currentId) {
        (matched.current(currentId) ?: matched.efforts.first()).toSegmentEffort()
    }
    val trace = remember(profile) { profile?.streams?.full() }
    val tiles = if (route != null) rememberTileSource() else null
    val slots = analysis.attempts(currentEffort, null)
    val byId = remember(matched) { matched.efforts.associateBy { it.activityId } }

    fun openEffort(effort: MatchedEffort) {
        if (effort.activityId == activity.id) {
            close()
            return
        }
        val target = effort.workout(activity.sport, activity.author, activity.avatar, activity.athleteId)
        timeline.nav.openLinkedWorkout(
            if (demo) target.copy(metrics = listOf(Metric(localized(R.string.time), effort.timeText), Metric(localized(R.string.pace), effort.paceText)))
            else target
        )
    }

    fun attemptOf(row: SegmentEffort): Attempt {
        val matchedRow = byId[row.id]
        val loaded = if (row.id == currentEffort.id) activity else analysis.pages[row.id]?.workout
        val label = loaded?.title?.takeIf { it.isNotBlank() }
            ?: matchedRow?.name?.takeIf { it.isNotBlank() }
            ?: localized(R.string.matched_run)
        return Attempt(row, label, activity.author.ifBlank { localized(R.string.tab_you) }, activity.avatar,
            mine = true, record = row.id == fastestId)
    }

    fun pick(effort: MatchedEffort) {
        val row = effort.toSegmentEffort()
        val list = slots.toMutableList()
        val index = analysis.replacing
        if (list.none { it.id == row.id }) {
            if (index < list.size) list[index] = row else if (list.size < MAX_ATTEMPTS) list += row
        }
        analysis.order = list
        screen = MatchedView.ANALYSIS
    }

    fun back() {
        when (screen) {
            MatchedView.HISTORY -> close()
            MatchedView.ANALYSIS -> screen = MatchedView.HISTORY
            MatchedView.PICK -> screen = MatchedView.ANALYSIS
        }
    }

    BackHandler(onBack = ::back)

    val historySource = remember(matched, currentId, fastestId, screen) {
        object : EffortHistorySource<MatchedEffort> {
            override val title = "Matched Runs"
            override val items = matched.efforts
            override fun entry(item: MatchedEffort) = EffortHistoryItem(
                id = item.activityId,
                year = item.start.year,
                dateLabel = formatDayMonth(item.start),
                chartValue = item.paceSeconds,
                trendValue = item.trendSpeed?.takeIf { it > 0 }?.let { 1000.0 / it },
                primaryMetric = item.paceText,
                secondaryMetric = item.timeText,
                tertiaryMetric = item.relativeEffort?.let { "$it RE" }.orEmpty(),
                isCurrent = item.activityId == currentId,
                isBest = item.activityId == fastestId
            )
            override fun formatAxis(value: Double) = duration(value) + " /km"
            override fun onOpen(item: MatchedEffort) {
                if (screen == MatchedView.PICK) pick(item) else openEffort(item)
            }
            override fun onCompare(selected: List<MatchedEffort>) {
                analysis.order = selected.map { it.toSegmentEffort() }
                screen = MatchedView.ANALYSIS
            }
        }
    }

    Overlay {
        TopBar(screen.title, ::back)
        val landscape = isCompactLandscape(LocalConfiguration.current)
        Box(Modifier.widthIn(max = if (landscape) 860.dp else 680.dp).fillMaxSize()) {
            when (screen) {
                MatchedView.HISTORY -> EffortHistoryView(historySource, allowCompare = true)
                MatchedView.PICK -> EffortHistoryView(historySource, allowCompare = false)
                MatchedView.ANALYSIS -> SegmentAnalysis(
                    state = analysis,
                    attempts = slots.map(::attemptOf),
                    current = currentEffort,
                    trace = trace,
                    complete = true,
                    history = null,
                    page = page,
                    profile = profile,
                    route = route,
                    tiles = tiles,
                    demo = demo,
                    segmentId = null,
                    replace = { index ->
                        analysis.replacing = index
                        screen = MatchedView.PICK
                    },
                    reorder = { analysis.order = it },
                    remove = { row -> if (slots.size > 2) analysis.order = slots.filter { it.id != row.id } },
                    open = { attempt -> byId[attempt.effort.id]?.let(::openEffort) }
                )
            }
        }
    }
}
