package dev.stride.reader.activity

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

    suspend fun fetchUploadCsrf(): String {
        val html = Workouts.request("$ORIGIN/upload/select") {
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("Referer", "$ORIGIN/upload/device")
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
        val uploadResponse = Workouts.request("$ORIGIN/upload/files", client = HttpTransport.uploadHttp) {
            header("Accept", "text/plain, */*; q=0.01")
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/upload/select")
            header("X-CSRF-Token", csrf)
            header("X-Requested-With", "XMLHttpRequest")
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
            val progressBody = Workouts.request(progressUrl) {
                header("Accept", "application/json, text/javascript, */*; q=0.01")
                header("Referer", "$ORIGIN/upload/select")
                header("X-Requested-With", "XMLHttpRequest")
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

    suspend fun manualWorkoutHtml(): String = Workouts.request("$ORIGIN/upload/manual") {
        header("User-Agent", RecaptchaMinter.DESKTOP_UA)
        header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        header("Accept-Language", "en-US")
        header("Referer", "$ORIGIN/upload/select")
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
        val response = Workouts.request(url, activityRedirect = true) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("Accept-Language", "en-US,en;q=0.9")
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/upload/manual")
            post(body)
        }
        return ManualWorkoutParser.parseRedirectActivityId(response)
            ?: throw ManualWorkoutException(
                ManualWorkoutParser.parseFormError(response)
                    ?: "Strava не создала тренировку. Проверьте введённые данные."
            )
    }

    private suspend fun activityCsrf(activityId: String): String {
        val html = Workouts.request(Workouts.activity(activityId))
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseCsrfToken(html)
        } ?: error("Missing CSRF token")
    }

    suspend fun swapElevationStream(activityId: String, fromSource: String, existingCsrf: String? = null) {
        val token = existingCsrf ?: activityCsrf(activityId)
        val url = "${Workouts.activity(activityId)}/swap_elevation_stream".toHttpUrl().newBuilder()
            .addQueryParameter("from_source", fromSource)
            .build()
            .toString()
        val body = FormBody.Builder()
            .add("authenticity_token", token)
            .add("_method", "put")
            .build()
        Workouts.request(url, activityRedirect = true) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Origin", ORIGIN)
            header("Referer", Workouts.activity(activityId))
            post(body)
        }
    }

    suspend fun refreshAchievements(activityId: String, existingCsrf: String? = null) {
        val token = existingCsrf ?: activityCsrf(activityId)
        val url = "${Workouts.activity(activityId)}/refresh_achievements"
        val body = FormBody.Builder()
            .add("_method", "post")
            .add("authenticity_token", token)
            .build()
        Workouts.request(url, activityRedirect = true) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Origin", ORIGIN)
            header("Referer", Workouts.activity(activityId))
            post(body)
        }
    }

    suspend fun deleteActivity(activityId: String, existingCsrf: String? = null) {
        val token = existingCsrf ?: activityCsrf(activityId)
        val url = Workouts.activity(activityId)
        val body = FormBody.Builder()
            .add("_method", "delete")
            .add("authenticity_token", token)
            .build()
        Workouts.request(url, activityRedirect = true) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Origin", ORIGIN)
            header("Referer", url)
            post(body)
        }
    }

    suspend fun loadMapVisibility(activityId: String): MapVisibilityData {
        val pageUrl = "${Workouts.activity(activityId)}/edit_map_visibility"
        val html = Workouts.request(pageUrl)
        val csrf = withContext(Dispatchers.Default) {
            ActivityActionParser.parseCsrfToken(html)
        } ?: error("Missing CSRF token")
        val streamsUrl = "${Workouts.activity(activityId)}/streams".toHttpUrl().newBuilder()
            .addQueryParameter("stream_types[]", "distance")
            .addQueryParameter("stream_types[]", "privacy")
            .addQueryParameter("stream_types[]", "latlng")
            .build()
            .toString()
        val json = Workouts.activityData(streamsUrl, activityId, StreamHeaders(csrf))
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseMapVisibility(csrf, json)
        }
    }

    suspend fun saveMapVisibility(activityId: String, csrf: String, subStreams: List<IntRange>, length: Int) {
        val payload = ActivityActionParser.buildStreamPrivacyBody(subStreams, length)
        Workouts.request("${Workouts.activity(activityId)}/stream_privacy") {
            header("Accept", "application/json, text/plain, */*")
            header("Origin", ORIGIN)
            header("Referer", "${Workouts.activity(activityId)}/edit_map_visibility")
            header("X-CSRF-Token", csrf)
            header("X-Requested-With", "XMLHttpRequest")
            put(payload.toRequestBody("application/json".toMediaType()))
        }
    }

    suspend fun loadTruncate(item: Workout): TruncateLoadData {
        val id = requireNotNull(item.id)
        val html = Workouts.request("${Workouts.activity(id)}/truncate") {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            header("Referer", Workouts.activity(id))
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

    suspend fun truncateActivity(activityId: String, token: String, csrf: String, startIndex: Int, endIndex: Int) {
        val url = "${Workouts.activity(activityId)}/truncate"
        val body = FormBody.Builder()
            .add("authenticity_token", token)
            .add("start_index", startIndex.toString())
            .add("end_index", endIndex.toString())
            .build()
        Workouts.request(url, activityRedirect = true) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Origin", ORIGIN)
            header("Referer", url)
            post(body)
        }
        val statusUrl = "$ORIGIN/activities/truncate_status".toHttpUrl().newBuilder()
            .addQueryParameter("activity_id", activityId)
            .build()
            .toString()
        repeat(30) {
            delay(500L)
            val statusJson = Workouts.request(statusUrl) {
                header("Accept", "application/json, text/javascript, */*; q=0.01")
                header("Referer", url)
                header("X-CSRF-Token", csrf)
                header("X-Requested-With", "XMLHttpRequest")
            }
            val truncating = withContext(Dispatchers.Default) {
                ActivityActionParser.parseTruncateStatus(statusJson)
            }
            if (!truncating) return
        }
    }

    suspend fun loadCreateSegment(item: Workout, existingCsrf: String? = null): CreateSegmentData {
        val id = requireNotNull(item.id)
        val csrf = existingCsrf ?: activityCsrf(id)
        val html = Workouts.request("$ORIGIN/segments/new?id=$id")
        val initialRange = withContext(Dispatchers.Default) {
            ActivityActionParser.parseNewSegmentRange(html)
        }
        val athleteId = try {
            val athleteJson = Workouts.request("$ORIGIN/frontend/athletes/current") {
                header("Accept", "application/json")
                header("X-Requested-With", "XMLHttpRequest")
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

    suspend fun checkSegments(activityId: String, csrf: String, startIndex: Int, endIndex: Int): SegmentCheckResult {
        val payload = ActivityActionParser.buildCheckSegmentsBody(activityId, startIndex, endIndex)
        val response = Workouts.request("$ORIGIN/api/next/data/segments/check-segments", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/segments/new?id=$activityId")
            header("X-CSRF-Token", csrf)
            header("X-Requested-With", "XMLHttpRequest")
            post(payload.toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseCheckSegmentsResponse(response)
        }
    }

    suspend fun createSegment(
        activityId: String,
        csrf: String,
        name: String,
        startIndex: Int,
        endIndex: Int,
        restrictedToAthleteId: String?
    ): String? {
        val payload = ActivityActionParser.buildCreateSegmentBody(
            activityId, name, startIndex, endIndex, restrictedToAthleteId
        )
        val response = Workouts.request("$ORIGIN/api/next/data/segments/create-segment", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("Origin", ORIGIN)
            header("Referer", "$ORIGIN/segments/new?id=$activityId")
            header("X-CSRF-Token", csrf)
            header("X-Requested-With", "XMLHttpRequest")
            post(payload.toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) {
            ActivityActionParser.parseCreateSegmentResponse(response)
        }
    }

    suspend fun reportQuestions(activityId: String, csrfToken: String? = null): ReportPrompt {
        val csrf = csrfToken ?: FeedActions.fromPage(activityHtml(activityId))?.token
            ?: throw IllegalStateException("Missing CSRF token")
        val payload = ActivityReportParser.buildQuestionsBody(activityId)
        val response = Workouts.request("$ORIGIN/api/next/data/reporting/report-questions", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("Accept-Language", "en-US")
            header("Origin", ORIGIN)
            header("Referer", Workouts.activity(activityId))
            header("X-CSRF-Token", csrf)
            header("X-Requested-With", "XMLHttpRequest")
            post(payload.toRequestBody("application/json".toMediaType()))
        }
        return withContext(Dispatchers.Default) {
            ActivityReportParser.parseQuestions(response)
        }
    }

    suspend fun createAbuseReport(activityId: String, responses: List<ReportAnswer>, csrfToken: String? = null) {
        val csrf = csrfToken ?: FeedActions.fromPage(activityHtml(activityId))?.token
            ?: throw IllegalStateException("Missing CSRF token")
        val payload = ActivityReportParser.buildSubmitBody(activityId, responses)
        val response = Workouts.request("$ORIGIN/api/next/data/reporting/create-abuse-report", client = Workouts.profileHttp) {
            header("User-Agent", RecaptchaMinter.DESKTOP_UA)
            header("Accept", "application/json, text/plain, */*")
            header("Accept-Language", "en-US")
            header("Origin", ORIGIN)
            header("Referer", Workouts.activity(activityId))
            header("X-CSRF-Token", csrf)
            header("X-Requested-With", "XMLHttpRequest")
            post(payload.toRequestBody("application/json".toMediaType()))
        }
        withContext(Dispatchers.Default) {
            ActivityReportParser.parseSubmitResponse(response)
        }
    }
}
