package dev.stride.reader

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import org.jsoup.Jsoup
import java.util.Locale

internal enum class SegmentTab(val label: String, val path: String) {
    STARRED("Любимые", "starred"), CREATED("Созданные", "created"), HIDDEN("Скрытые", "hidden")
}

internal data class SavedSegment(val id: String, val name: String, val sport: String,
                                val distance: String, val elevation: String, val grade: String, val record: String) {
    fun line(details: MapSegment): ExploreLine? {
        val route = details.route ?: return null
        return ExploreLine(id, name, sport, details.meters ?: 0.0, details.gain, details.grade,
            "", route.segments, segment = true)
    }
}

internal data class SegmentListPage(val rows: List<SavedSegment>, val more: Boolean)

internal fun parseSegmentList(html: String, tab: SegmentTab): SegmentListPage {
    val page = Jsoup.parse(html)
    val starred = tab == SegmentTab.STARRED
    val table = requireNotNull(page.selectFirst(if (starred) "table.starred-segments" else "table.my-segments"))
    val rows = table.select("tbody tr").mapNotNull { tr ->
        val cells = tr.select("td")
        val link = tr.selectFirst("a[href^=/segments/]") ?: return@mapNotNull null
        val id = link.attr("href").removePrefix("/segments/").substringBefore('?').trimEnd('/')
        if (!id.matches(Regex("[1-9][0-9]{0,19}"))) return@mapNotNull null
        fun cell(index: Int) = cells.getOrNull(index)?.text()?.trim().orEmpty().takeUnless { it in listOf("-", "—") }.orEmpty()
        fun measure(index: Int) = cell(index).replace("km", "км").replace("mi", "ми")
            .replace("ft", "фт").replace("m", "м").replace(Regex("(?<=\\d)\\s*(?=[а-я])"), " ")
        val elevation = if (starred) 5 else 3
        SavedSegment(id, link.text(), cell(if (starred) 1 else 0), if (starred) measure(4) else "",
            measure(elevation), cell(elevation + 1), if (starred) cell(9) else "")
    }
    require(rows.isNotEmpty() || table.select("tbody tr td:not([colspan])").isEmpty())
    return SegmentListPage(rows, page.selectFirst(".pagination a[rel=next]") != null)
}

internal suspend fun loadSegmentList(tab: SegmentTab, update: (List<SavedSegment>) -> Unit = {},
                                     fetch: suspend (SegmentTab, Int) -> SegmentListPage = Workouts::savedSegments): List<SavedSegment> {
    val all = linkedMapOf<String, SavedSegment>()
    var page = 1
    do {
        val result = fetch(tab, page++)
        val before = all.size
        for (row in result.rows) all[row.id] = row
        check(!result.more || all.size > before)
        update(all.values.toList())
    } while (result.more)
    return all.values.toList()
}

// Segment tables contain no coordinates. Fetch only the requested collection, in bounded batches.
internal suspend fun loadSegmentTracks(rows: List<SavedSegment>, publish: (SavedSegment, MapSegment?, String?) -> Unit,
                                       fetch: suspend (String) -> MapSegment = Workouts::mapSegment) {
    for (batch in rows.chunked(4)) {
        coroutineScope {
            for (row in batch) launch {
                val data = try {
                    fetch(row.id)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: LoginRequired) {
                    throw e
                } catch (e: Exception) {
                    if (e is HttpFailure && e.status == 429) throw e
                    publish(row, null, detailError(e))
                    return@launch
                }
                publish(row, data, if (data.route == null) "Нет трека" else null)
            }
        }
    }
}

