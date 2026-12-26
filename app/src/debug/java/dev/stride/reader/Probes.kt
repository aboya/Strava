package dev.stride.reader

import dev.stride.reader.record.StadiumLane
import androidx.compose.animation.core.TargetBasedAnimation
import androidx.compose.animation.core.VectorConverter
import com.google.gson.JsonParser
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.activity.ActivityRecord
import dev.stride.reader.activity.ManualWorkoutDraft
import dev.stride.reader.activity.ManualWorkoutForm
import dev.stride.reader.activity.ReportPrompt
import dev.stride.reader.athlete.commentHeartPulse
import dev.stride.reader.athlete.filterMentionMatches
import dev.stride.reader.challenge.ChallengeBoardState
import dev.stride.reader.club.ClubState
import dev.stride.reader.club.ClubsState
import dev.stride.reader.club.sorted
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.feed.loadFeedSince
import dev.stride.reader.map.MapBrowser
import dev.stride.reader.map.MapPopupRequests
import dev.stride.reader.map.MapPopupState
import dev.stride.reader.map.MapViewState
import dev.stride.reader.segment.withPersonalResult
import dev.stride.reader.settings.AccountSettingsState
import dev.stride.reader.settings.GearState
import dev.stride.reader.training.TrainingResults
import dev.stride.reader.training.family
import dev.stride.reader.training.journalNote
import dev.stride.reader.workout.Channel
import dev.stride.reader.workout.Curve
import dev.stride.reader.workout.DETAIL_MAP_HEIGHT
import dev.stride.reader.workout.DETAIL_PROGRESS_HEIGHT
import dev.stride.reader.workout.DetailLoad
import dev.stride.reader.workout.chartViews
import dev.stride.reader.workout.efforts
import dev.stride.reader.workout.hasMapPreview
import dev.stride.reader.workout.mcpBackdrops
import dev.stride.reader.workout.points
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

internal class BadProbe(val field: String) : Exception()
internal var probeAppContext: android.content.Context? = null
// The same session as the open screens have.
internal val probeAccount get() = AppGraph.of(requireNotNull(probeAppContext)).account

private fun Failure?.orLogin() = also { if (it?.kind == FailureKind.LOGIN) throw LoginRequired() }

private const val PAGE_SIZE = 200

// How an activity page is built when its parser refuses it: tags, components and JSON keys, no texts.
private fun pageShape(html: String): Map<String, Any?> {
    val page = org.jsoup.Jsoup.parse(html)
    fun shape(value: com.google.gson.JsonElement?, depth: Int): Any? = when {
        value == null || value.isJsonNull -> "null"
        value.isJsonObject -> if (depth == 0) "object" else value.asJsonObject.entrySet().take(60).associate { it.key to shape(it.value, depth - 1) }
        value.isJsonArray -> listOf(value.asJsonArray.size(), shape(value.asJsonArray.firstOrNull(), depth - 1))
        value.asJsonPrimitive.isString -> "text"
        value.asJsonPrimitive.isBoolean -> value.asBoolean
        else -> "number"
    }
    return mapOf("bytes" to html.length, "summary" to page.select(".activity-summary").size, "name" to page.select(".activity-name").size,
        "canonical" to page.selectFirst("link[rel=canonical]")?.attr("href")?.replace(Regex("[0-9]+"), "N")?.takeIf { it.length < 80 },
        "body" to page.body().let { it.id() + "." + it.className() },
        "headings" to page.select("h1,h2").map { it.tagName() + "." + it.className() }.take(20),
        "components" to page.select("[data-react-class]").map { it.attr("data-react-class") }.distinct(),
        "blocks" to page.select("body [id]").map { it.tagName() + "#" + it.id().replace(Regex("[0-9]+"), "N") }.distinct().take(40),
        "next" to page.selectFirst("script#__NEXT_DATA__")?.data()?.let { shape(JsonParser.parseString(it), 6) })
}

// The first pages of the list of workouts with the same state and texts as the screen, no names.
private suspend fun trainingProbe(pages: Int): Map<String, Any?> {
    if (pages > 10) throw BadProbe("offset")
    val results = TrainingResults(TrainingFilter())
    repeat(pages + 1) { results.more(probeAccount.activities::training) }
    return mapOf("total" to results.total, "loaded" to results.rows.size, "more" to (results.next != null), "error" to results.error,
        "rows" to results.rows.mapIndexed { i, workout ->
            mapOf("id" to workout.id, "date" to results.date(workout)?.toString(), "monthStart" to results.monthStart(i)?.toString(),
                "sport" to workout.kind?.family?.name?.lowercase(), "race" to workout.race, "distance" to workout.stat(MetricLabel.DISTANCE),
                "seconds" to workout.stats.movingSeconds, "note" to journalNote(workout).takeIf { it != workout.sport })
        }.take(PAGE_SIZE))
}

