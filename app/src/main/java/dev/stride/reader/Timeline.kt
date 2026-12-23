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
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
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
import dev.stride.reader.athlete.Avatar
import dev.stride.reader.athlete.ProfileNotice
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.feed.FeedTab
import dev.stride.reader.feed.LocalFavorites
import dev.stride.reader.feed.NotificationBell
import dev.stride.reader.feed.WeeklyCard
import dev.stride.reader.feed.WorkoutCard
import dev.stride.reader.feed.filteredWorkouts
import dev.stride.reader.feed.rememberFavorites
import dev.stride.reader.feed.smoothScrollFastTo
import dev.stride.reader.segment.LocalSegmentStars
import dev.stride.reader.segment.SegmentStars
import dev.stride.reader.training.CalendarPage
import dev.stride.reader.training.TrainingList
import dev.stride.reader.workout.DETAIL_MAP_HEIGHT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

// How close to the end of the list the next page is requested, in entries.
private const val PREFETCH = 4

@Composable
internal fun Timeline(session: Session, settings: () -> Unit) {
    CompositionLocalProvider(LocalAccount provides session.timeline.account, LocalFavorites provides rememberFavorites(session.timeline.store)) {
        TimelineContent(session, settings)
    }
}

@Composable
private fun TimelineContent(session: Session, settings: () -> Unit) {
    val account = LocalAccount.current
    val state = session.timeline
    val store = state.store
    KeepScreens(state)
    if (BuildConfig.DEBUG) {
        LaunchedEffect(state) { DebugCommands.commands.collect { state.handle(it, session.screen) } }
    }
    val feed = state.nav.screens.entry(Navigator.FEED).retained
    val stars = remember(state, store.ownerId) {
        feed.get("stars", listOf(store.ownerId)) {
            SegmentStars(feed.scope,
                read = { if (state.demo) emptySet() else account.segments.starred() },
                write = { id, star -> if (!state.demo) account.segments.setStarred(SegmentId(id), star) },
                failure = { error ->
                    if (error !is LoginRequired) feed.scope.launch { state.snackbar.showSnackbar(localized(R.string.starred_refresh_failed)) }
                })
        }
    }
    CompositionLocalProvider(LocalSegmentStars provides stars) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
            TopScreen(session, state, settings)
            if (state.nav.pinned) SnackbarHost(state.snackbar, Modifier.align(Alignment.BottomCenter))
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
            if (saved != null) state.nav.restore(saved)
            if (BuildConfig.DEBUG) Debug.log("navigation read chars=${waiting[0]?.length ?: 0} " +
                "decoded=${saved != null} ownerMatch=${saved?.owner == owner} layers=${state.nav.layers.size}")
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
    val places = state.nav.places
    val place = places.last()
    val entry = state.nav.screens.entry(place)
    holder.SaveableStateProvider(entry.id) {
        CompositionLocalProvider(LocalRetained provides entry.retained) {
            if (place is Layer) {
                BackHandler { state.nav.pop() }
                place.Show(state)
            } else FeedPage(session, state, settings)
        }
    }
    SideEffect { state.nav.screens.keep(places).forEach(holder::removeState) }
}

// Every list shows the same block with the same actions. open(true) comes from the map and shows the
// full-screen track first, open(false) from the rest of the card.
@Composable
internal fun TimelineCard(workout: Workout, state: TimelineState, open: (map: Boolean) -> Unit) {
    WorkoutCard(workout, state.demo, state.social.pending != null, { state.social.submit(workout, SocialAction.Kudos) },
        { state.nav.openLikers(workout) }, { state.nav.openComments(workout) }, { state.nav.openPhotos(workout, it) },
        state.author(workout), state.nav::openAthlete, { open(true) }) { open(false) }
}

