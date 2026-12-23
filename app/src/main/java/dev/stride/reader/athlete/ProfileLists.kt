package dev.stride.reader.athlete

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun profileError(e: Throwable) = when (e) {
    is HttpFailure -> localized(R.string.strava_answer_http, e.status)
    is java.net.SocketTimeoutException -> localized(R.string.strava_timeout)
    is java.io.IOException -> localized(R.string.network_error)
    else -> localized(R.string.data_read_failed)
}

// Owned by the profile, so leaving a subtab does not interrupt a search or discard its pages.
internal class ProfilePages<T>(
    private val scope: CoroutineScope,
    private val identity: (T) -> Any,
    private val load: suspend (Int) -> AthleteList<T>
) {
    private val seen = mutableSetOf<Any>()
    private val entries = mutableStateListOf<T>()
    val items get() = entries.toList()
    var more by mutableStateOf(true)
        private set
    var failure by mutableStateOf<String?>(null)
        private set
    var loading by mutableStateOf(false)
        private set
    private var page = 1
    private var loadAll = false

    fun next(all: Boolean = false) {
        if (all) loadAll = true
        if (!more || loading) return
        loading = true
        failure = null
        scope.launch {
            try {
                do {
                    val result = load(page)
                    val added = result.items.filter { seen.add(identity(it)) }
                    entries.addAll(added)
                    // Stop if the server keeps returning the same page.
                    more = result.more && added.isNotEmpty()
                    page++
                } while (loadAll && more)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: LoginRequired) {
            // Reported by the client.
        } catch (e: Exception) {
                failure = profileError(e)
            } finally {
                loading = false
            }
        }
    }
}

internal fun List<Person>.matchingName(query: String): List<Person> {
    val term = query.trim()
    return if (term.isEmpty()) this else filter { it.name.contains(term, ignoreCase = true) }
}

internal class ConnectionList(val pages: ProfilePages<Person>) {
    var query by mutableStateOf("")
    val scroll = LazyListState()
}

@Composable
internal fun ConnectionsTab(
    profile: AthleteOverview, lists: Map<Connections, ConnectionList>, selected: Connections,
    select: (Connections) -> Unit, open: (Person) -> Unit
) {
    val focus = LocalFocusManager.current
    val options = if (profile.mine) Connections.entries else Connections.entries.take(2)
    ScrollableTabRow(selected.ordinal, edgePadding = 0.dp) {
        options.forEach { type ->
            val count = when (type) {
                Connections.FOLLOWING -> profile.info.following
                Connections.FOLLOWERS -> profile.info.followers
                else -> null
            }
            Tab(selected == type, onClick = {
                focus.clearFocus()
                select(type)
            }, text = { Text(type.label + (count?.let { " · $it" } ?: ""), maxLines = 1) },
                selectedContentColor = Orange, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    key(selected) {
        val list = lists.getValue(selected)
        val pages = list.pages
        val scope = rememberCoroutineScope()
        RoundedSearch(list.query, stringResource(R.string.search_by_name), stringResource(R.string.search), { pages.next(all = true) }) {
            list.query = it
            if (it.isNotEmpty()) pages.next(all = true)
            scope.launch { list.scroll.scrollToItem(0) }
        }
        val names = pages.items
        val filtered = remember(names, list.query) { names.matchingName(list.query) }
        ProfileList(pages, filtered, list.scroll, list.query.isNotBlank(), key = { it.id }) { person ->
            PersonRow(person) { focus.clearFocus(); open(person) }
        }
    }
}

@Composable
internal fun <T> ProfileList(
    pages: ProfilePages<T>, visible: List<T> = pages.items,
    scroll: LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),
    searching: Boolean = false, key: ((T) -> Any)? = null, row: @Composable (T) -> Unit
) {
    val failure = pages.failure
    if (failure != null) {
        TextButton(onClick = { pages.next() }) { Text(stringResource(R.string.failure_retry, failure)) }
    } else if (pages.loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
    }
    if (!pages.more && visible.isEmpty()) ProfileNotice(if (searching) stringResource(R.string.nobody_found) else stringResource(R.string.list_empty))
    LazyColumn(Modifier.fillMaxSize(), state = scroll) {
        items(visible, key = key) { row(it) }
        if (pages.more && failure == null) {
            item {
                LaunchedEffect(pages, pages.items.size) { pages.next() }
                Spacer(Modifier.height(1.dp))
            }
        }
    }
}
