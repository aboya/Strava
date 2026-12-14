package dev.stride.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

internal fun profileError(e: Exception) = when (e) {
    is HttpFailure -> "Ответ Strava · HTTP ${e.status}"
    is java.net.SocketTimeoutException -> "Strava не ответила вовремя"
    is java.io.IOException -> "Ошибка сети"
    else -> "Не удалось прочитать данные"
}

// Owned by the profile, so leaving a subtab does not interrupt a search or discard its pages.
internal class ProfilePages<T>(
    private val scope: CoroutineScope,
    private val expired: () -> Unit,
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
                expired()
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
        RoundedSearch(list.query, "Поиск по имени", "Поиск", { pages.next(all = true) }) {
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
        TextButton(onClick = { pages.next() }) { Text("$failure · Повторить") }
    } else if (pages.loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
    }
    if (!pages.more && visible.isEmpty()) ProfileNotice(if (searching) "Никого не найдено." else "Список пуст.")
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

@Composable
internal fun RoundedSearch(query: String, label: String, placeholder: String, focused: () -> Unit = {}, edit: (String) -> Unit) {
    val focus = LocalFocusManager.current
    val colors = MaterialTheme.colorScheme
    val style = MaterialTheme.typography.bodyMedium
    BasicTextField(
        value = query,
        onValueChange = edit,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp)
            .semantics { contentDescription = label }
            .onFocusChanged { if (it.isFocused) focused() },
        singleLine = true,
        textStyle = style.copy(color = colors.onSurface),
        cursorBrush = SolidColor(Orange),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { focus.clearFocus() })
    ) { input ->
        Box {
            Box(Modifier.matchParentSize().padding(vertical = 6.dp)
                .background(colors.onSurface.copy(alpha = 0.07f), CircleShape))
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(start = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Search, null, Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                Box(Modifier.weight(1f).padding(horizontal = 8.dp, vertical = 12.dp)) {
                    if (query.isEmpty()) Text(placeholder, style = style, color = colors.onSurfaceVariant)
                    input()
                }
                if (query.isNotEmpty()) IconButton(onClick = {
                    edit("")
                }) { Icon(Icons.Default.Close, "Очистить", Modifier.size(18.dp), tint = colors.onSurfaceVariant) }
            }
        }
    }
}
