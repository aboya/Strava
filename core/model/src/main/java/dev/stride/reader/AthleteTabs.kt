package dev.stride.reader

import org.jsoup.Jsoup
import org.jsoup.nodes.Element

enum class Connections(val wire: String, private val labelText: ModelText) {
    FOLLOWING("following", ModelText.FOLLOWING), FOLLOWERS("followers", ModelText.FOLLOWERS),
    SUGGESTED("suggested", ModelText.SUGGESTED), BLOCKED("blocked", ModelText.BLOCKED);

    val label get() = localized(labelText)
}

enum class SegmentSport(val code: Int?, private val labelText: ModelText) {
    ALL(null, ModelText.ALL), RUN(9, ModelText.RUN), RIDE(1, ModelText.RIDE), HIKE(4, ModelText.HIKE), WALK(10, ModelText.WALK);

    val label get() = localized(labelText)
}

data class Trophy(val title: String, val icon: String, val date: String, val effort: String)
data class SegmentResult(val rank: Int?, val sport: String, val name: String,
                                  val distance: String, val elevation: String, val time: String, val date: String,
                                  val segmentId: String? = null, val effortId: String? = null) {
    fun resultRow() = ResultRow(name,
        listOf(distance, time, elevation.takeIf { it.isNotBlank() }?.let { "↑ $it" }.orEmpty())
            .filter(String::isNotBlank).joinToString("    "),
        rank, crown = rank == 1, note = listOf(sport, date).filter(String::isNotBlank).joinToString(" · "))

    fun effort(person: Person): SegmentEffort? {
        val seconds = (clockSeconds(time) ?: time.removeSuffix("s").trim().toIntOrNull())
            ?.takeIf { it > 0 } ?: return null
        return SegmentEffort(effortId ?: return null, seconds.toDouble(), date = date, person = person, rank = rank)
    }
}
data class AthleteList<T>(val items: List<T>, val more: Boolean)
data class StatRow(val label: String, val value: String, val activityId: String? = null)
data class StatSection(val title: String, val rows: List<StatRow>, val years: List<Int>)
data class SportStats(val sport: String, val sections: List<StatSection>)

object AthleteTabs {
    fun trophies(body: String): List<Trophy> {
        return trophyItems(requireNotNull(Jsoup.parse(body).selectFirst("#trophy-case")))
    }

    fun trophyItems(root: Element): List<Trophy> {
        return root.select(".list-trophies li").mapNotNull { item ->
            val image = item.selectFirst(".trophy-link img") ?: return@mapNotNull null
            Trophy(item.selectFirst("h6")?.text().orEmpty().ifBlank { image.attr("alt") },
                image.attr("src"), item.selectFirst("time")?.text().orEmpty(), item.selectFirst(".effort")?.text().orEmpty())
        }
    }

    fun people(body: String): AthleteList<Person> {
        val root = requireNotNull(Jsoup.parse(body).selectFirst("#athlete-followers-list"))
        val people = root.select(".list-athletes li[data-athlete-id]").mapNotNull { li ->
            val id = li.attr("data-athlete-id").takeIf { it.matches(Regex("[0-9]{1,20}")) } ?: return@mapNotNull null
            val name = li.selectFirst(".text-callout a")?.text()?.ifBlank { null } ?: return@mapNotNull null
            val avatar = li.selectFirst("[data-react-class=AvatarWrapper]")?.reactProps()
                .field("src")
            Person(id, name, avatar, li.selectFirst(".location")?.text().orEmpty())
        }
        return AthleteList(people.distinctBy { it.id }, root.selectFirst(".next_page a") != null)
    }

    private val rank = Regex("""icon-segment-effort-(\d+)""")
    private val segmentLink = Regex("""(?:https://www\.strava\.com)?/(segments|segment_efforts)/([1-9]\d{0,19})/?(?:[?#].*)?""")

    fun segments(body: String): AthleteList<SegmentResult> {
        val root = requireNotNull(Jsoup.parse(body).selectFirst(".tab-content"))
        val rows = root.select(".my-segments tr").mapNotNull { tr ->
            val cells = tr.select("td")
            if (cells.size < 7) return@mapNotNull null
            val place = rank.find(cells[0].selectFirst("img")?.attr("src").orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            val sport = cells[1].text()
            val links = tr.select("a[href]").mapNotNull { segmentLink.matchEntire(it.attr("href")) }
                .associate { it.groupValues[1] to it.groupValues[2] }
            // Some rows have an extra cell after the segment name instead of colspan=2.
            val start = cells.size - 4
            SegmentResult(place, Sport.labels[sport] ?: sport, cells[2].text(), cells[start].text(),
                cells[start + 1].text(), cells[start + 2].text(), cells[start + 3].text(),
                links["segments"], links["segment_efforts"])
        }
        return AthleteList(rows, root.selectFirst(".next_page a") != null)
    }

    private val labels = FeedParser.labels + mapOf(
        "Last 4 Weeks" to localized(ModelText.LAST_4_WEEKS), "Activities / Week" to localized(ModelText.WORKOUTS_PER_WEEK),
        "Avg Distance / Week" to localized(ModelText.DISTANCE_PER_WEEK), "Avg Time / Week" to localized(ModelText.TIME_PER_WEEK),
        "Elev Gain / Week" to localized(ModelText.ELEVATION_PER_WEEK), "Best Efforts" to localized(ModelText.BEST_EFFORTS),
        "Activities" to localized(ModelText.WORKOUTS), "All-Time" to localized(ModelText.ALL_TIME), "Half-Marathon" to localized(ModelText.HALF_MARATHON),
        "Marathon" to localized(ModelText.MARATHON), "Longest Ride" to localized(ModelText.LONGEST_RIDE), "Biggest Climb" to localized(ModelText.BIGGEST_CLIMB),
        "Elevation Gain" to localized(ModelText.ELEVATION_GAIN), "All-Time PRs" to localized(ModelText.PERSONAL_RECORDS)
    )

    private val bestEffort = Regex("""/activities/([1-9][0-9]{0,19})/best-efforts/?""")

    fun stats(body: String, year: Int? = null): List<SportStats> = Jsoup.parse(body).select("div.hidden").mapNotNull { panel ->
        val sport = panel.selectFirst("button.selected[title]")?.attr("title") ?: return@mapNotNull null
        val sections = mutableListOf<StatSection>()
        var rows = mutableListOf<StatRow>()
        for (row in panel.select("tr")) {
            val head = row.selectFirst("th")
            if (head != null) {
                val title = (head.selectFirst(".selection") ?: head).text()
                if (title.isBlank()) continue
                rows = mutableListOf()
                val years = head.select("li[data-value]").mapNotNull { it.attr("data-value").toIntOrNull() }
                // The server updates the numbers but leaves the menu heading on the current year.
                val heading = if (years.isNotEmpty() && year != null) year.toString() else labels[title] ?: title
                sections += StatSection(heading, rows, years)
            } else {
                val cells = row.select("td")
                if (cells.size < 2) continue
                // The first value belongs to the viewed athlete. A third cell compares the viewer.
                val name = cells[0].text()
                val value = cells[1].text()
                val link = cells[1].selectFirst("a[href]")?.attr("href")
                val id = link?.let { bestEffort.matchEntire(it)?.groupValues?.get(1) }
                rows += StatRow(labels[name] ?: name, value.ifBlank { "—" }, id?.takeIf { value.isNotBlank() })
            }
        }
        SportStats(Sport.labels[sport] ?: sport, sections)
    }.also { require(it.isNotEmpty()) }
}
