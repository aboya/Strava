package dev.stride.reader.workout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.activity.CreateSegmentData
import dev.stride.reader.activity.MapVisibilityData
import dev.stride.reader.activity.SegmentCheckResult
import dev.stride.reader.activity.TruncateLoadData

/**
 * One form over the track of an activity: crop, new segment or map visibility. [request] loads what the form
 * needs, [describe] words a failed load.
 */
internal class TrackEditState<T : Any>(
    private val describe: (Failure) -> String,
    private val request: suspend () -> T
) {
    val form = Section<T>()
    val data get() = form.value
    private var refusal by mutableStateOf<String?>(null)
    val error get() = refusal ?: form.failure?.let(describe)
    // Stays true after success, the screen closes then.
    var saving by mutableStateOf(false)
        private set

    suspend fun load() {
        refusal = null
        form.load(request)
    }

    // [send] returns why Strava refused, or null. True means the change is saved.
    suspend fun save(failed: String, send: suspend (T) -> String?): Boolean {
        val current = data ?: return false
        if (saving) return false
        saving = true
        refusal = null
        var saved = false
        try {
            guarded { send(current) }
                .onSuccess {
                    refusal = it
                    saved = it == null
                }
                .onFailure { if (it !is LoginRequired) refusal = "$failed (${Failure.of(it).message})" }
        } finally {
            saving = saved
        }
        return saved
    }
}

internal fun cropLoadError(failure: Failure): String =
    if (failure.status == 403) "Strava не разрешает обрезку этой тренировки (HTTP 403)."
    else "Не удалось загрузить данные для обрезки (${failure.message})."

/** What the three forms load and send for one activity. A demo shows sample tracks and sends nothing. */
internal class TrackEdits(private val item: Workout, private val demo: Boolean, private val api: TrackEditRequests) {
    fun crop() = TrackEditState(::cropLoadError) { if (demo) demoTruncateData() else api.loadTruncate(item) }

    suspend fun crop(form: TrackEditState<TruncateLoadData>, start: Int, end: Int) = form.save("Не удалось обрезать тренировку") {
        if (!demo) api.truncateActivity(item.activityId, it.token, it.csrf, start, end)
        null
    }

    fun segment(csrf: String?) = TrackEditState({ "Не удалось загрузить данные для создания сегмента (${it.message})" }) {
        if (demo) demoCreateSegmentData() else api.loadCreateSegment(item, csrf)
    }

    // [created] gets the ID of the new segment when Strava names it.
    suspend fun createSegment(form: TrackEditState<CreateSegmentData>, name: String, range: IntRange, onlyMe: Boolean,
                              created: (String?) -> Unit) {
        var id: String? = null
        val saved = form.save("Не удалось создать сегмент") {
            if (demo) return@save null
            val refused = api.checkSegments(item.activityId, it.csrf, range.first, range.last).reason
            if (!refused.isNullOrBlank()) return@save refused
            id = api.createSegment(item.activityId, it.csrf, name, range.first, range.last, if (onlyMe) it.athleteId else null)
            null
        }
        if (saved) created(id)
    }

    fun visibility() = TrackEditState({ "Не удалось загрузить настройки видимости карты (${it.message})" }) {
        if (demo) demoVisibilityData() else api.loadMapVisibility(item.activityId)
    }

    suspend fun saveVisibility(form: TrackEditState<MapVisibilityData>, hidden: List<IntRange>) =
        form.save("Не удалось сохранить видимость карты") {
            if (!demo) api.saveMapVisibility(item.activityId, it.csrf, hidden, it.length)
            null
        }
}

/** The part of the track others see: points [start]..[end], or nothing when [hideAll]. */
internal data class VisiblePart(val hideAll: Boolean, val start: Int, val end: Int) {
    // Ranges of points to hide, as the form sends them.
    fun hidden(lastIndex: Int): List<IntRange> = when {
        hideAll -> listOf(0..lastIndex)
        else -> listOf(0 until start, end + 1..lastIndex).filterNot { it.isEmpty() }
    }

    companion object {
        // Strava marks each point: 0 is visible.
        fun of(privacy: List<Int>, lastIndex: Int): VisiblePart {
            if (privacy.isNotEmpty() && privacy.all { it != 0 }) return VisiblePart(true, 0, lastIndex)
            val start = privacy.indexOf(0).coerceIn(0, lastIndex)
            val end = if (privacy.isEmpty()) lastIndex else privacy.lastIndexOf(0).coerceIn(start, lastIndex)
            return VisiblePart(false, start, end)
        }
    }
}
