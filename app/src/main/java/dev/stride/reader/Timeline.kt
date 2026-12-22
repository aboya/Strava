package dev.stride.reader

import android.content.res.Configuration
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.material3.pulltorefresh.PullToRefreshContainer
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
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
import androidx.compose.ui.unit.Dp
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
    val state = session.timeline
    val store = state.store
    KeepScreens(state)
    if (BuildConfig.DEBUG) {
        LaunchedEffect(state) { Debug.commands.collect { state.handle(it, session.screen) } }
    }
    val feed = state.screens.entry(TimelineState.FEED).retained
    val stars = remember(state, store.ownerId) {
        feed.get("stars", listOf(store.ownerId)) {
            SegmentStars(feed.scope,
                read = { if (state.demo) emptySet() else SegmentApi.starred() },
                write = { id, star -> if (!state.demo) SegmentApi.setStarred(SegmentId(id), star) },
                failure = { error ->
                    if (error is LoginRequired) session.expired()
                    else feed.scope.launch { state.snackbar.showSnackbar("Не удалось обновить любимые сегменты") }
                })
        }
    }
    CompositionLocalProvider(LocalSegmentStars provides stars) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            TopScreen(session, state, settings)
            if (state.pinned) SnackbarHost(state.snackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
}

// The open screens survive the end of the process in the background. See SavedScreens.
@Composable
private fun KeepScreens(state: TimelineState) {
    val registry = LocalSaveableStateRegistry.current ?: return
    // Waits until the feed tells whose session it is: the screens belong to one account.
    val waiting = remember(registry) { arrayOf(registry.consumeRestored("screens") as? String) }
    val owner = state.store.ownerId
    remember(state, owner) {
        if (owner != null && !state.demo) {
            val saved = waiting[0]?.let(SavedScreens::read)
            if (saved != null) state.restore(saved)
            if (BuildConfig.DEBUG) Debug.log("navigation read chars=${waiting[0]?.length ?: 0} " +
                "decoded=${saved != null} ownerMatch=${saved?.owner == owner} layers=${state.layers.size}")
            waiting[0] = null
        }
        owner
    }
    DisposableEffect(registry, state) {
        val entry = registry.registerProvider("screens") {
            val text = SavedScreens.write(state) ?: waiting[0]
            if (BuildConfig.DEBUG) Debug.log("navigation write chars=${text?.length ?: 0}")
            text
        }
        onDispose { entry.unregister() }
    }
}

// Only the screen on top is composed. The covered ones keep their saved state in the holder and
// their data in Retained until they close.
@Composable
private fun TopScreen(session: Session, state: TimelineState, settings: () -> Unit) {
    val holder = rememberSaveableStateHolder()
    val places = state.places
    val place = places.last()
    val entry = state.screens.entry(place)
    holder.SaveableStateProvider(entry.id) {
        CompositionLocalProvider(LocalRetained provides entry.retained) {
            val current = state.selected
            when {
                place is Layer -> LayerScreen(session, state, place)
                current != null -> WorkoutDetail(session, state, current,
                    state.outside == current.id && current.id != null, null) {
                    state.selected = null
                    state.mapFirst = null
                }
                else -> FeedPage(session, state, settings)
            }
        }
    }
    SideEffect { state.screens.keep(places).forEach(holder::removeState) }
}