internal suspend fun probe(arg: (String) -> String?): Map<String, Any?> {
    fun id(key: String) = arg(key)?.takeIf(flybyId::matches) ?: throw BadProbe(key)
    fun offset() = arg("offset")?.let { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw BadProbe("offset") } ?: 0
    if (arg("cmd") == "refactor") {
        val app = requireNotNull(probeAppContext)
        return when (arg("source")) {
            null -> refactorProbe(app.cacheDir) + ("launchBackground" to launchBackground(app))
            "storage" -> fitStorageProbe(app)
            else -> throw BadProbe("source")
        }
    }
    if (arg("cmd") == "week") {
        val sports = arg("sports")?.split(",")?.map { key ->
            WeekSport.entries.find { it.name.lowercase() == key } ?: throw BadProbe("sports")
        }?.toSet().orEmpty()
        val start = offset()
        val window = WeekWindow(ZonedDateTime.now())
        val cutoff = mineCutoffSeconds(window.now)
        return coroutineScope {
            val history = async { weekHistory(window, probeAccount.activities::training) }
            val mine = async {
                val first = probeAccount.activities.feed(FeedType.MINE)
                val (full, extra) = loadFeedSince(FeedType.MINE, first, cutoff, load = probeAccount.activities::feed)
                full to (1 + extra)
            }
            val (feed, pages) = mine.await()
            weekReport(window, history.await(), sports, start, feed.athleteStats, feed, pages)
        }
    }
    if (arg("cmd") == "segments") return segmentListProbe(arg("tab"), offset(), arg("tracks"))
    if (arg("cmd") == "routes") return routeListProbe(arg("sports"), offset(), arg("query"))
    if (arg("cmd") == "clubs") {
        val query = arg("query")?.let { hex ->
            String(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray())
        }
        val sport = arg("sports")?.let { code ->
            ClubSport.entries.firstOrNull { it.code.equals(code, ignoreCase = true) }
                ?: throw BadProbe("sports")
        } ?: ClubSport.ALL
        return clubsProbe(query, sport)
    }
    if (arg("cmd") == "sports") {
        val favorites = AppGraph.of(requireNotNull(probeAppContext)).sports
        val filter = probeAccount.activities.trainingOptions().sports.keys.toList()
        val edit = arg("id")?.let { probeAccount.activities.editor(Workout.ref(id("id"), mine = true)) }
        return mapOf("favorites" to favorites.codes.sorted(), "filterTotal" to filter.size, "filter" to favorites.of(filter),
            "editTotal" to edit?.sports?.size, "edit" to edit?.let { favorites.of(it.sports, it.initial.sport) })
    }
    if (arg("cmd") == "training") return trainingProbe(offset())
    if (arg("cmd") == "notifications") return notificationsProbe(offset())
    if (arg("cmd") == "comments" && arg("id") == null) return commentHeartReport()
    if (arg("cmd") == "feed") {
        val type = when (arg("source")) {
            null, "following" -> FeedType.FOLLOWING
            "mine" -> FeedType.MINE
            else -> throw BadProbe("source")
        }
        return feedProbe(type, offset())
    }
    if (arg("cmd") == "mentions") {
        val parentId = arg("id")?.let {
            it.takeIf(flybyId::matches) ?: throw BadProbe("id")
        }
        val parentType = if (parentId != null) "activity" else null
        val query = arg("query")?.let { hex ->
            String(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), Charsets.UTF_8)
        }
        return mentionsReport(probeAccount.clubs.mentionableEntities(parentType, parentId), parentType, parentId, query, offset())
    }
    if (arg("cmd") == "record") return recordProbe(requireNotNull(probeAppContext))
    if (arg("cmd") == "recordrun") return recordRunProbe(requireNotNull(probeAppContext), arg("source"), arg("lane")?.let(::stadiumLane))
    if (arg("cmd") == "stadium") {
        val activity = arg("peer")?.also { if (!flybyId.matches(it)) throw BadProbe("peer") }
        val all = arg("lane") == "all"
        val first = if (all) StadiumLane() else stadiumLane(arg("lane")?.substringBefore(','))
        return stadiumProbe(requireNotNull(probeAppContext), offset(), activity, first,
            laneChanges(arg("lane"), first), all, arg("source") in setOf("send", "filesend"), arg("source") in setOf("file", "filesend"), arg("map"))
    }
    if (arg("cmd") == "recordlog") return recordLogProbe(requireNotNull(probeAppContext), offset())
    if (arg("cmd") == "sensorlink") return sensorLinkProbe(requireNotNull(probeAppContext), arg("source"))
    if (arg("cmd") == "imucheck") return imuCheckProbe(requireNotNull(probeAppContext))
    if (arg("cmd") == "recordreplay") {
        val peer = arg("peer") ?: return recordReplayProbe(requireNotNull(probeAppContext), offset(), arg("source"))
        if (!flybyId.matches(peer)) throw BadProbe("peer")
        return trackCompareProbe(requireNotNull(probeAppContext), offset(), peer)
    }
    if (arg("cmd") == "trackcompass") {
        val peer = arg("peer")?.also { if (!flybyId.matches(it)) throw BadProbe("peer") }
        return trackCompassProbe(requireNotNull(probeAppContext), offset(), peer, arg("source"))
    }
    if (arg("cmd") == "tracksmooth") return trackSmoothProbe(requireNotNull(probeAppContext), offset(), arg("source") == "send")
    if (arg("cmd") == "tracklaps") return trackLapsProbe(requireNotNull(probeAppContext), offset(), arg("source") == "send")
    if (arg("cmd") == "croptrack") {
        val start = arg("start")?.let { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw BadProbe("start") }
        val end = arg("end")?.let { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: throw BadProbe("end") }
        return cropTrackProbe(requireNotNull(probeAppContext), offset(), start, end, arg("source") == "send")
    }
    if (arg("cmd") == "uploadtrack") return uploadTrackProbe(requireNotNull(probeAppContext), offset(), arg("source"))
    if (arg("cmd") == "manual") return manualProbe(arg("sports"), arg("source"))
    if (arg("cmd") == "profilesettings") return if (arg("source") == "send") settingsRoundTrip() else profileSettingsProbe()
    if (arg("cmd") == "gear") {
        // The same state holder as the gear screen.
        val state = GearState({}, probeAccount.gear)
        state.load()
        val data = state.gear ?: return mapOf("error" to state.lists.failure?.report())
        return mapOf(
            "metric" to data.metric,
            "bikesTotal" to data.bikes.size,
            "bikesActive" to data.bikes.count { it.active },
            "bikesRetired" to data.bikes.count { !it.active },
            "bikesWithDefaultSports" to data.bikes.count { it.defaultSports.isNotEmpty() },
            "shoesTotal" to data.shoes.size,
            "shoesActive" to data.shoes.count { it.active },
            "shoesRetired" to data.shoes.count { !it.active },
            "shoesWithDefaultSports" to data.shoes.count { it.defaultSports.isNotEmpty() },
            "brandsCount" to data.brands.size,
            "bikeDefaultSports" to data.bikeDefaultSports,
            "shoeDefaultSports" to data.shoeDefaultSports
        )
    }
    if (arg("cmd") == "mapykey") return mapyKeyProbe(requireNotNull(probeAppContext), arg("source") == "send")
    if (arg("cmd") == "network") {
        val cfg = HttpTransport.config
        val vpn = VpnTransport.status
        return mapOf(
            "timeoutSeconds" to cfg.timeoutSeconds,
            "vpnEnabled" to cfg.vpnEnabled,
            "vpnStage" to vpn.stage.name.lowercase(),
            "vpnMessage" to vpn.message,
            "vpnKind" to vpnForm().kind?.id
        )
    }
    if (arg("cmd") == "vpnroute") return vpnRouteProbe(arg("sports"))
    val id = id("id")
    return when (arg("cmd")) {
        "mapsegment" -> mapSegmentProbe(id, arg("sports"), arg("source"))
        "star" -> if (arg("source") == "send") starRoundTrip(id) else starProbe(id, arg("peer")?.let { id("peer") })
        "mappopup" -> mapPopupProbe(id)
        "media" -> mediaProbe(id)
        "effortgpx" -> effortGpxProbe(id, id("peer"), offset())
        "activitygpx" -> activityGpxProbe(id)
        "originalfile" -> {
            val bytes = probeAccount.activities.original(ActivityId(id))
            // It has coordinates, so the reply only names it. One file, the next call replaces it.
            java.io.File(requireNotNull(probeAppContext).cacheDir, "original.bin").writeBytes(bytes)
            mapOf("path" to "cache/original.bin", "bytes" to bytes.size,
                "fit" to (bytes.size > 12 && String(bytes, 8, 4, Charsets.ISO_8859_1) == ".FIT"),
                "gzip" to (bytes.size > 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()))
        }
        "editactions" -> editActionsProbe(id)
        "challenge" -> challengeProbe(id)
        "attempts" -> attemptsProbe(id, id("peer"), arg("time")?.let { probeClock(it) }, offset())
        "routegpx" -> {
            val file = probeAccount.routes.gpx(id)
            mapOf("points" to file.points, "bytes" to file.xml.toByteArray().size)
        }
        "page" -> pageShape(probeAccount.activities.activityHtml(id))
        "calendar" -> {
            val year = id.toIntOrNull()?.takeIf { it in 1990..2200 } ?: throw BadProbe("year")
            val start = offset()
            // The same request and the same marks as the screen: tiles from the site, races from the store.
            val yearData = probeAccount.activities.calendar(year)
            val stored = probeAccount.facts.read(yearData.days.values.flatten().map { it.id })
            val marked = yearData.marked(stored.filterValues { it.race == true }.keys)
            val days = marked.days
            val rows = days.flatMap { (date, entries) ->
                entries.map { mapOf("day" to date.dayOfYear, "id" to it.id, "race" to it.race,
                    "known" to (stored[it.id]?.race != null)) }
            }
            val months = (1..12).map { number ->
                val month = marked.month(java.time.YearMonth.of(year, number))
                val entries = month.values.flatten()
                mapOf("month" to number, "workouts" to entries.size, "activeDays" to month.size,
                    "races" to entries.count { it.race }, "sports" to entries.groupingBy { it.family.name.lowercase() }.eachCount())
            }
            mapOf("total" to rows.size, "races" to marked.races, "activeDays" to marked.activeDays,
                "longestStreak" to marked.longestStreak, "months" to months,
                "known" to rows.count { it["known"] == true }, "offset" to start, "tiles" to rows.drop(start).take(PAGE_SIZE))
        }
        "store" -> {
            // Without a source only the phone's database is read. A source loads it through ActivityApi first.
            val before = probeAccount.facts.get(id)
            when (arg("source")) {
                null -> Unit
                "page" -> probeAccount.activities.details(Workout.ref(id))
                "edit" -> probeAccount.activities.editor(Workout.ref(id, mine = true))
                else -> throw BadProbe("source")
            }
            val after = probeAccount.facts.get(id)
            mapOf("source" to arg("source"), "before" to storeRow(before), "after" to storeRow(after),
                "changed" to (before != after))
        }
        "layout" -> {
            val sport = probeSport(arg("sports")) ?: throw BadProbe("sports")
            val knownRoute = when (arg("source")) {
                null -> false
                "map" -> true
                else -> throw BadProbe("source")
            }
            layoutProbe(Workout(id, "", "", sport, "", emptyList(), 0, 0), knownRoute = knownRoute)
        }
        "charts" -> {
            // The page has no sport. Without one every channel with data is reported, pace included.
            val sport = arg("sports")?.let { probeSport(it) ?: throw BadProbe("sports") }
            chartsProbe(Workout(id, "", "", sport.orEmpty(), "", emptyList(), 0, 0), offset())
        }
        "splits" -> splitsProbe(Workout.ref(id), offset())
        "matched" -> matchedProbe(id)
        "comments" -> commentsProbe(id)
        "activity", "streams" -> {
            val streams = arg("cmd") == "streams"
            val start = offset()
            val page = probeAccount.activities.details(Workout.ref(id))
            if (streams) {
                val body = probeAccount.activities.streams(page.workout, page.streams, probeStreams)
                streamPage(body, start)
            } else activityReport(page)
        }
        "club" -> clubProbe(id)
        "athlete" -> {
            val data = probeAccount.athletes.athlete(Person(id, "", null))
            val followStatus = when (val f = data.info.follow) {
                is FollowStatus.Following -> "following"
                is FollowStatus.Requested -> "requested"
                FollowStatus.NotFollowing -> "not_following"
                null -> if (data.mine) "mine" else "unknown"
            }
            val followId = when (val f = data.info.follow) {
                is FollowStatus.Following -> f.followId
                is FollowStatus.Requested -> f.followId
                else -> null
            }
            mapOf("mine" to data.mine, "hasAvatar" to (data.info.avatar != null),
                "followers" to data.info.followers, "following" to data.info.following,
                "followStatus" to followStatus, "hasFollowId" to (followId != null),
                "requiresApproval" to data.info.requiresApproval,
                "hasCsrf" to (data.csrf != null), "hasViewerId" to (data.viewerId != null),
                "photos" to data.photos.size, "morePhotos" to data.morePhotos,
                "photoWorkouts" to data.photoWorkouts.size, "trophies" to data.recentTrophies.size,
                "graphBars" to data.graph?.bars?.size)
        }
        "report" -> reportProbeSummary(probeAccount.activities.reportQuestions(ActivityId(id), null))
        "companions" -> {
            val page = probeAccount.activities.details(Workout.ref(id))
            val group = probeAccount.activities.groupAthletes(ActivityId(id), page.streams)
            companionsProbeSummary(page, group)
        }
        "labels" -> flybyLabelsProbe(id, probeClock(arg("time")), arg("viewport"))
        "flyby" -> if (arg("peer") == null && arg("time") == null) {
            val start = offset()
            val entries = probeAccount.flyby.matches(id)
            val rows = entries.drop(start).take(PAGE_SIZE).map {
                mapOf("activity" to it.id, "meters" to it.meters, "elapsed" to it.elapsed,
                    "spatial" to it.spatial, "correlation" to it.correlation, "crossing" to it.crossing)
            }
            mapOf("total" to entries.size, "offset" to start, "participants" to rows)
        } else {
            val peer = id("peer")
            val clock = probeClock(arg("time"))
            coroutineScope {
                val reference = async { probeAccount.flyby.track(id, id) }
                val participant = if (id == peer) reference else async { probeAccount.flyby.track(id, peer) }
                flybyReport(reference.await(), participant.await(), clock)
            }
        }
        else -> throw BadProbe("cmd")
    }
}

