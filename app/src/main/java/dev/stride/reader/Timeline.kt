package dev.stride.reader

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshContainer
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected as semanticsSelected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// How close to the end of the list the next page is requested, in entries.
private const val PREFETCH = 4

@Composable
internal fun Timeline(session: Session, settings: () -> Unit) {
    CompositionLocalProvider(LocalFavorites provides rememberFavorites(session.feeds)) {
        TimelineContent(session, settings)
    }
}

@Composable
private fun TimelineContent(session: Session, settings: () -> Unit) {
    val store = session.feeds
    val scope = rememberCoroutineScope()
    val state = remember(store) { TimelineState(store, store.offline, scope) }
    DisposableEffect(session, state.pinned) {
        session.workoutOpen = state.pinned
        onDispose { session.workoutOpen = false }
    }
    LaunchedEffect(state) { Debug.commands.collect { state.handle(it, session.screen) } }
    val current = state.selected
    val stars = remember(state, store.ownerId) {
        SegmentStars(scope,
            read = { if (state.demo) emptySet() else Workouts.starredSegments(store.actions) },
            write = { id, star -> if (!state.demo) Workouts.setStarred(id, star, store.actions) },
            failure = { error ->
                if (error is LoginRequired) session.expired()
                else scope.launch { state.snackbar.showSnackbar("Не удалось обновить любимые сегменты") }
            })
    }
    CompositionLocalProvider(LocalSegmentStars provides stars) {
        TimelineLayers(session, state, current, settings)
    }
}

@Composable
private fun TimelineLayers(session: Session, state: TimelineState, current: Workout?, settings: () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        if (current != null) {
            WorkoutDetail(session, state, current, state.outside == current.id && current.id != null, null) {
                state.selected = null
                state.mapFirst = null
            }
        } else {
            FeedPage(session, state, settings)
        }
        Layers(session, state)
        if (state.pinned) SnackbarHost(state.snackbar, Modifier.align(Alignment.BottomCenter))
    }
}

@Composable
private fun WorkoutDetail(session: Session, state: TimelineState, current: Workout, outside: Boolean,
                          detail: Layer.Detail?, back: () -> Unit) = key(current.id) {
    WorkoutScreen(current, detail?.mapFirst ?: (state.mapFirst?.same(current) == true), state.demo, state.demoChanges, state.pending != null,
        { state.submit(current, SocialAction.Kudos) }, { state.openLikers(current) },
        { state.openComments(current) }, session::expired, back, state,
        { page ->
            if (detail?.fromLink == true) {
                detail.workout = page
            } else if (outside) {
                state.selected = current.copy(kudos = page.kudos, comments = page.comments,
                    commentsEnabled = page.commentsEnabled, athleteId = page.athleteId)
            } else if (page.title != current.title || page.description.isNotBlank() && page.description != current.description ||
                page.mine && page.photos != current.photos) {
                state.replace(current) { it.copy(title = page.title, description = page.description.ifBlank { it.description },
                    photos = if (page.mine) page.photos else it.photos) }
            }
        }
    ) { saved, changes ->
        if (state.demo) state.demoChanges = changes
        saved.id?.let { state.store.edited(it, changes) }
        state.replace(current) { it.copy(title = saved.title, description = saved.description, sport = saved.sport,
            gear = saved.gear, photos = saved.photos) }
    }
}

// Every list shows the same block with the same actions. open(true) comes from the map and shows the
// full-screen track first, open(false) from the rest of the card.
@Composable
internal fun TimelineCard(workout: Workout, state: TimelineState, open: (map: Boolean) -> Unit) {
    WorkoutCard(workout, state.demo, state.pending != null, { state.submit(workout, SocialAction.Kudos) },
        { state.openLikers(workout) }, { state.openComments(workout) }, { state.openPhotos(workout, it) },
        state.author(workout), state::openAthlete, { open(true) }) { open(false) }
}

