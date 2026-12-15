package dev.stride.reader

import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun starBody(id: String, star: Boolean): String {
    require(id.matches(Regex("[1-9][0-9]{0,18}")))
    return """{"segmentId":${id.toLong()},"star":$star}"""
}

internal fun starredIds(body: String): Set<String> =
    JsonParser.parseString(body).asJsonObject.getAsJsonObject("me").getAsJsonArray("starredSegmentIds")
        .mapTo(mutableSetOf()) { it.asString.also { id -> require(id.toLong() > 0) } }

// Shared by every open layer. A mutation can finish after the card that launched it is gone.
internal class SegmentStars(
    private val scope: CoroutineScope,
    private val read: suspend () -> Set<String>,
    private val write: suspend (String, Boolean) -> Unit,
    private val failure: (Exception) -> Unit
) {
    private var ids by mutableStateOf<Set<String>?>(null)
    private var loading = false
    private val changes = mutableStateMapOf<String, Boolean>()
    private val pending = mutableStateMapOf<String, Boolean>()
    var revision by mutableIntStateOf(0)
        private set

    fun value(id: String, initial: Boolean?) = pending[id] ?: changes[id] ?: ids?.contains(id) ?: initial
    fun busy(id: String) = id in pending

    fun retained(rows: List<SavedSegment>) = rows.filter { changes[it.id] != false }

    fun missingAdditions(rows: List<SavedSegment>): Boolean {
        val known = rows.mapTo(mutableSetOf()) { it.id }
        return changes.any { (id, added) -> added && id !in known }
    }

    fun ensureLoaded() {
        if (ids != null || loading) return
        loading = true
        scope.launch {
            try {
                ids = read()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure(e)
            } finally {
                loading = false
            }
        }
    }

    fun toggle(id: String, initial: Boolean?) {
        if (busy(id)) return
        val current = value(id, initial) ?: return ensureLoaded()
        pending[id] = !current
        scope.launch {
            try {
                write(id, !current)
                changes[id] = !current
                revision++
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure(e)
            } finally {
                pending.remove(id)
            }
        }
    }
}

internal val LocalSegmentStars = staticCompositionLocalOf<SegmentStars> { error("Missing segment stars") }

@Composable
internal fun SegmentStar(id: String, initial: Boolean?) {
    val stars = LocalSegmentStars.current
    val starred = stars.value(id, initial)
    if (starred == null) LaunchedEffect(stars) { stars.ensureLoaded() }
    IconButton({ stars.toggle(id, initial) }, Modifier.size(40.dp), enabled = !stars.busy(id)) {
        when (starred) {
            true -> Icon(Icons.Default.Star, "Убрать из любимых", Modifier.size(24.dp), tint = Orange)
            false -> Icon(androidx.compose.ui.res.painterResource(R.drawable.ic_star_outline),
                "Добавить в любимые", Modifier.size(24.dp), tint = Orange)
            null -> Text("…", color = Orange, fontSize = 20.sp)
        }
    }
}