private fun probeSport(key: String?) = when (key) {
    "run" -> "Бег"
    "walk" -> "Ходьба"
    "ride" -> "Велосипед"
    "other" -> "Тренировка"
    else -> null
}

internal fun mentionsReport(
    entities: List<MentionEntity>,
    parentType: String?,
    parentId: String?,
    query: String?,
    offset: Int
): Map<String, Any?> {
    val matched = filterMentionMatches(entities, query ?: "")
    return mapOf(
        "parentType" to parentType,
        "parentId" to parentId,
        "hasQuery" to !query.isNullOrEmpty(),
        "total" to entities.size,
        "matched" to matched.size,
        "offset" to offset,
        "rows" to matched.drop(offset).take(PAGE_SIZE).map {
            mapOf("id" to it.id, "hasAvatar" to (it.avatar != null), "hasLocation" to it.location.isNotBlank())
        }
    )
}

internal fun storeRow(row: ActivityRecord?) = row?.let {
    mapOf("race" to it.race, "updatedAt" to it.updated / 1000)
}

internal fun weekReport(window: WeekWindow, history: WeekHistory, sports: Set<WeekSport>, offset: Int,
                        stats: AthleteStats? = null, mineFeed: Feed? = null, feedPages: Int? = null): Map<String, Any?> {
    val rows = history.rows
    val current = window.totals(rows, sports)
    val previous = window.totals(rows, sports, last = true)
    val summary = streakSummary(stats)
    val cutoff = mineCutoffSeconds(window.now)
    val weekdays = listOf("Пн", "Вт", "Ср", "Чт", "Пт", "Сб", "Вс")
    val feedWorkouts = mineFeed?.workouts.orEmpty()
    val streak = mapOf(
        "weeks" to summary.weeks,
        "rawWeeks" to stats?.streakWeeks,
        "expired" to (stats?.expired ?: false),
        "active" to summary.active,
        "label" to summary.label,
        "cutoff" to cutoff,
        "feedPages" to feedPages,
        "feedWorkouts" to mineFeed?.workouts?.size,
        "covers7Days" to mineFeed?.coversSince(cutoff),
        "days" to window.streakDays(rows).mapIndexed { i, day ->
            val ids = day.ids.toSet()
            val feedIndex = if (ids.isEmpty() || mineFeed == null) null
            else feedWorkouts.indexOfFirst { it.id != null && it.id in ids }.takeIf { it >= 0 }
            mapOf("date" to day.date.toString(), "weekday" to weekdays[i], "day" to day.date.dayOfMonth,
                "icon" to day.icon?.name?.lowercase(), "count" to day.count,
                "today" to day.isToday, "future" to day.isFuture, "feedIndex" to feedIndex)
        }
    )
    return mapOf("monday" to window.monday.toString(), "start" to window.start.epochSecond,
        "through" to window.now.toEpochSecond(), "previousStart" to window.previous.epochSecond,
        "previousThrough" to window.previousEnd.epochSecond, "sports" to sports,
        "current" to current, "previous" to previous, "delta" to current - previous,
        "streak" to streak,
        "total" to rows.size, "offset" to offset, "rows" to rows.drop(offset).take(PAGE_SIZE).map {
            mapOf("id" to it.id, "group" to WeekSport.of(it.sport), "race" to it.race,
                "start" to it.instant(window.now.zone)?.epochSecond, "localFallback" to (it.start == null),
                "seconds" to it.seconds, "meters" to it.meters)
        })
}

