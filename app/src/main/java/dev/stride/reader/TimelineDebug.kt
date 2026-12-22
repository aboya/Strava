package dev.stride.reader

import dev.stride.reader.activity.ActivityApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

// Every stream name the site is known to request. A probe asks for all of them to see which come back.
internal val probeStreams = listOf("resting", "altitude", "heartrate", "distance", "time", "watts", "watts_calc",
    "grade_adjusted_distance", "cadence", "velocity_smooth", "moving", "temp", "grade_smooth")

// Debug broadcasts that need the open feed. See Debug.USAGE.
internal suspend fun TimelineState.handle(command: DebugCommand, screen: Screen) {
    fun describe(w: Workout) = "id=${w.id} kudos=${w.kudos} liked=${w.liked} canLike=${w.canLike} mine=${w.mine} " +
        "comments=${w.comments} loaded=${w.thread.size} commentsEnabled=${w.commentsEnabled}"
    val loaded = listOfNotNull(selected, discussion) + store.tabs.flatMap { it.feed?.workouts.orEmpty() }
    val workout = command.id?.let { id -> loaded.firstOrNull { it.id == id } }
    val source = command.comment?.let { LikeSource.Reply(it) } ?: command.id?.let { LikeSource.Activity(it) }
    // name=mine or name=following picks a tab without opening it. The open tab otherwise.
    val target = FeedType.entries.firstOrNull { it.name.equals(command.personName, true) }?.let { store[it] } ?: store.tab
    try {
        when (command.name) {
            "state" -> Debug.log("screen=$screen demo=$demo tab=${store.tab.type} calendar=${store.calendarOpen} " +
                "selected=${selected?.let { "${it.id} kudos=${it.kudos} comments=${it.comments}" }} discussion=${discussion?.id} pending=${pending?.id} layers=" +
                layers.map {
                    when (it) {
                        is Layer.Detail -> "detail"
                        is Layer.Comparison -> "comparison"
                        is Layer.ProfileSegment -> if (it.compare) "comparison" else "segment"
                        Layer.Maps -> "maps"
                        Layer.Tracks -> "tracks"
                        Layer.ManualWorkout -> "manual-workout"
                        Layer.StravaSettings -> "strava-settings"
                        Layer.Gear -> "gear"
                        Layer.Segments -> "segments"
                        Layer.Routes -> "routes"
                        is Layer.SegmentMap -> "segment-map(${it.collection.tab.path},${it.segmentId},rows=${it.rows.size})"
                        Layer.Challenges -> "challenges"
                        is Layer.Challenge -> "challenge(${it.challenge.id})"
                        Layer.Clubs -> "clubs"
                        is Layer.Club -> "club(${it.club.clubId})"
                        is Layer.Discussion -> "discussion"
                        is Layer.Likers -> "likers(${it.source?.path})"
                        is Layer.Athlete -> "athlete(${it.person.id})"
                        is Layer.Photos -> "photos(${it.start + 1}/${it.photos.size})"
                    }
                } + store.tabs.joinToString("") {
                    "\n${it.type}: ${it.feed?.workouts?.size} тренировок, next=${it.feed?.next}, " +
                        "csrf=${Csrf.known != null}, refreshing=${it.refreshing}, appending=${it.appending}, " +
                        "failed=${it.failed}, checked=${it.checkedAt != 0L}, savedAt=${it.savedAt}"
                })
            "feed" -> Debug.log(target.feed?.workouts.orEmpty().joinToString("\n", "${target.type}:\n") { w ->
                describe(w) + " photos=${w.photos.size} position=${w.position}" + w.thread.joinToString("") {
                    "\n  comment=${it.id} likes=${it.likes} liked=${it.liked} author=${it.athlete?.id} " +
                        "mentions=${it.mentions.size} posted=${it.posted}"
                }
            })
            // Requests the next page as scrolling would and reports what came.
            "more" -> {
                val tab = target
                store.restore(tab.type)
                val before = tab.feed?.workouts?.size
                Debug.log("${tab.type}: до=$before next=${tab.feed?.next} canLoadMore=${tab.canLoadMore}")
                store.loadMore(tab) {}
                tab.job?.join()
                Debug.log("${tab.type}: после=${tab.feed?.workouts?.size} next=${tab.feed?.next} failed=${tab.failed}")
            }
            "refresh" -> {
                val tab = target
                store.restore(tab.type)
                val before = tab.feed?.workouts?.size
                store.refresh(tab)
                Debug.log("${tab.type}: было=$before стало=${tab.feed?.workouts?.size} next=${tab.feed?.next}")
            }
            "discussion" -> if (workout == null) Debug.log("Тренировка ${command.id} не загружена")
                else { openComments(workout); Debug.log("Обсуждение: " + describe(workout)) }
            "likers" -> if (source == null) Debug.log(Debug.USAGE)
                else layers += Layer.Likers(source.takeUnless { demo }, source is LikeSource.Reply)
            "athlete" -> if (command.id == null) Debug.log(Debug.USAGE)
                else layers += Layer.Athlete(Person(command.id, command.personName ?: "Спортсмен ${command.id}", null))
            "segment_map" -> {
                val tab = SegmentTab.entries.firstOrNull { it.path == command.personName } ?: SegmentTab.STARRED
                layers += Layer.Segments
                layers += Layer.SegmentMap(SegmentCollection(tab), segmentId = command.id, restored = true)
            }
            "my_profile" -> store.tabs.firstNotNullOfOrNull { it.feed?.athlete }?.let {
                openAthlete(Person(it, "Вы", null))
            }
            "back" -> when {
                layers.isNotEmpty() -> pop()
                selected != null -> selected = null
                else -> Debug.log("Открыта лента, закрывать нечего")
            }
            "fetch_likers" -> if (source == null) Debug.log(Debug.USAGE) else {
                val people = SocialApi.likers(source)
                Debug.log("${source.path}: ${people.size} чел., подписан=${people.count { it.following == true }}, " +
                    "не подписан=${people.count { it.following == false }}, неизвестно=${people.count { it.following == null }}, " +
                    "закрытых=${people.count { it.private }}, без аватара=${people.count { it.avatar == null }}" +
                    (workout?.let { ", kudos в ленте=${it.kudos}" } ?: "") + "\nids=${people.map { it.id }}")
            }
            "probe_streams" -> if (workout == null) Debug.log("Тренировка ${command.id} не загружена") else {
                val page = ActivityApi.details(workout)
                val body = ActivityApi.streams(workout, page.streams)
                Debug.log(withContext(Dispatchers.Default) { Debug.describeStreams(body, workout) })
            }
            // Any activity by id, also one not in the feed: the page, then every known stream.
            "probe_activity" -> if (command.id == null) Debug.log(Debug.USAGE) else {
                val stub = workout ?: Workout(command.id, "?", "?", command.personName ?: "Бег", "", emptyList(), 0, 0)
                val html = ActivityApi.activityHtml(command.id)
                val page = withContext(Dispatchers.Default) { WorkoutHtml.details(html, stub) }
                Debug.log(withContext(Dispatchers.Default) { Debug.describeActivityPage(html, page) })
                val body = ActivityApi.streams(page.workout, page.streams, probeStreams)
                Debug.log("Все потоки: " + withContext(Dispatchers.Default) { Debug.describeStreams(body, page.workout) })
                // The set the workout screen asks for, which depends on the sport.
                val usual = ActivityApi.streams(page.workout, page.streams)
                Debug.log("Как на экране: " + withContext(Dispatchers.Default) { Debug.describeStreams(usual, page.workout) })
            }
            // The calendar page of a year: counts and sport types per month, no names.
            "calendar" -> {
                val year = command.id?.toIntOrNull() ?: java.time.YearMonth.now().year
                val data = ActivityApi.calendar(year)
                Debug.log("Календарь $year: дней=${data.days.size} тренировок=${data.days.values.sumOf { it.size }}" +
                    data.days.entries.groupBy { it.key.monthValue }.entries.joinToString("") { (month, days) ->
                        "\n  $month: дней=${days.size} тренировок=${days.sumOf { it.value.size }} " +
                            "виды=${days.flatMap { it.value }.groupingBy { it.sport }.eachCount()}"
                    } + "\nids=${data.days.values.flatten().take(5).map { it.id }}")
            }
            // Opens an activity the way a calendar line does.
            "calendar_open" -> if (command.id == null) Debug.log(Debug.USAGE) else {
                openFromCalendar(CalendarEntry(command.id, command.personName ?: "?", "Бег"), java.time.LocalDate.now())
                Debug.log("Открыта ${selected?.id}, вне ленты=${outside != null}")
            }
            "segment_check" -> if (!demo) checkSegment(store[FeedType.MINE].feed ?: ActivityApi.feed(FeedType.MINE))
            "workout_results" -> {
                val id = store.tabs.firstNotNullOfOrNull { it.feed?.athlete }
                if (demo || id == null) Debug.log("WorkoutResults: unavailable")
                else checkWorkoutResults(Person(id, "Вы", null))
            }
            "profile_tabs" -> {
                val id = store.tabs.firstNotNullOfOrNull { it.feed?.athlete }
                if (demo || id == null) Debug.log("ProfileTabs: unavailable")
                else checkProfileTabs(Person(id, "Вы", null))
            }
            "probe_athlete" -> if (command.id == null) Debug.log(Debug.USAGE) else {
                val html = AthleteApi.athleteHtml(Person(command.id, "?", null))
                Debug.log(withContext(Dispatchers.Default) { Debug.describeAthletePage(html, command.id) })
            }
            "probe_manual" -> {
                val html = ActivityApi.manualWorkoutHtml()
                Debug.log(withContext(Dispatchers.Default) { Debug.describeManualUploadForm(html) })
            }
            else -> Debug.log(Debug.USAGE)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Debug.log("${command.name}: ${Debug.failure(failure)}")
    }
}

// Only report the presence of fields. No athlete, location, time, or activity identifiers.
private suspend fun checkSegment(feed: Feed) {
    for (item in feed.workouts.filter { it.mine && it.id != null }.take(3)) {
        val page = ActivityApi.details(item)
        val segment = page.segments.firstNotNullOfOrNull { it.segment } ?: continue
        val profile = ActivityApi.profile(page.workout, page.streams, keepStreams = true)
        val line = profile?.streams?.section(segment.effort.range)
        Debug.log("SegmentCheck map=${segment.map != null} trace=${line != null} date=${segment.effort.start != null}")
        val overview = SegmentApi.overview(segment)
        Debug.log("SegmentCheck overview route=${overview.route != null} record=${overview.record != null} " +
            "date=${overview.record?.start != null} pagination=${overview.subscriber} viewer=${overview.viewer != null}")
        val history = SegmentBoard()
        history.load(true, { Debug.log("SegmentCheck expired") }) { index ->
            SegmentApi.personalPage(page, segment, overview, index)
        }
        val current = segment.effort.copy(activityId = item.id)
        val rows = personalResults(history.rows, current, true)
        val prior = previousBest(rows, current)
        Debug.log("SegmentCheck history failed=${history.failed} partial=${history.incomplete} " +
            "profile=${history.rows.all { it.person?.id == overview.viewer }} record=${rows.any { it.id == overview.record?.id }} " +
            "pulse=${rows.any { it.pulse != null }} watts=${rows.any { it.watts != null }} previous=${prior != null}")
        Debug.log("SegmentCheck history " + avatars(history.rows))
        if (prior != null) {
            val trace = previousTrace(prior, page, profile)
            val gap = if (line != null && trace != null) line.timeGap(trace) else emptyList()
            Debug.log("SegmentCheck comparison=${trace?.elapsed(.5f) != null} gap=${gap.isNotEmpty()}")
        }
        for (filter in boardFilters) {
            val board = SegmentApi.leaderboard(page, segment, filter, 1)
            Debug.log("SegmentCheck $filter rows=${board.rows.size} profile=${board.rows.all { it.person != null }} " +
                "avatar=${board.rows.any { it.person?.avatar != null }} activity=${board.rows.all { it.activityId != null }}")
            Debug.log("SegmentCheck $filter " + avatars(board.rows))
        }
        Debug.log("SegmentCheck fields " + boardFields(SegmentApi.leaderboardBody(page, segment, BoardFilter.ALL, 1)))
        return
    }
    Debug.log("SegmentCheck no segments")
}

// Field names of leaderboard rows. Link values are cut to their host, other values to their type.
private fun boardFields(body: String): String {
    val root = com.google.gson.JsonParser.parseString(body).asJsonObject
    val rows = (root["leaderboard"] ?: root["top_results"])?.takeIf { it.isJsonArray }?.asJsonArray ?: return "top=${root.keySet()}"
    fun describe(e: com.google.gson.JsonElement): String = when {
        e.isJsonObject -> e.asJsonObject.entrySet().joinToString(", ", "{", "}") { (k, v) -> "$k=" + describe(v) }
        e.isJsonArray -> "[${e.asJsonArray.size()}]"
        e.isJsonNull -> "null"
        e.asJsonPrimitive.isString -> e.asString.let { s ->
            s.toHttpUrlOrNull()?.let { "url(${it.host})" } ?: if ('/' in s) "path" else "str"
        }
        else -> e.asJsonPrimitive.let { if (it.isBoolean) it.asString else "num" }
    }
    return "top=${root.keySet()}\n" + rows.take(3).joinToString("\n") { describe(it) }
}

// Picture hosts and how many pictures decode. No names, ids or paths.
private suspend fun avatars(rows: List<SegmentEffort>): String {
    val urls = rows.map { it.person?.avatar }
    val hosts = urls.groupingBy { url ->
        url?.toHttpUrlOrNull()?.let { "${it.scheme}://${it.host}" } ?: if (url == null) "null" else "relative"
    }.eachCount()
    val loaded = urls.filterNotNull().distinct().take(10).map { url ->
        runCatching { Images.thumbnail(url) != null }.getOrElse { false }
    }
    // Rows without a picture take it from the athlete page, as the leaderboard screen does.
    val missing = rows.mapNotNull { it.person }.filter { it.avatar == null }.distinctBy { it.id }.take(3)
    val filled = missing.count { person ->
        runCatching { Images.athleteAvatar(person) }
        Images.avatars[person.id]?.let { url -> url.isNotEmpty() && runCatching { Images.thumbnail(url) != null }.getOrElse { false } } == true
    }
    return "rows=${rows.size} person=${rows.count { it.person != null }} hosts=$hosts decoded=${loaded.count { it }}/${loaded.size} " +
        "athletePage=$filled/${missing.size}"
}

// Follow a profile photo and a best effort without relying on feed data or changing the activity.
private suspend fun checkWorkoutResults(person: Person) {
    suspend fun check(source: String, load: suspend () -> Workout?) {
        try {
            val item = load() ?: return Debug.log("WorkoutResults: $source empty")
            val page = ActivityApi.details(item)
            val map = page.workout.mapUrl?.let { Images.map(it) } != null
            Debug.log("WorkoutResults: $source map=$map segments=${page.segments.size} shoes=${page.workout.gear.isNotEmpty()}")
            if (page.editable) {
                val form = ActivityApi.editor(page.workout)
                val selected = form.initial.shoeId?.takeIf { it.isNotBlank() }
                val name = form.shoes[selected]
                val gear = page.workout.gear
                val matches = if (selected == null) gear.isBlank() else !name.isNullOrBlank() && gear.contains(name)
                val prefix = if (matches && !name.isNullOrBlank()) gear.indexOf(name) else -1
                val suffix = if (prefix >= 0) gear.length - prefix - name.orEmpty().length else -1
                Debug.log("WorkoutResults: $source choices=${form.shoes.keys.count { it.isNotBlank() }} matches=$matches prefix=$prefix suffix=$suffix")
            }
            val efforts = ActivityApi.bestEfforts(page)
            Debug.log("WorkoutResults: $source efforts=${efforts.size} medals=${efforts.count { it.awarded }}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val error = if (e is HttpFailure) "HTTP ${e.status}" else e.javaClass.simpleName
            Debug.log("WorkoutResults: $source $error")
        }
    }
    check("photo") {
        AthleteApi.athlete(person).photoWorkouts.values.firstOrNull { it.usesShoes }
    }
    check("stats") {
        AthleteApi.stats(person, null).firstOrNull { it.sport == "Бег" }?.sections?.flatMap { it.rows }
            ?.firstNotNullOfOrNull { it.activityId }?.let { Workout(it, "Вы", "", "Бег", "", emptyList(), 0, 0, mine = true) }
    }
    Debug.log("WorkoutResults: done")
}

// Same read-only loads as opening the tabs. Never include personal data or response bodies.
private suspend fun checkProfileTabs(person: Person) {
    suspend fun report(tab: String, load: suspend () -> Boolean) {
        val status = try {
            if (load()) "ok" else "empty"
        } catch (e: CancellationException) {
            throw e
        } catch (e: HttpFailure) {
            "HTTP ${e.status}"
        } catch (e: Exception) {
            e.javaClass.simpleName
        }
        Debug.log("ProfileTabs: $tab $status")
    }
    var overview: AthleteOverview? = null
    report("overview") {
        overview = AthleteApi.athlete(person)
        overview.graph?.visible?.isNotEmpty() == true
    }
    report("following") { AthleteApi.connections(person, Connections.FOLLOWING, 1).items.isNotEmpty() }
    report("followers") { AthleteApi.connections(person, Connections.FOLLOWERS, 1).items.isNotEmpty() }
    report("trophies") {
        val first = AthleteApi.trophies(person).firstOrNull() ?: return@report false
        Images.trophyIcon(first.icon) != null
    }
    report("segments") { AthleteApi.segments(person, false, SegmentSport.ALL, 1).items.isNotEmpty() }
    report("stats") {
        val sports = AthleteApi.stats(person, null)
        sports.any { it.sections.isNotEmpty() }
    }
    report("photoDetail") {
        val item = overview?.photoWorkouts?.values?.firstOrNull() ?: return@report false
        ActivityApi.details(item).workout.metrics.isNotEmpty()
    }
    report("month") {
        val page = overview ?: return@report false
        val graph = page.graph ?: return@report false
        val selected = page.switchSpan(graph.choice, Span.MONTH)
        AthleteApi.interval(person, graph, selected).visible.any { it.date == selected.date && it.value > 0 }
    }
    Debug.log("ProfileTabs: done")
}