@Composable
private fun WorkoutDetail(session: Session, state: TimelineState, current: Workout, outside: Boolean,
                          detail: Layer.Detail?, back: () -> Unit) = key(current.id) {
    WorkoutScreen(current, detail?.mapFirst ?: (state.mapFirst?.same(current) == true), state.demo, state.demoChanges, state.pending != null,
        { state.submit(current, SocialAction.Kudos) }, { state.openLikers(current) },
        { state.openComments(current) }, session::expired, back, state,
        { page ->
            state.applyPageDetails(current, page)
        }
    ) { saved, changes ->
        if (state.demo) state.demoChanges = changes
        state.edited(current, saved, changes)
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
private fun LayerScreen(session: Session, state: TimelineState, layer: Layer) {
    BackHandler { state.pop() }
    when (layer) {
        Layer.Maps -> MapsScreen(state, session::expired)
        Layer.Tracks -> dev.stride.reader.record.TracksScreen(state, session::expired)
        Layer.ManualWorkout -> ManualWorkoutScreen(state, session::expired)
        Layer.StravaSettings -> StravaSettingsScreen(state, session::expired)
        Layer.Gear -> GearScreen(state, session::expired)
        Layer.Segments -> SavedSegmentsScreen(state, session::expired)
        Layer.Routes -> SavedRoutesScreen(state, session::expired)
        is Layer.SegmentMap -> MapsScreen(state, session::expired, layer)
        Layer.Challenges -> ChallengesScreen(state.store, state::pop, session::expired) { card ->
            state.layers += Layer.Challenge(card)
        }
        is Layer.Challenge -> ChallengeLeaderboardScreen(layer.challenge, state, state::pop, session::expired)
        Layer.Clubs -> ClubsScreen(state.store, state::pop, session::expired) { club ->
            state.layers += Layer.Club(ClubState(club, state.store.ownerId))
        }
        is Layer.Club -> ClubDetailScreen(layer.club, state, state::pop, session::expired)
        is Layer.Detail -> WorkoutDetail(session, state, layer.workout, false, layer) { state.close(layer) }
        is Layer.LinkedSegment -> LinkedSegmentScreen(layer, state, session::expired)
        is Layer.Discussion -> layer.workout.let { item ->
            val id = item.id
            val detailBusy = id != null && state.detailLoading[id] == true
            val detailFail = id != null && state.detailFailed[id] == true
            val page = retain("page") { Section<Unit>() }
            LoadOnce("page", page.version) {
                if (state.demo || id == null) return@LoadOnce
                // The workout below may be loading the same page right now.
                if (page.version == 0 && state.detailLoading[id] == true) return@LoadOnce
                val opened = layer.workout
                val version = state.workouts.version(opened)
                page.load(session::expired) {
                    val details = dev.stride.reader.activity.ActivityApi.details(opened)
                    if (state.workouts.version(opened) == version) state.applyPageDetails(opened, details.workout)
                }
            }
            val loadingComments = detailBusy || page.loading
            val loadError = if (item.thread.isEmpty()) {
                page.failure?.message ?: if (detailFail && !detailBusy) "Не удалось загрузить комментарии" else null
            } else null
            Discussion(item, state.demo, state.pending != null, layer.error,
                loadingComments, loadError, { page.reload() },
                { state.people(if (state.demo) null else LikeSource.Activity(requireNotNull(item.id))) },
                state::pop, { state.submit(item, SocialAction.Kudos) }, { state.openLikers(item, it) },
                state::openAthlete) { state.submit(item, it) }
        }
        is Layer.Likers -> LikersScreen(if (layer.reply) "Лайки комментария" else "Лайки",
            { state.people(layer.source) }, session::expired, state::pop, state::openAthlete)
        is Layer.Athlete -> AthleteScreen(layer, state, session::expired)
        is Layer.Photos -> if (layer.photos.isNotEmpty()) PhotoViewer(layer, state) else {
            val album = retain("album") { Section<Unit>() }
            LoadOnce("album.load", album.version) { album.load(session::expired) { layer.reload() } }
            Overlay {
                TopBar("Фото", state::pop)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    if (album.failed) RetryButton("Не удалось загрузить фото", album.failure) { album.reload() }
                    else CircularProgressIndicator()
                }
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
            record -> scope.launch { dev.stride.reader.record.TrackRecorder.refreshLastFile(context) }
            state.pending == null -> store.refreshInBackground(tab, session::expired, forceWeek = true)
        }
        scope.launch { state.refreshNotifications(session::expired) }
    }
    fun closeSearch() {
        view.searching = false
        view.query = ""
    }
    BackHandler(enabled = view.searching && feedOpen) { closeSearch() }
    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val landscape = isCompactLandscape(maxWidth, maxHeight)
        val headerHeight = if (landscape) 48.dp else 56.dp
        val menuMaxHeight = mainMenuMaxHeight(maxHeight, headerHeight)
        val index = when {
            state.favoritesOpen -> store.tabs.size
            training.open -> store.tabs.size + 1
            calendar -> store.tabs.size + 2
            record -> store.tabs.size + 3
            else -> store.selected
        }
        val owner = store.ownerProfile()
        val content: @Composable (Modifier, Boolean) -> Unit = { modifier, hasBottomBar ->
            Column(modifier) {
                if (view.searching && feedOpen) {
                    SearchBar(view.query, { view.search(it, scope) }, ::closeSearch, headerHeight)
                } else {
                    val title = when {
                        state.favoritesOpen -> "Избранное"
                        demo -> "Пример ленты"
                        training.open -> "Тренировки" + training.results.total?.let { " · $it" }.orEmpty()
                        calendar -> "Календарь"
                        record -> "Запись"
                        else -> tab.type.label
                    }
                    FeedHeader(title, state, session, settings, ::refresh, if (feedOpen) ({ view.searching = true }) else null, menuMaxHeight, headerHeight)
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
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    Column(Modifier.fillMaxSize()) {
                        when {
                            record -> dev.stride.reader.record.RecordScreen(Modifier.fillMaxSize(), bottomBar = hasBottomBar)
                            calendar -> CalendarPage(store.calendar, session::expired, state::openFromCalendar, compact = !hasBottomBar, bottomBar = hasBottomBar)
                            training.open -> TrainingList(state, session::expired, compact = !hasBottomBar, bottomBar = hasBottomBar)
                            state.favoritesOpen && LocalFavorites.current.ids.isEmpty() ->
                                ProfileNotice("Нажмите на сердечко в профиле спортсмена. Здесь появятся тренировки избранных из «Подписок».")
                            else -> key(view) { FeedList(session, state, bottomBar = hasBottomBar) }
                        }
                    }
                    if (!feedOpen && !state.pinned) {
                        SnackbarHost(state.snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = if (hasBottomBar) 68.dp else 16.dp))
                    }
                    if (hasBottomBar) {
                        FeedBottomBar(
                            selectedIndex = index,
                            owner = owner,
                            onSelect = { i -> state.choose(i, index == i, scope) },
                            modifier = Modifier.align(Alignment.BottomCenter)
                        )
                    }
                }
            }
        }
        if (landscape) {
            Row(Modifier.fillMaxSize()) {
                FeedNavRail(
                    selectedIndex = index,
                    owner = owner,
                    onSelect = { i -> state.choose(i, index == i, scope) }
                )
                Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.TopCenter) {
                    content(Modifier.widthIn(max = 860.dp).fillMaxSize(), false)
                }
            }
        } else {
            content(Modifier.widthIn(max = 680.dp).fillMaxSize(), true)
        }
    }
}

