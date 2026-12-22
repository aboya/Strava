package dev.stride.reader.activity

import dev.stride.reader.ActivityId
import dev.stride.reader.MarkupError
import dev.stride.reader.activityId
import dev.stride.reader.*
import dev.stride.reader.record.TrackUploadException
import dev.stride.reader.record.TrackUploadParser
import dev.stride.reader.record.TrackUploadResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.RequestBody.Companion.asRequestBody

// Every request that returns data about activities: the feed, the training list, the calendar,
// the activity page, its measurements and the edit form. Each response that carries a fact about an
// activity passes it to ActivityStore here, so callers need not remember to.
// Transport, cookies and the HTTP clients stay in StravaClient.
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

    suspend fun feed(type: FeedType, cursor: Cursor? = null): Feed {
        // The first page is HTML, the continuation is JSON.
        val body = StravaClient.request(feedUrl(type, cursor)) { if (cursor != null) xhr("application/json") }
        val feed = withContext(Dispatchers.Default) {
            FeedParser.read(body, type, cursor?.athlete)
        }
        ActivityStore.remember(feed.workouts)
        return feed
    }

    suspend fun activityHtml(id: String) = StravaClient.request(StravaClient.activity(ActivityId(id)))

    override suspend fun details(item: Workout): ActivityPage {
        val html = activityHtml(requireNotNull(item.id))
        val page = withContext(Dispatchers.Default) { WorkoutHtml.details(html, item) }
        ActivityStore.rememberFacts(listOf(ActivityFacts(item.activityId.value, page.reportedRace)))
        return page
    }

    suspend fun trainingOptions(): TrainingOptions {
        val html = StravaClient.request(TRAINING) { header("Accept-Language", "en-US") }
        return withContext(Dispatchers.Default) { TrainingOptions.parse(html) }
    }

    suspend fun training(filter: TrainingFilter, searchId: String, page: Int): TrainingPage {
        val body = StravaClient.request(filter.url(searchId, page), client = StravaClient.trophyHttp) {
            desktop().xhr(JS_ACCEPT).from(TRAINING)
        }
        val result = withContext(Dispatchers.Default) { TrainingPage.parse(body, page, filter) }
        if (result.skipped.isNotEmpty()) Debug.log("Тренировки: пропущено строк ${result.skipped.size}, " +
            result.skipped.joinToString { "${it.parser}: ${it.reason}" })
        ActivityStore.rememberFacts(result.stats.map { ActivityFacts(it.id, it.race) })
        return result
    }

    // The calendar page has no tags. Race marks come from ActivityStore.
    suspend fun calendar(year: Int): CalendarYear {
        require(year in 1990..2200)
        val html = StravaClient.request("$ORIGIN/athlete/calendar/$year")
        return withContext(Dispatchers.Default) { CalendarParser.parse(html, year) ?: throw MarkupError("calendar", "no trainingCalendar") }
    }

    suspend fun editor(item: Workout): EditForm {
        require(item.mine)
        val id = item.activityId
        val html = StravaClient.request("${StravaClient.activity(id)}/edit")
        val form = withContext(Dispatchers.Default) { WorkoutHtml.edit(html, id.value) }
        ActivityStore.rememberFacts(listOf(ActivityFacts(id.value, form.initial.race)))
        return form
    }

    suspend fun save(item: Workout, form: EditForm, changes: Changes) {
        require(item.mine)
        val id = item.activityId
        val url = StravaClient.activity(id)
        StravaClient.submit(url) {
            from("$url/edit", origin = true)
            post(form.body(changes))
        }.movedTo("activity.edit", "/activities/$id")
        ActivityStore.rememberFacts(listOf(ActivityFacts(id.value, changes.race)))
    }

    // The file is encoded only after the metadata response, which sets the size limit.
    suspend fun uploadMedia(item: Workout, form: EditForm, media: EditMedia, file: java.io.File,
                            encode: suspend (UploadTarget) -> Unit) {
        require(item.mine)
        val url = StravaClient.activity(item.activityId)
        val json = media.metadata(requireNotNull(form.uploader).athlete)
        val response = StravaClient.request("$ORIGIN/photos/metadata") {
            xhr("application/json").from("$url/edit", origin = true)
            requireNotNull(form.headers).applyTo(this)
            putJson(json)
        }
        val target = UploadTarget.parse(response, media.type)
        encode(target)
        StravaClient.upload(target, file.asRequestBody(target.contentType))
    }

    suspend fun caption(photo: Photo, value: String) {
        val path = photo.captionPath()
        val source = photo.activityId?.let { StravaClient.activity(ActivityId(it)) } ?: DASHBOARD
        val result = Csrf.withActions { form ->
            StravaClient.request(ORIGIN + path) {
                form.read(this)
                from(source, origin = true)
                putJson(captionBody(value))
            }
        }
        check(result.isBlank())
    }

    suspend fun groupAthletes(activityId: ActivityId, headers: StreamHeaders?): List<CompanionAthlete> {
        val body = StravaClient.activityData("$ORIGIN/feed/activity/$activityId/group_athletes", activityId, headers)
        return withContext(Dispatchers.Default) { WorkoutHtml.parseGroupAthletes(body) }
    }

    override suspend fun bestEfforts(details: ActivityPage): List<ResultRow> {
        val id = details.workout.activityId
        val body = StravaClient.request("$ORIGIN/api/next/data/activities/best-efforts", client = StravaClient.profileHttp) {
            desktop().xhr().from("${StravaClient.activity(id)}/best-efforts", origin = true)
            details.streams?.applyTo(this)
            postJson(ResultParser.request(id.value))
        }
        return withContext(Dispatchers.Default) { ResultParser.best(body) }
    }

    override suspend fun lapData(details: ActivityPage): String {
        require(details.showLaps)
        val id = details.workout.activityId
        return StravaClient.activityData("${StravaClient.activity(id)}/lap_efforts", id, details.streams)
    }

    override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean): Profile? {
        val body = streams(item, headers)
        return withContext(Dispatchers.Default) {
            parseProfile(body, item.stats.movingSeconds, item.stats.elapsedSeconds, keepStreams)
        }
    }

    suspend fun streams(item: Workout, headers: StreamHeaders?, types: List<String> = streamTypes(item)): String {
        val id = item.activityId
        val url = "${StravaClient.activity(id)}/streams".toHttpUrl().newBuilder()
        for (stream in types) {
            url.addQueryParameter("stream_types[]", stream)
        }
        url.addQueryParameter("_", System.currentTimeMillis().toString())
        return StravaClient.activityData(url.build().toString(), id, headers)
    }

    fun streamTypes(item: Workout) = buildList {
        addAll(listOf("resting", "altitude", "heartrate", "distance", "time", "watts", "temp", "cadence"))
        if (item.kind?.running == true) add("grade_adjusted_distance")
        // The site requests the estimate for rides without a power meter.
        if (item.kind?.riding == true || item.sport.endsWith("Ride")) add("watts_calc")
    }

    override suspend fun route(item: Workout, headers: StreamHeaders?): Route? {
        val body = streams(item, headers, listOf("latlng", "privacy"))
        return withContext(Dispatchers.Default) { Route.parse(body) }
    }

    // The exact start comes from the page, a segment effort or Flyby, in that order. Flyby is asked only
    // when the page has neither. Without any of them the times count from 1970-01-01.
    suspend fun activityGpx(page: ActivityPage): ActivityGpx {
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
        FlybyApi.matches(id).firstOrNull { it.id == id }?.start?.let(java.time.Instant::ofEpochSecond)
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
            val id = SegmentApi.effortActivity(reference)
            details(reference.workout(id, "Тренировка", mine))
        }
        Images.keepAvatar(page.workout)
        loaded(page)
        val range = requireNotNull(page.exportEffort(segmentId, reference)?.range)
        val body = streams(page.workout, page.streams, listOf("latlng", "privacy", "time", "distance"))
        return withContext(Dispatchers.Default) { attemptPath(body, range) }
    }

    suspend fun effortGpx(segmentId: String, reference: SegmentEffort, cached: ActivityPage? = null): GpxTrack {
        val page = cached?.takeIf { it.matchSegment(segmentId, reference) != null } ?: run {
            val id = SegmentApi.effortActivity(reference)
            details(reference.workout(id, "Тренировка", false))
        }
        val effort = requireNotNull(page.exportEffort(segmentId, reference))
        val body = streams(page.workout, page.streams, listOf("latlng", "privacy", "time"))
        return withContext(Dispatchers.Default) { effortTrack(body, effort) }
    }

    suspend fun fetchUploadCsrf(): String {
        val html = StravaClient.request("$ORIGIN/upload/select") {
            from("$ORIGIN/upload/device")
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }
        return withContext(Dispatchers.Default) {
            TrackUploadParser.parseCsrfToken(html)
        } ?: throw TrackUploadException("Не удалось получить CSRF-токен для загрузки")
    }

    suspend fun uploadFitTrack(
        fileName: String,
        bytes: ByteArray,
        onProgress: (Int, String) -> Unit = { _, _ -> }
    ): TrackUploadResult {
        if (bytes.isEmpty()) throw TrackUploadException("Файл трека пустой")
        val csrf = fetchUploadCsrf()
        val body = TrackUploadParser.buildUploadBody(csrf, fileName, bytes)
        val uploadResponse = StravaClient.request("$ORIGIN/upload/files", client = HttpTransport.uploadHttp) {
            xhr("text/plain, */*; q=0.01").from("$ORIGIN/upload/select", origin = true).csrf(csrf)
            post(body)
        }
        val initial = withContext(Dispatchers.Default) {
            TrackUploadParser.parseUploadResponse(uploadResponse)
        }
        onProgress(initial.progress, initial.workflow)
        if (initial.workflow == "error" || initial.workflow == "empty" || initial.error != null) {
            throw TrackUploadException(TrackUploadParser.formatFailure(initial))
        }
        if (initial.workflow == "success" && initial.activity != null) {
            return initial.activity
        }

        val progressUrl = "$ORIGIN/upload/progress.json".toHttpUrl().newBuilder()
            .addQueryParameter("ids[]", initial.uploadId)
            .build()
            .toString()

        repeat(45) {
            delay(1000L)
            val progressBody = StravaClient.request(progressUrl) {
                xhr("application/json, text/javascript, */*; q=0.01").from("$ORIGIN/upload/select")
            }
            val entry = withContext(Dispatchers.Default) {
                TrackUploadParser.parseProgressResponse(progressBody)
            }
            onProgress(entry.progress, entry.workflow)
            if (entry.workflow == "success" && entry.activity != null) {
                return entry.activity
            }
            if (entry.workflow == "error" || entry.workflow == "empty") {
                throw TrackUploadException(TrackUploadParser.formatFailure(entry))
            }
        }
        throw TrackUploadException("Превышено время ожидания обработки трека")
    }

    suspend fun manualWorkoutHtml(): String = StravaClient.request("$ORIGIN/upload/manual") {
        desktop(english = true).from("$ORIGIN/upload/select")
        header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
    }

    suspend fun manualWorkoutForm(): ManualWorkoutForm {
        val html = manualWorkoutHtml()
        return withContext(Dispatchers.Default) {
            ManualWorkoutParser.parseForm(html)
        }
    }

    suspend fun createManualWorkout(form: ManualWorkoutForm, draft: ManualWorkoutDraft): String {
        val body = form.buildBody(draft)
        val url = ORIGIN + form.actionPath
        runCatching {
            val fields = (0 until body.size).joinToString { i -> "${body.name(i)}(len=${body.value(i).length})" }
            dev.stride.reader.Debug.log("manual POST ${form.actionPath}: $fields")
        }
        val answer = StravaClient.submit(url) {
            desktop().from("$ORIGIN/upload/manual", origin = true)
            header("Accept-Language", "en-US,en;q=0.9")
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            post(body)
        }
        if (answer is FormAnswer.Page) throw ManualWorkoutException(
            ManualWorkoutParser.parseFormError(answer.html)
                ?: "Strava не создала тренировку. Проверьте введённые данные."
        )
        val target = answer.moved("activity.create") { ManualWorkoutParser.parseRedirectActivityId(it.encodedPath) != null }
        return requireNotNull(ManualWorkoutParser.parseRedirectActivityId(target.encodedPath))
    }

    private suspend fun activityCsrf(activityId: ActivityId): String {
        val html = StravaClient.request(StravaClient.activity(activityId))
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseCsrfToken(html)
        } ?: error("Missing CSRF token")
    }

    suspend fun swapElevationStream(activityId: ActivityId, fromSource: String, existingCsrf: String? = null) {
        val token = existingCsrf ?: activityCsrf(activityId)
        val url = "${StravaClient.activity(activityId)}/swap_elevation_stream".toHttpUrl().newBuilder()
            .addQueryParameter("from_source", fromSource)
            .build()
            .toString()
        val body = FormBody.Builder()
            .add("authenticity_token", token)
            .add("_method", "put")
            .build()
        StravaClient.submit(url) {
            desktop().from(StravaClient.activity(activityId), origin = true)
            post(body)
        }.movedTo("activity.elevation", "/activities/$activityId")
    }

    suspend fun refreshAchievements(activityId: ActivityId, existingCsrf: String? = null) {
        val token = existingCsrf ?: activityCsrf(activityId)
        val url = "${StravaClient.activity(activityId)}/refresh_achievements"
        val body = FormBody.Builder()
            .add("_method", "post")
            .add("authenticity_token", token)
            .build()
        StravaClient.submit(url) {
            desktop().from(StravaClient.activity(activityId), origin = true)
            post(body)
        }.movedTo("activity.achievements", "/activities/$activityId")
    }

    suspend fun deleteActivity(activityId: ActivityId, existingCsrf: String? = null) {
        val token = existingCsrf ?: activityCsrf(activityId)
        val url = StravaClient.activity(activityId)
        val body = FormBody.Builder()
            .add("_method", "delete")
            .add("authenticity_token", token)
            .build()
        StravaClient.submit(url) {
            desktop().from(url, origin = true)
            post(body)
        }.movedTo("activity.delete", "/athlete/training")
    }

    suspend fun loadMapVisibility(activityId: ActivityId): MapVisibilityData {
        val pageUrl = "${StravaClient.activity(activityId)}/edit_map_visibility"
        val html = StravaClient.request(pageUrl)
        val csrf = withContext(Dispatchers.Default) {
            ActivityActionParser.parseCsrfToken(html)
        } ?: error("Missing CSRF token")
        val streamsUrl = "${StravaClient.activity(activityId)}/streams".toHttpUrl().newBuilder()
            .addQueryParameter("stream_types[]", "distance")
            .addQueryParameter("stream_types[]", "privacy")
            .addQueryParameter("stream_types[]", "latlng")
            .build()
            .toString()
        val json = StravaClient.activityData(streamsUrl, activityId, StreamHeaders(csrf))
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseMapVisibility(csrf, json)
        }
    }

    suspend fun saveMapVisibility(activityId: ActivityId, csrf: String, subStreams: List<IntRange>, length: Int) {
        val payload = ActivityActionParser.buildStreamPrivacyBody(subStreams, length)
        StravaClient.request("${StravaClient.activity(activityId)}/stream_privacy") {
            xhr().from("${StravaClient.activity(activityId)}/edit_map_visibility", origin = true).csrf(csrf)
            putJson(payload)
        }
    }

    suspend fun loadTruncate(item: Workout): TruncateLoadData {
        val id = item.activityId
        val html = StravaClient.request("${StravaClient.activity(id)}/truncate") {
            desktop().from(StravaClient.activity(id))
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

    suspend fun truncateActivity(activityId: ActivityId, token: String, csrf: String, startIndex: Int, endIndex: Int) {
        val url = "${StravaClient.activity(activityId)}/truncate"
        val body = FormBody.Builder()
            .add("authenticity_token", token)
            .add("start_index", startIndex.toString())
            .add("end_index", endIndex.toString())
            .build()
        // The dump has only a 200 while Strava works on the crop. A redirect back to the form is a refusal.
        val answer = StravaClient.submit(url) {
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
            val statusJson = StravaClient.request(statusUrl) {
                xhr("application/json, text/javascript, */*; q=0.01").from(url).csrf(csrf)
            }
            val truncating = withContext(Dispatchers.Default) {
                ActivityActionParser.parseTruncateStatus(statusJson)
            }
            if (!truncating) return
        }
    }

    suspend fun loadCreateSegment(item: Workout, existingCsrf: String? = null): CreateSegmentData {
        val id = item.activityId
        val csrf = existingCsrf ?: activityCsrf(id)
        val html = StravaClient.request("$ORIGIN/segments/new?id=$id")
        val initialRange = withContext(Dispatchers.Default) {
            ActivityActionParser.parseNewSegmentRange(html)
        }
        val athleteId = try {
            val athleteJson = StravaClient.request("$ORIGIN/frontend/athletes/current") {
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

    suspend fun checkSegments(activityId: ActivityId, csrf: String, startIndex: Int, endIndex: Int): SegmentCheckResult {
        val payload = ActivityActionParser.buildCheckSegmentsBody(activityId.value, startIndex, endIndex)
        val response = StravaClient.request("$ORIGIN/api/next/data/segments/check-segments", client = StravaClient.profileHttp) {
            desktop().xhr().from("$ORIGIN/segments/new?id=$activityId", origin = true).csrf(csrf)
            postJson(payload)
        }
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseCheckSegmentsResponse(response)
        }
    }

    suspend fun createSegment(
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
        val response = StravaClient.request("$ORIGIN/api/next/data/segments/create-segment", client = StravaClient.profileHttp) {
            desktop().xhr().from("$ORIGIN/segments/new?id=$activityId", origin = true).csrf(csrf)
            postJson(payload)
        }
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseCreateSegmentResponse(response)
        }
    }

    suspend fun reportQuestions(activityId: ActivityId, csrfToken: String? = null): ReportPrompt {
        val csrf = csrfToken ?: FeedActions.fromPage(activityHtml(activityId.value))?.token
            ?: throw IllegalStateException("Missing CSRF token")
        val payload = ActivityReportParser.buildQuestionsBody(activityId.value)
        val response = StravaClient.request("$ORIGIN/api/next/data/reporting/report-questions", client = StravaClient.profileHttp) {
            desktop(english = true).xhr().from(StravaClient.activity(activityId), origin = true).csrf(csrf)
            postJson(payload)
        }
        return withContext(Dispatchers.Default) {
            ActivityReportParser.parseQuestions(response)
        }
    }

    suspend fun createAbuseReport(activityId: ActivityId, responses: List<ReportAnswer>, csrfToken: String? = null) {
        val csrf = csrfToken ?: FeedActions.fromPage(activityHtml(activityId.value))?.token
            ?: throw IllegalStateException("Missing CSRF token")
        val payload = ActivityReportParser.buildSubmitBody(activityId.value, responses)
        val response = StravaClient.request("$ORIGIN/api/next/data/reporting/create-abuse-report", client = StravaClient.profileHttp) {
            desktop(english = true).xhr().from(StravaClient.activity(activityId), origin = true).csrf(csrf)
            postJson(payload)
        }
        withContext(Dispatchers.Default) {
            ActivityReportParser.parseSubmitResponse(response)
        }
    }
}