@Composable
private fun FeedPage(session: Session, state: TimelineState, settings: () -> Unit) {
    val store = state.store
    val tab = state.nav.tab
    val view = state.nav.view
    val scope = rememberCoroutineScope()
    val training = state.training
    val feedOpen = tab.feed != null
    val context = androidx.compose.ui.platform.LocalContext.current
    fun refresh() {
        when (tab) {
            Tab.CALENDAR -> store.calendar.reload()
            Tab.TRAINING -> training.refresh()
            Tab.RECORD -> scope.launch { dev.stride.reader.record.TrackRecorder.refreshLastFile(context) }
            Tab.MINE, Tab.FOLLOWING, Tab.FAVORITES ->
                if (state.social.pending == null) store.refreshInBackground(state.nav.feed, forceWeek = true)
        }
        scope.launch { state.notifications.refresh() }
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
        val owner = store.ownerProfile(state.account.avatars)
        val content: @Composable (Modifier, Boolean) -> Unit = { modifier, hasBottomBar ->
            Column(modifier) {
                if (view.searching && feedOpen) {
                    SearchBar(view.query, { view.search(it, scope) }, ::closeSearch, headerHeight)
                } else {
                    val title = when {
                        tab == Tab.FAVORITES || !state.demo && tab != Tab.TRAINING -> tab.label
                        state.demo -> stringResource(R.string.sample_feed)
                        else -> tab.label + training.results.total?.let { " · $it" }.orEmpty()
                    }
                    FeedHeader(title, state, session, settings, ::refresh, if (feedOpen) ({ view.searching = true }) else null, menuMaxHeight, headerHeight)
                }
                state.uploads.status?.let { status ->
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
                        when (tab) {
                            Tab.RECORD -> dev.stride.reader.record.RecordScreen(Modifier.fillMaxSize(), bottomBar = hasBottomBar)
                            Tab.CALENDAR -> CalendarPage(store.calendar, state.nav::openFromCalendar, compact = !hasBottomBar, bottomBar = hasBottomBar)
                            Tab.TRAINING -> TrainingList(state, compact = !hasBottomBar, bottomBar = hasBottomBar)
                            Tab.MINE, Tab.FOLLOWING, Tab.FAVORITES ->
                                if (tab == Tab.FAVORITES && LocalFavorites.current.ids.isEmpty())
                                    ProfileNotice(stringResource(R.string.favorites_hint))
                                else key(view) { FeedList(session, state, bottomBar = hasBottomBar) }
                        }
                    }
                    if (!feedOpen && !state.nav.pinned) {
                        SnackbarHost(state.snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = if (hasBottomBar) 68.dp else 16.dp))
                    }
                    if (hasBottomBar) {
                        FeedBottomBar(
                            selectedTab = tab,
                            owner = owner,
                            onSelect = { state.choose(it, scope) },
                            modifier = Modifier.align(Alignment.BottomCenter)
                        )
                    }
                }
            }
        }
        if (landscape) {
            Row(Modifier.fillMaxSize()) {
                FeedNavRail(
                    selectedTab = tab,
                    owner = owner,
                    onSelect = { state.choose(it, scope) }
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

private fun FeedStore.ownerProfile(avatars: Avatars): Pair<String, String?> {
    val ownWorkout = this[FeedType.MINE].feed?.workouts?.firstOrNull { !it.avatar.isNullOrBlank() || it.author.isNotBlank() }
        ?: this[FeedType.FOLLOWING].feed?.workouts?.firstOrNull { it.mine || (ownerId != null && it.athleteId == ownerId) }
    val avatar = ownWorkout?.avatar?.takeIf { it.isNotBlank() } ?: ownerId?.let { avatars[it] }
    val name = ownWorkout?.author?.takeIf { it.isNotBlank() } ?: localized(R.string.tab_mine)
    return name to avatar
}

@Composable
private fun FeedNavIcon(
    tab: Tab,
    selected: Boolean,
    owner: Pair<String, String?>
) {
    val colors = MaterialTheme.colorScheme
    val label = tab.label
    val tint = if (selected) Orange else colors.onSurfaceVariant
    if (tab == Tab.MINE) {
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
            when (tab) {
                Tab.MINE, Tab.FOLLOWING -> Icon(painterResource(R.drawable.ic_nav_following), label, Modifier.size(24.dp), tint = tint)
                Tab.FAVORITES -> if (selected) {
                    Icon(Icons.Default.Star, label, Modifier.size(24.dp), tint = tint)
                } else {
                    Icon(painterResource(R.drawable.ic_star_outline), label, Modifier.size(24.dp), tint = tint)
                }
                Tab.TRAINING -> Icon(painterResource(R.drawable.ic_nav_training), label, Modifier.size(24.dp), tint = tint)
                Tab.CALENDAR -> Icon(painterResource(R.drawable.ic_nav_calendar), label, Modifier.size(24.dp), tint = tint)
                Tab.RECORD -> Icon(painterResource(R.drawable.ic_nav_record), label, Modifier.size(24.dp), tint = tint)
            }
        }
    }
}

@Composable
private fun FeedBottomBar(
    selectedTab: Tab,
    owner: Pair<String, String?>,
    onSelect: (Tab) -> Unit,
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
            for (tab in Tab.entries) {
                val label = tab.label
                val selected = selectedTab == tab
                Box(
                    Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Tab, onClickLabel = label) { onSelect(tab) }
                        .semantics {
                            contentDescription = label
                            semanticsSelected = selected
                        },
                    contentAlignment = Alignment.Center
                ) {
                    FeedNavIcon(tab, selected, owner)
                }
            }
        }
    }
}

