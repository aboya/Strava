package dev.stride.reader

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Every stream name the site is known to request. A probe asks for all of them to see which come back.
private val probeStreams = listOf("resting", "altitude", "heartrate", "distance", "time", "watts", "watts_calc",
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
                        Layer.Discussion -> "discussion"
                        is Layer.Likers -> "likers(${it.source?.path})"
                        is Layer.Athlete -> "athlete(${it.person.id})"
                        is Layer.Photos -> "photos(${it.start + 1}/${it.photos.size})"
                    }
                } + store.tabs.joinToString("") {
                    "\n${it.type}: ${it.feed?.workouts?.size} тренировок, next=${it.feed?.next}, " +
                        "csrf=${it.feed?.actions != null}, refreshing=${it.refreshing}, appending=${it.appending}, " +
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
            "back" -> when {
                layers.isNotEmpty() -> pop()
                selected != null -> selected = null
                else -> Debug.log("Открыта лента, закрывать нечего")
            }
            "fetch_likers" -> if (source == null) Debug.log(Debug.USAGE) else {
                val people = Workouts.likers(source, store.actions)
                Debug.log("${source.path}: ${people.size} чел., подписан=${people.count { it.following == true }}, " +
                    "не подписан=${people.count { it.following == false }}, неизвестно=${people.count { it.following == null }}, " +
                    "закрытых=${people.count { it.private }}, без аватара=${people.count { it.avatar == null }}" +
                    (workout?.let { ", kudos в ленте=${it.kudos}" } ?: "") + "\nids=${people.map { it.id }}")
            }
            "probe_streams" -> if (workout == null) Debug.log("Тренировка ${command.id} не загружена") else {
                val page = Workouts.details(workout)
                val body = Workouts.streams(workout, page.streams)
                Debug.log(withContext(Dispatchers.Default) { Debug.describeStreams(body, workout) })
            }
            // Any activity by id, also one not in the feed: the page, then every known stream.
            "probe_activity" -> if (command.id == null) Debug.log(Debug.USAGE) else {
                val stub = workout ?: Workout(command.id, "?", "?", command.personName ?: "Бег", "", emptyList(), 0, 0)
                val html = Workouts.activityHtml(command.id)
                val page = withContext(Dispatchers.Default) { WorkoutHtml.details(html, stub) }
                Debug.log(withContext(Dispatchers.Default) { Debug.describeActivityPage(html, page) })
                val body = Workouts.streams(page.workout, page.streams, probeStreams)
                Debug.log("Все потоки: " + withContext(Dispatchers.Default) { Debug.describeStreams(body, page.workout) })
                // The set the workout screen asks for, which depends on the sport.
                val usual = Workouts.streams(page.workout, page.streams)
                Debug.log("Как на экране: " + withContext(Dispatchers.Default) { Debug.describeStreams(usual, page.workout) })
            }
            // The calendar page of a year: counts and sport types per month, no names.
            "calendar" -> {
                val year = command.id?.toIntOrNull() ?: java.time.YearMonth.now().year
                val data = Workouts.calendar(year)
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
            "probe_athlete" -> if (command.id == null) Debug.log(Debug.USAGE) else {
                val html = Workouts.athleteHtml(Person(command.id, "?", null))
                Debug.log(withContext(Dispatchers.Default) { Debug.describeAthletePage(html, command.id) })
            }
            else -> Debug.log(Debug.USAGE)
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: Exception) {
        Debug.log("${command.name}: ${Debug.failure(failure)}")
    }
}