@Composable
private fun Layers(session: Session, state: TimelineState) {
    state.layers.forEachIndexed { level, layer ->
        key(level, layer) {
            BackHandler { state.pop() }
            when (layer) {
                Layer.Maps -> MapsScreen(state, session::expired)
                Layer.Tracks -> dev.stride.reader.record.TracksScreen(state::pop)
                Layer.ManualWorkout -> ManualWorkoutScreen(state, session::expired)
                Layer.Segments -> SavedSegmentsScreen(state, session::expired)
                Layer.Routes -> SavedRoutesScreen(state, session::expired)
                is Layer.SegmentMap -> MapsScreen(state, session::expired, layer)
                Layer.Challenges -> ChallengesScreen(state.store, state::pop, session::expired) { card ->
                    state.layers += Layer.Challenge(card)
                }
                is Layer.Challenge -> ChallengeLeaderboardScreen(layer.challenge, state, state::pop, session::expired)
                Layer.Clubs -> ClubsScreen(state.store, state::pop, session::expired) { club ->
                    state.layers += Layer.Club(club)
                }
                is Layer.Club -> ClubDetailScreen(layer.club, state, state::pop, session::expired)
                is Layer.Detail -> WorkoutDetail(session, state, layer.workout, false, layer, state::pop)
                is Layer.LinkedSegment -> LinkedSegmentScreen(layer, state, session::expired)
                is Layer.Discussion -> layer.workout.let { item ->
                    Discussion(item, state.demo, state.pending != null, layer.error,
                        { state.people(if (state.demo) null else LikeSource.Activity(requireNotNull(item.id))) },
                        state::pop, { state.submit(item, SocialAction.Kudos) }, { state.openLikers(item, it) },
                        state::openAthlete) { state.submit(item, it) }
                }
                is Layer.Likers -> LikersScreen(if (layer.reply) "Лайки комментария" else "Лайки",
                    { state.people(layer.source) }, session::expired, state::pop, state::openAthlete)
                is Layer.Athlete -> AthleteScreen(layer, state, session::expired)
                is Layer.Photos -> PhotoViewer(layer, level == state.layers.lastIndex, state)
            }
        }
    }
}

@Composable
private fun FeedPage(session: Session, state: TimelineState, settings: () -> Unit) {
    val store = state.store
    val demo = state.demo
    val tab = store.tab
    val view = state.view
    val scope = rememberCoroutineScope()
    val training = state.training
    val calendar = store.calendarOpen
    val record = state.recordOpen
    val feedOpen = !calendar && !training.open && !record
    val context = androidx.compose.ui.platform.LocalContext.current
    fun refresh() {
        when {
            calendar -> store.calendar.reload()
            training.open -> training.refresh()
            record -> dev.stride.reader.record.TrackRecorder.refreshLastFile(context)
            state.pending == null -> store.refreshInBackground(tab, session::expired, forceWeek = true)
        }
        scope.launch { state.refreshNotifications(session::expired) }
    }
    fun closeSearch() {
        view.searching = false
        view.query = ""
    }
    BackHandler(enabled = view.searching && feedOpen) { closeSearch() }
    Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        if (view.searching && feedOpen) {
            SearchBar(view.query, { view.search(it, scope) }, ::closeSearch)
        } else {
            val title = when {
                state.favoritesOpen -> "Избранное"
                demo -> "Пример ленты"
                training.open -> "Тренировки" + training.results.total?.let { " · $it" }.orEmpty()
                calendar -> "Календарь"
                record -> "Запись"
                else -> tab.type.label
            }
            FeedHeader(title, state, session, settings, ::refresh, if (feedOpen) ({ view.searching = true }) else null)
        }
        state.trackUploadStatus?.let { status ->
            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            Text(
                status,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                fontSize = 13.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        val index = when {
            state.favoritesOpen -> store.tabs.size
            training.open -> store.tabs.size + 1
            calendar -> store.tabs.size + 2
            record -> store.tabs.size + 3
            else -> store.selected
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Column(Modifier.fillMaxSize()) {
                when {
                    record -> dev.stride.reader.record.RecordScreen(Modifier.fillMaxSize())
                    calendar -> CalendarPage(store.calendar, session::expired, state::openFromCalendar)
                    training.open -> TrainingList(state, session::expired)
                    state.favoritesOpen && LocalFavorites.current.ids.isEmpty() ->
                        ProfileNotice("Нажмите на сердечко в профиле спортсмена. Здесь появятся тренировки избранных из «Подписок».")
                    else -> key(view) { FeedList(session, state) }
                }
            }
            if (!feedOpen && !state.pinned) {
                SnackbarHost(state.snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = 68.dp))
            }
            FeedBottomBar(
                selectedIndex = index,
                owner = store.ownerProfile(),
                onSelect = { i -> state.choose(i, index == i, scope) },
                modifier = Modifier.align(Alignment.BottomCenter)
            )
        }
    }
}

