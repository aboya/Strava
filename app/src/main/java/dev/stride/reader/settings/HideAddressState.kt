package dev.stride.reader.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private val coordinateInputRegex = Regex("""^\s*(-?\d+(?:\.\d+)?)\s*[, ]\s*(-?\d+(?:\.\d+)?)\s*$""")

internal fun parseCoordinateSuggestion(query: String): LocationSuggestion? {
    val m = coordinateInputRegex.matchEntire(query) ?: return null
    val lat = m.groupValues[1].toDoubleOrNull()?.takeIf { it in -90.0..90.0 } ?: return null
    val lng = m.groupValues[2].toDoubleOrNull()?.takeIf { it in -180.0..180.0 } ?: return null
    val label = "Lat: $lat, Lng: $lng"
    return LocationSuggestion(
        title = label,
        locationText = label,
        city = "",
        state = "",
        country = "",
        lat = lat,
        lng = lng,
        formattedAddress = label
    )
}

/** A place typed into a search field. The screen calls [run] for each new text and cancels the previous one. */
internal class PlaceSearch(
    initial: String,
    private val failed: String,
    private val local: (String) -> LocationSuggestion? = { null },
    private val fetch: suspend (String) -> List<LocationSuggestion>
) {
    var query by mutableStateOf(initial)
    var searching by mutableStateOf(false)
        private set
    var results by mutableStateOf<List<LocationSuggestion>>(emptyList())
        private set
    var error by mutableStateOf<String?>(null)
        private set
    private val text get() = query.trim()
    val nothingFound get() = !searching && text.length >= 2 && results.isEmpty() && error == null

    fun clear() {
        results = emptyList()
        error = null
        searching = false
    }

    suspend fun run() {
        val q = text
        if (q.length < 2) return clear()
        local(q)?.let {
            clear()
            results = listOf(it)
            return
        }
        delay(320)
        searching = true
        error = null
        try {
            guarded { fetch(q) }.onSuccess { results = it }
                .onFailure { if (it !is LoginRequired) error = settingsError(it, failed) }
        } finally {
            searching = false
        }
    }
}

/** The hidden addresses of the account without Compose UI. [counted] gets their number after each load. */
internal class HideAddressState(
    private val scope: CoroutineScope,
    private val path: String,
    private val counted: (Int) -> Unit,
    private val api: AddressRequests
) {
    var version by mutableIntStateOf(0)
        private set
    var data by mutableStateOf<HideAddressData?>(null)
        private set
    var loading by mutableStateOf(true)
        private set
    var loadError by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf(false)
        private set
    var message by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
        private set
    var chosen by mutableStateOf<LocationSuggestion?>(null)
        private set
    var radius by mutableIntStateOf(600)
    val search = PlaceSearch("", localized(R.string.address_search_failed), ::parseCoordinateSuggestion) {
        api.searchLocations(it, data?.athleteLat, data?.athleteLng, path)
    }

    fun reload() {
        version++
    }

    private fun show(loaded: HideAddressData) {
        data = loaded
        counted(loaded.privateLocations.size)
    }

    suspend fun load() {
        loading = true
        loadError = null
        try {
            guarded { api.loadHideAddress(path) }.onSuccess { loaded ->
                show(loaded)
                if (loaded.radiiOptions.none { it.meters == radius }) radius = loaded.radiiOptions.firstOrNull()?.meters ?: 600
            }.onFailure { if (it !is LoginRequired) loadError = settingsError(it, localized(R.string.addresses_load_failed)) }
        } finally {
            loading = false
        }
    }

    // A chosen address is not searched for again.
    suspend fun find() = if (chosen != null) search.clear() else search.run()

    fun type(text: String) {
        search.query = text
        chosen = null
        error = null
        message = null
    }

    fun choose(place: LocationSuggestion) {
        chosen = place
        search.query = place.displayLabel
        search.clear()
        error = null
    }

    // The list is read again after each change: only Strava knows the new paths.
    private fun change(success: String, done: () -> Unit = {}, request: suspend (HideAddressData) -> Unit) {
        val current = data ?: return
        if (busy) return
        busy = true
        error = null
        message = null
        scope.launch {
            try {
                guarded {
                    request(current)
                    show(api.loadHideAddress(path))
                }.onSuccess {
                    done()
                    message = success
                }.onFailure { if (it !is LoginRequired) error = settingsError(it, localized(R.string.operation_failed)) }
            } finally {
                busy = false
            }
        }
    }

    fun add() {
        val place = chosen ?: return
        change(localized(R.string.address_added), done = {
            search.query = ""
            chosen = null
        }) { api.createPrivateLocation(it.csrfToken, it.createPath, radius, place.lat, place.lng, place.displayLabel) }
    }

    fun delete(item: PrivateLocationItem) = change(localized(R.string.address_deleted)) { api.deletePrivateLocation(it.csrfToken, item.deletePath) }

    fun reposition(item: PrivateLocationItem) = change(localized(R.string.zone_moved)) { api.regeneratePrivateLocation(it.csrfToken, item.regeneratePath) }
}