private data class DetailTiming(val name: String, val startMs: Long, val endMs: Long, val error: String?)

internal suspend fun layoutProbe(input: Workout, api: DetailRequests = probeAccount.activities,
                                 knownRoute: Boolean = input.hasMapPreview): Map<String, Any?> {
    val start = System.nanoTime()
    fun elapsed() = (System.nanoTime() - start) / 1_000_000
    val timings = mutableListOf<DetailTiming>()
    suspend fun <T> timed(name: String, request: suspend () -> T): T {
        val from = elapsed()
        var error: String? = null
        try {
            return request()
        } catch (e: Exception) {
            error = detailError(e)
            throw e
        } finally {
            val row = DetailTiming(name, from, elapsed(), error)
            synchronized(timings) { timings.add(row) }
        }
    }
    val load = DetailLoad(object : DetailRequests {
        override suspend fun details(item: Workout) = timed("page") { api.details(item) }
        override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean) =
            timed("streams") { api.profile(item, headers, keepStreams) }
        override suspend fun lapData(details: ActivityPage) = timed("laps") { api.lapData(details) }
        override suspend fun route(item: Workout, headers: StreamHeaders?) = timed("route") { api.route(item, headers) }
        override suspend fun bestEfforts(details: ActivityPage) = timed("best") { api.bestEfforts(details) }
    })
    load.load(input, knownRoute = knownRoute)
    val page = load.page
    val measured = requireNotNull(load.measured)
    val item = page?.workout ?: input
    fun cells(profile: Profile?) = summaryMetrics(item, profile).chunked(2).map { pair -> pair.map { it.label } }
    return mapOf("progressDp" to DETAIL_PROGRESS_HEIGHT, "routeDp" to if (knownRoute || page?.hasRoute == true) DETAIL_MAP_HEIGHT else 0,
        "initialCells" to cells(null), "loadedCells" to cells(measured.profile),
        "gear" to item.gear.isNotBlank(), "companions" to page?.companions?.size, "photos" to item.photos.size,
        "streamError" to measured.error, "splits" to measured.profile?.splits?.size, "laps" to measured.device.size,
        "knownRoute" to knownRoute, "requests" to timings.sortedBy { it.startMs }, "pageReady" to (page != null),
        "profileReady" to (measured.profile != null), "routeReady" to (load.route != null),
        "bestCount" to load.best?.getOrNull()?.size)
}

// Bars of every detail chart in each view, from the same loader and grouping as the screen.
internal suspend fun chartsProbe(input: Workout, offset: Int, api: DetailRequests = probeAccount.activities): Map<String, Any?> {
    val load = DetailLoad(api)
    val page = api.details(input)
    load.page = page
    load.loadMeasurements(page.workout)
    val measured = requireNotNull(load.measured)
    val profile = measured.profile
    // The pace chart is shown only for sports on foot. The sport comes from the request, as from the feed card.
    val channels = Channel.entries.filter {
        profile != null && profile.points(it).isNotEmpty() && (it != Channel.PACE || input.sport.isEmpty() || input.usesShoes)
    }
    fun curveData(channel: Channel, curve: Curve, byDistance: Boolean): Map<String, Any?>? {
        val list = profile?.efforts(channel, curve, byDistance).orEmpty()
        if (list.size <= 1) return null
        return mapOf(
            "backdrops" to mcpBackdrops(channel, list).map { it.name.lowercase() },
            "total" to list.size,
            "efforts" to list.drop(offset).take(PAGE_SIZE).map { e ->
                mapOf("seconds" to e.seconds, "meters" to e.meters, "value" to e.value,
                    "pace" to e.pace, "heart" to e.heart, "power" to e.power)
            }
        )
    }
    return mapOf("showLaps" to page.showLaps, "profileReady" to (profile != null), "streamError" to measured.error,
        "byLap" to profile?.byLap, "distance" to profile?.distance, "laps" to measured.device.size, "offset" to offset,
        "charts" to channels.associate { channel ->
            channel.name.lowercase() to requireNotNull(profile).chartViews(channel, measured.device).entries.associate { (view, bars) ->
                view.name.lowercase() to mapOf("total" to bars.size, "bars" to bars.drop(offset).take(PAGE_SIZE).map {
                    mapOf("start" to it.start, "end" to it.end, "value" to it.value)
                })
            }
        },
        "curves" to channels.associate { channel ->
            channel.name.lowercase() to listOf(false to "time", true to "distance").mapNotNull { (byDistance, axisName) ->
                val byCurve = listOf(Curve.HIGH, Curve.LOW).mapNotNull { curve ->
                    curveData(channel, curve, byDistance)?.let { curve.name.lowercase() to it }
                }.toMap()
                byCurve.takeIf { it.isNotEmpty() }?.let { axisName to it }
            }.toMap()
        })
}

// Every value the splits table can rotate through, from the same loader and formulas as the screen.
internal suspend fun splitsProbe(input: Workout, offset: Int, api: DetailRequests = probeAccount.activities): Map<String, Any?> {
    val load = DetailLoad(api)
    val page = api.details(input)
    load.page = page
    load.loadMeasurements(page.workout)
    val measured = requireNotNull(load.measured)
    fun view(rows: List<Split>) = mapOf("total" to rows.size,
        "columns" to SplitValue.columns(rows).map { it.name.lowercase() },
        "available" to SplitValue.entries.filter { it.available(rows) }.map { it.name.lowercase() },
        // Two views of nine values stay under the reply limit with 60 rows each.
        "rows" to rows.withIndex().drop(offset).take(60).map { (i, split) ->
            mapOf("number" to i + 1, "start" to split.start, "meters" to split.meters, "grade" to split.grade,
                "factor" to split.grade?.let(HeartCost::factor),
                "values" to SplitValue.entries.associate { it.name.lowercase() to it.number(split) })
        })
    return mapOf("profileReady" to (measured.profile != null), "streamError" to measured.error, "offset" to offset,
        "kilometers" to measured.profile?.splits?.let(::view), "laps" to measured.device.takeIf { it.isNotEmpty() }?.let(::view),
        "calibration" to HeartCost.calibration.map { (grade, factor) ->
            mapOf("grade" to grade, "expected" to factor, "factor" to HeartCost.factor(grade), "loss" to HeartCost.loss(grade))
        })
}

