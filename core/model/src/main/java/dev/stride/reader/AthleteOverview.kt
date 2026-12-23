package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.IsoFields
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import kotlin.math.*

enum class GraphMetric(val wire: String, private val labelText: ModelText) {
    TIME("hours", ModelText.TIME), DISTANCE("miles", ModelText.DISTANCE), GAIN("elev_gain", ModelText.GAIN);

    val label get() = localized(labelText)
}

enum class Span(val wire: String, private val labelText: ModelText) {
    WEEK("week", ModelText.WEEKS), MONTH("month", ModelText.MONTHS);

    val label get() = localized(labelText)

    fun start(date: LocalDate): LocalDate = when (this) {
        WEEK -> date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        MONTH -> date.withDayOfMonth(1)
    }

    fun shift(date: LocalDate, amount: Long): LocalDate =
        if (this == WEEK) date.plusWeeks(amount) else date.plusMonths(amount)

    fun previousYear(end: LocalDate, years: Int): LocalDate {
        if (this == MONTH) return end.minusYears(years.toLong())
        val year = end.get(IsoFields.WEEK_BASED_YEAR) - years
        val lastWeek = LocalDate.of(year, 12, 28).get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        return date(year * 100 + minOf(end.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), lastWeek))
    }

    // Thursday determines which year (and half) owns an ISO week.
    fun representative(date: LocalDate) = if (this == WEEK) date.plusDays(3) else date

    fun half(date: LocalDate): Half {
        val day = representative(date)
        return Half(day.year, day.monthValue <= 6)
    }

    fun code(date: LocalDate): Int = when (this) {
        WEEK -> date.get(IsoFields.WEEK_BASED_YEAR) * 100 + date.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR)
        MONTH -> date.year * 100 + date.monthValue
    }

    fun date(code: Int): LocalDate = when (this) {
        WEEK -> start(LocalDate.of(code / 100, 1, 4)).plusWeeks(code % 100L - 1)
        MONTH -> LocalDate.of(code / 100, code % 100, 1)
    }
}

data class Half(val year: Int, val first: Boolean)
data class Period(val half: Half, val start: LocalDate, val end: LocalDate)
data class IntervalChoice(
    val date: LocalDate, val offset: Int, val span: Span = Span.WEEK, val metric: GraphMetric = GraphMetric.DISTANCE
) {
    val half get() = span.half(date)
    val code get() = span.code(date)
    fun path(previous: IntervalChoice): String {
        val action = when {
            offset != previous.offset -> "graph_date_range"
            span != previous.span || metric != previous.metric -> "interval_type"
            else -> "interval"
        }
        return "/$action?interval=$code&interval_type=${span.wire}&chart_type=${metric.wire}&year_offset=$offset"
    }
}

data class Bar(val date: LocalDate, val value: Double)
data class Plot(val limit: Double, val ticks: List<String>)

data class Graph(
    val choice: IntervalChoice, val bars: List<Bar>, val totals: List<String>, val workouts: List<Workout>
) {
    val visible get() = bars.filter { choice.span.half(it.date) == choice.half }

    // Round one division upward to two significant digits, keeping the visible peak close to the top.
    fun plot(): Plot {
        val peak = visible.maxOfOrNull { it.value } ?: 0.0
        val unit = when (choice.metric) {
            GraphMetric.TIME -> localized(ModelText.UNIT_H)
            GraphMetric.GAIN -> localized(ModelText.UNIT_M)
            GraphMetric.DISTANCE -> localized(ModelText.UNIT_KM)
        }
        if (peak <= 0.0) return Plot(1.0, listOf("0 $unit"))
        val raw = peak / 5
        val precision = 1 - floor(log10(raw)).toInt()
        val quantum = 10.0.pow(-precision)
        val step = ceil(raw / quantum - 1e-8) * quantum
        val format = "%.${precision.coerceIn(0, 4)}f"
        val labels = (5 downTo 1).map { String.format(Locale.ROOT, format, step * it).removeSuffix(".0") }
        return Plot(step * 5, labels + "0 $unit")
    }

    fun withBarsFrom(other: Graph): Graph {
        if (choice.metric != other.choice.metric || choice.span != other.choice.span) return this
        return copy(bars = (bars + other.bars).distinctBy { it.date }.sortedBy { it.date })
    }
}

