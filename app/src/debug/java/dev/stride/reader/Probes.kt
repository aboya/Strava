package dev.stride.reader

import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope

internal class BadProbe(val field: String) : Exception()

private const val PAGE_SIZE = 200

internal suspend fun probe(arg: (String) -> String?): Map<String, Any?> {
    fun id(key: String) = arg(key)?.takeIf(flybyId::matches) ?: throw BadProbe(key)
    fun offset() = arg("offset")?.let { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw BadProbe("offset") } ?: 0
    val id = id("id")
    return when (arg("cmd")) {
        "activity", "streams" -> {
            val streams = arg("cmd") == "streams"
            val start = offset()
            val page = Workouts.details(Workout(id, "", "", "", "", emptyList(), 0, 0))
            if (streams) {
                val body = Workouts.streams(page.workout, page.streams, probeStreams)
                streamPage(body, start)
            } else activityReport(page)
        }
        "athlete" -> {
            val data = Workouts.athlete(Person(id, "", null))
            mapOf("mine" to data.mine, "hasAvatar" to (data.info.avatar != null),
                "followers" to data.info.followers, "following" to data.info.following,
                "photos" to data.photos.size, "morePhotos" to data.morePhotos,
                "photoWorkouts" to data.photoWorkouts.size, "trophies" to data.recentTrophies.size,
                "graphBars" to data.graph?.bars?.size)
        }
        "flyby" -> if (arg("peer") == null && arg("time") == null) {
            val start = offset()
            val entries = Workouts.flybyMatches(id)
            val rows = entries.drop(start).take(PAGE_SIZE).map {
                mapOf("activity" to it.id, "meters" to it.meters, "elapsed" to it.elapsed,
                    "spatial" to it.spatial, "correlation" to it.correlation, "crossing" to it.crossing)
            }
            mapOf("total" to entries.size, "offset" to start, "participants" to rows)
        } else {
            val peer = id("peer")
            val clock = probeClock(arg("time"))
            coroutineScope {
                val reference = async { Workouts.flybyTrack(id, id) }
                val participant = if (id == peer) reference else async { Workouts.flybyTrack(id, peer) }
                flybyReport(reference.await(), participant.await(), clock)
            }
        }
        else -> throw BadProbe("cmd")
    }
}

// Keep the response schema explicit. Details, Workout and raw stream JSON contain private fields.
internal fun activityReport(page: Details): Map<String, Any?> = with(page.workout) {
    mapOf("metrics" to metrics, "mine" to mine, "editable" to page.editable,
        "hasDevice" to device.isNotBlank(), "hasGear" to gear.isNotBlank(), "hasRoute" to page.hasRoute,
        "hasMap" to (mapUrl != null), "hasAvatar" to (avatar != null), "hasStreams" to (page.streams != null),
        "showLaps" to page.showLaps, "segments" to page.segments.size, "companions" to page.companions.size,
        "photos" to photos.size, "videos" to photos.count { it.video }, "comments" to comments, "kudos" to kudos)
}

internal fun streamPage(body: String, offset: Int): Map<String, Any?> {
    val root = JsonParser.parseString(body).asJsonObject
    val series = probeStreams.mapNotNull { key ->
        root[key]?.takeIf { it.isJsonArray }?.let { key to it.asJsonArray }
    }.toMap()
    val samples = series.mapValues { (_, rows) ->
        rows.asSequence().drop(offset).take(PAGE_SIZE).map { value ->
            val p = value.takeIf { it.isJsonPrimitive }?.asJsonPrimitive
            when {
                p == null -> null
                p.isNumber -> p.asNumber
                p.isBoolean -> p.asBoolean
                else -> null
            }
        }.toList()
    }
    return mapOf("lengths" to series.mapValues { it.value.size() }, "offset" to offset, "samples" to samples)
}