// Keep the response schema explicit. ActivityPage, Workout and raw stream JSON contain private fields.
internal fun activityReport(page: ActivityPage): Map<String, Any?> = with(page.workout) {
    mapOf("metrics" to metrics, "mine" to mine, "editable" to page.editable,
        "hasDevice" to device.isNotBlank(), "hasGear" to gear.isNotBlank(), "hasRoute" to page.hasRoute,
        "hasMap" to (mapUrl != null), "hasAvatar" to (avatar != null), "hasStreams" to (page.streams != null),
        "showLaps" to page.showLaps, "segments" to page.segments.size, "companions" to page.companions.size,
        "photos" to photos.size, "videos" to photos.count { it.video }, "comments" to comments,
        "commentsEnabled" to commentsEnabled, "thread" to thread.size, "kudos" to kudos,
        "matchedCount" to page.matched?.count, "elevationSource" to page.elevationSource,
        "issues" to page.issues.report(), "timeoutSeconds" to HttpTransport.timeoutSeconds)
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

internal fun matchedReport(html: String): Map<String, Any?> {
    val page = org.jsoup.Jsoup.parse(html)
    val scripts = page.select("script").map { it.data() }
    val premium = Regex("""\.isPremium\((true|false)\)""").find(html)?.groupValues?.get(1)?.toBooleanStrictOrNull()
    val matched = MatchedRuns.parse(scripts)
    return mapOf(
        "isPremium" to premium,
        "hasUpsell" to ("matched-activities-upsell" in html),
        "hasData" to (matched != null),
        "count" to matched?.count,
        "trendDirection" to matched?.trendDirection,
        "trendSpeeds" to matched?.trendSpeeds?.size,
        "timeoutSeconds" to HttpTransport.timeoutSeconds,
        "efforts" to matched?.efforts?.take(PAGE_SIZE)?.map { e ->
            mapOf("id" to e.activityId, "epoch" to e.startEpoch, "seconds" to e.movingTime,
                "paceSeconds" to e.paceSeconds, "relativeEffort" to e.relativeEffort)
        }
    )
}

internal suspend fun matchedProbe(id: String): Map<String, Any?> {
    val base = matchedReport(probeAccount.activities.activityHtml(id)).toMutableMap()
    base["mobileApi"] = probeMatchedMobileApi(id)
    return base
}

private suspend fun probeMatchedMobileApi(id: String): List<Map<String, Any?>> =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val client = HttpTransport.profileHttp
        val targets = listOf(
            "cdn-1/api/v3/matches" to "https://cdn-1.strava.com/api/v3/activities/$id/matches?hl=en-US",
            "www/api/v3/matches" to "https://www.strava.com/api/v3/activities/$id/matches?hl=en-US",
            "www/matches" to "https://www.strava.com/activities/$id/matches",
            "www/api/v3/activity" to "https://www.strava.com/api/v3/activities/$id"
        )
        targets.map { (label, url) ->
            val session = probeAccount.cookies.get(url)?.takeIf { it.isNotBlank() }
            val hasCookie = session != null
            val req = okhttp3.Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .header("X-Requested-With", "XMLHttpRequest")
                .apply { if (session != null) header("Cookie", session) }
                .build()
            try {
                client.newCall(req).execute().use { res ->
                    val contentType = res.header("Content-Type")?.substringBefore(';')?.trim()
                    val location = res.header("Location")?.substringBefore('?')
                    val body = res.body?.string().orEmpty()
                    val parsed = runCatching {
                        if (body.trimStart().startsWith("{") || body.trimStart().startsWith("["))
                            JsonParser.parseString(body)
                        else null
                    }.getOrNull()
                    val obj = parsed?.takeIf { it.isJsonObject }?.asJsonObject
                    val sections = obj?.get("sections")?.takeIf { it.isJsonArray }?.asJsonArray
                    val rowCount = sections?.sumOf { sec ->
                        sec.takeIf { it.isJsonObject }?.asJsonObject
                            ?.get("rows")?.takeIf { it.isJsonArray }?.asJsonArray?.size() ?: 0
                    }
                    val gp = (obj?.get("graph_properties") ?: obj?.get("graphProperties"))
                        ?.takeIf { it.isJsonObject }?.asJsonObject
                    val yAxis = (gp?.get("y_axis_titles") ?: gp?.get("yAxisTitles"))
                        ?.takeIf { it.isJsonArray }?.asJsonArray?.size()
                    val msg = obj?.get("message")?.takeIf { it.isJsonPrimitive }?.asString?.take(80)
                    mapOf(
                        "endpoint" to label,
                        "hasCookie" to hasCookie,
                        "status" to res.code,
                        "contentType" to contentType,
                        "redirectHost" to location?.substringAfter("://")?.substringBefore('/'),
                        "jsonKeys" to obj?.keySet()?.sorted(),
                        "sections" to sections?.size(),
                        "rows" to rowCount,
                        "hasGraphProperties" to (gp != null),
                        "yAxisCount" to yAxis,
                        "message" to msg
                    )
                }
            } catch (e: Exception) {
                mapOf(
                    "endpoint" to label,
                    "hasCookie" to hasCookie,
                    "error" to e.javaClass.simpleName
                )
            }
        }
    }

private suspend fun editActionsProbe(id: String): Map<String, Any?> {
    val item = Workout.ref(id, mine = true)
    val vis = runCatching { probeAccount.activities.loadMapVisibility(ActivityId(id)) }
    val trunc = runCatching { probeAccount.activities.loadTruncate(item) }
    val seg = runCatching { probeAccount.activities.loadCreateSegment(item, null) }
    return mapOf(
        "id" to id,
        "mapVisibility" to vis.fold(
            onSuccess = { mapOf("ok" to true, "length" to it.length, "hiddenPoints" to it.privacy.count { p -> p != 0 }) },
            onFailure = { mapOf("ok" to false, "error" to it.javaClass.simpleName) }
        ),
        "truncate" to trunc.fold(
            onSuccess = { mapOf("ok" to true, "hasToken" to it.token.isNotBlank(), "points" to it.streams.points.size, "hasSpeed" to it.streams.speedKmh.any { s -> s > 0.0 }) },
            onFailure = { mapOf("ok" to false, "error" to it.javaClass.simpleName, "status" to (it as? HttpFailure)?.status) }
        ),
        "createSegment" to seg.fold(
            onSuccess = {
                mapOf(
                    "ok" to true,
                    "hasAthleteId" to !it.athleteId.isNullOrBlank(),
                    "startIndex" to it.initialStartIndex,
                    "endIndex" to it.initialEndIndex,
                    "points" to it.streams.points.size,
                    "hasAltitude" to it.streams.altitude.any { a -> a != null },
                    "hasHeartRate" to it.streams.heartrate.any { h -> h != null }
                )
            },
            onFailure = { mapOf("ok" to false, "error" to it.javaClass.simpleName) }
        )
    )
}

// The challenge board through the same ChallengeBoardState as the screen, for every filter.
internal suspend fun challengeProbe(
    id: String,
    api: ChallengeRequests = probeAccount.challenges,
    gallery: suspend () -> List<GalleryChallenge> = { probeAccount.challenges.challenges(ChallengeSport.ALL) }
): Map<String, Any?> {
    val challengeId = id.toLongOrNull() ?: throw BadProbe("id")
    val cards = guarded { gallery() }
    val challenge = cards.getOrNull()?.firstOrNull { it.id == challengeId }
        ?: GalleryChallenge(challengeId, "", "", "", "", "", false)
    val board = ChallengeBoardState(challenge, api = api)
    board.loadContext()
    board.context.failure.orLogin()
    val ctx = board.context.value
    suspend fun summary(filter: LeaderboardFilter, gender: GenderFilter = GenderFilter.ALL): Map<String, Any?> {
        board.filter = filter
        board.gender = gender
        board.load()
        val page = board.board.page
        val failure = board.board.section.failure
        return if (page == null || failure != null) mapOf("ok" to false, "error" to failure?.report())
        else mapOf("ok" to true, "size" to page.size, "viewerPlace" to page.viewerPlace, "count" to page.entries.size,
            "hasMore" to page.hasMore)
    }
    board.load()
    val overall = board.board.page
    val first = overall?.entries?.size ?: 0
    board.board.more()
    val page2 = board.board.page?.entries?.drop(first).orEmpty()
    return mapOf(
        "id" to challengeId,
        "galleryCount" to cards.getOrNull()?.size,
        "galleryIds" to cards.getOrNull()?.take(5)?.map { it.id },
        "galleryError" to cards.exceptionOrNull()?.let { Failure.of(it).report() },
        "contextError" to board.context.failure?.report(),
        "clubsCount" to ctx?.clubs?.size,
        "hasCountryIso3" to (ctx?.countryIso3 != null),
        "countryIso3" to ctx?.countryIso3,
        "overall" to mapOf(
            "size" to overall?.size,
            "viewerPlace" to overall?.viewerPlace,
            "count" to first,
            "hasMore" to overall?.hasMore,
            "page2Count" to page2.size,
            "page2FirstPlace" to page2.firstOrNull()?.place,
            "error" to (board.board.section.failure ?: board.board.moreFailure)?.report()
        ),
        "men" to summary(LeaderboardFilter.OVERALL, GenderFilter.MEN),
        "women" to summary(LeaderboardFilter.OVERALL, GenderFilter.WOMEN),
        "following" to summary(LeaderboardFilter.FOLLOWING),
        "club" to ctx?.clubs?.firstOrNull()?.let { summary(LeaderboardFilter.CLUB) },
        "country" to ctx?.countryIso3?.let { summary(LeaderboardFilter.COUNTRY) }
    )
}

