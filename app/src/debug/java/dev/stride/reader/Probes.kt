package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.activity.ActivityRecord
import dev.stride.reader.activity.ActivityStore
import dev.stride.reader.activity.ManualWorkoutDraft
import dev.stride.reader.activity.ManualWorkoutForm
import dev.stride.reader.activity.ReportPrompt
import com.google.gson.JsonParser
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

internal class BadProbe(val field: String) : Exception()
internal var probeAppContext: android.content.Context? = null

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
        val cutoff = mineCutoffSeconds(window.now)
        return coroutineScope {
            val history = async { weekHistory(window) }
            val mine = async {
                val first = ActivityApi.feed(FeedType.MINE)
                val (full, extra) = loadFeedSince(FeedType.MINE, first, cutoff)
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
        return if (query != null) {
            val sport = arg("sports")?.let { code ->
                ClubSport.entries.firstOrNull { it.code.equals(code, ignoreCase = true) }
                    ?: throw BadProbe("sports")
            } ?: ClubSport.ALL
            val page = Workouts.searchClubs(query, "", sport, page = 1)
            mapOf("query" to query, "sport" to sport.code, "count" to page.clubs.size,
                "hasMore" to (page.nextPage != null), "ids" to page.clubs.map { it.id })
        } else {
            val clubs = Workouts.myClubs()
            mapOf("count" to clubs.size, "ids" to clubs.map { it.id })
        }
    }
    if (arg("cmd") == "notifications") return notificationsProbe(offset())
    if (arg("cmd") == "mentions") {
        val parentId = arg("id")?.let {
            it.takeIf(flybyId::matches) ?: throw BadProbe("id")
        }
        val parentType = if (parentId != null) "activity" else null
        val query = arg("query")?.let { hex ->
            String(hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray(), Charsets.UTF_8)
        }
        return mentionsReport(Workouts.mentionableEntities(parentType, parentId), parentType, parentId, query, offset())
    }
    if (arg("cmd") == "record") return recordProbe(requireNotNull(probeAppContext))
    if (arg("cmd") == "recordlog") return recordLogProbe(requireNotNull(probeAppContext), offset())
    if (arg("cmd") == "recordreplay") return recordReplayProbe(requireNotNull(probeAppContext), offset(), arg("source"))
    if (arg("cmd") == "uploadtrack") return uploadTrackProbe(requireNotNull(probeAppContext), offset(), arg("source"))
    if (arg("cmd") == "manual") return manualProbe(arg("sports"), arg("source"))
    if (arg("cmd") == "profilesettings") {
        val snap = StravaSettingsApi.loadAll()
        val hideAddress = snap.privacy.mapVisibility?.let {
            StravaSettingsApi.loadHideAddress(it.hideAddressPath)
        }
        return profileSettingsReport(snap, hideAddress)
    }
    if (arg("cmd") == "gear") {
        val data = GearApi.load()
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
    if (arg("cmd") == "network") {
        val cfg = HttpTransport.config
        val vpn = VpnTransport.status
        return mapOf(
            "timeoutSeconds" to cfg.timeoutSeconds,
            "vpnEnabled" to cfg.vpnEnabled,
            "vpnStage" to vpn.stage.name.lowercase(),
            "vpnMessage" to vpn.message,
            "vpnEndpoint" to vpn.endpoint,
            "vpnCachedNodes" to VpnTransport.cachedCount()
        )
    }
    val id = id("id")
    return when (arg("cmd")) {
        "mapsegment" -> mapSegmentProbe(id, arg("sports"), arg("source"))
        "star" -> starProbe(id, arg("peer")?.let { id("peer") })
        "media" -> mediaProbe(id)
        "effortgpx" -> effortGpxProbe(id, id("peer"), offset())
        "activitygpx" -> activityGpxProbe(id)
        "editactions" -> editActionsProbe(id)
        "challenge" -> challengeProbe(id)
        "attempts" -> attemptsProbe(id, id("peer"), arg("time")?.let { probeClock(it) }, offset())
        "routegpx" -> {
            val file = Workouts.routeGpx(id)
            mapOf("points" to file.points, "bytes" to file.xml.toByteArray().size)
        }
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
        "splits" -> splitsProbe(Workout(id, "", "", "", "", emptyList(), 0, 0), offset())
        "matched" -> matchedProbe(id)
        "comments" -> commentsProbe(id)
        "activity", "streams" -> {
            val streams = arg("cmd") == "streams"
            val start = offset()
            val page = ActivityApi.details(Workout(id, "", "", "", "", emptyList(), 0, 0))
            if (streams) {
                val body = ActivityApi.streams(page.workout, page.streams, probeStreams)
                streamPage(body, start)
            } else activityReport(page)
        }
        "club" -> {
            val detail = Workouts.clubDetail(id)
            val isAdmin = runCatching { Workouts.clubAdminStatus(detail.id, null) }.getOrDefault(false)
            val coverLoaded = detail.coverUrl?.let { Workouts.photo(it, 1200) != null } ?: false
            val thisWeek = Workouts.clubLeaderboard(detail.id, lastWeek = false)
            val lastWeek = Workouts.clubLeaderboard(detail.id, lastWeek = true)
            val recent = Workouts.clubRecentActivities(detail.id)
            val posts = Workouts.clubPosts(detail.id)
            mapOf("id" to detail.id, "hasCover" to (detail.coverUrl != null),
                "coverLoaded" to coverLoaded, "isAdmin" to isAdmin,
                "hasAvatar" to (detail.avatarUrl != null),
                "hasDescription" to detail.description.isNotBlank(),
                "joined" to detail.joined, "canJoin" to detail.canJoin,
                "thisWeekCount" to thisWeek.size, "lastWeekCount" to lastWeek.size,
                "recentCount" to recent.workouts.size, "recentHasMore" to (recent.next != null),
                "postsCount" to posts.posts.size, "postsHasMore" to (posts.next != null))
        }
        "athlete" -> {
            val data = Workouts.athlete(Person(id, "", null))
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
        "report" -> reportProbeSummary(ActivityApi.reportQuestions(id))
        "companions" -> {
            val page = ActivityApi.details(Workout(id, "", "", "", "", emptyList(), 0, 0))
            val group = Workouts.groupAthletes(id, page.streams)
            companionsProbeSummary(page, group)
        }
        "labels" -> flybyLabelsProbe(id, probeClock(arg("time")), arg("viewport"))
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

internal suspend fun layoutProbe(input: Workout, api: DetailRequests = ActivityApi,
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
        override suspend fun lapData(details: Details) = timed("laps") { api.lapData(details) }
        override suspend fun route(item: Workout, headers: StreamHeaders?) = timed("route") { api.route(item, headers) }
        override suspend fun bestEfforts(details: Details) = timed("best") { api.bestEfforts(details) }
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
internal suspend fun chartsProbe(input: Workout, offset: Int, api: DetailRequests = ActivityApi): Map<String, Any?> {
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
internal suspend fun splitsProbe(input: Workout, offset: Int, api: DetailRequests = ActivityApi): Map<String, Any?> {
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

// Keep the response schema explicit. Details, Workout and raw stream JSON contain private fields.
internal fun activityReport(page: Details): Map<String, Any?> = with(page.workout) {
    mapOf("metrics" to metrics, "mine" to mine, "editable" to page.editable,
        "hasDevice" to device.isNotBlank(), "hasGear" to gear.isNotBlank(), "hasRoute" to page.hasRoute,
        "hasMap" to (mapUrl != null), "hasAvatar" to (avatar != null), "hasStreams" to (page.streams != null),
        "showLaps" to page.showLaps, "segments" to page.segments.size, "companions" to page.companions.size,
        "photos" to photos.size, "videos" to photos.count { it.video }, "comments" to comments,
        "commentsEnabled" to commentsEnabled, "thread" to thread.size, "kudos" to kudos,
        "matchedCount" to page.matched?.count, "elevationSource" to page.elevationSource, "timeoutSeconds" to Workouts.timeoutSeconds)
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
        "timeoutSeconds" to Workouts.timeoutSeconds,
        "efforts" to matched?.efforts?.take(PAGE_SIZE)?.map { e ->
            mapOf("id" to e.activityId, "epoch" to e.startEpoch, "seconds" to e.movingTime,
                "paceSeconds" to e.paceSeconds, "relativeEffort" to e.relativeEffort)
        }
    )
}

internal suspend fun matchedProbe(id: String): Map<String, Any?> {
    val base = matchedReport(ActivityApi.activityHtml(id)).toMutableMap()
    base["mobileApi"] = probeMatchedMobileApi(id)
    return base
}

private suspend fun probeMatchedMobileApi(id: String): List<Map<String, Any?>> =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val cookies = android.webkit.CookieManager.getInstance()
        val client = Workouts.profileHttp
        val targets = listOf(
            "cdn-1/api/v3/matches" to "https://cdn-1.strava.com/api/v3/activities/$id/matches?hl=en-US",
            "www/api/v3/matches" to "https://www.strava.com/api/v3/activities/$id/matches?hl=en-US",
            "www/matches" to "https://www.strava.com/activities/$id/matches",
            "www/api/v3/activity" to "https://www.strava.com/api/v3/activities/$id"
        )
        targets.map { (label, url) ->
            val session = cookies.getCookie(url)?.takeIf { it.isNotBlank() }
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
    val item = Workout(id, "", "", "", "", emptyList(), 0, 0, mine = true)
    val vis = runCatching { ActivityApi.loadMapVisibility(id) }
    val trunc = runCatching { ActivityApi.loadTruncate(item) }
    val seg = runCatching { ActivityApi.loadCreateSegment(item) }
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

private suspend fun challengeProbe(id: String): Map<String, Any?> {
    val challengeId = id.toLongOrNull() ?: throw BadProbe("id")
    val gallery = runCatching { Workouts.challenges(ChallengeSport.ALL, null) }
    val challenge = gallery.getOrNull()?.firstOrNull { it.id == challengeId }
        ?: GalleryChallenge(challengeId, "", "", "", "", "", false)
    val (ctx, acts) = Workouts.challengeContext(challenge)
    val overall = Workouts.challengeLeaderboard(challenge, LeaderboardFilter.OVERALL, GenderFilter.ALL, null, null, null, acts)
    val page2 = overall.entries.lastOrNull()?.let {
        Workouts.challengeLeaderboard(challenge, LeaderboardFilter.OVERALL, GenderFilter.ALL, null, null, it, acts)
    }
    val men = runCatching {
        Workouts.challengeLeaderboard(challenge, LeaderboardFilter.OVERALL, GenderFilter.MEN, null, null, null, acts)
    }
    val women = runCatching {
        Workouts.challengeLeaderboard(challenge, LeaderboardFilter.OVERALL, GenderFilter.WOMEN, null, null, null, acts)
    }
    val following = runCatching {
        Workouts.challengeLeaderboard(challenge, LeaderboardFilter.FOLLOWING, GenderFilter.ALL, null, null, null, acts)
    }
    val club = ctx.clubs.firstOrNull()?.let { c ->
        runCatching {
            Workouts.challengeLeaderboard(challenge, LeaderboardFilter.CLUB, GenderFilter.ALL, c.id, null, null, acts)
        }
    }
    val country = ctx.countryIso3?.let { iso ->
        runCatching {
            Workouts.challengeLeaderboard(challenge, LeaderboardFilter.COUNTRY, GenderFilter.ALL, null, iso, null, acts)
        }
    }
    fun summary(res: Result<ChallengeLeaderboardPage>?) = res?.fold(
        onSuccess = { mapOf("ok" to true, "size" to it.size, "viewerPlace" to it.viewerPlace, "count" to it.entries.size, "hasMore" to it.hasMore) },
        onFailure = { mapOf("ok" to false, "error" to it.javaClass.simpleName, "status" to (it as? HttpFailure)?.status) }
    )
    return mapOf(
        "id" to challengeId,
        "galleryCount" to gallery.getOrNull()?.size,
        "galleryError" to gallery.exceptionOrNull()?.javaClass?.simpleName,
        "clubsCount" to ctx.clubs.size,
        "hasCountryIso3" to (ctx.countryIso3 != null),
        "countryIso3" to ctx.countryIso3,
        "overall" to mapOf(
            "size" to overall.size,
            "viewerPlace" to overall.viewerPlace,
            "count" to overall.entries.size,
            "hasMore" to overall.hasMore,
            "page2Count" to (page2?.entries?.size ?: 0),
            "page2FirstPlace" to page2?.entries?.firstOrNull()?.place
        ),
        "men" to summary(men),
        "women" to summary(women),
        "following" to summary(following),
        "club" to summary(club),
        "country" to summary(country)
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
        visibility = if ("only_me" in form.audiences) "only_me" else form.defaultVisibility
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
    val form = ActivityApi.manualWorkoutForm()
    val date = LocalDate.now()
    val time = LocalTime.of(12, 30)
    if (!send) return manualProbeReport(form, sportArg, date, time)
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
        visibility = if ("only_me" in form.audiences) "only_me" else form.defaultVisibility
    )
    val activityId = ActivityApi.createManualWorkout(form, draft)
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

internal fun companionsProbeSummary(page: Details, group: List<CompanionAthlete>): Map<String, Any?> = mapOf(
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

private suspend fun notificationsProbe(offset: Int): Map<String, Any?> =
    notificationsReport(Workouts.notifications(null), offset)

internal fun commentsReport(id: String, details: Details, offset: Int = 0): Map<String, Any?> = with(details.workout) {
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
    commentsReport(id, ActivityApi.details(Workout(id, "", "", "", "", emptyList(), 0, 0)))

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