internal val routeSports = linkedMapOf(
    "Ride" to "Велосипед", "Run" to "Бег", "Walk" to "Ходьба", "Hike" to "Поход", "TrailRun" to "Трейл",
    "GravelRide" to "Гравий", "MountainBikeRide" to "Маунтинбайк", "EMountainBikeRide" to "Электро-МТБ",
    "EBikeRide" to "Электровелосипед", "Swim" to "Плавание", "Kayak" to "Каяк", "Golf" to "Гольф",
    "Sail" to "Парусный спорт", "Canoe" to "Каноэ", "AlpineSki" to "Горные лыжи", "BackcountrySki" to "Скитур",
    "IceSkate" to "Коньки", "InlineSkate" to "Ролики", "Handcycle" to "Хендбайк", "Kitesurf" to "Кайтсёрфинг",
    "NordicSki" to "Лыжи", "RockClimbing" to "Скалолазание", "RollerSki" to "Лыжероллеры", "Rowing" to "Гребля",
    "Skateboard" to "Скейтборд", "Snowshoe" to "Снегоступы", "StandUpPaddle" to "Сапборд", "Surfing" to "Сёрфинг",
    "Velomobile" to "Веломобиль", "Windsurf" to "Виндсёрфинг", "Wheelchair" to "Кресло-коляска"
)

internal data class RouteFilter(val query: String = "", val sport: String? = null) {
    fun body(after: String): String {
        require(sport == null || sport in routeSports)
        val filters = mapOf("query" to query.trim(), "onlyStarred" to false, "createdBy" to "Any",
            "routeTypes" to (sport?.let { listOf(it) } ?: routeSports.keys),
            "elevGainMin" to 0, "elevGainMax" to null, "distanceMin" to 0, "distanceMax" to null)
        return GsonBuilder().serializeNulls().create().toJson(mapOf("pageSize" to 16, "after" to after,
            "searchArgs" to filters, "resolutions" to listOf(mapOf("height" to 192, "width" to 280, "isRetina" to true))))
    }
}

internal data class SavedRoute(val id: String, val name: String, val sport: String, val meters: Double?,
                              val gain: Double?, val seconds: Double?, val preview: String?, val starred: Boolean)
internal data class RouteListPage(val rows: List<SavedRoute>, val next: String?)

internal fun parseSavedRoutes(body: String): RouteListPage {
    val routes = JsonParser.parseString(body).asJsonObject.getAsJsonObject("me").getAsJsonObject("searchRoutes")
    fun JsonObject.text(key: String) = get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
    fun JsonObject.number(key: String) = text(key).toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }
    val rows = routes.getAsJsonArray("nodes").map { node ->
        val row = node.asJsonObject
        val id = row.text("id")
        require(id.matches(Regex("[1-9][0-9]{0,19}")))
        val preview = row["themedMapImages"]?.takeIf { it.isJsonArray }?.asJsonArray?.firstNotNullOfOrNull {
            it.takeIf { it.isJsonObject }?.asJsonObject?.text("lightUrl")
                ?.takeIf { url -> url.startsWith("https://d3o5xota0a1fcr.cloudfront.net/") }
        }
        val seconds = row["estimatedTime"]?.takeIf { it.isJsonObject }?.asJsonObject?.number("expectedTime")
        SavedRoute(id, row.text("title").ifEmpty { "Без названия" }, row.text("routeType"),
            row.number("length"), row.number("elevationGain"), seconds, preview, row.text("isStarred") == "true")
    }
    val info = routes.getAsJsonObject("pageInfo")
    val next = if (info["hasNextPage"].asBoolean) info.text("endCursor").also { require(it.isNotBlank()) } else null
    return RouteListPage(rows, next)
}

internal class RoutePager(private val filter: RouteFilter, private var actions: FeedActions?) {
    private val seen = mutableSetOf<String>()
    private val ids = mutableSetOf<String>()
    private var cursor: String? = "0"
    val more get() = cursor != null

    suspend fun next(): List<SavedRoute> {
        val after = requireNotNull(cursor)
        if (actions == null) actions = Workouts.routeActions()
        val page = Workouts.savedRoutes(filter, after, actions)
        check(page.next == null || page.next != after && page.next !in seen)
        seen += after
        cursor = page.next
        return page.rows.filter { ids.add(it.id) }
    }
}

internal fun Double.kilometres() = String.format(Locale.getDefault(), "%.2f км", this / 1000)
