package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.activity.ActivityRecord
import dev.stride.reader.activity.ActivityStore
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.ZonedDateTime

internal class BadProbe(val field: String) : Exception()

private const val PAGE_SIZE = 200

internal suspend fun probe(arg: (String) -> String?): Map<String, Any?> {
    fun id(key: String) = arg(key)?.takeIf(flybyId::matches) ?: throw BadProbe(key)
    fun offset() = arg("offset")?.let { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw BadProbe("offset") } ?: 0
    if (arg("cmd") == "week") {
        val sports = arg("sports")?.split(",")?.map { key ->
            WeekSport.entries.find { it.name.lowercase() == key } ?: throw BadProbe("sports")
        }?.toSet().orEmpty()
        val start = offset()
        val window = WeekWindow(ZonedDateTime.now())
        return weekReport(window, weekHistory(window), sports, start)
    }
    val id = id("id")
    return when (arg("cmd")) {
        "calendar" -> {
            val year = id.toIntOrNull()?.takeIf { it in 1990..2200 } ?: throw BadProbe("year")
            val start = offset()
            // The same request and the same marks as the screen: tiles from the site, races from the store.
            val yearData = ActivityApi.calendar(year)
            val stored = ActivityStore.read(yearData.days.values.flatten().map { it.id })
            val days = yearData.marked(stored.filterValues { it.race == true }.keys).days
            val rows = days.flatMap { (date, entries) ->
                entries.map { mapOf("day" to date.dayOfYear, "id" to it.id, "race" to it.race,
                    "known" to (stored[it.id]?.race != null)) }
            }
            mapOf("total" to rows.size, "races" to rows.count { it["race"] == true },
                "known" to rows.count { it["known"] == true }, "offset" to start, "tiles" to rows.drop(start).take(PAGE_SIZE))
        }
        "store" -> {
            // Without a source only the phone's database is read. A source loads it through ActivityApi first.
            val before = ActivityStore.get(id)
            when (arg("source")) {
                null -> Unit
                "page" -> ActivityApi.details(Workout(id, "", "", "", "", emptyList(), 0, 0))
                "edit" -> ActivityApi.editor(Workout(id, "", "", "", "", emptyList(), 0, 0, mine = true))
                else -> throw BadProbe("source")
            }
            val after = ActivityStore.get(id)
            mapOf("source" to arg("source"), "before" to storeRow(before), "after" to storeRow(after),
                "changed" to (before != after))
        }
        "layout" -> {
            val sport = when (arg("sports")) {
                "run" -> "Бег"
                "walk" -> "Ходьба"
                "ride" -> "Велосипед"
                "other" -> "Тренировка"
                else -> throw BadProbe("sports")
            }
            val page = ActivityApi.details(Workout(id, "", "", sport, "", emptyList(), 0, 0))
            layoutReport(page, measurements(page))
        }
        "activity", "streams" -> {
            val streams = arg("cmd") == "streams"
            val start = offset()
            val page = ActivityApi.details(Workout(id, "", "", "", "", emptyList(), 0, 0))
            if (streams) {
                val body = ActivityApi.streams(page.workout, page.streams, probeStreams)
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

internal fun storeRow(row: ActivityRecord?) = row?.let {
    mapOf("race" to it.race, "updatedAt" to it.updated / 1000)
}

internal fun weekReport(window: WeekWindow, history: WeekHistory, sports: Set<WeekSport>, offset: Int): Map<String, Any?> {
    val rows = history.rows
    val current = window.totals(rows, sports)
    val previous = window.totals(rows, sports, last = true)
    return mapOf("monday" to window.monday.toString(), "start" to window.start.epochSecond,
        "through" to window.now.toEpochSecond(), "previousStart" to window.previous.epochSecond,
        "previousThrough" to window.previousEnd.epochSecond, "sports" to sports,
        "current" to current, "previous" to previous, "delta" to current - previous,
        "total" to rows.size, "offset" to offset, "rows" to rows.drop(offset).take(PAGE_SIZE).map {
            mapOf("id" to it.id, "group" to WeekSport.of(it.sport), "race" to it.race,
                "start" to it.instant(window.now.zone)?.epochSecond, "localFallback" to (it.start == null),
                "seconds" to it.seconds, "meters" to it.meters)
        })
}

internal fun layoutReport(page: Details, measured: Measurements): Map<String, Any?> {
    val item = page.workout
    fun cells(profile: Profile?) = summaryMetrics(item, profile).chunked(2).map { pair -> pair.map { it.label } }
    val results = WorkoutResults(emptyList(), page.segments, 0)
    return mapOf("progressDp" to DETAIL_PROGRESS_HEIGHT, "routeDp" to if (page.hasRoute) DETAIL_MAP_HEIGHT else 0,
        "initialCells" to cells(null), "loadedCells" to cells(measured.profile),
        "gear" to item.gear.isNotBlank(), "companions" to page.companions.size, "photos" to item.photos.size,
        "streamError" to measured.error, "splits" to measured.profile?.splits?.size, "laps" to measured.device.size,
        "beforeMeasurements" to detailReady(null, results, false),
        "waitingForResults" to detailReady(measured, results.copy(loading = true), false),
        "afterMeasurementsAndResults" to detailReady(measured, results, true))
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