data class AthleteOverview(
    val info: AthletePage, val mine: Boolean, val photos: List<Photo>, val morePhotos: Boolean,
    val graph: Graph?, val offsets: List<Int>, val photoWorkouts: Map<String, Workout>,
    val recentTrophies: List<Trophy>, val viewerId: String? = null, val csrf: String? = null
) {
    private fun last(span: Span) = span.start(Span.WEEK.representative(requireNotNull(graph).bars.last().date))

    fun periods(span: Span): List<Period> {
        val end = last(span)
        val start = span.previousYear(end, offsets.last() + 1)
        return generateSequence(end) { span.shift(it, -1) }.takeWhile { it >= start }
            .groupBy(span::half).map { (half, dates) -> Period(half, dates.last(), dates.first()) }
    }

    fun select(choice: IntervalChoice, date: LocalDate, span: Span = choice.span): IntervalChoice {
        val end = last(span)
        val selected = span.start(date).coerceIn(span.previousYear(end, offsets.last() + 1), end)
        val offset = offsets.last { selected <= span.previousYear(end, it) }
        return choice.copy(date = selected, offset = offset, span = span)
    }

    fun switchSpan(choice: IntervalChoice, span: Span) =
        select(choice, choice.date.plusDays(3), span)

    // Strava's pages cover rolling years. A calendar half may need bars from the adjacent page.
    fun missingWindow(result: Graph): IntervalChoice? {
        val choice = result.choice
        val period = periods(choice.span).firstOrNull { it.half == choice.half } ?: return null
        return listOf(period.start, period.end).firstNotNullOfOrNull { date ->
            if (result.bars.any { it.date == date }) null
            else select(choice, date).takeIf { it.offset != choice.offset }
        }
    }
}

object AthleteParser {
    private val offset = Regex("""[?&]year_offset=(\d+)""")
    private val height = Regex("""height:\s*([\d.]+)px""")
    private val bottom = Regex("""bottom:\s*([\d.]+)px""")
    private val currentAthleteRegex = Regex(""""currentAthleteId"\s*:\s*"?([1-9][0-9]{0,19})"?""")

    fun overview(html: String, id: String): AthleteOverview {
        val page = Jsoup.parse(html)
        val info = parseAthletePage(page, id)
        val media = page.selectFirst("[data-react-class=MediaThumbnailList]")?.reactProps()
            ?: page.selectFirst("[data-react-class=AthleteProfileHeaderMediaGrid]")?.reactProps()
        val photoWorkouts = mutableMapOf<String, Workout>()
        val photos = media.array("items")?.mapNotNull { item ->
            val photo = Photo.parse(item) ?: return@mapNotNull null
            photoWorkout(item.asJsonObject, id, info)?.let { photoWorkouts[photo.url] = it }
            photo
        }?.distinctBy { it.url }.orEmpty()
        val context = feedContext(page, id)
        val viewerId = context.field("currentAthleteId")
            ?.takeIf { it.matches(StravaIds.pattern) }
            ?: currentAthleteRegex.find(html)?.groupValues?.get(1)
        val csrf = page.selectFirst("meta[name=csrf-token][content], meta[name=csrf][content]")
            ?.attr("content")?.trim()?.ifBlank { null }
        val offsets = page.select("#interval-date-range a[href*=graph_date_range]").mapNotNull {
            offset.find(it.attr("href"))?.groupValues?.get(1)?.toIntOrNull()?.takeIf { n -> n in 1..100 }
        }
        val bars = bars(page, Span.WEEK)
        val selected = page.selectFirst(".interval.selected")?.id()?.removePrefix("interval-")?.toIntOrNull()
        val choice = bars.lastOrNull()?.let { last ->
            val date = bars.find { Span.WEEK.code(it.date) == selected }?.date ?: last.date
            IntervalChoice(date, 0)
        }
        val graph = choice?.let { graph(page, it, bars, context, id) }
        return AthleteOverview(info, viewerId == id, photos,
            media?.get("hasMore")?.asBoolean == true, graph, (listOf(0) + offsets).distinct().sorted(), photoWorkouts,
            page.selectFirst("#trophy-case-summary")?.let(AthleteTabs::trophyItems).orEmpty(), viewerId, csrf)
    }

