package dev.stride.reader.activity

import dev.stride.reader.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.RequestBody.Companion.asRequestBody

// Every request that returns data about activities: the feed, the training list, the calendar,
// the activity page, its measurements and the edit form. Each response that carries a fact about an
// activity passes it to ActivityStore here, so callers need not remember to.
// Transport, cookies and the HTTP clients stay in Workouts.
internal object ActivityApi : DetailRequests {
    fun feedUrl(type: FeedType, cursor: Cursor?): String {
        if (cursor == null) return when (type) {
            FeedType.MINE -> "$DASHBOARD?feed_type=my_activity"
            FeedType.FOLLOWING -> DASHBOARD
        }
        return "$DASHBOARD/feed".toHttpUrl().newBuilder()
            .addQueryParameter("feed_type", type.wire)
            .addQueryParameter("athlete_id", cursor.athlete)
            .addQueryParameter("before", cursor.before.toString())
            .apply { cursor.rank?.let { addQueryParameter("cursor", it.toString()) } }
            .build().toString()
    }

    // A failed write must not fail the response that has already arrived.
    private suspend fun remember(facts: List<ActivityFacts>) {
        try {
            ActivityStore.record(facts)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Debug.log("Хранилище тренировок: ${Debug.failure(e)}")
        }
    }

    private fun Workout.facts() = id?.let { ActivityFacts(it, race) }

    suspend fun feed(type: FeedType, cursor: Cursor? = null): Feed {
        val body = Workouts.request(feedUrl(type, cursor))
        val feed = withContext(Dispatchers.Default) {
            requireNotNull(FeedParser.parse(body, type, cursor?.athlete))
        }
        remember(feed.workouts.mapNotNull { it.facts() })
        return feed
    }

    suspend fun activityHtml(id: String) = Workouts.request(Workouts.activity(id))

    override suspend fun details(item: Workout): Details {
        val html = activityHtml(requireNotNull(item.id))
        val page = withContext(Dispatchers.Default) { WorkoutHtml.details(html, item) }
        remember(listOfNotNull(page.workout.facts()))
        return page
    }

    suspend fun trainingOptions(): TrainingOptions {
        val html = Workouts.request(TRAINING) { header("Accept-Language", "en-US") }
        return withContext(Dispatchers.Default) { TrainingOptions.parse(html) }
    }

    suspend fun training(filter: TrainingFilter, searchId: String, page: Int): TrainingPage {
        val body = Workouts.request(filter.url(searchId, page), client = Workouts.trophyHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Referer", TRAINING)
            header("X-Requested-With", "XMLHttpRequest")
            header("Accept", "text/javascript, application/javascript, application/ecmascript, application/x-ecmascript")
        }
        val result = withContext(Dispatchers.Default) { TrainingPage.parse(body, page, filter) }
        remember(result.stats.map { ActivityFacts(it.id, it.race) })
        return result
    }

    // The calendar page has no tags. Race marks come from ActivityStore.
    suspend fun calendar(year: Int): CalendarYear {
        require(year in 1990..2200)
        val html = Workouts.request("$ORIGIN/athlete/calendar/$year")
        return withContext(Dispatchers.Default) { requireNotNull(CalendarParser.parse(html, year)) }
    }

    suspend fun editor(item: Workout): EditForm {
        require(item.mine)
        val id = requireNotNull(item.id)
        val html = Workouts.request("${Workouts.activity(id)}/edit")
        val form = withContext(Dispatchers.Default) { WorkoutHtml.edit(html, id) }
        remember(listOf(ActivityFacts(id, form.initial.race)))
        return form
    }

    suspend fun save(item: Workout, form: EditForm, changes: Changes) {
        require(item.mine)
        val id = requireNotNull(item.id)
        Workouts.request(Workouts.activity(id), form, changes)
        remember(listOf(ActivityFacts(id, changes.race)))
    }

    // The file is encoded only after the metadata response, which sets the size limit.
    suspend fun uploadMedia(item: Workout, form: EditForm, media: EditMedia, file: java.io.File,
                            encode: suspend (UploadTarget) -> Unit) {
        require(item.mine)
        val url = Workouts.activity(requireNotNull(item.id))
        val json = media.metadata(requireNotNull(form.uploader).athlete)
        val response = Workouts.request("$ORIGIN/photos/metadata") {
            header("Origin", ORIGIN)
            header("Referer", "$url/edit")
            header("X-Requested-With", "XMLHttpRequest")
            header("Accept", "application/json")
            requireNotNull(form.headers).applyTo(this)
            put(json.toRequestBody("application/json".toMediaType()))
        }
        val target = UploadTarget.parse(response, media.type)
        encode(target)
        Workouts.upload(target, file.asRequestBody(target.contentType))
    }

    suspend fun caption(photo: Photo, value: String, actions: FeedActions?) {
        val path = photo.captionPath()
        val source = photo.activityId?.let(Workouts::activity) ?: DASHBOARD
        val form = actions ?: requireNotNull(FeedActions.fromPage(Workouts.request(DASHBOARD)))
        val result = Workouts.request(ORIGIN + path) {
            form.read(this)
            header("Origin", ORIGIN)
            header("Referer", source)
            put(captionBody(value).toRequestBody("application/json".toMediaType()))
        }
        check(result.isBlank())
    }