internal fun manualProbeReport(
    form: ManualWorkoutForm,
    sportArg: String?,
    date: LocalDate = LocalDate.now(),
    time: LocalTime = LocalTime.of(12, 30),
    createdActivityId: String? = null
): Map<String, Any?> {
    val resolvedSport = if (sportArg == null) {
        form.sports.firstOrNull { it == "Run" } ?: form.sports.firstOrNull() ?: "Run"
    } else {
        form.sports.firstOrNull { it.equals(sportArg, ignoreCase = true) } ?: throw BadProbe("sports")
    }
    val draft = ManualWorkoutDraft(
        title = "Probe Workout",
        sport = resolvedSport,
        date = date,
        time = time,
        hours = 0,
        minutes = 30,
        seconds = 0,
        distanceKm = 5.0,
        description = "",
        visibility = if (createdActivityId == null) form.visibilityFor(null) else "only_me"
    )
    val body = form.buildBody(draft)
    val bodyMap = (0 until body.size).associate { i -> body.name(i) to body.value(i) }
    val safeKeys = setOf(
        form.sportFieldName,
        form.distanceFieldName,
        form.distanceUnitFieldName,
        form.dateFieldName,
        form.startDateIsoFieldName,
        form.timeFieldName,
        form.visibilityFieldName,
        form.hoursFieldName,
        form.minutesFieldName,
        form.secondsFieldName,
        form.elapsedFieldName
    ).filterNotNull()
    return mapOf(
        "mode" to if (createdActivityId != null) "send" else "draft",
        "activityId" to createdActivityId,
        "actionPath" to form.actionPath,
        "hasCsrf" to form.csrfToken.isNotBlank(),
        "sportsCount" to form.sports.size,
        "firstSports" to form.sports.take(10),
        "sportFieldName" to form.sportFieldName,
        "distanceUnitFieldName" to form.distanceUnitFieldName,
        "distanceUnitValue" to form.distanceUnitValue,
        "dateFieldName" to form.dateFieldName,
        "datePattern" to form.datePattern,
        "startDateIsoFieldName" to form.startDateIsoFieldName,
        "timeFieldName" to form.timeFieldName,
        "timeUse12Hour" to form.timeUse12Hour,
        "timePattern" to form.timePattern,
        "useSplitDurationFields" to form.useSplitDurationFields,
        "visibilityFieldName" to form.visibilityFieldName,
        "audiences" to form.audiences,
        "defaultVisibility" to form.defaultVisibility,
        "accountVisibility" to form.accountVisibility,
        "initialVisibility" to form.visibilityFor(null),
        "preservedKeys" to form.preserved.map { it.first },
        "bodyKeys" to (0 until body.size).map { i -> body.name(i) },
        "formatted" to safeKeys.associateWith { bodyMap[it] }
    )
}

private suspend fun manualProbe(sportArg: String?, source: String?): Map<String, Any?> {
    val send = when (source) {
        null -> false
        "send" -> true
        else -> throw BadProbe("source")
    }
    val form = probeAccount.activities.manualWorkoutForm()
    val date = LocalDate.now()
    val time = LocalTime.of(12, 30)
    if (!send) return manualProbeReport(form, sportArg, date, time)
    if ("only_me" !in form.audiences || form.visibilityFieldName == null) throw BadProbe("only_me")
    val resolvedSport = if (sportArg == null) {
        form.sports.firstOrNull { it == "Run" } ?: form.sports.firstOrNull() ?: "Run"
    } else {
        form.sports.firstOrNull { it.equals(sportArg, ignoreCase = true) } ?: throw BadProbe("sports")
    }
    val draft = ManualWorkoutDraft(
        title = "Probe Workout",
        sport = resolvedSport,
        date = date,
        time = time,
        hours = 0,
        minutes = 30,
        seconds = 0,
        distanceKm = 5.0,
        description = "",
        visibility = "only_me"
    )
    val activityId = probeAccount.activities.createManualWorkout(form, draft)
    return manualProbeReport(form, resolvedSport, date, time, createdActivityId = activityId)
}

internal fun reportProbeSummary(prompt: ReportPrompt): Map<String, Any?> {
    val root = prompt.questions.firstOrNull()
    val choices = root?.choices.orEmpty()
    val nestedCount = choices.sumOf { it.nextQuestion?.choices?.size ?: 0 }
    return mapOf(
        "rootKey" to root?.key,
        "questionsCount" to prompt.questions.size,
        "choicesCount" to choices.size,
        "choiceKeys" to choices.map { it.key },
        "nestedCount" to nestedCount,
        "hasConfirmation" to prompt.confirmationTitle.isNotBlank()
    )
}

internal fun companionsProbeSummary(page: ActivityPage, group: List<CompanionAthlete>): Map<String, Any?> = mapOf(
    "htmlCount" to page.companions.size,
    "groupCount" to group.size,
    "rows" to group.take(PAGE_SIZE).map {
        mapOf(
            "athleteId" to it.id,
            "activityId" to it.activityId,
            "hasTitle" to !it.activityTitle.isNullOrBlank(),
            "hasAvatar" to (it.avatar != null),
            "hasLocation" to it.location.isNotBlank(),
            "following" to it.following,
            "private" to it.isPrivate
        )
    }
)

internal fun notificationsReport(items: List<FeedNotification>, offset: Int): Map<String, Any?> = mapOf(
    "total" to items.size,
    "unread" to items.count { it.unread },
    "offset" to offset,
    "rows" to items.drop(offset).take(PAGE_SIZE).map { item ->
        mapOf(
            "category" to item.category,
            "activityId" to item.activityId,
            "opensComments" to item.opensComments,
            "unread" to item.unread,
            "hasTitle" to item.title.isNotBlank(),
            "hasText" to item.text.isNotBlank(),
            "hasDate" to item.date.isNotBlank(),
            "athleteId" to item.athlete?.id
        )
    }
)

