package dev.stride.reader.map

import android.content.Context
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.google.gson.Gson
import dev.stride.reader.*
import dev.stride.reader.feed.FeedStore
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest

internal data class MapViewState(
    val mode: ExploreMode = ExploreMode.ROUTES,
    val sport: ExploreSport = ExploreSport.ALL,
    val heat: Boolean = false,
    val camera: Camera? = null,
    val freeRotation: Boolean = false,
    val showLocation: Boolean = false
) {
    fun encode(): String = gson.toJson(this)

    companion object {
        private val gson = Gson()

        fun decode(json: String?): MapViewState {
            if (json == null) return MapViewState()
            return runCatching {
                val state = gson.fromJson(json, MapViewState::class.java)
                // Gson may return null for an enum removed in a future version.
                requireNotNull(state.mode)
                requireNotNull(state.sport)
                if (state.mode == ExploreMode.SEGMENTS) {
                    require(state.sport == ExploreSport.ALL || state.sport.segmentType != null)
                }
                state.camera?.let {
                    require(it.x.isFinite() && it.y in 0.0..1.0 && it.zoom in 1.0..19.0 && it.bearing in 0.0..360.0)
                }
                state
            }.getOrElse { MapViewState() }
        }
    }
}

@Composable
internal fun rememberMapBrowser(store: FeedStore): MapBrowser {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences("maps", Context.MODE_PRIVATE) }
    val key = remember(store) { "view-${store.ownerId ?: "local"}" }
    val browser = retain("browser", store, prefs) {
        MapBrowser(store, MapViewState.decode(prefs.getString(key, null)))
    }
    fun save(view: MapViewState) {
        prefs.edit().putString(key, view.encode()).apply()
    }
    LaunchedEffect(browser) {
        snapshotFlow { browser.viewState() }.collectLatest {
            delay(250) // Let a continuous pan or pinch finish before writing.
            save(it)
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(browser, lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) save(browser.viewState())
        }
        lifecycle.addObserver(observer)
        onDispose {
            lifecycle.removeObserver(observer)
            save(browser.viewState())
        }
    }
    return browser
}
