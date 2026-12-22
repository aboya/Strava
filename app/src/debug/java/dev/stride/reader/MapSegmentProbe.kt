package dev.stride.reader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.math.floor

internal suspend fun mapSegmentProbe(id: String, sports: String?, source: String?): Map<String, Any?> {
    val sport = when (sports) {
        null, "all" -> ExploreSport.ALL
        "run" -> ExploreSport.RUN
        "ride" -> ExploreSport.RIDE
        else -> throw BadProbe("sports")
    }
    if (source != null && source != "top10") throw BadProbe("source")
    val page = probeAccount.segments.mapSegment(id)
    val owner = page.viewer ?: throw BadProbe("no_viewer")
    val route = page.route ?: throw BadProbe("no_track")
    val levels = segmentLevels(id, route, sport) { tile, observe ->
        probeAccount.maps.segmentTile(tile, owner, sport, source == "top10", observe)
    }
    return mapOf("pageSport" to page.sport?.takeIf(routeSports::containsKey),
        "meters" to page.meters, "athletes" to page.athletes, "starred" to page.starred,
        "filter" to sport.name, "top10" to (source == "top10"), "levels" to levels)
}

internal suspend fun segmentLevels(id: String, route: Route, sport: ExploreSport,
                                   load: suspend (MapTile, (String) -> Unit) -> List<ExploreLine>) = coroutineScope {
    val points = route.segments.flatten()
    (8..19).groupBy { overlayZoom(it.toDouble(), 16) }.map { (z, zooms) ->
        async {
            val n = 1 shl z
            val tiles = points.map { point ->
                MapTile(z, floor(point.x.mod(1.0) * n).toInt(), (point.y * n).toInt().coerceIn(0, n - 1))
            }.distinct()
            // Bound requests for long tracks while sampling both ends and the middle.
            val sample = if (tiles.size <= 10) tiles else (0..9).map { tiles[it * tiles.lastIndex / 9] }
            val errors = mutableListOf<String>()
            var tagged = false
            val lines = sample.flatMap { tile ->
                try {
                    load(tile) { if (it == id) tagged = true }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    errors += if (e is HttpFailure) "http_${e.status}" else e.javaClass.simpleName
                    emptyList()
                }
            }
            val target = lines.filter { it.id == id }
            val status = when {
                target.any(sport::matches) -> "visible"
                target.isNotEmpty() -> "sport_filter"
                tagged -> "geometry_rejected"
                errors.isNotEmpty() -> "load_error"
                tiles.size > sample.size -> "not_in_sample"
                else -> "not_in_tiles"
            }
            mapOf("zoom" to zooms, "tileZoom" to z, "tiles" to tiles.size, "checked" to sample.size,
                "segments" to lines.distinctBy { it.id }.size, "tagged" to tagged,
                "tileSport" to target.firstOrNull()?.sport, "status" to status, "errors" to errors)
        }
    }.awaitAll()
}
