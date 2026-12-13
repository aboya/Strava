package dev.stride.reader

import org.jsoup.Jsoup
import org.jsoup.nodes.Element

internal enum class Connections(val wire: String, val label: String) {
    FOLLOWING("following", "Подписки"), FOLLOWERS("followers", "Подписчики"),
    SUGGESTED("suggested", "Рекомендации"), BLOCKED("blocked", "Заблокированные")
}

internal enum class SegmentSport(val code: Int?, val label: String) {
    ALL(null, "Все"), RUN(9, "Бег"), RIDE(1, "Велосипед"), HIKE(4, "Поход"), WALK(10, "Ходьба")
}

internal data class Trophy(val title: String, val icon: String, val date: String, val effort: String)
internal data class SegmentResult(val rank: Int?, val sport: String, val name: String,
                                  val distance: String, val elevation: String, val time: String, val date: String,
                                  val effortPath: String? = null)
internal data class AthleteList<T>(val items: List<T>, val more: Boolean)
internal data class StatRow(val label: String, val value: String, val activityId: String? = null)
internal data class StatSection(val title: String, val rows: List<StatRow>, val years: List<Int>)
internal data class SportStats(val sport: String, val sections: List<StatSection>)

internal object AthleteTabs {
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
                ?.get("src")?.takeIf { it.isJsonPrimitive }?.asString
            Person(id, name, avatar, li.selectFirst(".location")?.text().orEmpty())
        }
        return AthleteList(people.distinctBy { it.id }, root.selectFirst(".next_page a") != null)
    }

    private val rank = Regex("""icon-segment-effort-(\d+)""")

    fun segments(body: String): AthleteList<SegmentResult> {
        val root = requireNotNull(Jsoup.parse(body).selectFirst(".tab-content"))
        val rows = root.select(".my-segments tr").mapNotNull { tr ->
            val cells = tr.select("td")
            if (cells.size < 7) return@mapNotNull null
            val place = rank.find(cells[0].selectFirst("img")?.attr("src").orEmpty())?.groupValues?.get(1)?.toIntOrNull()
            val sport = cells[1].text()
            SegmentResult(place, FeedParser.sports[sport] ?: sport, cells[2].text(), cells[3].text(),
                cells[4].text(), cells[5].text(), cells[6].text(),
                tr.selectFirst("a[href^=/segment_efforts/]")?.attr("href"))
        }
        return AthleteList(rows, root.selectFirst(".next_page a") != null)
    }

    private val labels = FeedParser.labels + mapOf(
        "Last 4 Weeks" to "Последние 4 недели", "Activities / Week" to "Тренировок в неделю",
        "Avg Distance / Week" to "Дистанция в неделю", "Avg Time / Week" to "Время в неделю",
        "Elev Gain / Week" to "Набор высоты в неделю", "Best Efforts" to "Лучшие результаты",
        "Activities" to "Тренировки", "All-Time" to "За всё время", "Half-Marathon" to "Полумарафон",
        "Marathon" to "Марафон", "Longest Ride" to "Самая длинная поездка", "Biggest Climb" to "Самый большой подъём",
        "Elevation Gain" to "Набор высоты", "All-Time PRs" to "Личные рекорды"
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
        SportStats(FeedParser.sports[sport] ?: sport, sections)
    }.also { require(it.isNotEmpty()) }
}
