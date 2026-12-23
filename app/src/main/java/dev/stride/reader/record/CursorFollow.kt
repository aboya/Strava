package dev.stride.reader.record

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.Camera
import dev.stride.reader.MapPoint
import kotlinx.coroutines.delay

/**
 * The map of a recording follows the cursor. A gesture lets the map go for [PAUSE_MS] and then it returns,
 * the button turns following off for good.
 */
internal class CursorFollow {
    // Null: the map fits the route itself.
    val camera = mutableStateOf<Camera?>(null)
    var on by mutableStateOf(true)
        private set
    // The user looks at another place for a while.
    var away by mutableStateOf(false)
        private set
    // Each gesture starts the pause again.
    var gestures by mutableIntStateOf(0)
        private set
    private var centered = false

    fun moved(location: MapPoint?) {
        if (on && !away) center(location)
    }

    fun gesture() {
        if (!on) return
        away = true
        gestures++
    }

    /** The «◎» button. The map has just fitted the whole track when there is one: leave time to look at it. */
    fun fitted(hasTrack: Boolean, location: MapPoint?) {
        if (hasTrack) gesture() else center(location)
    }

    fun toggle(location: MapPoint?) {
        if (on && !away) {
            on = false
            return
        }
        on = true
        away = false
        center(location)
    }

    // Restarted by every change of on, away and gestures.
    suspend fun comeBack() {
        if (!on || !away) return
        delay(PAUSE_MS)
        away = false
    }

    // Keeps the zoom the user has chosen, unless it shows a whole region.
    private fun center(location: MapPoint?) {
        location ?: return
        val now = camera.value
        val zoom = now?.zoom?.takeIf { centered && it >= 12.0 } ?: 16.5
        camera.value = Camera(location.x, location.y, zoom, now?.bearing ?: 0.0)
        centered = true
    }

    companion object {
        const val PAUSE_MS = 7_000L
    }
}
