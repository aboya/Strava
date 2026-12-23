package dev.stride.reader.workout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.R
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
                is HttpFailure -> localized(R.string.strava_form_http, it.status)
                else -> localized(R.string.manual_form_failed)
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
                    is HttpFailure -> if (it.status == 422) localized(R.string.manual_values_rejected)
                        else localized(R.string.strava_error_http, it.status)
                    else -> localized(R.string.workout_create_failed)
                }
            }
            return result.getOrNull()
        } finally {
            saving = false
        }
    }
}
