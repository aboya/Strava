package dev.stride.reader

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.SaveableStateHolder
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * What an open screen keeps while another one covers it. Only the top screen is composed, so `remember` lasts
 * until the next screen opens. Values here and the work in [scope] last until the screen itself closes.
 */
internal class Retained(parent: CoroutineScope) {
    // No frame clock: scrolling and animations need the scope of the composition.
    val scope = CoroutineScope(parent.coroutineContext + SupervisorJob(parent.coroutineContext[Job]))
    private class Value(val inputs: List<Any?>, val value: Any?)
    private class Load(val inputs: List<Any?>, val job: Job)
    private val values = mutableMapOf<String, Value>()
    private val loads = mutableMapOf<String, Load>()

    // Like remember: made again when the inputs change.
    @Suppress("UNCHECKED_CAST")
    fun <T> get(name: String, inputs: List<Any?>, make: () -> T): T {
        val known = values[name]?.takeIf { it.inputs == inputs } ?: Value(inputs, make()).also { values[name] = it }
        return known.value as T
    }

    // Starts the work once for these inputs. New inputs cancel what still runs for the old ones.
    fun once(name: String, inputs: List<Any?>, block: suspend () -> Unit) {
        val known = loads[name]
        if (known?.inputs == inputs) return
        known?.job?.cancel()
        loads[name] = Load(inputs, scope.launch { block() })
    }

    fun close() {
        scope.cancel()
        values.clear()
        loads.clear()
    }
}

internal val LocalRetained = staticCompositionLocalOf<Retained?> { null }

// remember for state that must survive a screen opened on top. The name is unique within the screen.
@Composable
internal fun <T> retain(name: String, vararg inputs: Any?, make: () -> T): T {
    val retained = LocalRetained.current
    return remember(retained, name, *inputs) {
        if (retained == null) make() else retained.get(name, inputs.toList(), make)
    }
}

// LaunchedEffect for loading: goes on under another screen and does not start over on return.
@Composable
internal fun LoadOnce(name: String, vararg inputs: Any?, block: suspend () -> Unit) {
    val retained = LocalRetained.current
    LaunchedEffect(retained, name, *inputs) {
        if (retained == null) block() else retained.once(name, inputs.toList(), block)
    }
}

// For requests that the screen starts and that must finish when it is covered.
@Composable
internal fun screenScope(): CoroutineScope {
    val composition = rememberCoroutineScope()
    return LocalRetained.current?.scope ?: composition
}

/** The open screens by place: "feed", the open workout and each Layer, which is compared by identity. */
internal class Screens(private val scope: CoroutineScope) {
    // The id names the saved state of the screen, also after the process was killed.
    class Entry(val place: Any, val id: String, val retained: Retained)

    private val entries = mutableListOf<Entry>()
    private var last = 0

    private fun Entry.at(other: Any) = place === other || other is String && place == other

    fun entry(place: Any): Entry =
        entries.find { it.at(place) } ?: open(place, if (place is String) place else "layer-${++last}")

    fun restore(place: Any, id: String) {
        last = maxOf(last, id.substringAfter("layer-", "").toIntOrNull() ?: 0)
        open(place, id)
    }

    private fun open(place: Any, id: String) = Entry(place, id, Retained(scope)).also { entries += it }

    // Closes the screens that are gone and returns their ids.
    fun keep(places: List<Any>): List<String> {
        val gone = entries.filter { entry -> places.none { entry.at(it) } }
        entries -= gone.toSet()
        gone.forEach { it.retained.close() }
        return gone.map { it.id }
    }
}

/** Screens that one screen opens over itself, the last one is on top. Each has its own [Retained]. */
internal class Panes<T : Any>(scope: CoroutineScope, first: T? = null) {
    private val stack = mutableStateListOf<T>().apply { if (first != null) add(first) }
    val screens = Screens(scope)
    val open: List<T> get() = stack.toList()

    fun open(pane: T) {
        stack += pane
    }

    fun close(pane: T) {
        stack.remove(pane)
    }
}

@Composable
internal fun paneStates(panes: Panes<*>): SaveableStateHolder {
    val states = rememberSaveableStateHolder()
    val open = panes.open
    SideEffect { panes.screens.keep(open).forEach(states::removeState) }
    return states
}

@Composable
internal fun <T : Any> SaveableStateHolder.Show(panes: Panes<T>, pane: T, content: @Composable () -> Unit) {
    val entry = panes.screens.entry(pane)
    SaveableStateProvider(entry.id) {
        CompositionLocalProvider(LocalRetained provides entry.retained, content = content)
    }
}