private fun FeedStore.ownerProfile(): Pair<String, String?> {
    val ownWorkout = this[FeedType.MINE].feed?.workouts?.firstOrNull { !it.avatar.isNullOrBlank() || it.author.isNotBlank() }
        ?: this[FeedType.FOLLOWING].feed?.workouts?.firstOrNull { it.mine || (ownerId != null && it.athleteId == ownerId) }
    val avatar = ownWorkout?.avatar?.takeIf { it.isNotBlank() } ?: ownerId?.let { Workouts.avatars[it] }
    val name = ownWorkout?.author?.takeIf { it.isNotBlank() } ?: "Я"
    return name to avatar
}

@Composable
private fun FeedBottomBar(
    selectedIndex: Int,
    owner: Pair<String, String?>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val labels = listOf("Я", "Подписки", "Избранное", "Тренировки", "Календарь", "Запись")
    Column(
        modifier
            .fillMaxWidth()
            .background(colors.surface.copy(alpha = 0.84f))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}
    ) {
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
        Row(
            Modifier.fillMaxWidth().heightIn(min = 58.dp).padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            labels.forEachIndexed { i, label ->
                val selected = selectedIndex == i
                val tint = if (selected) Orange else colors.onSurfaceVariant
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Tab, onClickLabel = label) { onSelect(i) }
                        .semantics {
                            contentDescription = label
                            semanticsSelected = selected
                        },
                    contentAlignment = Alignment.Center
                ) {
                    if (i == 0) {
                        val borderModifier = if (selected) {
                            Modifier.border(2.dp, Orange, CircleShape)
                        } else {
                            Modifier.border(1.dp, colors.outlineVariant, CircleShape)
                        }
                        Avatar(owner.first, owner.second, Modifier.size(28.dp).then(borderModifier), fontSize = 11.sp)
                    } else {
                        Box(
                            Modifier
                                .size(width = 48.dp, height = 34.dp)
                                .clip(RoundedCornerShape(17.dp))
                                .background(if (selected) Orange.copy(alpha = 0.14f) else androidx.compose.ui.graphics.Color.Transparent),
                            contentAlignment = Alignment.Center
                        ) {
                            when (i) {
                                1 -> Icon(painterResource(R.drawable.ic_nav_following), label, Modifier.size(24.dp), tint = tint)
                                2 -> if (selected) {
                                    Icon(Icons.Default.Star, label, Modifier.size(24.dp), tint = tint)
                                } else {
                                    Icon(painterResource(R.drawable.ic_star_outline), label, Modifier.size(24.dp), tint = tint)
                                }
                                3 -> Icon(painterResource(R.drawable.ic_nav_training), label, Modifier.size(24.dp), tint = tint)
                                4 -> Icon(painterResource(R.drawable.ic_nav_calendar), label, Modifier.size(24.dp), tint = tint)
                                else -> Icon(painterResource(R.drawable.ic_nav_record), label, Modifier.size(24.dp), tint = tint)
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FeedList(session: Session, state: TimelineState) {
    val store = state.store
    val demo = state.demo
    val tab = store.tab
    val view = state.view
    val favorites = if (state.favoritesOpen) LocalFavorites.current.ids else null
    val refresh = { store.refreshInBackground(tab, session::expired, forceWeek = true) }
    // A tab first opened in this run asks for its first page. Cached entries show meanwhile.
    LaunchedEffect(tab) {
        if (demo || tab.checkedAt != 0L || tab.refreshing) return@LaunchedEffect
        store.restore(tab.type)
        if (tab.checkedAt == 0L && !tab.refreshing) refresh()
    }
    val query = view.query
    val feed = tab.feed
    val workouts = remember(query, feed, favorites) { feed?.filteredWorkouts(query, favorites).orEmpty() }
    // Keep a reader at the top when refresh prepends new entries.
    val first by rememberUpdatedState(workouts.firstOrNull()?.id)
    LaunchedEffect(view) {
        var before: Pair<String?, Boolean>? = null
        snapshotFlow {
            first to (view.list.firstVisibleItemIndex == 0 && view.list.firstVisibleItemScrollOffset == 0)
        }.collect { now ->
            val was = before
            before = now
            if (was != null && was.first != now.first && was.second) view.list.scrollToItem(0)
        }
    }

    // Endless scrolling. A search filters loaded entries and does not pull the rest of the feed.
    val nearEnd by remember(view) {
        derivedStateOf {
            val layout = view.list.layoutInfo
            val last = layout.visibleItemsInfo.lastOrNull()?.index ?: return@derivedStateOf false
            last >= layout.totalItemsCount - 1 - PREFETCH
        }
    }
    // The cursor advances even when a page contains no favorites.
    LaunchedEffect(view, nearEnd, feed?.next, tab.canLoadMore, query) {
        if (nearEnd && query.isBlank() && tab.canLoadMore) store.loadMore(tab, session::expired)
    }

    val scope = rememberCoroutineScope()
    var jumpJob by remember(view) { mutableStateOf<Job?>(null) }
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
            state = view.list,
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 84.dp)
        ) {
            if (!demo && tab.type == FeedType.MINE && favorites == null && !view.searching) item(key = "week") {
                val stats = store.ownerId?.let(store::statsFor) ?: tab.feed?.athleteStats
                WeeklyCard(tab, stats, onDayClick = { day ->
                    if (day.ids.isEmpty()) return@WeeklyCard
                    jumpJob?.cancel()
                    jumpJob = scope.launch {
                        val ids = day.ids.toSet()
                        var target = tab.feed?.workouts?.indexOfFirst { it.id != null && it.id in ids } ?: -1
                        if (target < 0) {
                            store.ensureMineWeekLoaded(session::expired)
                            target = tab.feed?.workouts?.indexOfFirst { it.id != null && it.id in ids } ?: -1
                        }
                        if (target >= 0) {
                            val itemIndex = 1 + target
                            withTimeoutOrNull(1000) {
                                snapshotFlow { view.list.layoutInfo.totalItemsCount }.first { it > itemIndex }
                            }
                            view.list.smoothScrollFastTo(itemIndex)
                        }
                    }
                }) { store.loadWeek(force = true) }
            }
            if (workouts.isEmpty() && feed != null && !tab.busy && (query.isNotBlank() || feed.next == null)) item(key = "empty") {
                ProfileNotice(when {
                    query.isNotBlank() -> "Совпадений в загруженной ленте нет."
                    favorites != null -> "В загруженных подписках нет тренировок избранных спортсменов."
                    else -> "В этой части ленты нет тренировок."
                })
            }
            itemsIndexed(workouts, key = { index, workout -> workout.id ?: "index-$index" }) { _, workout ->
                TimelineCard(workout, state) { map ->
                    state.mapFirst = workout.takeIf { map }
                    state.selected = workout
                }
            }
            if (!demo && feed != null && query.isBlank() && (workouts.isNotEmpty() || feed.next != null)) {
                item(key = "end") { FeedEnd(tab) { store.retry(tab, session::expired) } }
            }
        }
        PullToRefreshContainer(pull, Modifier.align(Alignment.TopCenter))
    }
}

private fun TimelineState.choose(index: Int, selected: Boolean, scope: CoroutineScope) {
    if (selected) {
        if (recordOpen) return
        if (store.calendarOpen) store.calendar.month = java.time.YearMonth.now()
        else scope.launch {
            (if (training.open) training.results.list else view.list).animateScrollToItem(0)
        }
    } else {
        favoritesOpen = index == store.tabs.size
        training.open = index == store.tabs.size + 1
        store.calendarOpen = index == store.tabs.size + 2
        recordOpen = index == store.tabs.size + 3
        if (favoritesOpen) store.selected = FeedType.FOLLOWING.ordinal
        else if (index < store.tabs.size) store.selected = index
    }
}

private fun FeedView.search(text: String, scope: CoroutineScope) {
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
            tab.feed?.workouts?.isNotEmpty() == true -> Text("На этом всё",
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, fontSize = 14.sp)
        }
    }
}

