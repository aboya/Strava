package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.library.RoutePager
import dev.stride.reader.segment.attemptGap
import dev.stride.reader.workout.points
import kotlinx.coroutines.CancellationException
import java.io.StringWriter
import java.time.Duration
import java.time.LocalDateTime
import java.util.concurrent.ConcurrentHashMap

internal suspend fun effortGpxProbe(activity: String, segment: String, index: Int): Map<String, Any?> {
    val page = probeAccount.activities.details(Workout.ref(activity))
    val attempts = page.segments.mapNotNull { it.segment }.filter { it.id == segment }.map { it.effort }
    if (attempts.isEmpty()) throw BadProbe("segment_not_found")
    val first = attempts.getOrNull(index) ?: throw BadProbe("offset")
    val track = probeAccount.activities.effortGpx(segment, first, page)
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

// The same export as the GPX button in the activity details. Never returns coordinates or the start itself.
internal suspend fun activityGpxProbe(activity: String): Map<String, Any?> {
    val page = probeAccount.activities.details(Workout.ref(activity))
    val gpx = probeAccount.activities.activityGpx(page)
    val xml = StringWriter().also { writeGpx(it, "Test", gpx.track) }.toString()
    val marks = Regex("<time>([^<]+)</time>").findAll(xml).map { java.time.Instant.parse(it.groupValues[1]) }.toList()
    val steps = marks.zipWithNext { a, b -> Duration.between(a, b).toMillis() }
    // With an exact start from the page or a segment, compare it with the Flyby start used as a fallback.
    val exact = page.start ?: segmentStart(page.segments.mapNotNull { it.segment?.effort },
        streamTimes(probeAccount.activities.streams(page.workout, page.streams, listOf("time"))))
    val flyby = if (exact == null) null else probeAccount.activities.flybyStart(activity)
    return mapOf("hasRoute" to page.hasRoute, "clock" to gpx.clock.name.lowercase(), "pageStart" to (page.start != null),
        "flybyDeltaMs" to flyby?.let { Duration.between(requireNotNull(exact), it).toMillis() },
        "segmentsWithStart" to page.segments.count { it.segment?.effort?.startInstant != null },
        "points" to RouteGpx(xml).points, "trackSegments" to gpx.track.lines.size, "timestamps" to marks.size,
        "durationMs" to Duration.between(marks.first(), marks.last()).toMillis(),
        "minStepMs" to steps.minOrNull(), "maxStepMs" to steps.maxOrNull(), "bytes" to xml.toByteArray().size)
}

// The Analyze Effort replay map: attempt N of segment S in activity A is the reference, followed by the first
// page of own results, as in the side list. time is the replay clock from each start, HH:MM:SS.
internal suspend fun attemptsProbe(activity: String, segmentId: String, clock: java.time.LocalTime?, index: Int): Map<String, Any?> {
    val page = probeAccount.activities.details(Workout.ref(activity))
    val segments = page.segments.mapNotNull { it.segment }.filter { it.id == segmentId }
    if (segments.isEmpty()) throw BadProbe("segment_not_found")
    val segment = segments.getOrNull(index) ?: throw BadProbe("offset")
    val current = segment.effort.copy(activityId = page.workout.id)
    val overview = try {
        probeAccount.segments.overview(segment)
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }
    val history = probeAccount.segments.personalPage(page, segment, overview, 1).rows
    val rows = (listOf(current) + history + listOfNotNull(overview?.record)).distinctBy { it.id }.take(6)
    val paths = rows.map { row ->
        try {
            Result.success(probeAccount.activities.attemptPath(segmentId, row, page, page.workout.mine))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    val second = clock?.toSecondOfDay()?.toDouble()
    val reference = paths.first().getOrNull()
    return mapOf("attempts" to rows.size, "historyRows" to history.size, "subscriber" to overview?.subscriber,
        "second" to second, "rows" to rows.zip(paths).map { (row, result) ->
            val path = result.getOrNull()
            mapOf("effort" to row.id, "seconds" to row.seconds, "error" to result.exceptionOrNull()?.let(::detailError),
                "points" to path?.track?.route?.segments?.sumOf { it.size }, "lines" to path?.track?.route?.segments?.size,
                "trackSeconds" to path?.track?.let { it.end - it.start }, "meters" to path?.meters,
                "fraction" to second?.let { path?.fraction(it) },
                "aheadSeconds" to if (second == null || path == null || reference == null) null
                    else if (path === reference) 0 else attemptGap(reference, path)(second))
        })
}

internal suspend fun starProbe(id: String, activity: String?): Map<String, Any?> {
    val ids = probeAccount.segments.starred()
    val segment = probeAccount.segments.mapSegment(id)
    val results = activity?.let {
        probeAccount.activities.details(Workout.ref(it)).segments
            .filter { row -> row.segment?.id == id }.map { row -> row.starred }
    }
    return mapOf("starred" to (id in ids), "total" to ids.size, "card" to segment.starred, "results" to results,
        "changeReady" to starBody(id, id !in ids).isNotBlank())
}

// Flips the star of segment S and sets it back through probeAccount.segments.setStarred, as the star button does.
internal suspend fun starRoundTrip(id: String): Map<String, Any?> {
    val before = id in probeAccount.segments.starred()
    probeAccount.segments.setStarred(SegmentId(id), !before)
    val flipped = id in probeAccount.segments.starred()
    probeAccount.segments.setStarred(SegmentId(id), before)
    val restored = id in probeAccount.segments.starred()
    return mapOf("starred" to before, "flipped" to (flipped != before), "restored" to (restored == before))
}

internal suspend fun mediaProbe(id: String): Map<String, Any?> {
    val page = probeAccount.activities.details(Workout.ref(id))
    val photos = page.workout.photos
    val form = if (page.editable) probeAccount.activities.editor(page.workout) else null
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
        "draft" to draft, "photoLimit" to mapOf("edgePx" to PHOTO_LIMIT, "bytes" to PHOTO_LIMIT * 1024L,
            "qualities" to jpegQualities()),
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
    val all = loadSegmentList(tab, fetch = probeAccount.segments::saved, update = { pages++ })
    val rows = all.drop(offset).take(200)
    val map = ConcurrentHashMap<String, Map<String, Any?>>()
    loadSegmentTracks(rows.take(count), fetch = probeAccount.segments::mapSegment, publish = { row, details, error ->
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
    val pager = RoutePager(filter, probeAccount.routes)
    val loaded = mutableListOf<SavedRoute>()
    var pages = 0
    while (pager.more && loaded.size <= offset) {
        loaded += pager.next()
        pages++
    }
    val rows = loaded.drop(offset)
    val preview = rows.firstOrNull()?.preview
    val image = if (preview == null) null else try {
        val bitmap = Images.map(preview)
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
