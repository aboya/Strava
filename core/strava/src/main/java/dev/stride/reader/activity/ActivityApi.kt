package dev.stride.reader.activity

import dev.stride.reader.ActivityId
import dev.stride.reader.MarkupError
import dev.stride.reader.activityId
import dev.stride.reader.*
import dev.stride.reader.strava.R
import dev.stride.reader.upload.TrackUploadException
import dev.stride.reader.upload.TrackUploadParser
import dev.stride.reader.upload.TrackUploadRequests
import dev.stride.reader.upload.TrackUploadProgress
import dev.stride.reader.upload.UploadFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.asRequestBody

// Every request that returns data about activities: the feed, the training list, the calendar,
// the activity page, its measurements and the edit form. Each response that carries a fact about an
// activity passes it to ActivityStore here, so callers need not remember to.
// Transport, cookies and the HTTP clients stay in client.
class ActivityApi(
    private val client: StravaClient, private val facts: ActivityStore, private val avatars: Avatars,
    private val segments: SegmentApi, private val flyby: FlybyApi, private val settings: StravaSettingsApi
) : DetailRequests, WorkoutRequests, WorkoutEditRequests, TrackEditRequests, ManualWorkoutRequests, ReportRequests, TrackUploadRequests {
    companion object {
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

        fun streamTypes(item: Workout) = buildList {
            addAll(listOf("resting", "altitude", "heartrate", "distance", "time", "watts", "temp", "cadence"))
            if (item.kind?.running == true) add("grade_adjusted_distance")
            // The site requests the estimate for rides without a power meter.
            if (item.kind?.riding == true || item.sport.endsWith("Ride")) add("watts_calc")
        }
    }

    suspend fun feed(type: FeedType, cursor: Cursor? = null): Feed {
        val receipt = facts.request()
        // The first page is HTML, the continuation is JSON.
        val body = client.request(feedUrl(type, cursor)) { if (cursor != null) xhr("application/json") }
        val feed = withContext(Dispatchers.Default) {
            FeedParser.read(body, type, cursor?.athlete)
        }
        // The dashboard establishes the owner. Other tabs and continuations must agree before writing facts.
        val owner = facts.owner
        if ((type != FeedType.FOLLOWING || cursor != null) && owner != null && feed.athlete != owner) {
            throw MarkupError("feed", "owner")
        }
        facts.remember(receipt, feed.workouts)
        return feed
    }

    suspend fun activityHtml(id: String) = client.request(activityUrl(ActivityId(id)))

    override suspend fun details(item: Workout): ActivityPage {
        val receipt = facts.request()
        val html = activityHtml(requireNotNull(item.id))
        val page = withContext(Dispatchers.Default) { WorkoutHtml.details(html, item) }
        facts.rememberFacts(receipt, listOf(ActivityFacts(item.activityId.value, page.reportedRace)))
        return page
    }

    suspend fun trainingOptions(): TrainingOptions {
        val html = client.request(TRAINING) { header("Accept-Language", "en-US") }
        return withContext(Dispatchers.Default) { TrainingOptions.parse(html) }
    }

    suspend fun training(filter: TrainingFilter, searchId: String, page: Int): TrainingPage {
        val receipt = facts.request()
        val body = client.request(filter.url(searchId, page), client = HttpTransport.trophyHttp) {
            desktop().xhr(JS_ACCEPT).from(TRAINING)
        }
        val result = withContext(Dispatchers.Default) { TrainingPage.parse(body, page, filter) }
        if (result.skipped.isNotEmpty()) Debug.log("Тренировки: пропущено строк ${result.skipped.size}, " +
            result.skipped.joinToString { "${it.parser}: ${it.reason}" })
        facts.rememberFacts(receipt, result.stats.map { ActivityFacts(it.id, it.race) })
        return result
    }

    // The calendar page has no tags. Race marks come from facts.
    suspend fun calendar(year: Int): CalendarYear {
        require(year in 1990..2200)
        val html = client.request("$ORIGIN/athlete/calendar/$year")
        return withContext(Dispatchers.Default) { CalendarParser.parse(html, year) ?: throw MarkupError("calendar", "no trainingCalendar") }
    }

    override suspend fun editor(item: Workout): EditForm {
        val receipt = facts.request()
        require(item.mine)
        val id = item.activityId
        val html = client.request("${activityUrl(id)}/edit")
        val form = withContext(Dispatchers.Default) { WorkoutHtml.edit(html, id.value) }
        facts.rememberFacts(receipt, listOf(ActivityFacts(id.value, form.initial.race)))
        return form
    }

    override suspend fun save(item: Workout, form: EditForm, changes: Changes) {
        val receipt = facts.request()
        require(item.mine)
        val id = item.activityId
        val url = activityUrl(id)
        client.submit(url) {
            from("$url/edit", origin = true)
            post(form.body(changes))
        }.movedTo("activity.edit", "/activities/$id")
        facts.rememberFacts(receipt, listOf(ActivityFacts(id.value, changes.race)), confirmedEdit = true)
    }

    // The file is encoded only after the metadata response, which sets the size limit.
    suspend fun uploadMedia(item: Workout, form: EditForm, media: EditMedia, file: java.io.File,
                            encode: suspend (UploadTarget) -> Unit) {
        require(item.mine)
        val url = activityUrl(item.activityId)
        val json = media.metadata(requireNotNull(form.uploader).athlete)
        val response = client.request("$ORIGIN/photos/metadata") {
            xhr("application/json").from("$url/edit", origin = true)
            requireNotNull(form.headers).applyTo(this)
            putJson(json)
        }
        val target = UploadTarget.parse(response, media.type)
        encode(target)
        client.upload(target, file.asRequestBody(target.contentType))
    }

    suspend fun caption(photo: Photo, value: String) {
        val path = photo.captionPath()
        val source = photo.activityId?.let { activityUrl(ActivityId(it)) } ?: DASHBOARD
        val result = client.csrf.withActions { form ->
            client.request(ORIGIN + path) {
                form.read(this)
                from(source, origin = true)
                putJson(captionBody(value))
            }
        }
        check(result.isBlank())
    }

    suspend fun groupAthletes(activityId: ActivityId, headers: StreamHeaders?): List<CompanionAthlete> {
        val body = client.activityData("$ORIGIN/feed/activity/$activityId/group_athletes", activityId, headers)
        return withContext(Dispatchers.Default) { WorkoutHtml.parseGroupAthletes(body) }
    }

    override suspend fun bestEfforts(details: ActivityPage): List<ResultRow> {
        val id = details.workout.activityId
        val body = client.request("$ORIGIN/api/next/data/activities/best-efforts", client = HttpTransport.profileHttp) {
            desktop().xhr().from("${activityUrl(id)}/best-efforts", origin = true)
            details.streams?.applyTo(this)
            postJson(ResultParser.request(id.value))
        }
        return withContext(Dispatchers.Default) { ResultParser.best(body) }
    }

    override suspend fun lapData(details: ActivityPage): String {
        require(details.showLaps)
        val id = details.workout.activityId
        return client.activityData("${activityUrl(id)}/lap_efforts", id, details.streams)
    }

    override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean): Profile? {
        val body = streams(item, headers)
        return withContext(Dispatchers.Default) {
            parseProfile(body, item.stats.movingSeconds, item.stats.elapsedSeconds, keepStreams)
        }
    }

    suspend fun streams(item: Workout, headers: StreamHeaders?, types: List<String> = streamTypes(item)): String {
        val id = item.activityId
        val url = "${activityUrl(id)}/streams".toHttpUrl().newBuilder()
        for (stream in types) {
            url.addQueryParameter("stream_types[]", stream)
        }
        url.addQueryParameter("_", System.currentTimeMillis().toString())
        return client.activityData(url.build().toString(), id, headers)
    }

    override suspend fun route(item: Workout, headers: StreamHeaders?): Route? {
        val body = streams(item, headers, listOf("latlng", "privacy"))
        return withContext(Dispatchers.Default) { Route.parse(body) }
    }

    // The exact start comes from the page, a segment effort or Flyby, in that order. Flyby is asked only
    // when the page has neither. Without any of them the times count from 1970-01-01.
    /** The file the workout was uploaded with, as it is. Only the owner gets it. */
    suspend fun original(id: ActivityId): ByteArray =
        client.requestBytes("${activityUrl(id)}/export_original", HttpTransport.profileHttp) { desktop().from(activityUrl(id)) }

    override suspend fun activityGpx(page: ActivityPage): ActivityGpx {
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

    suspend fun flybyStart(id: String) = try {
        flyby.matches(id).firstOrNull { it.id == id }?.start?.let(java.time.Instant::ofEpochSecond)
    } catch (e: CancellationException) {
        throw e
    } catch (e: LoginRequired) {
        throw e
    } catch (_: Exception) {
        null // Activities without GPS or with Flyby turned off have no match list.
    }

    // An attempt for the replay map: its own positions with seconds and meters since its start.
    suspend fun attemptPath(segmentId: String, reference: SegmentEffort, cached: ActivityPage?, mine: Boolean,
                            loaded: (ActivityPage) -> Unit = {}): AttemptPath {
        val page = cached?.takeIf { it.matchSegment(segmentId, reference) != null } ?: run {
            val id = segments.effortActivity(reference)
            details(reference.workout(id, localized(R.string.site_workout), mine))
        }
        avatars.keep(page.workout)
        loaded(page)
        val range = requireNotNull(page.exportEffort(segmentId, reference)?.range)
        val body = streams(page.workout, page.streams, listOf("latlng", "privacy", "time", "distance"))
        return withContext(Dispatchers.Default) { attemptPath(body, range) }
    }

    suspend fun effortGpx(segmentId: String, reference: SegmentEffort, cached: ActivityPage? = null): GpxTrack {
        val page = cached?.takeIf { it.matchSegment(segmentId, reference) != null } ?: run {
            val id = segments.effortActivity(reference)
            details(reference.workout(id, localized(R.string.site_workout), false))
        }
        val effort = requireNotNull(page.exportEffort(segmentId, reference))
        val body = streams(page.workout, page.streams, listOf("latlng", "privacy", "time"))
        return withContext(Dispatchers.Default) { effortTrack(body, effort) }
    }

    suspend fun fetchUploadCsrf(): String {
        val html = client.request("$ORIGIN/upload/select") {
            from("$ORIGIN/upload/device")
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }
        return withContext(Dispatchers.Default) {
            TrackUploadParser.parseCsrfToken(html)
        } ?: throw TrackUploadException(localized(R.string.site_upload_csrf_missing))
    }

    override suspend fun startUpload(file: UploadFile): TrackUploadProgress {
        val csrf = fetchUploadCsrf()
        val body = TrackUploadParser.buildUploadBody(csrf, file)
        val response = client.request("$ORIGIN/upload/files", client = HttpTransport.uploadHttp) {
            xhr("text/plain, */*; q=0.01").from("$ORIGIN/upload/select", origin = true).csrf(csrf)
            post(body)
        }
        return withContext(Dispatchers.Default) { TrackUploadParser.parseUploadResponse(response) }
    }

    override suspend fun uploadProgress(id: String): TrackUploadProgress {
        val url = "$ORIGIN/upload/progress.json".toHttpUrl().newBuilder()
            .addQueryParameter("ids[]", id).build().toString()
        val response = client.request(url) {
            xhr("application/json, text/javascript, */*; q=0.01").from("$ORIGIN/upload/select")
        }
        return withContext(Dispatchers.Default) { TrackUploadParser.parseProgressResponse(response) }
    }

    suspend fun manualWorkoutHtml(): String = client.request("$ORIGIN/upload/manual") {
        desktop(english = true).from("$ORIGIN/upload/select")
        header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
    }

    override suspend fun manualWorkoutForm(): ManualWorkoutForm = coroutineScope {
        val visibility = async { optional("Видимость тренировок") { settings.activityVisibility() } }
        val html = manualWorkoutHtml()
        val form = withContext(Dispatchers.Default) { ManualWorkoutParser.parseForm(html) }
        form.copy(accountVisibility = visibility.await())
    }

    override suspend fun createManualWorkout(form: ManualWorkoutForm, draft: ManualWorkoutDraft): String {
        val body = form.buildBody(draft)
        val url = ORIGIN + form.actionPath
        if (dev.stride.reader.strava.BuildConfig.DEBUG) runCatching {
            val fields = (0 until body.size).joinToString { i -> "${body.name(i)}(len=${body.value(i).length})" }
            dev.stride.reader.Debug.log("manual POST ${form.actionPath}: $fields")
        }
        val answer = client.submit(url) {
            desktop().from("$ORIGIN/upload/manual", origin = true)
            header("Accept-Language", "en-US,en;q=0.9")
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            post(body)
        }
        if (answer is FormAnswer.Page) throw ManualWorkoutException(
            ManualWorkoutParser.parseFormError(answer.html)
                ?: localized(R.string.site_workout_not_created)
        )
        val target = answer.moved("activity.create") { ManualWorkoutParser.parseRedirectActivityId(it.encodedPath) != null }
        return requireNotNull(ManualWorkoutParser.parseRedirectActivityId(target.encodedPath))
    }

    private suspend fun activityCsrf(activityId: ActivityId): String {
        val html = client.request(activityUrl(activityId))
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseCsrfToken(html)
        } ?: error("Missing CSRF token")
    }

    override suspend fun swapElevationStream(activityId: ActivityId, fromSource: String, existingCsrf: String?) {
        val token = existingCsrf ?: activityCsrf(activityId)
        val url = "${activityUrl(activityId)}/swap_elevation_stream".toHttpUrl().newBuilder()
            .addQueryParameter("from_source", fromSource)
            .build()
            .toString()
        val body = FormBody.Builder()
            .add("authenticity_token", token)
            .add("_method", "put")
            .build()
        client.submit(url) {
            desktop().from(activityUrl(activityId), origin = true)
            post(body)
        }.movedTo("activity.elevation", "/activities/$activityId")
    }

    override suspend fun refreshAchievements(activityId: ActivityId, existingCsrf: String?) {
        val token = existingCsrf ?: activityCsrf(activityId)
        val url = "${activityUrl(activityId)}/refresh_achievements"
        val body = FormBody.Builder()
            .add("_method", "post")
            .add("authenticity_token", token)
            .build()
        client.submit(url) {
            desktop().from(activityUrl(activityId), origin = true)
            post(body)
        }.movedTo("activity.achievements", "/activities/$activityId")
    }

    override suspend fun deleteActivity(activityId: ActivityId, existingCsrf: String?) {
        val token = existingCsrf ?: activityCsrf(activityId)
        val url = activityUrl(activityId)
        val body = FormBody.Builder()
            .add("_method", "delete")
            .add("authenticity_token", token)
            .build()
        client.submit(url) {
            desktop().from(url, origin = true)
            post(body)
        }.movedTo("activity.delete", "/athlete/training")
    }

    override suspend fun loadMapVisibility(activityId: ActivityId): MapVisibilityData {
        val pageUrl = "${activityUrl(activityId)}/edit_map_visibility"
        val html = client.request(pageUrl)
        val csrf = withContext(Dispatchers.Default) {
            ActivityActionParser.parseCsrfToken(html)
        } ?: error("Missing CSRF token")
        val streamsUrl = "${activityUrl(activityId)}/streams".toHttpUrl().newBuilder()
            .addQueryParameter("stream_types[]", "distance")
            .addQueryParameter("stream_types[]", "privacy")
            .addQueryParameter("stream_types[]", "latlng")
            .build()
            .toString()
        val json = client.activityData(streamsUrl, activityId, StreamHeaders(csrf))
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseMapVisibility(csrf, json)
        }
    }

    override suspend fun saveMapVisibility(activityId: ActivityId, csrf: String, subStreams: List<IntRange>, length: Int) {
        val payload = ActivityActionParser.buildStreamPrivacyBody(subStreams, length)
        client.request("${activityUrl(activityId)}/stream_privacy") {
            xhr().from("${activityUrl(activityId)}/edit_map_visibility", origin = true).csrf(csrf)
            putJson(payload)
        }
    }

    override suspend fun loadTruncate(item: Workout): TruncateLoadData {
        val id = item.activityId
        val html = client.request("${activityUrl(id)}/truncate") {
            desktop().from(activityUrl(id))
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }
        val (token, csrf) = withContext(Dispatchers.Default) {
            val formToken = ActivityActionParser.parseTruncateToken(html) ?: error("Missing truncate token")
            val metaCsrf = ActivityActionParser.parseCsrfToken(html) ?: formToken
            formToken to metaCsrf
        }
        val json = streams(
            item,
            StreamHeaders(csrf),
            listOf("latlng", "time", "distance", "velocity_smooth", "altitude")
        )
        val parsed = withContext(Dispatchers.Default) {
            ActivityActionParser.parseEditorStreams(json)
        }
        return TruncateLoadData(token = token, csrf = csrf, streams = parsed)
    }

    override suspend fun truncateActivity(activityId: ActivityId, token: String, csrf: String, startIndex: Int, endIndex: Int) {
        val url = "${activityUrl(activityId)}/truncate"
        val body = FormBody.Builder()
            .add("authenticity_token", token)
            .add("start_index", startIndex.toString())
            .add("end_index", endIndex.toString())
            .build()
        // The dump has only a 200 while Strava works on the crop. A redirect back to the form is a refusal.
        val answer = client.submit(url) {
            desktop().from(url, origin = true)
            post(body)
        }
        if (answer is FormAnswer.Moved) answer.moved("activity.truncate") {
            it.pathSegments.take(2) == listOf("activities", activityId.value) && it.pathSegments.getOrNull(2) != "truncate"
        }
        val statusUrl = "$ORIGIN/activities/truncate_status".toHttpUrl().newBuilder()
            .addQueryParameter("activity_id", activityId.value)
            .build()
            .toString()
        repeat(30) {
            delay(500L)
            val statusJson = client.request(statusUrl) {
                xhr("application/json, text/javascript, */*; q=0.01").from(url).csrf(csrf)
            }
            val truncating = withContext(Dispatchers.Default) {
                ActivityActionParser.parseTruncateStatus(statusJson)
            }
            if (!truncating) return
        }
    }

    override suspend fun loadCreateSegment(item: Workout, existingCsrf: String?): CreateSegmentData {
        val id = item.activityId
        val csrf = existingCsrf ?: activityCsrf(id)
        val html = client.request("$ORIGIN/segments/new?id=$id")
        val initialRange = withContext(Dispatchers.Default) {
            ActivityActionParser.parseNewSegmentRange(html)
        }
        val athleteId = try {
            val athleteJson = client.request("$ORIGIN/frontend/athletes/current") {
                xhr("application/json")
            }
            withContext(Dispatchers.Default) { ActivityActionParser.parseCurrentAthleteId(athleteJson) }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val json = streams(
            item,
            StreamHeaders(csrf),
            listOf("latlng", "time", "distance", "velocity_smooth", "altitude", "heartrate")
        )
        val parsed = withContext(Dispatchers.Default) {
            ActivityActionParser.parseEditorStreams(json)
        }
        val last = (parsed.points.size - 1).coerceAtLeast(1)
        val start = (initialRange?.first ?: 0).coerceIn(0, last - 1)
        val end = (initialRange?.second ?: (last / 2).coerceAtLeast(start + 1)).coerceIn(start + 1, last)
        return CreateSegmentData(
            csrf = csrf,
            athleteId = athleteId,
            initialStartIndex = start,
            initialEndIndex = end,
            streams = parsed
        )
    }

    override suspend fun checkSegments(activityId: ActivityId, csrf: String, startIndex: Int, endIndex: Int): SegmentCheckResult {
        val payload = ActivityActionParser.buildCheckSegmentsBody(activityId.value, startIndex, endIndex)
        val response = client.request("$ORIGIN/api/next/data/segments/check-segments", client = HttpTransport.profileHttp) {
            desktop().xhr().from("$ORIGIN/segments/new?id=$activityId", origin = true).csrf(csrf)
            postJson(payload)
        }
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseCheckSegmentsResponse(response)
        }
    }

    override suspend fun createSegment(
        activityId: ActivityId,
        csrf: String,
        name: String,
        startIndex: Int,
        endIndex: Int,
        restrictedToAthleteId: String?
    ): String? {
        val payload = ActivityActionParser.buildCreateSegmentBody(
            activityId.value, name, startIndex, endIndex, restrictedToAthleteId
        )
        val response = client.request("$ORIGIN/api/next/data/segments/create-segment", client = HttpTransport.profileHttp) {
            desktop().xhr().from("$ORIGIN/segments/new?id=$activityId", origin = true).csrf(csrf)
            postJson(payload)
        }
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseCreateSegmentResponse(response)
        }
    }

    override suspend fun reportQuestions(activityId: ActivityId, csrfToken: String?): ReportPrompt {
        val csrf = csrfToken ?: FeedActions.fromPage(activityHtml(activityId.value))?.token
            ?: throw IllegalStateException("Missing CSRF token")
        val payload = ActivityReportParser.buildQuestionsBody(activityId.value)
        val response = client.request("$ORIGIN/api/next/data/reporting/report-questions", client = HttpTransport.profileHttp) {
            desktop(english = true).xhr().from(activityUrl(activityId), origin = true).csrf(csrf)
            postJson(payload)
        }
        return withContext(Dispatchers.Default) {
            ActivityReportParser.parseQuestions(response)
        }
    }

    override suspend fun createAbuseReport(activityId: ActivityId, responses: List<ReportAnswer>, csrfToken: String?) {
        val csrf = csrfToken ?: FeedActions.fromPage(activityHtml(activityId.value))?.token
            ?: throw IllegalStateException("Missing CSRF token")
        val payload = ActivityReportParser.buildSubmitBody(activityId.value, responses)
        val response = client.request("$ORIGIN/api/next/data/reporting/create-abuse-report", client = HttpTransport.profileHttp) {
            desktop(english = true).xhr().from(activityUrl(activityId), origin = true).csrf(csrf)
            postJson(payload)
        }
        withContext(Dispatchers.Default) {
            ActivityReportParser.parseSubmitResponse(response)
        }
    }
}