    override suspend fun bestEfforts(details: Details): List<ResultRow> {
        val id = requireNotNull(details.workout.id)
        val body = Workouts.request("$ORIGIN/api/next/data/activities/best-efforts", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("X-Requested-With", "XMLHttpRequest")
            header("Origin", ORIGIN)
            header("Referer", "${Workouts.activity(id)}/best-efforts")
            details.streams?.applyTo(this)
            post(ResultParser.request(id).toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) { ResultParser.best(body) }
    }

    override suspend fun lapData(details: Details): String {
        require(details.showLaps)
        val id = requireNotNull(details.workout.id)
        return Workouts.activityData("${Workouts.activity(id)}/lap_efforts", id, details.streams)
    }

    override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean): Profile? {
        val body = streams(item, headers)
        return withContext(Dispatchers.Default) {
            parseProfile(body, clockSeconds(item.stat("В движении")),
                clockSeconds(item.stat("Общее время")) ?: item.elapsedSeconds, keepStreams)
        }
    }

    suspend fun streams(item: Workout, headers: StreamHeaders?, types: List<String> = streamTypes(item)): String {
        val id = requireNotNull(item.id)
        val url = "${Workouts.activity(id)}/streams".toHttpUrl().newBuilder()
        for (stream in types) {
            url.addQueryParameter("stream_types[]", stream)
        }
        url.addQueryParameter("_", System.currentTimeMillis().toString())
        return Workouts.activityData(url.build().toString(), id, headers)
    }

    fun streamTypes(item: Workout) = buildList {
        addAll(listOf("resting", "altitude", "heartrate", "distance", "time", "watts", "temp", "cadence"))
        if (item.sport in listOf("Бег", "Трейл", "VirtualRun")) add("grade_adjusted_distance")
        // The site requests the estimate for rides without a power meter.
        if (item.sport in listOf("Велосипед", "Велотренажёр") || item.sport.endsWith("Ride")) add("watts_calc")
    }

    override suspend fun route(item: Workout, headers: StreamHeaders?): Route? {
        val body = streams(item, headers, listOf("latlng", "privacy"))
        return withContext(Dispatchers.Default) { Route.parse(body) }
    }

    // The exact start comes from the page, a segment effort or Flyby, in that order. Flyby is asked only
    // when the page has neither. Without any of them the times count from 1970-01-01.
    suspend fun activityGpx(page: Details): ActivityGpx {
        val id = requireNotNull(page.workout.id)
        val body = streams(page.workout, page.streams, listOf("latlng", "privacy", "time"))
        val times = withContext(Dispatchers.Default) { streamTimes(body) }
        val efforts = page.segments.mapNotNull { it.segment?.effort }
        val (start, clock) = page.start?.let { it to GpxClock.PAGE }
            ?: segmentStart(efforts, times)?.let { it to GpxClock.SEGMENT }
            ?: flybyStart(id)?.let { it to GpxClock.FLYBY }
            ?: (null to GpxClock.RELATIVE)
        return withContext(Dispatchers.Default) { activityTrack(body, start, clock) }
    }

    internal suspend fun flybyStart(id: String) = try {
        Workouts.flybyMatches(id).firstOrNull { it.id == id }?.start?.let(java.time.Instant::ofEpochSecond)
    } catch (e: CancellationException) {
        throw e
    } catch (e: LoginRequired) {
        throw e
    } catch (_: Exception) {
        null // Activities without GPS or with Flyby turned off have no match list.
    }

    // An attempt for the replay map: its own positions with seconds and meters since its start.
    suspend fun attemptPath(segmentId: String, reference: SegmentEffort, cached: Details?, mine: Boolean,
                            loaded: (Details) -> Unit = {}): AttemptPath {
        val page = cached?.takeIf { it.matchSegment(segmentId, reference) != null } ?: run {
            val id = Workouts.segmentActivity(reference)
            details(reference.workout(id, "Тренировка", mine))
        }
        Workouts.keepAvatar(page.workout)
        loaded(page)
        val range = requireNotNull(page.exportEffort(segmentId, reference)?.range)
        val body = streams(page.workout, page.streams, listOf("latlng", "privacy", "time", "distance"))
        return withContext(Dispatchers.Default) { attemptPath(body, range) }
    }

    suspend fun effortGpx(segmentId: String, reference: SegmentEffort, cached: Details? = null): GpxTrack {
        val page = cached?.takeIf { it.matchSegment(segmentId, reference) != null } ?: run {
            val id = Workouts.segmentActivity(reference)
            details(reference.workout(id, "Тренировка", false))
        }
        val effort = requireNotNull(page.exportEffort(segmentId, reference))
        val body = streams(page.workout, page.streams, listOf("latlng", "privacy", "time"))
        return withContext(Dispatchers.Default) { effortTrack(body, effort) }
    }
}
