package dev.stride.reader.workout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.activity.ManualWorkoutDraft
import dev.stride.reader.activity.ManualWorkoutException
import dev.stride.reader.activity.ManualWorkoutForm

/** The form of a workout added by hand: its page and the request that creates the activity. */
internal class ManualWorkoutState(private val api: ManualWorkoutRequests) {
    var version by mutableIntStateOf(0)
        private set
    var form by mutableStateOf<ManualWorkoutForm?>(null)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set
    var submitError by mutableStateOf<String?>(null)
        private set
    var saving by mutableStateOf(false)
        private set

    fun reload() {
        version++
    }

    suspend fun load() {
        loadError = null
        guarded { api.manualWorkoutForm() }.onSuccess { form = it }.onFailure {
            loadError = when (it) {
                is LoginRequired -> null
                is ManualWorkoutException -> it.message
                is HttpFailure -> "Не удалось загрузить форму Strava (HTTP ${it.status})."
                else -> "Не удалось загрузить форму ручной тренировки."
            }
        }
    }

    // The ID of the new activity, or null when it was not created.
    suspend fun create(draft: ManualWorkoutDraft): String? {
        val current = form ?: return null
        if (saving) return null
        saving = true
        submitError = null
        try {
            val result = guarded { api.createManualWorkout(current, draft) }
            result.onFailure {
                submitError = when (it) {
                    is LoginRequired -> null
                    is ManualWorkoutException -> it.message
                    is HttpFailure -> if (it.status == 422) "Strava отклонила значения. Проверьте дату, время и дистанцию."
                        else "Ошибка Strava (HTTP ${it.status})."
                    else -> "Не удалось создать тренировку. Проверьте подключение."
                }
            }
            return result.getOrNull()
        } finally {
            saving = false
        }
    }
}
