package dev.stride.reader.feed

import android.os.SystemClock
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.training.CalendarState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.ZonedDateTime
import kotlin.coroutines.coroutineContext

internal class FeedTab(val type: FeedType, workouts: WorkoutRepository) {
    // The server's answers as they came. Everyone reads them with the changes made since, see WorkoutRepository.
    private var loaded by mutableStateOf<Feed?>(null)
    private var loadedWeek by mutableStateOf<WeekHistory?>(null)
    private val shownFeed = derivedStateOf { loaded?.let(workouts::project) }
    private val shownWeek = derivedStateOf { loadedWeek?.let(workouts::project) }
    var feed: Feed?
        get() = shownFeed.value
        set(value) { loaded = value }
    var week: WeekHistory?
        get() = shownWeek.value
        set(value) { loadedWeek = value }

    fun lists(id: String) = loaded?.workouts.orEmpty().any { it.id == id } || loadedWeek?.rows.orEmpty().any { it.id == id }

    var refreshing by mutableStateOf(false)
        internal set
    var appending by mutableStateOf(false)
        internal set
    // Which request failed. A failed continuation waits for a tap instead of retrying in a loop.
    var failed by mutableStateOf<Request?>(null)
        internal set
    // Why it failed, shown next to the retry button.
    var failure by mutableStateOf<Failure?>(null)
        internal set

    internal fun fail(request: Request, cause: Throwable) {
        failed = request
        failure = Failure.of(cause)
    }
    var weekFailed by mutableStateOf(false)
    var weekSports by mutableStateOf(emptySet<WeekSport>())
    var weekPage by mutableIntStateOf(0)
    internal var weekJob: Job? = null

    fun clearWeek() {
        weekJob?.cancel()
        week = null
        weekFailed = false
        weekSports = emptySet()
        weekPage = 0
    }

    // Wall clock of the newest server page under the loaded entries, also kept in the cache.
    internal var savedAt = 0L
    // Uptime of the last refresh in this process. Zero means the entries came from the cache only.
    internal var checkedAt = 0L
    internal var job: Job? = null

    val busy get() = refreshing || appending
    val canLoadMore get() = feed?.next != null && !busy && failed == null

    enum class Request { REFRESH, MORE }
}

internal const val MAX_MINE_COVERAGE_PAGES = 10