internal fun isCompactLandscape(width: Dp, height: Dp): Boolean = width > height && width >= 600.dp && height < 520.dp

internal fun isCompactLandscape(config: Configuration): Boolean =
    isCompactLandscape(config.screenWidthDp.dp, config.screenHeightDp.dp)

internal fun mainMenuMaxHeight(availableHeight: Dp, headerHeight: Dp = 56.dp): Dp {
    if (availableHeight <= 0.dp) return 0.dp
    // Reserve space for the top bar anchor and Material3 MenuVerticalMargin (48dp) so tall menus scroll instead of clipping.
    return (availableHeight - headerHeight - 48.dp).coerceAtLeast(minOf(120.dp, availableHeight))
}

internal fun detailMapHeight(screenHeight: Dp, screenWidth: Dp): Dp =
    if (isCompactLandscape(screenWidth, screenHeight)) (screenHeight * 0.56f).coerceIn(140.dp, 220.dp)
    else DETAIL_MAP_HEIGHT.dp

internal fun mediaMaxHeight(screenHeight: Dp, screenWidth: Dp): Dp =
    if (isCompactLandscape(screenWidth, screenHeight)) (screenHeight * 0.44f).coerceIn(130.dp, 210.dp)
    else Dp.Unspecified

private fun FeedStore.ownerProfile(): Pair<String, String?> {
    val ownWorkout = this[FeedType.MINE].feed?.workouts?.firstOrNull { !it.avatar.isNullOrBlank() || it.author.isNotBlank() }
        ?: this[FeedType.FOLLOWING].feed?.workouts?.firstOrNull { it.mine || (ownerId != null && it.athleteId == ownerId) }
    val avatar = ownWorkout?.avatar?.takeIf { it.isNotBlank() } ?: ownerId?.let { Images.avatars[it] }
    val name = ownWorkout?.author?.takeIf { it.isNotBlank() } ?: "Я"
    return name to avatar
}

private val feedNavLabels = listOf("Я", "Подписки", "Избранное", "Тренировки", "Календарь", "Запись")

@Composable
private fun FeedNavIcon(
    index: Int,
    label: String,
    selected: Boolean,
    owner: Pair<String, String?>
) {
    val colors = MaterialTheme.colorScheme
    val tint = if (selected) Orange else colors.onSurfaceVariant
    if (index == 0) {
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
            when (index) {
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

@Composable
private fun FeedBottomBar(
    selectedIndex: Int,
    owner: Pair<String, String?>,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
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
            feedNavLabels.forEachIndexed { i, label ->
                val selected = selectedIndex == i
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
                    FeedNavIcon(i, label, selected, owner)
                }
            }
        }
    }
}