@Composable
private fun FeedHeader(title: String, state: TimelineState, session: Session, settings: () -> Unit,
                       refresh: () -> Unit, search: (() -> Unit)?) {
    val demo = state.demo
    val context = androidx.compose.ui.platform.LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val trackPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) state.uploadTrackUri(context.applicationContext, uri, session::expired)
    }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (demo) BackButton(session::back) else Spacer(Modifier.width(16.dp))
        Text(title, modifier = Modifier.weight(1f),
            fontSize = 23.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (search != null) IconButton(onClick = search) { Icon(Icons.Default.Search, "Поиск по ленте") }
        if (!demo) {
            IconButton(onClick = refresh) { Icon(Icons.Default.Refresh, "Обновить", tint = Orange) }
            NotificationBell(state, session::expired)
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Меню") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Maps") },
                        leadingIcon = { Icon(Icons.Default.LocationOn, null) },
                        onClick = { menu = false; state.layers += Layer.Maps })
                    DropdownMenuItem(text = { Text("Tracks") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_folded_map), null) },
                        onClick = { menu = false; state.layers += Layer.Tracks })
                    DropdownMenuItem(text = { Text("Сегменты") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_segments), null) },
                        onClick = { menu = false; state.layers += Layer.Segments })
                    DropdownMenuItem(text = { Text("Маршруты") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_routes), null) },
                        onClick = { menu = false; state.layers += Layer.Routes })
                    DropdownMenuItem(text = { Text("Challenges") },
                        leadingIcon = { Icon(Icons.Default.Star, null) },
                        onClick = { menu = false; state.layers += Layer.Challenges })
                    DropdownMenuItem(text = { Text("Clubs") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_segments), null) },
                        onClick = { menu = false; state.layers += Layer.Clubs })
                    DropdownMenuItem(text = { Text("Настройки") },
                        leadingIcon = { Icon(Icons.Default.Settings, null) },
                        onClick = { menu = false; settings() })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text("Загрузить из файла") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_upload), null) },
                        enabled = state.trackUploadStatus == null,
                        onClick = { menu = false; trackPicker.launch(arrayOf("*/*")) })
                    DropdownMenuItem(text = { Text("Добавить вручную") },
                        leadingIcon = { Icon(Icons.Default.Edit, null) },
                        onClick = { menu = false; state.layers += Layer.ManualWorkout })
                }
            }
        }
    }
}

@Composable
private fun SearchBar(query: String, edit: (String) -> Unit, close: () -> Unit) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
        BackButton(close)
        RoundedSearch(query, "Поиск по ленте", "Имя, тренировка или спорт",
            modifier = Modifier.weight(1f).padding(end = 12.dp).focusRequester(focus), edit = edit)
    }
}