internal class FeedStore(
    private val scope: CoroutineScope,
    private val cache: FeedCache?,
    private val clock: () -> ZonedDateTime = ZonedDateTime::now,
    private val session: CookieStore? = null,
    private val training: TrainingLoader = { _, _, _ -> error("offline") },
    year: suspend (Int) -> CalendarYear = { error("offline") },
    private val load: suspend (FeedType, Cursor?) -> Feed = { _, _ -> error("offline") }
) {
    val workouts = WorkoutRepository(::changed)
    val tabs = FeedType.entries.map { FeedTab(it, workouts) }
    val offline get() = cache == null
    val calendar = CalendarState(cache == null, workouts, year)
    val ownerId get() = get(FeedType.FOLLOWING).feed?.athlete ?: get(FeedType.MINE).feed?.athlete
    private var generation = 0

    private suspend fun fetch(type: FeedType, cursor: Cursor?): Feed {
        val expected = generation
        val account = session?.account
        val requestedAt = workouts.revision
        val result = load(type, cursor)
        if (generation != expected || account != session?.account) throw StaleSession()
        if (type == FeedType.FOLLOWING && cursor == null) {
            if (ownerId != null && result.athlete != ownerId) workouts.clear()
            session?.bindOwner(result.athlete)
        } else if (ownerId != null && result.athlete != ownerId) {
            throw MarkupError("feed", "owner")
        }
        return workouts.received(result, requestedAt)
    }

    fun statsFor(id: String): AthleteStats? = tabs
        .filter { it.feed?.athlete == id && it.feed?.athleteStats != null }
        .maxByOrNull { it.savedAt }?.feed?.athleteStats

    operator fun get(type: FeedType) = tabs.first { it.type == type }

    // Reads the cache into empty tabs. True when the tab has something to show.
    suspend fun restore(type: FeedType): Boolean {
        val tab = get(type)
        if (tab.feed == null && cache != null) {
            val expected = generation
            val account = session?.account
            val snapshot = withContext(Dispatchers.IO) { cache.read(type) }
            if (expected != generation || account != session?.account) return false
            val owner = ownerId ?: session?.owner
            if (snapshot != null && tab.feed == null && owner != null && snapshot.athlete == owner &&
                (session == null || session.owner == owner)) {
                tab.feed = Feed(snapshot.workouts, snapshot.next, athlete = snapshot.athlete, athleteStats = snapshot.athleteStats)
                tab.savedAt = snapshot.savedAt
                tab.week = snapshot.week
            }
        }
        return tab.feed != null
    }

    // The first page goes on top of loaded entries. Feed.refresh decides whether the older ones stay.
    suspend fun refresh(tab: FeedTab, forceWeek: Boolean = false) {
        if (offline) return
        val job = coroutineContext[Job]
        tab.job?.takeIf { it != job }?.cancel()
        tab.job = job
        tab.appending = false
        tab.refreshing = true
        tab.failed = null
        try {
            val fresh = fetch(tab.type, null)
            if (tab.feed != null && tab.feed?.athlete != fresh.athlete) {
                tab.clearWeek()
                calendar.clear()
            }
            val changed = tab.feed?.workouts?.firstOrNull()?.id != fresh.workouts.firstOrNull()?.id
            tab.feed = tab.feed?.refresh(fresh) ?: fresh
            tab.savedAt = System.currentTimeMillis()
            tab.checkedAt = SystemClock.elapsedRealtime()
            fresh.athlete?.let(::forget)
            save(tab)
            if (tab.type == FeedType.MINE) {
                loadWeek(force = forceWeek || changed)
                ensureMineCoverage(tab, mineCutoffSeconds(clock()))
            }
        } catch (failure: Exception) {
            if (failure !is CancellationException) tab.fail(FeedTab.Request.REFRESH, failure)
            throw failure
        } finally {
            // A newer request that cancelled this one owns the flags now.
            if (tab.job == job) {
                tab.refreshing = false
                tab.job = null
            }
        }
    }

    fun refreshInBackground(tab: FeedTab, forceWeek: Boolean = false) {
        scope.launch { quietly { refresh(tab, forceWeek) } }
    }

    // Waits for any in-flight MINE request and loads pages until at least 7 days back are covered.
    suspend fun ensureMineWeekLoaded() {
        val mine = get(FeedType.MINE)
        if (offline) return
        mine.job?.join()
        val cutoff = mineCutoffSeconds(clock())
        val current = mine.feed
        if (current == null || current.coversSince(cutoff) || mine.busy) return
        val job = coroutineContext[Job]
        mine.appending = true
        mine.job = job
        mine.failed = null
        try {
            quietly { ensureMineCoverage(mine, cutoff) }
        } finally {
            if (mine.job == job) {
                mine.appending = false
                mine.job = null
            }
        }
    }

    private suspend fun ensureMineCoverage(tab: FeedTab, cutoff: Long) {
        val current = tab.feed ?: return
        try {
            loadFeedSince(tab.type, current, cutoff, onPage = { updated ->
                tab.feed = updated
                save(tab)
            }, load = ::fetch)
        } catch (e: CancellationException) {
            throw e
        } catch (e: LoginRequired) {
            throw e
        } catch (e: Exception) {
            tab.fail(FeedTab.Request.MORE, e)
            Debug.log("Лента 7д: ${Debug.failure(e)}")
        }
    }

    fun loadWeek(force: Boolean = false) {
        val mine = get(FeedType.MINE)
        if (offline || mine.feed == null) return
        val window = WeekWindow(ZonedDateTime.now())
        val cached = mine.week
        if (!force && (mine.weekJob?.isActive == true || cached != null && cached.covers(window) &&
                System.currentTimeMillis() - cached.checked in 0..59_999L)) return
        mine.weekJob?.cancel()
        mine.weekFailed = false
        mine.weekJob = scope.launch {
            try {
                mine.week = weekHistory(window, training)
                save(mine)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                mine.weekFailed = true
                Debug.log("Неделя: ${Debug.failure(e)}")
            }
        }
    }

    fun loadMore(tab: FeedTab) {
        if (offline || !tab.canLoadMore) return
        val before = tab.feed ?: return
        val cursor = before.next ?: return
        tab.appending = true
        tab.job = scope.launch {
            quietly {
                try {
                    val page = fetch(tab.type, cursor)
                    // A refresh in between replaces the feed and cancels this request.
                    tab.feed = (tab.feed ?: before).append(page)
                    save(tab)
                } catch (failure: Exception) {
                    if (failure !is CancellationException) tab.fail(FeedTab.Request.MORE, failure)
                    throw failure
                } finally {
                    if (tab.job == coroutineContext[Job]) {
                        tab.appending = false
                        tab.job = null
                    }
                }
            }
        }
    }

    fun retry(tab: FeedTab) {
        val request = tab.failed ?: return
        tab.failed = null
        if (request == FeedTab.Request.MORE) loadMore(tab) else refreshInBackground(tab)
    }

    fun find(item: Workout) = tabs.firstNotNullOfOrNull { it.feed?.workouts?.find { workout -> workout.same(item) } }

    // The lists show the change by themselves. Only the copies on disk have to be written again.
    private fun changed(id: String, edited: Boolean) {
        if (edited) calendar.changed(id)
        for (tab in tabs) if (tab.lists(id)) scope.launch { save(tab) }
    }

    // Another account signed in: its tabs must not show the previous one's entries.
    private fun forget(athlete: String) {
        for (tab in tabs) {
            val owner = tab.feed?.athlete ?: continue
            if (owner == athlete) continue
            calendar.clear()
            tab.job?.cancel()
            tab.clearWeek()
            tab.feed = null
            tab.checkedAt = 0
            scope.launch(Dispatchers.IO) { cache?.clear(tab.type) }
        }
    }

    fun clear() {
        generation++
        workouts.clear()
        for (tab in tabs) {
            tab.job?.cancel()
            tab.clearWeek()
            tab.feed = null
            tab.failed = null
            tab.checkedAt = 0
            tab.savedAt = 0
        }
        calendar.clear()
    }

    suspend fun forgetAll() {
        clear()
        withContext(Dispatchers.IO) { cache?.clear() }
    }

    private suspend fun save(tab: FeedTab) {
        val feed = tab.feed ?: return
        val savedAt = tab.savedAt
        val week = tab.week
        cache ?: return
        withContext(Dispatchers.IO) {
            runCatching { cache.write(tab.type, feed, savedAt, week) { tab.feed === feed } }
                .onFailure { Debug.log("Кеш ${tab.type}: ${Debug.failure(it)}") }
        }
    }

    private suspend fun quietly(block: suspend () -> Unit) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            // Reported by the client.
        } catch (failure: Exception) {
            Debug.log("Лента: ${Debug.failure(failure)}")
        }
    }

    companion object {
        // Sample entries never touch the network or the cache.
        fun sample(scope: CoroutineScope, source: Feed) = FeedStore(scope, null) { _, _ -> error("offline") }.apply {
            // Changes are shared by ID, and the sample file has none.
            val feed = source.copy(workouts = source.workouts.mapIndexed { i, item -> item.copy(id = item.id ?: "${i + 1}") })
            val mine = feed.workouts.filter { it.mine }
            this[FeedType.MINE].feed = feed.copy(workouts = mine)
            this[FeedType.FOLLOWING].feed = feed
            // The sample workouts are dated today.
            val today = java.time.LocalDate.now()
            calendar.show(CalendarYear(today.year,
                mapOf(today to mine.map { CalendarEntry(it.id.orEmpty(), it.title, it.sport) })))
        }
    }
}

internal fun Workout.same(other: Workout) = if (other.id == null) this == other else id == other.id

internal suspend fun loadFeedSince(
    type: FeedType,
    initial: Feed,
    cutoffSeconds: Long,
    maxPages: Int = MAX_MINE_COVERAGE_PAGES,
    onPage: suspend (Feed) -> Unit = {},
    load: suspend (FeedType, Cursor?) -> Feed
): Pair<Feed, Int> {
    var current = initial
    var extra = 0
    while (extra < maxPages && !current.coversSince(cutoffSeconds)) {
        val cursor = current.next ?: break
        val page = load(type, cursor)
        current = current.append(page)
        extra++
        onPage(current)
    }
    return current to extra
}
