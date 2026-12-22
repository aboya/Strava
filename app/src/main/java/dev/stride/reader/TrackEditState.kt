package dev.stride.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * One form over the track of an activity: crop, new segment or map visibility. [request] loads what the form
 * needs, [describe] words a failed load.
 */
internal class TrackEditState<T : Any>(
    private val expired: () -> Unit,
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
        form.load(expired, request)
    }

    // [send] returns why Strava refused, or null. True means the change is saved.
    suspend fun save(failed: String, send: suspend (T) -> String?): Boolean {
        val current = data ?: return false
        if (saving) return false
        saving = true
        refusal = null
        var saved = false
        try {
            guarded(expired) { send(current) }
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
