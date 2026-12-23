package dev.stride.reader.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.R

/**
 * The gear lists and their changes without Compose UI. One change runs at a time and the lists are read
 * again after it. [notify] gets the message for a snackbar.
 */
internal class GearState(
    private val notify: suspend (String) -> Unit,
    private val api: GearRequests
) {
    val lists = Section<GearData>()
    val gear get() = lists.value
    var busy by mutableStateOf(false)
        private set

    suspend fun load() = lists.load(api::load)

    // Strava keeps the token on the settings page, so each change uses the one that came with the lists.
    // [done] closes the dialog. A failed refresh does not turn a saved change into a failed one.
    suspend fun change(message: String, done: () -> Unit = {}, block: suspend GearRequests.(GearData) -> Unit) {
        val current = gear ?: return
        if (busy) return
        busy = true
        val result = try {
            guarded { api.block(current) }.onSuccess {
                load()
                done()
            }
        } finally {
            busy = false
        }
        val failure = result.exceptionOrNull()
        if (failure is LoginRequired) return
        notify(when {
            failure != null -> settingsError(failure, localized(R.string.gear_refresh_failed))
            lists.failed -> localized(R.string.gear_list_stale, message, lists.failure?.message)
            else -> message
        })
    }
}