// The first page and, with an offset N, N continuation pages of the same loader as the feed screen.
// Entries the parser skipped are counted by reason; a failure names its kind and parser.
internal fun feedReport(type: FeedType, feed: Feed?, pages: Int, failure: Throwable?): Map<String, Any?> = mapOf(
    "type" to type.wire,
    "pages" to pages,
    "count" to feed?.workouts?.size,
    "withId" to feed?.workouts?.count { it.id != null },
    "mine" to feed?.workouts?.count { it.mine },
    "hasMore" to feed?.hasMore,
    "athleteKnown" to (feed?.athlete != null),
    "skippedCount" to feed?.skipped?.size,
    "skipped" to feed?.skipped?.report(),
    "error" to failure?.let { Failure.of(it).report() }
)

private suspend fun feedProbe(type: FeedType, extraPages: Int): Map<String, Any?> {
    var feed: Feed? = null
    var pages = 0
    val failure = try {
        feed = probeAccount.activities.feed(type).also { pages = 1 }
        repeat(extraPages.coerceAtMost(10)) {
            val next = feed?.next ?: return@repeat
            feed = feed!!.append(probeAccount.activities.feed(type, next))
            pages++
        }
        null
    } catch (e: LoginRequired) {
        throw e
    } catch (e: Exception) {
        e
    }
    return feedReport(type, feed, pages, failure)
}

// The club page through the same ClubState as the screen: detail, both leaderboard weeks,
// the first page and one continuation of recent activities and posts, with the reason of each failure.
internal suspend fun clubProbe(id: String, api: ClubRequests = probeAccount.clubs): Map<String, Any?> {
    val club = ClubState(ClubSummary(id, id, "", null), null, api)
    club.loadDetail()
    club.detail.failure.orLogin()
    val detail = club.detail.value
    val coverLoaded = detail?.coverUrl?.let { Images.photo(it, 1200) != null } ?: false
    club.loadLeaderboard()
    val thisWeek = club.leaderboard.value?.size
    val thisWeekError = club.leaderboard.failure
    club.toggleWeek()
    club.loadLeaderboard()
    club.recent.refresh()
    val recentFirst = club.recent.page?.workouts?.size
    val recentHasMore = club.recent.hasMore
    club.recent.more()
    club.posts.refresh()
    val postsFirst = club.posts.page?.posts?.size
    val postsHasMore = club.posts.hasMore
    club.posts.more()
    return mapOf("id" to club.clubId, "hasCover" to (detail?.coverUrl != null),
        "coverLoaded" to coverLoaded, "isAdmin" to club.isAdmin,
        "hasAvatar" to (detail?.avatarUrl != null),
        "hasDescription" to (detail?.description?.isNotBlank() == true),
        "joined" to detail?.joined, "canJoin" to detail?.canJoin,
        "detailError" to club.detail.failure?.report(),
        "thisWeekCount" to thisWeek, "thisWeekError" to thisWeekError?.report(),
        "lastWeekCount" to club.leaderboard.value?.size, "lastWeekError" to club.leaderboard.failure?.report(),
        "recentCount" to recentFirst, "recentHasMore" to recentHasMore,
        "recentAfterMore" to club.recent.page?.workouts?.size, "recentSkipped" to club.recent.page?.skipped?.report(),
        "recentError" to (club.recent.section.failure ?: club.recent.moreFailure)?.report(),
        "postsCount" to postsFirst, "postsHasMore" to postsHasMore,
        "postsAfterMore" to club.posts.page?.posts?.size,
        "postsError" to (club.posts.section.failure ?: club.posts.moreFailure)?.report())
}

// My clubs or a club search through the same ClubsState as the screen, with one continuation page.
internal suspend fun clubsProbe(query: String?, sport: ClubSport, api: ClubsRequests = probeAccount.clubs): Map<String, Any?> {
    val clubs = ClubsState({ null }, api)
    if (query == null) {
        clubs.loadMine()
        clubs.mine.failure.orLogin()
        val mine = clubs.mine.value
        return mapOf("count" to mine?.size, "ids" to mine?.map { it.id }, "error" to clubs.mine.failure?.report())
    }
    clubs.text = query
    clubs.sport = sport
    clubs.search()
    clubs.results.refresh()
    clubs.results.section.failure.orLogin()
    val first = clubs.results.page?.clubs
    val hasMore = clubs.results.hasMore
    clubs.results.more()
    return mapOf("query" to query, "sport" to sport.code, "count" to first?.size, "hasMore" to hasMore,
        "ids" to first?.map { it.id }, "afterMore" to clubs.results.page?.clubs?.size,
        "error" to (clubs.results.section.failure ?: clubs.results.moreFailure)?.report())
}

private suspend fun notificationsProbe(offset: Int): Map<String, Any?> =
    notificationsReport(probeAccount.social.notifications(), offset)

internal fun commentHeartReport(): Map<String, Any> {
    val pulse = TargetBasedAnimation(commentHeartPulse, Float.VectorConverter, 1f, 1f)
    val durationMs = pulse.durationNanos / 1_000_000
    return mapOf(
        "durationMs" to durationMs,
        "scaleByMs" to (0L..durationMs step 30).associateWith { pulse.getValueFromNanos(it * 1_000_000) }
    )
}

internal fun commentsReport(id: String, details: ActivityPage, offset: Int = 0): Map<String, Any?> = with(details.workout) {
    mapOf(
        "id" to id,
        "commentsCount" to comments,
        "commentsEnabled" to commentsEnabled,
        "threadSize" to thread.size,
        "kudos" to kudos,
        "canLike" to canLike,
        "offset" to offset,
        "comments" to thread.drop(offset).take(PAGE_SIZE).map { c ->
            mapOf(
                "id" to c.id,
                "hasText" to c.text.isNotBlank(),
                "mentions" to c.mentions.size,
                "likes" to c.likes,
                "liked" to c.liked,
                "deletable" to c.deletable,
                "hasAthleteId" to (c.athlete?.id != null),
                "hasTimestamp" to (c.posted != null)
            )
        }
    )
}

private suspend fun commentsProbe(id: String): Map<String, Any?> =
    commentsReport(id, probeAccount.activities.details(Workout.ref(id)))

// The map card of segment S through the same MapPopupState as the screen. The GPX stays in memory.
internal suspend fun mapPopupProbe(id: String, api: MapPopupRequests = probeAccount.mapCards): Map<String, Any?> = coroutineScope {
    val browser = MapBrowser(FeedStore(this, null) { _, _ -> error("offline") }, MapViewState(mode = ExploreMode.SEGMENTS))
    val tapped = ExploreLine(id, "", "", 0.0, null, null, "", emptyList(), segment = true)
    browser.select(listOf(tapped))
    val first = MapPopupState(this, browser, tapped, null, api)
    first.loadSegment()
    val loaded = browser.details ?: return@coroutineScope mapOf("error" to first.segmentFailure?.report())
    // The map tile gives length and sport; the card of the probe takes them from the segment page.
    val item = tapped.copy(meters = loaded.meters ?: 0.0, sport = loaded.sport.orEmpty())
    val popup = MapPopupState(this, browser, item, null, api)
    popup.loadRecord()
    val details = requireNotNull(browser.details)
    var opened: Workout? = null
    var gpxPoints: Int? = null
    // Each card launches its request; coroutineScope returns when it has finished.
    val opener = coroutineScope {
        MapPopupState(this, browser, item, null, api).also { card -> details.leader?.let { card.open(it) { workout -> opened = workout } } }
    }
    val exporter = coroutineScope {
        MapPopupState(this, browser, item, null, api).also { card -> card.export { _, track -> gpxPoints = track.lines.sumOf { it.size }; "" } }
    }
    mapOf(
        "hasRoute" to (details.route != null), "elevations" to details.elevations.size,
        "athletes" to details.athletes, "attempts" to details.attempts, "starred" to details.starred,
        "hasLeader" to (details.leader != null), "hasPersonalResult" to details.hasPersonalResult,
        "recordOnPage" to (loaded.record != null), "recordFromBoard" to (loaded.record == null && details.record != null),
        "hasViewer" to (details.viewer != null), "sport" to details.sport,
        "comparison" to withPersonalResult(details.record, listOfNotNull(details.leader)).size,
        "leaderActivity" to opened?.id, "leaderOpenedMine" to opened?.mine, "openMessage" to opener.message.ifEmpty { null },
        "gpxPoints" to gpxPoints, "gpxMessage" to exporter.message.ifEmpty { null }
    )
}