    private fun photoWorkout(item: JsonObject, id: String, info: AthletePage): Workout? {
        val activity = item.obj("activity")
        val key = item.id("activity_id_str") ?: item.id("activity_id")
            ?: activity.id("id_str") ?: activity.id("id") ?: return null
        val owner = activity.id("athlete_id_str") ?: activity.id("athlete_id") ?: id
        val sport = activity.field("type") ?: ""
        val date = activity.field("start_date")?.let {
            runCatching { calendarDate(java.time.Instant.parse(it).atZone(java.time.ZoneId.systemDefault()).toLocalDate()) }.getOrNull()
        }
        return Workout(key, info.name.takeIf { owner == id } ?: localized(ModelText.ATHLETE),
            activity.field("name") ?: localized(ModelText.WORKOUT), Sport.labels[sport] ?: sport.ifBlank { localized(ModelText.WORKOUT) },
            date.orEmpty(), emptyList(), 0, 0, avatar = info.avatar.takeIf { owner == id }, athleteId = owner,
            elapsedSeconds = activity.field("elapsed_time")?.toIntOrNull(), sportCode = sport.ifBlank { null })
    }

    // Rails returns jQuery replacements. Decode only the named HTML string literals.
    // A bar click updates totals and cards but leaves the graph columns in place.
    fun interval(body: String, id: String, previous: Graph, choice: IntervalChoice): Graph {
        val html = buildString {
            for (line in body.lineSequence()) {
                val key = line.substringBefore(").html(").substringAfter("#").dropLast(1)
                if (key !in setOf("interval-graph-columns", "totals", "interval-rides")) continue
                val value = line.substringAfter(").html(").substringBeforeLast(");")
                val fragment = JsonParser.parseString(value).asString
                append("<div id='$key'>$fragment</div>")
            }
        }
        val page = Jsoup.parseBodyFragment(html)
        require(page.selectFirst("#totals") != null)
        val context = requireNotNull(feedContext(page, id))
        val columns = bars(page, choice.span)
        if (columns.isEmpty()) {
            require(previous.choice.span == choice.span && previous.choice.metric == choice.metric &&
                previous.choice.offset == choice.offset)
            return graph(page, choice, previous.bars, context, id)
        }
        return graph(page, choice, columns, context, id).withBarsFrom(previous)
    }

    private fun bars(page: Element, span: Span): List<Bar> {
        val labels = page.select(".athlete-graph .y-axis li")
        fun axis(el: Element?) = el?.let { bottom.find(it.attr("style"))?.groupValues?.get(1)?.toFloatOrNull() }
        val scale = ((axis(labels.lastOrNull()) ?: 100f) - (axis(labels.firstOrNull()) ?: 0f)).coerceAtLeast(1f)
        // Convert the source pixel scale to km, metres or hours before merging pages.
        val upper = labels.lastOrNull()?.text()?.replace(",", "")?.filter { it.isDigit() || it == '.' }
            ?.toDoubleOrNull() ?: 0.0
        return page.select(".intervals li.interval[id]").mapNotNull { li ->
            val code = li.id().removePrefix("interval-").toIntOrNull() ?: return@mapNotNull null
            val date = runCatching { span.date(code) }.getOrNull() ?: return@mapNotNull null
            val style = li.selectFirst(".fill")?.attr("style").orEmpty()
            val px = height.find(style)?.groupValues?.get(1)?.toFloatOrNull()
            Bar(date, (px ?: 0f) * upper / scale)
        }
    }

    private fun feedContext(page: Element, id: String): JsonObject? {
        val context = page.selectFirst(".react-feed-component")?.reactProps().obj("appContext") ?: return null
        require(context["athleteProfileId"]?.asString == id)
        return context
    }

    private fun graph(page: Element, choice: IntervalChoice, bars: List<Bar>, context: JsonObject?, id: String): Graph {
        val workouts = context.array("preFetchedEntries")?.flatMap { entry ->
            FeedParser.activities(entry.asJsonObject).map(FeedParser::workout)
        }?.filter { it.athleteId == id }?.distinctBy { it.id }.orEmpty()
        return Graph(choice, bars,
            page.select("#totals li").map { it.text() }, workouts)
    }
}
