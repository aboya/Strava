package dev.stride.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshContainer
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

// How close to the end of the list the next page is requested, in entries.
private const val PREFETCH = 4

@Composable
internal fun Timeline(session: Session) {
    val store = session.feeds
    val scope = rememberCoroutineScope()
    val state = remember(store) { TimelineState(store, store.offline, scope) }
    DisposableEffect(session, state.pinned) {
        session.workoutOpen = state.pinned
        onDispose { session.workoutOpen = false }
    }
    LaunchedEffect(state) { Debug.commands.collect { state.handle(it, session.screen) } }
    val current = state.selected
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        if (current != null) {
            WorkoutDetail(session, state, current, state.outside == current.id && current.id != null, null) {
                state.selected = null
                state.mapFirst = null
            }
        } else {
            FeedPage(session, state)
        }
        Layers(session, state)
        if (state.pinned) SnackbarHost(state.snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun WorkoutDetail(session: Session, state: TimelineState, current: Workout, outside: Boolean,
                          detail: Layer.Detail?, back: () -> Unit) {
    WorkoutScreen(current, detail == null && state.mapFirst?.same(current) == true, state.demo, state.demoChanges, state.pending != null,
        { state.submit(current, SocialAction.Kudos) }, { state.openLikers(current) },
        { state.openComments(current) }, session::expired, back, state::author, state::openAthlete, state::openLinkedWorkout,
        { page ->
            if (detail?.fromLink == true) {
                detail.workout = page
            } else if (outside) {
                state.selected = current.copy(kudos = page.kudos, comments = page.comments,
                    commentsEnabled = page.commentsEnabled, athleteId = page.athleteId)
            } else if (page.title != current.title || page.description.isNotBlank() && page.description != current.description) {
                state.replace(current) { it.copy(title = page.title, description = page.description.ifBlank { it.description }) }
            }
        }
    ) { saved, changes ->
        if (state.demo) state.demoChanges = changes
        state.replace(current) { it.copy(title = saved.title, description = saved.description, sport = saved.sport, gear = saved.gear) }
    }
}

@Composable
internal fun TimelineCard(workout: Workout, state: TimelineState, map: (() -> Unit)? = null, details: () -> Unit) {
    WorkoutCard(workout, state.demo, state.pending != null, { state.submit(workout, SocialAction.Kudos) },
        { state.openLikers(workout) }, { state.openComments(workout) }, { state.openPhotos(workout, it) },
        state.author(workout), state::openAthlete, map, details)
}

@Composable
private fun Layers(session: Session, state: TimelineState) {
    state.layers.forEachIndexed { level, layer ->
        key(level, layer) {
            BackHandler { state.pop() }
            when (layer) {
                is Layer.Detail -> WorkoutDetail(session, state, layer.workout, false, layer, state::pop)
                is Layer.Discussion -> layer.workout.let { item ->
                    Discussion(item, state.demo, state.pending != null, layer.error,
                        { state.people(if (state.demo) null else LikeSource.Activity(requireNotNull(item.id))) },
                        state::pop, { state.submit(item, SocialAction.Kudos) }, { state.openLikers(item, it) },
                        state::openAthlete) { state.submit(item, it) }
                }
                is Layer.Likers -> LikersScreen(if (layer.reply) "Лайки комментария" else "Лайки",
                    { state.people(layer.source) }, session::expired, state::pop, state::openAthlete)
                is Layer.Athlete -> AthleteScreen(layer, state, session::expired)
                is Layer.Photos -> PhotoViewer(layer, state::pop, state::openLinkedWorkout)
            }
        }
    }
}

@Composable
private fun FeedPage(session: Session, state: TimelineState) {
    val store = state.store
    val demo = state.demo
    val tab = store.tab
    val scope = rememberCoroutineScope()
    val training = state.training
    val calendar = store.calendarOpen
    val feedOpen = !calendar && !training.open
    fun refresh() {
        when {
            calendar -> store.calendar.reload()
            training.open -> training.refresh()
            state.pending == null -> store.refreshInBackground(tab, session::expired)
        }
    }
    fun closeSearch() {
        tab.searching = false
        tab.query = ""
    }
    BackHandler(enabled = tab.searching && feedOpen) { closeSearch() }
    Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        if (tab.searching && feedOpen) {
            SearchBar(tab.query, { tab.search(it, scope) }, ::closeSearch)
        } else {
            val title = when {
                demo -> "Пример ленты"
                training.open -> "Тренировки" + training.results.total?.let { " · $it" }.orEmpty()
                else -> "Лента"
            }
            FeedHeader(title, demo, session, ::refresh, if (feedOpen) ({ tab.searching = true }) else null)
        }
        val index = when {
            training.open -> store.tabs.size
            calendar -> store.tabs.size + 1
            else -> store.selected
        }
        Row(Modifier.fillMaxWidth()) {
            (store.tabs.map { it.type.label } + listOf("Тренировки", "Календарь")).forEachIndexed { i, label ->
                val selected = index == i
                Box(Modifier.weight(if (i == 0) .45f else if (i == store.tabs.size) 1.24f else 1f)) {
                    Tab(selected, onClick = { state.choose(i, selected, scope) }, modifier = Modifier.heightIn(min = 48.dp),
                        selectedContentColor = MaterialTheme.colorScheme.primary,
                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
                        Text(label, fontWeight = FontWeight.Bold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (selected) HorizontalDivider(Modifier.align(Alignment.BottomCenter), 3.dp, Orange)
                }
            }
        }
        when {
            calendar -> CalendarPage(store.calendar, session::expired, state::openFromCalendar)
            training.open -> TrainingList(state, session::expired)
            else -> FeedList(session, state)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FeedList(session: Session, state: TimelineState) {
    val store = state.store
    val demo = state.demo
    val tab = store.tab
    val refresh = { store.refreshInBackground(tab, session::expired) }
    // A tab first opened in this run asks for its first page. Cached entries show meanwhile.
    LaunchedEffect(tab) {
        if (demo || tab.checkedAt != 0L || tab.refreshing) return@LaunchedEffect
        store.restore(tab.type)
        if (tab.checkedAt == 0L && !tab.refreshing) refresh()
    }
    // A reader at the very top sees entries that a refresh puts above, instead of staying on the old first one.
    LaunchedEffect(tab) {
        var before: Pair<String?, Boolean>? = null
        snapshotFlow {
            tab.feed?.workouts?.firstOrNull()?.id to
                (tab.list.firstVisibleItemIndex == 0 && tab.list.firstVisibleItemScrollOffset == 0)
        }.collect { now ->
            val was = before
            before = now
            if (was != null && was.first != now.first && was.second) tab.list.scrollToItem(0)
        }
    }

    val query = tab.query
    val feed = tab.feed
    val workouts = remember(query, feed) {
        val term = query.trim()
        feed?.workouts.orEmpty().filter {
            it.author.contains(term, true) || it.title.contains(term, true) || it.sport.contains(term, true)
        }
    }
    // Endless scrolling. A search filters loaded entries and does not pull the rest of the feed.
    val nearEnd by remember(tab) {
        derivedStateOf {
            val layout = tab.list.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()?.index ?: return@derivedStateOf false
            last >= layout.totalItemsCount - 1 - PREFETCH
        }
    }
    LaunchedEffect(tab, nearEnd, feed, tab.canLoadMore, query) {
        if (nearEnd && query.isBlank()) store.loadMore(tab, session::expired)
    }

    val pull = rememberPullToRefreshState(enabled = { !demo })
    if (pull.isRefreshing) LaunchedEffect(true) { if (!tab.refreshing) refresh() }
    LaunchedEffect(tab, tab.refreshing) { if (tab.refreshing) pull.startRefresh() else pull.endRefresh() }

    if (!state.pinned) SnackbarHost(state.snackbar)
    if (state.pending != null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
    if (tab.failed == FeedTab.Request.REFRESH) {
        TextButton(onClick = { store.retry(tab, session::expired) }, modifier = Modifier.fillMaxWidth()) {
            Text(if (feed == null) "Не удалось загрузить тренировки. Повторить" else "Не удалось обновить ленту. Повторить")
        }
    }
    // The resting indicator waits above the list. Without the clip it shows over the tabs.
    Box(Modifier.fillMaxSize().clipToBounds().nestedScroll(pull.nestedScrollConnection)) {
        LazyColumn(
            state = tab.list,
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 16.dp)
        ) {
            if (workouts.isEmpty() && feed != null && feed.next == null && !tab.busy) item(key = "empty") {
                Text(if (query.isBlank()) "В этой части ленты нет тренировок." else "Совпадений в загруженной ленте нет.",
                    modifier = Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            itemsIndexed(workouts, key = { index, workout -> workout.id ?: "index-$index" }) { _, workout ->
                // In my own feed the map opens full screen. The rest of the card opens the details.
                val map = if (tab.type == FeedType.MINE) ({
                    state.mapFirst = workout
                    state.selected = workout
                }) else null
                TimelineCard(workout, state, map) {
                    state.mapFirst = null
                    state.selected = workout
                }
            }
            if (!demo && feed != null && query.isBlank()) item(key = "end") {
                FeedEnd(tab) { store.retry(tab, session::expired) }
            }
        }
        PullToRefreshContainer(pull, Modifier.align(Alignment.TopCenter))
    }
}

private fun TimelineState.choose(index: Int, selected: Boolean, scope: CoroutineScope) {
    if (selected) {
        if (store.calendarOpen) store.calendar.month = java.time.YearMonth.now()
        else scope.launch {
            (if (training.open) training.results.list else store.tab.list).animateScrollToItem(0)
        }
    } else {
        training.open = index == store.tabs.size
        store.calendarOpen = index == store.tabs.size + 1
        if (index < store.tabs.size) store.selected = index
    }
}

private fun FeedTab.search(text: String, scope: CoroutineScope) {
    query = text
    scope.launch { list.scrollToItem(0) }
}

@Composable
private fun FeedEnd(tab: FeedTab, retry: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(16.dp), contentAlignment = Alignment.Center) {
        when {
            tab.failed == FeedTab.Request.MORE -> TextButton(onClick = retry) {
                Text("Не удалось загрузить продолжение. Повторить")
            }
            tab.feed?.next != null -> CircularProgressIndicator(Modifier.size(28.dp), color = Orange, strokeWidth = 3.dp)
            tab.feed?.workouts?.isNotEmpty() == true -> Text("Дальше Strava ленту не отдаёт.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, fontSize = 14.sp)
        }
    }
}

@Composable
private fun FeedHeader(title: String, demo: Boolean, session: Session, refresh: () -> Unit, search: (() -> Unit)?) {
    var menu by remember { mutableStateOf(false) }
    var settings by remember { mutableStateOf(false) }
    if (settings) AccountSettings(session) { settings = false }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (demo) BackButton(session::back) else Spacer(Modifier.width(16.dp))
        Text(title, modifier = Modifier.weight(1f),
            fontSize = 23.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (search != null) IconButton(onClick = search) { Icon(Icons.Default.Search, "Поиск по ленте") }
        if (!demo) {
            IconButton(onClick = refresh) { Icon(Icons.Default.Refresh, "Обновить", tint = Orange) }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Меню") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Настройки") },
                        leadingIcon = { Icon(Icons.Default.Settings, null) },
                        onClick = { menu = false; settings = true })
                    DropdownMenuItem(text = { Text("Выйти") },
                        leadingIcon = { Icon(Icons.AutoMirrored.Filled.ExitToApp, null) },
                        onClick = { menu = false; session.logout() })
                }
            }
        }
    }
}

@Composable
private fun SearchBar(query: String, edit: (String) -> Unit, close: () -> Unit) {
    val focus = remember { FocusRequester() }
    val manager = LocalFocusManager.current
    LaunchedEffect(Unit) { focus.requestFocus() }
    TextField(
        value = query, onValueChange = edit, singleLine = true,
        modifier = Modifier.fillMaxWidth().focusRequester(focus),
        placeholder = { Text("Имя, тренировка или спорт", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        leadingIcon = { BackButton(close) },
        trailingIcon = {
            if (query.isNotEmpty()) IconButton(onClick = { edit("") }) { Icon(Icons.Default.Clear, "Очистить") }
        },
        colors = TextFieldDefaults.colors(focusedContainerColor = MaterialTheme.colorScheme.surface,
            unfocusedContainerColor = MaterialTheme.colorScheme.surface, focusedIndicatorColor = Orange),
        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
        keyboardActions = KeyboardActions(onSearch = { manager.clearFocus() })
    )
}