// Sends a change and its undo through AccountSettingsState, as the temperature switch does.
// Only the temperature unit changes, and it is set back; each step reads the settings again.
private suspend fun settingsRoundTrip(): Map<String, Any?> {
    val messages = mutableListOf<String>()
    suspend fun settings(change: (AccountSettingsState) -> Unit = {}) = coroutineScope {
        AccountSettingsState(this, { messages += it }, probeAccount.settings).also { it.load(); change(it) }
    }
    fun AccountSettingsState.temperature(metric: Boolean, message: String) {
        val display = requireNotNull(display)
        setDisplay("temperature_show_metric", metric, display.copy(temperatureShowMetric = metric), message)
    }
    val before = requireNotNull(settings().display).temperatureShowMetric
    settings { it.temperature(!before, "sent") }
    val flipped = settings().display?.temperatureShowMetric
    settings { it.temperature(before, "restored") }
    val restored = settings().display?.temperatureShowMetric
    return mapOf("flipped" to (flipped == !before), "restored" to (restored == before), "messages" to messages)
}

// The same AccountSettingsState as the settings screen; nothing is sent.
private suspend fun profileSettingsProbe(): Map<String, Any?> = coroutineScope {
    val settings = AccountSettingsState(this, {}, probeAccount.settings)
    settings.load()
    val snap = settings.snapshot.value ?: return@coroutineScope mapOf("error" to settings.snapshot.failure?.report())
    val hideAddress = snap.privacy.mapVisibility?.let { probeAccount.settings.loadHideAddress(it.hideAddressPath) }
    val profile = requireNotNull(settings.profile)
    profileSettingsReport(snap, hideAddress) + mapOf(
        "formProblem" to (settings.form.problem(profile) != null),
        "formFields" to settings.form.fields().keys.sorted(),
        "metric" to settings.metric
    )
}

internal fun profileSettingsReport(snap: StravaSettingsSnapshot, hideAddress: HideAddressData?): Map<String, Any?> {
    val emailItems = snap.email.groups.flatMap { it.items }
    val checkboxes = emailItems.filterNot { it.isNewsletter }
    val newsletter = emailItems.firstOrNull { it.isNewsletter }?.checked
    return mapOf(
        "hasAvatar" to !snap.profile.avatarUrl.isNullOrBlank(),
        "hasFirstName" to snap.profile.firstName.isNotBlank(),
        "hasLastName" to snap.profile.lastName.isNotBlank(),
        "hasBirthday" to (snap.profile.birthYear.isNotBlank() && snap.profile.birthMonth.isNotBlank() && snap.profile.birthDay.isNotBlank()),
        "gender" to snap.profile.gender,
        "hasCountry" to snap.profile.country.isNotBlank(),
        "hasCity" to snap.profile.city.isNotBlank(),
        "hasTimezone" to snap.profile.timezone.isNotBlank(),
        "hasWeight" to snap.profile.weight.isNotBlank(),
        "weightLabel" to snap.profile.weightLabel,
        "hasUsername" to snap.profile.username.isNotBlank(),
        "measurement" to snap.display.measurementPreference,
        "temperatureMetric" to snap.display.temperatureShowMetric,
        "defaultSport" to snap.display.athleteType,
        "chronologicalFeed" to snap.display.prioritizeRecentFeed,
        "privacyCount" to snap.privacy.settings.size,
        "privacy" to snap.privacy.settings.associate { it.name to it.selectedValue },
        "defaultActivityMapVisibility" to snap.privacy.mapVisibility?.defaultActivityMapVisibility,
        "defaultStreamPrivacy" to snap.privacy.mapVisibility?.defaultStreamPrivacy,
        "numPrivateLocations" to snap.privacy.mapVisibility?.numPrivateLocations,
        "hideAddressCount" to hideAddress?.privateLocations?.size,
        "hideAddressRadii" to hideAddress?.radiiOptions?.map { it.meters },
        "hideAddressHasMaps" to hideAddress?.privateLocations?.count { !it.mapUrl.isNullOrBlank() },
        "hideAddressRateLimited" to hideAddress?.privateLocations?.count { it.repositionRateLimited },
        "hasAthleteLocation" to (hideAddress?.athleteLat != null && hideAddress.athleteLng != null),
        "emailGroups" to snap.email.groups.size,
        "emailCheckboxes" to checkboxes.size,
        "emailChecked" to checkboxes.count { it.checked },
        "newsletter" to newsletter
    )
}

// Raises the tunnel if needed and asks Strava through it. Picking a node can outlast the broadcast:
// it then goes on in the background, and the next call shows where it got to.
private suspend fun vpnForm() = AppGraph.of(checkNotNull(probeAppContext)).vpn.form()

// The values themselves are passwords and keys: only whether each kind has what it needs.
private suspend fun vpnRouteProbe(tried: String?): Map<String, Any?> {
    val form = vpnForm()
    val kinds = mapOf(
        "enabled" to form.enabled, "kind" to form.kind?.id,
        "kinds" to VpnKinds.all.map { kind ->
            mapOf("id" to kind.id, "fields" to kind.fields.map { it.key }, "ready" to (kind.missing(form.settings.getValue(kind.id)) == null))
        }
    )
    if (tried != null) {
        val kind = VpnKinds.find(tried) ?: throw BadProbe("kind")
        val started = System.currentTimeMillis()
        // The receiver gives up after 40 seconds.
        val outcome = guarded {
            kotlinx.coroutines.withTimeoutOrNull(35_000) {
                AppGraph.of(checkNotNull(probeAppContext)).vpn.check(kind, form.settings.getValue(kind.id))
                true
            }
        }
        return mapOf("kind" to kind.id, "ok" to (outcome.getOrNull() == true), "ms" to System.currentTimeMillis() - started,
            "error" to if (outcome.isSuccess && outcome.getOrNull() == null) "timeout" else outcome.exceptionOrNull()?.message)
    }
    if (!HttpTransport.vpnEnabled) return kinds
    var ok = false
    var answer: String? = null
    var error: String? = null
    var connectMs: Long? = null
    var routeMs: Long? = null
    val worker = kotlin.concurrent.thread(name = "stride-vpn-probe", isDaemon = true) {
        try {
            val started = System.currentTimeMillis()
            VpnTransport.connect()
            val up = System.currentTimeMillis()
            connectMs = up - started
            answer = VpnTransport.checkRoute()
            routeMs = System.currentTimeMillis() - up
            ok = true
        } catch (e: java.io.IOException) {
            error = e.message
        }
    }
    worker.join(35_000)
    val vpn = VpnTransport.status
    return kinds + mapOf(
        "ok" to ok, "answer" to answer, "error" to error, "waiting" to worker.isAlive,
        "connectMs" to connectMs, "routeMs" to routeMs, "vpnStage" to vpn.stage.name.lowercase(),
        "vpnMessage" to vpn.message
    )
}
