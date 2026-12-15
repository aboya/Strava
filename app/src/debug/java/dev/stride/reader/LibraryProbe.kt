package dev.stride.reader

import kotlinx.coroutines.CancellationException
import dev.stride.reader.activity.ActivityApi
import java.io.StringWriter
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap

internal suspend fun effortGpxProbe(activity: String, segment: String, index: Int): Map<String, Any?> {
    val page = ActivityApi.details(Workout(activity, "", "", "", "", emptyList(), 0, 0))
    val attempts = page.segments.mapNotNull { it.segment }.filter { it.id == segment }.map { it.effort }
    if (attempts.isEmpty()) throw BadProbe("segment_not_found")
    val first = attempts.getOrNull(index) ?: throw BadProbe("offset")
    val track = ActivityApi.effortGpx(segment, first, page)
    val xml = StringWriter().also { writeGpx(it, "Test", track) }.toString()
    val marks = Regex("<time>([^<]+)</time>").findAll(xml).map {
        LocalDateTime.parse(it.groupValues[1].removeSuffix("Z"))
    }.toList()
    val steps = marks.zipWithNext { a, b -> Duration.between(a, b).toMillis() }
    return mapOf("attempts" to attempts.size, "index" to index, "effort" to first.id,
        "points" to RouteGpx(xml).points, "timestamps" to marks.size,
        "durationMs" to steps.sum(), "expectedSeconds" to first.seconds,
        "minStepMs" to steps.minOrNull(), "maxStepMs" to steps.maxOrNull(),
        "relative" to (marks.first() == LocalDateTime.of(1970, 1, 1, 0, 0)))
}

internal suspend fun starProbe(id: String, activity: String?): Map<String, Any?> {
    val ids = Workouts.starredSegments(null)
    val segment = Workouts.mapSegment(id)
    val results = activity?.let {
        ActivityApi.details(Workout(it, "", "", "", "", emptyList(), 0, 0)).segments
            .filter { row -> row.segment?.id == id }.map { row -> row.starred }
    }
    return mapOf("starred" to (id in ids), "total" to ids.size, "card" to segment.starred, "results" to results,
        "changeReady" to starBody(id, id !in ids).isNotBlank())
}

internal suspend fun mediaProbe(id: String): Map<String, Any?> {
    val page = ActivityApi.details(Workout(id, "", "", "", "", emptyList(), 0, 0))
    val photos = page.workout.photos
    val form = if (page.editable) ActivityApi.editor(page.workout) else null
    val entries = form?.initial?.media.orEmpty()
    val body = form?.body(form.initial)
    val draft = form?.uploader?.let { uploader ->
        // Simulate removing the first file and adding one photo and one video. Never send this form.
        val additions = (1..2).map { type ->
            EditMedia(java.util.UUID.randomUUID().toString(), type, takenAt = System.currentTimeMillis())
        }
        val updated = entries.drop(1) + additions
        val fields = form.body(form.initial.copy(media = updated))
        val values = (0 until fields.size).associate { fields.name(it) to fields.value(it) }
        mapOf("ordered" to updated.withIndex().all { (i, entry) -> values["photos[${entry.id}][rank]"] == i.toString() },
            "removed" to entries.firstOrNull()?.let { "photos[${it.id}][rank]" !in values },
            "metadataTypes" to additions.map {
                com.google.gson.JsonParser.parseString(it.metadata(uploader.athlete)).asJsonObject["media_type"].asInt
            })
    }
    return mapOf("editable" to page.editable, "uploadReady" to (form?.uploader != null && form.headers != null),
        "draft" to draft,
        "editorCount" to entries.size, "rankCount" to body?.let { fields ->
            (0 until fields.size).count { fields.name(it).endsWith("[rank]") }
        }, "total" to photos.size, "items" to photos.take(200).map { photo ->
            val entry = entries.find { it.id == photo.mediaId }
            mapOf("video" to photo.video, "captionLength" to photo.caption.length,
                "canEdit" to (photo.editable && photo.captionPath().isNotBlank()),
                "inEditor" to (entry != null), "rank" to entry?.let(entries::indexOf),
                "sameCaption" to entry?.let { it.caption == photo.caption })
        }, "segments" to page.segments.mapNotNull { it.segment?.id }.distinct().take(10))
}

internal suspend fun segmentListProbe(tabName: String?, offset: Int, tracks: String?): Map<String, Any?> {
    val tab = SegmentTab.entries.find { it.path == (tabName ?: "starred") } ?: throw BadProbe("tab")
    val count = tracks?.let { it.toIntOrNull()?.takeIf { n -> n in 0..20 } ?: throw BadProbe("tracks") } ?: 0
    var pages = 0
    val all = loadSegmentList(tab, update = { pages++ })
    val rows = all.drop(offset).take(200)
    val map = ConcurrentHashMap<String, Map<String, Any?>>()
    loadSegmentTracks(rows.take(count), { row, details, error ->
        val line = details?.let(row::line)
        map[row.id] = mapOf("error" to error, "parts" to line?.lines?.size,
            "points" to line?.lines?.sumOf { it.size }, "record" to (details?.record != null),
            "leader" to (details?.leader != null))
    })
    return mapOf("tab" to tab.path, "pages" to pages, "total" to all.size, "offset" to offset,
        "rows" to rows.map {
            mapOf("id" to it.id, "sport" to it.sport.takeIf(routeSports::containsKey),
                "distance" to it.distance.isNotBlank(), "elevation" to it.elevation.isNotBlank(),
                "grade" to it.grade.isNotBlank(), "record" to it.record.isNotBlank(), "map" to map[it.id])
        })
}

internal fun routeProbeFilter(sports: String?, encoded: String?): RouteFilter {
    val sport = sports?.let { name -> routeSports.keys.find { it.equals(name, true) } ?: throw BadProbe("sports") }
    val query = encoded?.let {
        if (!it.matches(Regex("(?:[0-9a-f]{2}){1,512}"))) throw BadProbe("query")
        it.chunked(2).map { part -> part.toInt(16).toByte() }.toByteArray().decodeToString()
    }.orEmpty()
    return RouteFilter(query, sport)
}

internal suspend fun routeListProbe(sports: String?, offset: Int, encoded: String?): Map<String, Any?> {
    val filter = routeProbeFilter(sports, encoded)
    val pager = RoutePager(filter, null)
    val loaded = mutableListOf<SavedRoute>()
    var pages = 0
    while (pager.more && loaded.size <= offset) {
        loaded += pager.next()
        pages++
    }
    val rows = loaded.drop(offset)
    val preview = rows.firstOrNull()?.preview
    val image = if (preview == null) null else try {
        val bitmap = Workouts.map(preview)
        if (bitmap == null) mapOf("error" to "no_image") else mapOf("width" to bitmap.width, "height" to bitmap.height)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        mapOf("error" to detailError(e))
    }
    return mapOf("pages" to pages, "loaded" to loaded.size, "more" to pager.more, "offset" to offset,
        "firstPreview" to image, "rows" to rows.map {
            mapOf("id" to it.id, "sport" to it.sport.takeIf(routeSports::containsKey), "meters" to it.meters,
                "gain" to it.gain, "seconds" to it.seconds, "hasPreview" to (it.preview != null),
                "matches" to it.name.contains(filter.query.trim(), ignoreCase = true))
        })
}