@Composable
private fun FeedNavRail(
    selectedIndex: Int,
    owner: Pair<String, String?>,
    onSelect: (Int) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxHeight().background(colors.surface)) {
        Column(
            Modifier
                .width(64.dp)
                .fillMaxHeight()
                .verticalScroll(rememberScrollState())
                .padding(vertical = 6.dp, horizontal = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            feedNavLabels.forEachIndexed { i, label ->
                val selected = selectedIndex == i
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 46.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Tab, onClickLabel = label) { onSelect(i) }
                        .semantics {
                            contentDescription = label
                            semanticsSelected = selected
                        },
                    contentAlignment = Alignment.Center
                ) {
                    FeedNavIcon(i, label, selected, owner)
                }
            }
        }
        VerticalDivider(color = colors.outlineVariant.copy(alpha = 0.45f))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FeedList(session: Session, state: TimelineState, bottomBar: Boolean = true) {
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
    val workouts by remember(query, feed, favorites, store) {
        derivedStateOf { feed?.let(store.workouts::project)?.filteredWorkouts(query, favorites).orEmpty() }
    }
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
            val reason = tab.failure?.message?.let { " ($it)" }.orEmpty()
            Text(if (feed == null) "Не удалось загрузить тренировки$reason. Повторить" else "Не удалось обновить ленту$reason. Повторить",
                textAlign = TextAlign.Center)
        }
    }
    // The resting indicator waits above the list. Without the clip it shows over the tabs.
    Box(Modifier.fillMaxSize().clipToBounds().nestedScroll(pull.nestedScrollConnection)) {
        LazyColumn(
            state = view.list,
            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceVariant),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = if (bottomBar) 84.dp else 16.dp)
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

// Entries the parser could not read are not silently missing from the feed.
internal fun skippedNote(skipped: List<MarkupIssue>) =
    if (skipped.isEmpty()) "" else "\nНе удалось разобрать записей: ${skipped.size}"

@Composable
private fun FeedEnd(tab: FeedTab, retry: () -> Unit) {
    Box(Modifier.fillMaxWidth().heightIn(min = 64.dp).padding(16.dp), contentAlignment = Alignment.Center) {
        when {
            tab.failed == FeedTab.Request.MORE -> TextButton(onClick = retry) {
                val reason = tab.failure?.message?.let { " ($it)" }.orEmpty()
                Text("Не удалось загрузить продолжение$reason. Повторить", textAlign = TextAlign.Center)
            }
            tab.feed?.next != null -> CircularProgressIndicator(Modifier.size(28.dp), color = Orange, strokeWidth = 3.dp)
            tab.feed?.workouts?.isNotEmpty() == true -> Text("На этом всё" + skippedNote(tab.feed?.skipped.orEmpty()),
                color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center, fontSize = 14.sp)
        }
    }
}

@Composable
private fun FeedHeader(title: String, state: TimelineState, session: Session, settings: () -> Unit,
                       refresh: () -> Unit, search: (() -> Unit)?, menuMaxHeight: Dp, minHeight: Dp = 56.dp) {
    val demo = state.demo
    val context = androidx.compose.ui.platform.LocalContext.current
    var menu by remember { mutableStateOf(false) }
    val menuScroll = rememberScrollState()
    LaunchedEffect(menu) { if (menu) menuScroll.scrollTo(0) }
    val trackPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) state.uploadTrackUri(context.applicationContext, uri, session::expired)
    }
    Row(Modifier.fillMaxWidth().heightIn(min = minHeight).padding(end = 4.dp),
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
                DropdownMenu(
                    expanded = menu,
                    onDismissRequest = { menu = false },
                    modifier = Modifier.heightIn(max = menuMaxHeight),
                    scrollState = menuScroll
                ) {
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
                    DropdownMenuItem(text = { Text("Gear") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_shoe), null, Modifier.size(24.dp)) },
                        onClick = { menu = false; state.layers += Layer.Gear })
                    DropdownMenuItem(text = { Text("Настройки аккаунта") },
                        leadingIcon = { Icon(Icons.Default.Person, null) },
                        onClick = { menu = false; state.layers += Layer.StravaSettings })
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
private fun SearchBar(query: String, edit: (String) -> Unit, close: () -> Unit, minHeight: Dp = 56.dp) {
    val focus = remember { FocusRequester() }
    // Not again when a workout found by the search closes.
    var focused by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (!focused) focus.requestFocus()
        focused = true
    }
    Row(Modifier.fillMaxWidth().heightIn(min = minHeight), verticalAlignment = Alignment.CenterVertically) {
        BackButton(close)
        RoundedSearch(query, "Поиск по ленте", "Имя, тренировка или спорт",
            modifier = Modifier.weight(1f).padding(end = 12.dp).focusRequester(focus), edit = edit)
    }
}
