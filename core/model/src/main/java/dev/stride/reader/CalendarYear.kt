package dev.stride.reader

import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import java.io.StringReader
import java.time.LocalDate
import java.time.YearMonth

data class CalendarEntry(val id: String, val name: String, val sport: String, val race: Boolean = false)

data class CalendarYear(val year: Int, val days: Map<LocalDate, List<CalendarEntry>>) {
    fun marked(ids: Set<String>) = copy(days = days.mapValues { (_, entries) ->
        entries.map { it.copy(race = it.id in ids) }
    })

    val activeDays get() = days.values.count { it.isNotEmpty() }
    val races get() = days.values.sumOf { entries -> entries.count { it.race } }

    // The most days in a row with a workout, within this year.
    val longestStreak: Int get() {
        var best = 0
        var length = 0
        var last: LocalDate? = null
        for (date in days.filterValues { it.isNotEmpty() }.keys.sorted()) {
            length = if (last?.plusDays(1) == date) length + 1 else 1
            best = maxOf(best, length)
            last = date
        }
        return best
    }

    fun month(month: YearMonth) = days.filterKeys { YearMonth.from(it) == month }
}

private val monthsOf get() = listOf(localized(ModelText.OF_JANUARY), localized(ModelText.OF_FEBRUARY), localized(ModelText.OF_MARCH), localized(ModelText.OF_APRIL), localized(ModelText.OF_MAY), localized(ModelText.OF_JUNE), localized(ModelText.OF_JULY), localized(ModelText.OF_AUGUST),
    localized(ModelText.OF_SEPTEMBER), localized(ModelText.OF_OCTOBER), localized(ModelText.OF_NOVEMBER), localized(ModelText.OF_DECEMBER))

fun calendarDate(date: LocalDate) = "${date.dayOfMonth} ${monthsOf[date.monthValue - 1]} ${date.year}"

// Observed in flows_navigation, records 519 and 546: /athlete/calendar/{year} is the signed-in athlete's
// own calendar. The page keeps the year in `var trainingCalendar = {"months":{"Jan":{...},...}}`. Every day
// in days.values_by_day has `activities`: 0 or a list of {id, name, type}. The dump has English month keys
// only, so a key in another language falls back to its position.
object CalendarParser {
    private val english = listOf("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")
    private val numericId = Regex("[0-9]{1,20}")

    fun parse(html: String, year: Int): CalendarYear? = runCatching {
        val start = html.indexOf("var trainingCalendar")
        if (start < 0) return null
        val value = html.indexOf('=', start)
        if (value < 0) return null
        // One JSON value from the script. Whatever follows it is not read.
        val root = JsonParser.parseReader(JsonReader(StringReader(html.substring(value + 1)))).asJsonObject
        val months = root.obj("months") ?: return null
        val days = sortedMapOf<LocalDate, List<CalendarEntry>>()
        months.entrySet().forEachIndexed { index, (key, element) ->
            val month = element.asObj ?: return@forEachIndexed
            val number = english.indexOf(key).takeIf { it >= 0 }?.plus(1) ?: (index + 1)
            val inYear = month.field("year")?.toIntOrNull() ?: year
            val byDay = month.obj("days").obj("values_by_day") ?: return@forEachIndexed
            for ((day, cell) in byDay.entrySet()) {
                val list = cell.asObj.array("activities") ?: continue
                val date = runCatching { LocalDate.of(inYear, number, day.toInt()) }.getOrNull() ?: continue
                val entries = list.mapNotNull { item ->
                    val activity = item.asObj ?: return@mapNotNull null
                    fun text(name: String) = activity.text(name)
                    val id = text("id").takeIf { it.matches(numericId) } ?: return@mapNotNull null
                    val type = text("type")
                    val sport = Sport.labels[type] ?: type.ifEmpty { localized(ModelText.WORKOUT) }
                    CalendarEntry(id, text("name").ifEmpty { sport }, sport)
                }
                if (entries.isNotEmpty()) days[date] = entries
            }
        }
        CalendarYear(year, days)
    }.getOrNull()
}