@Composable
private fun FeedNavRail(
    selectedTab: Tab,
    owner: Pair<String, String?>,
    onSelect: (Tab) -> Unit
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
            for (tab in Tab.entries) {
                val label = tab.label
                val selected = selectedTab == tab
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 46.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .clickable(role = Role.Tab, onClickLabel = label) { onSelect(tab) }
                        .semantics {
                            contentDescription = label
                            semanticsSelected = selected
                        },
                    contentAlignment = Alignment.Center
                ) {
                    FeedNavIcon(tab, selected, owner)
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
    val tab = state.nav.feed
    val view = state.nav.view
    val favorites = if (state.nav.tab == Tab.FAVORITES) LocalFavorites.current.ids else null
    val refresh = { store.refreshInBackground(tab, forceWeek = true) }
    // A tab first opened in this run asks for its first page. Cached entries show meanwhile.
    LaunchedEffect(tab) {
        if (demo || tab.checkedAt != 0L || tab.refreshing) return@LaunchedEffect
        store.restore(tab.type)
        if (tab.checkedAt == 0L && !tab.refreshing) refresh()
    }
    val query = view.query
    val feed = tab.feed
    val workouts by remember(query, feed, favorites, store) {
        derivedStateOf { feed?.filteredWorkouts(query, favorites).orEmpty() }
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
        if (nearEnd && query.isBlank() && tab.canLoadMore) store.loadMore(tab)
    }

    val scope = rememberCoroutineScope()
    var jumpJob by remember(view) { mutableStateOf<Job?>(null) }
    val pull = rememberPullToRefreshState(enabled = { !demo })
    if (pull.isRefreshing) LaunchedEffect(true) { if (!tab.refreshing) refresh() }
    LaunchedEffect(tab, tab.refreshing) { if (tab.refreshing) pull.startRefresh() else pull.endRefresh() }

    if (!state.nav.pinned) SnackbarHost(state.snackbar)
    if (state.social.pending != null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
    if (tab.failed == FeedTab.Request.REFRESH) {
        TextButton(onClick = { store.retry(tab) }, modifier = Modifier.fillMaxWidth()) {
            val reason = tab.failure?.message?.let { " ($it)" }.orEmpty()
            Text(if (feed == null) stringResource(R.string.feed_load_failed_retry, reason) else stringResource(R.string.feed_refresh_failed_retry, reason),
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
                            store.ensureMineWeekLoaded()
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
                    query.isNotBlank() -> stringResource(R.string.feed_no_matches)
                    favorites != null -> stringResource(R.string.feed_no_favorite_workouts)
                    else -> stringResource(R.string.feed_part_empty)
                })
            }
            itemsIndexed(workouts, key = { index, workout -> workout.id ?: "index-$index" }) { _, workout ->
                TimelineCard(workout, state) { map ->
                    state.nav.openWorkout(workout, mapFirst = map)
                }
            }
            if (!demo && feed != null && query.isBlank() && (workouts.isNotEmpty() || feed.next != null)) {
                item(key = "end") { FeedEnd(tab) { store.retry(tab) } }
            }
        }
        PullToRefreshContainer(pull, Modifier.align(Alignment.TopCenter))
    }
}

