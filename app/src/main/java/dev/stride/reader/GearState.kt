package dev.stride.reader

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

internal interface GearRequests {
    suspend fun load(): GearData
    suspend fun createBike(csrf: String, draft: BikeDraft)
    suspend fun setBikeRetired(csrf: String, bikeId: String, retire: Boolean)
    suspend fun deleteBike(csrf: String, bikeId: String)
    suspend fun createShoe(athleteId: String, csrf: String, draft: ShoeDraft)
    suspend fun updateShoe(athleteId: String, csrf: String, shoeId: String, draft: ShoeDraft)
    suspend fun setShoeRetired(athleteId: String, csrf: String, shoeId: String, retire: Boolean)
    suspend fun deleteShoe(athleteId: String, csrf: String, shoeId: String)
}

/**
 * The gear lists and their changes without Compose UI. One change runs at a time and the lists are read
 * again after it. [notify] gets the message for a snackbar.
 */
internal class GearState(
    private val expired: () -> Unit,
    private val notify: suspend (String) -> Unit,
    private val api: GearRequests = GearApi
) {
    val lists = Section<GearData>()
    val gear get() = lists.value
    var busy by mutableStateOf(false)
        private set

    suspend fun load() = lists.load(expired, api::load)

    // Strava keeps the token on the settings page, so each change uses the one that came with the lists.
    // [done] closes the dialog. A failed refresh does not turn a saved change into a failed one.
    suspend fun change(message: String, done: () -> Unit = {}, block: suspend GearRequests.(GearData) -> Unit) {
        val current = gear ?: return
        if (busy) return
        busy = true
        val result = try {
            guarded(expired) { api.block(current) }.onSuccess {
                load()
                done()
            }
        } finally {
            busy = false
        }
        val failure = result.exceptionOrNull()
        if (failure is LoginRequired) return
        notify(when {
            failure != null -> settingsError(failure, "Не удалось обновить снаряжение")
            lists.failed -> "$message. Список не обновился (${lists.failure?.message})"
            else -> message
        })
    }
}
