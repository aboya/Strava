package dev.stride.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.activity.ActivityApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal interface DetailRequests {
    suspend fun details(item: Workout): Details
    suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean = false): Profile?
    suspend fun lapData(details: Details): String
    suspend fun route(item: Workout, headers: StreamHeaders?): Route?
    suspend fun bestEfforts(details: Details): List<ResultRow>
}

internal data class Measurements(val profile: Profile?, val device: List<Split> = emptyList(),
                                 val error: String? = null, val splitsPending: Boolean = false)

internal val Workout.hasMapPreview get() = mapUrl != null || darkMapUrl != null
internal val Workout.hasEfforts get() = sport in setOf("Бег", "Трейл", "VirtualRun", "Велосипед", "Велотренажёр")

internal fun detailError(failure: Throwable) = when (failure) {
    is HttpFailure -> "HTTP ${failure.status}"
    is LoginRequired -> "Требуется вход"
    is java.io.IOException -> "Ошибка сети"
    else -> "Неизвестный формат данных"
}

// Keep failures local to each section. Cancellation and an expired login affect the whole screen.
private suspend fun <T> sectionResult(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: LoginRequired) {
    throw e
} catch (e: Exception) {
    Result.failure(e)
}

internal class DetailLoad(private val requests: DetailRequests = ActivityApi) {
    var page by mutableStateOf<Details?>(null)
    var failed by mutableStateOf(false)
        private set
    var measured by mutableStateOf<Measurements?>(null)
        private set
    var route by mutableStateOf<Route?>(null)
        private set
    var routeFailed by mutableStateOf(false)
        private set
    var best by mutableStateOf<Result<List<ResultRow>>?>(null)
        private set

    fun demo(item: Workout) {
        val sampleTitles = listOf("Утренняя пробежка", "Темповый бег", "Восстановительная")
        page = Details(item, item.mine, segments = if (item.mine) sampleSegments() else emptyList(),
            companions = if (item.mine) demoPeople.mapIndexed { idx, person ->
                CompanionAthlete(person.name, person.avatar, person.id, "900${idx + 1}", sampleTitles[idx % sampleTitles.size],
                    person.location, person.following, person.private)
            } else emptyList(),
            hasRoute = item.mine, matched = if (item.mine && item.usesShoes) sampleMatchedRuns(item.id) else null)
        val data = if (item.mine) sampleProfile() else null
        measured = Measurements(data, data?.let { sampleLaps(it) }.orEmpty())
        best = Result.success(if (item.mine) listOf(ResultRow("1K", "2:44    2:45 /km", range = 442..492)) else emptyList())
    }

    suspend fun load(item: Workout, fresh: (Workout) -> Unit = {}, knownRoute: Boolean = item.hasMapPreview) = coroutineScope {
        val details = async {
            val result = sectionResult { requests.details(item) }
            failed = result.isFailure
            page = result.getOrNull()
            page?.also { fresh(it.workout) }
        }
        launch {
            if (knownRoute || details.await()?.hasRoute == true) loadRoute(item) { details.await() }
        }
        launch {
            val data = details.await()
            if (data != null && item.hasEfforts) loadBest(data)
        }
        loadMeasurements(item) { details.await() }
    }

    // GETs can start with the activity ID alone. If the server requires the page headers,
    // retry once with them. A successful early request is never repeated when the page arrives.
    private suspend fun <T> readStreams(awaitPage: suspend () -> Details?,
                                        read: suspend (StreamHeaders?) -> T): T {
        val headers = page?.streams
        return try {
            read(headers)
        } catch (e: HttpFailure) {
            if (headers != null || e.status != 403) throw e
            read(awaitPage()?.streams ?: throw e)
        }
    }

    suspend fun loadRoute(item: Workout, awaitPage: suspend () -> Details? = { page }) {
        routeFailed = false
        route = sectionResult { readStreams(awaitPage) { requests.route(item, it) } }.getOrNull()
        routeFailed = route == null
    }

    suspend fun loadBest(data: Details) {
        best = null
        best = sectionResult { requests.bestEfforts(data) }
    }

    suspend fun loadMeasurements(item: Workout, awaitPage: suspend () -> Details? = { page }) = coroutineScope {
        measured = null
        val samples = async {
            val result = sectionResult { readStreams(awaitPage) { requests.profile(item, it, keepStreams = true) } }
            result.getOrNull()?.let { measured = Measurements(it, splitsPending = true) }
            result
        }
        val data = awaitPage()
        // Heart rate and power charts also use laps in sports without a splits table.
        val laps = if (data?.showLaps == true) {
            async { sectionResult { requests.lapData(data) }.getOrNull() }
        } else null
        val result = samples.await()
        val raw = result.getOrNull()
        val profile = if (raw != null && data != null) raw.withPageTimes(data.workout) else raw
        if (profile != null && laps != null) measured = Measurements(profile, splitsPending = true)
        val device = laps?.await()?.let { body ->
            sectionResult { withContext(Dispatchers.Default) { parseLaps(body, profile?.streams) } }.getOrNull()
        }
        measured = if (profile == null && device != null) Measurements(device)
            else Measurements(profile, device?.splits.orEmpty(), result.exceptionOrNull()?.let(::detailError))
    }
}

// Only these two totals come from HTML. All intervals and curves use the sensor timestamps.
private fun Profile.withPageTimes(item: Workout): Profile {
    val movingTime = clockSeconds(item.stat("В движении"))?.takeIf { it > 0 }?.toDouble() ?: moving
    val elapsedTime = (clockSeconds(item.stat("Общее время")) ?: item.elapsedSeconds)?.takeIf { it > 0 }?.toDouble() ?: elapsed
    return if (movingTime == moving && elapsedTime == elapsed) this else copy(moving = movingTime, elapsed = elapsedTime)
}