// The chosen tab again: back to its beginning.
private fun TimelineState.choose(tab: Tab, scope: CoroutineScope) {
    if (nav.tab != tab) {
        nav.tab = tab
        return
    }
    when (tab) {
        Tab.RECORD -> Unit
        Tab.CALENDAR -> store.calendar.home()
        Tab.TRAINING -> scope.launch { training.results.list.animateScrollToItem(0) }
        Tab.MINE, Tab.FOLLOWING, Tab.FAVORITES -> scope.launch { nav.view.list.animateScrollToItem(0) }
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
                val reason = tab.failure?.message?.let { " ($it)" }.orEmpty()
                Text(stringResource(R.string.feed_more_failed_retry, reason), textAlign = TextAlign.Center)
            }
            tab.feed?.next != null -> CircularProgressIndicator(Modifier.size(28.dp), color = Orange, strokeWidth = 3.dp)
            tab.feed?.workouts?.isNotEmpty() == true -> Text(stringResource(R.string.feed_end) + skippedNote(tab.feed?.skipped.orEmpty()),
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
        if (uri != null) state.uploads.start(context.applicationContext, uri)
    }
    Row(Modifier.fillMaxWidth().heightIn(min = minHeight).padding(end = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        if (demo) BackButton(session::back) else Spacer(Modifier.width(16.dp))
        Text(title, modifier = Modifier.weight(1f),
            fontSize = 23.sp, fontWeight = FontWeight.Bold, letterSpacing = (-0.5).sp,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (search != null) IconButton(onClick = search) { Icon(Icons.Default.Search, stringResource(R.string.feed_search)) }
        if (!demo) {
            IconButton(onClick = refresh) { Icon(Icons.Default.Refresh, stringResource(R.string.refresh), tint = Orange) }
            NotificationBell(state)
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, stringResource(R.string.menu)) }
                DropdownMenu(
                    expanded = menu,
                    onDismissRequest = { menu = false },
                    modifier = Modifier.heightIn(max = menuMaxHeight),
                    scrollState = menuScroll
                ) {
                    DropdownMenuItem(text = { Text("Maps") },
                        leadingIcon = { Icon(Icons.Default.LocationOn, null) },
                        onClick = { menu = false; state.nav.layers += Layer.Maps })
                    DropdownMenuItem(text = { Text("Tracks") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_folded_map), null) },
                        onClick = { menu = false; state.nav.layers += Layer.Tracks })
                    DropdownMenuItem(text = { Text(stringResource(R.string.segments)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_segments), null) },
                        onClick = { menu = false; state.nav.layers += Layer.Segments })
                    DropdownMenuItem(text = { Text(stringResource(R.string.routes)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_routes), null) },
                        onClick = { menu = false; state.nav.layers += Layer.Routes })
                    DropdownMenuItem(text = { Text("Challenges") },
                        leadingIcon = { Icon(Icons.Default.Star, null) },
                        onClick = { menu = false; state.nav.layers += Layer.Challenges })
                    DropdownMenuItem(text = { Text("Clubs") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_segments), null) },
                        onClick = { menu = false; state.nav.layers += Layer.Clubs })
                    DropdownMenuItem(text = { Text("Gear") },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_shoe), null, Modifier.size(24.dp)) },
                        onClick = { menu = false; state.nav.layers += Layer.Gear })
                    DropdownMenuItem(text = { Text(stringResource(R.string.account_settings)) },
                        leadingIcon = { Icon(Icons.Default.Person, null) },
                        onClick = { menu = false; state.nav.layers += Layer.StravaSettings })
                    DropdownMenuItem(text = { Text(stringResource(R.string.settings)) },
                        leadingIcon = { Icon(Icons.Default.Settings, null) },
                        onClick = { menu = false; settings() })
                    HorizontalDivider()
                    DropdownMenuItem(text = { Text(stringResource(R.string.upload_from_file)) },
                        leadingIcon = { Icon(painterResource(R.drawable.ic_upload), null) },
                        enabled = state.uploads.status == null,
                        onClick = { menu = false; trackPicker.launch(arrayOf("*/*")) })
                    DropdownMenuItem(text = { Text(stringResource(R.string.add_manually)) },
                        leadingIcon = { Icon(Icons.Default.Edit, null) },
                        onClick = { menu = false; state.nav.layers += Layer.ManualWorkout })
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
        RoundedSearch(query, stringResource(R.string.feed_search), stringResource(R.string.feed_search_hint),
            modifier = Modifier.weight(1f).padding(end = 12.dp).focusRequester(focus), edit = edit)
    }
}
