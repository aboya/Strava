package dev.stride.reader.athlete

import android.content.Intent
import androidx.annotation.StringRes
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.feed.AthleteName
import dev.stride.reader.feed.FavoriteStar
import dev.stride.reader.workout.MediaTile
import dev.stride.reader.workout.OverviewTab
import dev.stride.reader.workout.PhotoWorkoutButton
import dev.stride.reader.workout.ResultLine
import dev.stride.reader.workout.remotePhoto
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class AthleteTab(@StringRes private val titleText: Int) {
    OVERVIEW(R.string.overview), FOLLOWING(R.string.mutual_following), TROPHIES(R.string.trophies), SEGMENTS(R.string.top_places),
    PHOTOS(R.string.photo), STATS(R.string.statistics);

    val title get() = localized(titleText)
}

@Composable
private fun <T : Any> LoadTab(name: String, filter: Any, load: suspend () -> T, content: @Composable (T) -> Unit) {
    var value by retain("$name.value", filter) { mutableStateOf<T?>(null) }
    var failure by retain("$name.failure", filter) { mutableStateOf<String?>(null) }
    var attempt by retain("$name.attempt") { mutableIntStateOf(0) }
    LoadOnce(name, filter, attempt) {
        failure = null
        try {
            value = load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            // Reported by the client.
        } catch (e: Exception) {
            failure = profileError(e)
        }
    }
    when {
        failure != null -> TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.failure_retry, failure.orEmpty())) }
        value == null -> LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        else -> key(filter) { content(requireNotNull(value)) }
    }
}

@Composable
internal fun ProfileMenu(value: String, choices: List<String>, choose: (Int) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, contentPadding = PaddingValues(start = 14.dp, end = 6.dp)) {
            Text(value, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            Icon(Icons.Default.ArrowDropDown, stringResource(R.string.choose))
        }
        DropdownMenu(expanded, onDismissRequest = { expanded = false },
            modifier = Modifier.heightIn(max = LocalConfiguration.current.screenHeightDp.dp * .8f)) {
            choices.forEachIndexed { index, text ->
                DropdownMenuItem(text = { Text(text, color = if (text == value) Orange else LocalContentColor.current) },
                    onClick = { expanded = false; choose(index) })
            }
        }
    }
}

@Composable
internal fun ProfileSwitch(options: List<String>, selected: Int, icons: Boolean = false, change: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(MaterialTheme.colorScheme.outlineVariant)
        .padding(2.dp)) {
        options.forEachIndexed { index, label ->
            val active = index == selected
            val tint = if (active) Color.Black else MaterialTheme.colorScheme.onSurface
            Box(Modifier.weight(1f).clip(RoundedCornerShape(8.dp))
                .background(if (active) Orange else Color.Transparent)
                .clickable(onClickLabel = label) { change(index) }.heightIn(min = 24.dp),
                contentAlignment = Alignment.Center) {
                if (icons && label != stringResource(R.string.all)) Icon(painterResource(sportIcon(label)), label, Modifier.size(19.dp), tint)
                else Text(label, color = tint, textAlign = TextAlign.Center, fontSize = 14.sp,
                    lineHeight = 18.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Composable
internal fun ProfileNotice(message: String) {
    Text(message, Modifier.fillMaxWidth().padding(20.dp), textAlign = TextAlign.Center,
        color = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
internal fun AthleteScreen(layer: Layer.Athlete, state: TimelineState) {
    val account = LocalAccount.current
    val person = layer.person
    val context = LocalContext.current
    var tab by retain("tab") { mutableStateOf(AthleteTab.OVERVIEW) }
    var overview by retain("overview", person.id) { mutableStateOf<AthleteOverview?>(null) }
    val snackbar = retain("snackbar") { SnackbarHostState() }
    val scope = screenScope()
    val follow = retain("follow", person.id) {
        FollowState(person, state.demo, scope, { snackbar.showSnackbar(it) }, account.athletes::toggleFollow).apply {
            if (state.demo && person.id != state.store.ownerId) {
                loaded(if (person.following == true) FollowStatus.Following("demo") else FollowStatus.NotFollowing)
            }
        }
    }
    val followBusy = follow.busy
    val people = retain("people", layer) {
        Connections.entries.associateWith { type ->
            ConnectionList(ProfilePages(scope, Person::id) { account.athletes.connections(person, type, it) })
        }
    }
    val trophies = retain("trophies", layer) {
        ProfilePages<Trophy>(scope, { it }) { AthleteList(account.athletes.trophies(person), false) }
    }
    val trophyScroll = rememberLazyGridState()
    var connections by retain("connections") { mutableStateOf(Connections.FOLLOWING) }
    var top by retain("top") { mutableStateOf(false) }
    var sport by retain("sport") { mutableStateOf(SegmentSport.ALL) }
    var year by retain("year") { mutableStateOf<Int?>(null) }
    var statsSport by retain("statsSport") { mutableStateOf<String?>(null) }
    val statsList = retain("statsList", statsSport) { LazyListState() }
    fun launch(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(context, localized(R.string.strava_open_error), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    Overlay {
        val info = overview?.info
        val isOwn = overview?.mine == true || person.id == state.store.ownerId
        val effectiveFollow = follow.status ?: info?.follow
        val isFollowing = effectiveFollow is FollowStatus.Following || (effectiveFollow == null && person.following == true)
        Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            BackButton(state.nav::pop)
            Avatar(person.name, info?.avatar ?: person.avatar, Modifier.size(44.dp))
            Column(Modifier.weight(1f).padding(start = 10.dp, end = 4.dp)) {
                AthleteName(info?.name ?: person.name, 19.sp, weight = FontWeight.Bold)
                state.store.statsFor(person.id)?.let { stats ->
                    val streak = stats.streakWeeks?.let {
                        val weeks = quantity(it.toLong(), stringResource(R.string.week_one), stringResource(R.string.week_few), stringResource(R.string.week_many))
                        if (stats.expired) stringResource(R.string.streak_ended, weeks) else stringResource(R.string.streak_active, weeks)
                    }
                    val total = stats.activityCount?.let { quantity(it.toLong(), stringResource(R.string.workout_one), stringResource(R.string.workout_few), stringResource(R.string.workout_many)) }
                    Text(listOfNotNull(streak, total).joinToString(" · "), fontWeight = FontWeight.Medium,
                        fontSize = 13.sp, lineHeight = 17.sp)
                }
                val followSubtitle = when (effectiveFollow) {
                    is FollowStatus.Following -> stringResource(R.string.subscribed)
                    is FollowStatus.Requested -> stringResource(R.string.request_sent)
                    FollowStatus.NotFollowing -> null
                    null -> if (person.following == true) stringResource(R.string.subscribed) else null
                }
                val subtitle = listOfNotNull(
                    (info?.location ?: person.location).ifBlank { null },
                    if (person.private) stringResource(R.string.private_profile) else followSubtitle
                )
                if (subtitle.isNotEmpty()) Text(subtitle.joinToString(" · "), fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Row(Modifier.padding(end = 6.dp), horizontalArrangement = Arrangement.spacedBy(2.dp),
                verticalAlignment = Alignment.CenterVertically) {
                if (!isOwn && isFollowing) {
                    FavoriteStar(person.id, info?.name ?: person.name, Modifier.size(34.dp, 40.dp))
                }
                if (!isOwn && (state.demo || effectiveFollow != null)) {
                    val label = when (effectiveFollow) {
                        is FollowStatus.Following -> stringResource(R.string.unfollow)
                        is FollowStatus.Requested -> stringResource(R.string.cancel_request)
                        FollowStatus.NotFollowing, null -> stringResource(R.string.follow)
                    }
                    Box(
                        Modifier
                            .size(34.dp, 40.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !followBusy, onClickLabel = label) {
                                follow.change(overview?.viewerId ?: state.store.ownerId)
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        if (followBusy) {
                            CircularProgressIndicator(Modifier.size(18.dp), color = Orange, strokeWidth = 2.dp)
                        } else {
                            val iconRes = when (effectiveFollow) {
                                is FollowStatus.Following, is FollowStatus.Requested -> R.drawable.ic_person_check
                                FollowStatus.NotFollowing, null -> R.drawable.ic_person_add
                            }
                            val tint = when (effectiveFollow) {
                                is FollowStatus.Following -> Orange
                                is FollowStatus.Requested -> MaterialTheme.colorScheme.onSurfaceVariant
                                FollowStatus.NotFollowing, null -> LocalContentColor.current
                            }
                            Icon(painterResource(iconRes), label, Modifier.size(22.dp), tint = tint)
                        }
                    }
                }
                if (!state.demo) {
                    Box(
                        Modifier
                            .size(34.dp, 40.dp)
                            .clip(CircleShape)
                            .clickable(onClickLabel = stringResource(R.string.share)) {
                                launch(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, person.url), localized(R.string.share_profile)))
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Share, stringResource(R.string.share), Modifier.size(22.dp))
                    }
                }
            }
        }
        ScrollableTabRow(tab.ordinal, edgePadding = 0.dp, modifier = Modifier.widthIn(max = 680.dp)) {
            AthleteTab.entries.forEach { option ->
                Tab(tab == option, onClick = { tab = option }, text = { Text(option.title, maxLines = 1) },
                    selectedContentColor = Orange, unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Box(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
            if (state.social.pending != null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            if (state.demo) {
                if (tab == AthleteTab.OVERVIEW) {
                    val workouts = state.store.tabs.flatMap { it.feed?.workouts.orEmpty() }.distinct().filter { it.athleteId == person.id }
                    LazyColumn {
                        item { ProfileNotice(stringResource(R.string.demo_workouts)) }
                        items(workouts) { workout ->
                            TimelineCard(workout, state) { map -> state.nav.layers += Layer.Detail(workout, mapFirst = map) }
                        }
                    }
                } else ProfileNotice(stringResource(R.string.sign_in_for_section))
                return@Column
            }
            LoadTab("profile", person.id, {
                account.athletes.athlete(person).also {
                    overview = it
                    layer.graph = it.graph
                    layer.photoWorkouts = it.photoWorkouts
                    follow.loaded(it.info.follow)
                }
            }) { profile ->
                when (tab) {
                    AthleteTab.OVERVIEW -> OverviewTab(profile, layer, state,
                        { launch(Intent(Intent.ACTION_VIEW, person.url.toUri())) })
                    AthleteTab.TROPHIES -> {
                        LaunchedEffect(trophies) { if (trophies.failure == null) trophies.next() }
                        val failure = trophies.failure
                        if (failure != null) TextButton(onClick = { trophies.next() }) {
                            Text(stringResource(R.string.failure_retry, failure))
                        } else if (trophies.more) {
                            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                            Text(stringResource(R.string.trophies_loading), Modifier.padding(12.dp))
                        }
                        val awards = if (trophies.more) profile.recentTrophies else trophies.items
                        if (awards.isNotEmpty()) Trophies(awards, trophyScroll)
                        else if (!trophies.more) ProfileNotice(stringResource(R.string.trophies_empty))
                    }
                    AthleteTab.FOLLOWING -> ConnectionsTab(profile, people, connections,
                        { connections = it }, state.nav::openAthlete)
                    AthleteTab.SEGMENTS -> {
                        Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            ProfileSwitch(listOf("KOMs / CRs", "Top 10"), if (top) 1 else 0) { top = it == 1 }
                            ProfileSwitch(SegmentSport.entries.map { it.label }, sport.ordinal, icons = true) {
                                sport = SegmentSport.entries[it]
                            }
                            Text(sport.label, fontSize = 13.sp, lineHeight = 16.sp,
                                modifier = Modifier.align(Alignment.CenterHorizontally))
                        }
                        key(top, sport) {
                            val selectedTop = top
                            val selectedSport = sport
                            val tabScope = screenScope()
                            val segments = retain("segments", top, sport) {
                                ProfilePages<SegmentResult>(tabScope, { it.effortId ?: it }) {
                                    account.athletes.segments(person, selectedTop, selectedSport, it)
                                }
                            }
                            fun open(item: SegmentResult, compare: Boolean) {
                                val effort = item.effort(person.copy(name = profile.info.name ?: person.name,
                                    avatar = profile.info.avatar ?: person.avatar))
                                val segment = item.segmentId
                                if (segment == null || effort == null) {
                                    tabScope.launch { state.snackbar.showSnackbar(localized(R.string.effort_no_data)) }
                                    return
                                }
                                state.nav.layers += Layer.ProfileSegment(segment, item.sport, effort,
                                    profile.mine || person.id == state.store.ownerId, compare)
                            }
                            ProfileList(segments) { item ->
                                Box(Modifier.padding(horizontal = 16.dp)) {
                                    ResultLine(item.resultRow(), open = { open(item, false) },
                                        compare = if (selectedTop) ({ open(item, true) }) else null)
                                }
                            }
                        }
                    }
                    AthleteTab.PHOTOS -> PhotoGrid(profile, layer.photoWorkouts.filterValues { state.workouts.current(it) != null }, state.nav::openLinkedWorkout) {
                        state.nav.layers += Layer.Photos(profile.photos, it, layer.photoWorkouts, activityId = null, athleteId = person.id)
                    }
                    AthleteTab.STATS -> LoadTab("stats", year ?: 0, { account.athletes.stats(person, year) }) { stats ->
                        StatsTab(stats, statsList, statsSport, { statsSport = it }, { year = it }) { id, sportName ->
                            state.nav.openLinkedWorkout(Workout(id, profile.info.name ?: person.name, localized(R.string.workout),
                                sportName, "", emptyList(), 0, 0, mine = profile.mine,
                                avatar = profile.info.avatar ?: person.avatar, athleteId = person.id))
                        }
                    }
                }
            }
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter))
        }
    }
}

@Composable
private fun TrophyIcon(item: Trophy) {
    var image by remember(item.icon) { mutableStateOf<ImageBitmap?>(null) }
    var attempt by remember(item.icon) { mutableIntStateOf(0) }
    var failed by remember(item.icon) { mutableStateOf(false) }
    LaunchedEffect(item.icon, attempt) {
        failed = false
        repeat(2) { index ->
            if (index > 0) kotlinx.coroutines.delay(750)
            try {
                image = Images.trophyIcon(item.icon)
                if (image != null) return@LaunchedEffect
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: java.io.IOException) {
                // Retry a transient CDN failure while the tile is visible.
            }
        }
        failed = true
    }
    Box(Modifier.size(78.dp), contentAlignment = Alignment.Center) {
        val bitmap = image
        when {
            bitmap != null -> Image(bitmap, item.title, Modifier.fillMaxSize())
            failed -> IconButton(onClick = { attempt++ }) {
                Icon(Icons.Default.Refresh, stringResource(R.string.badge_retry), tint = Orange)
            }
            else -> CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
        }
    }
}

@Composable
private fun Trophies(list: List<Trophy>, scroll: LazyGridState) {
    LazyVerticalGrid(GridCells.Adaptive(108.dp), state = scroll, contentPadding = PaddingValues(8.dp)) {
        items(list.size) { index ->
            val item = list[index]
            Column(Modifier.padding(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                TrophyIcon(item)
                Text(item.title, textAlign = TextAlign.Center, fontSize = 13.sp, lineHeight = 16.sp)
                Text(listOf(item.date, item.effort).filter(String::isNotBlank).joinToString(" · "),
                    fontSize = 11.sp, lineHeight = 14.sp, textAlign = TextAlign.Center,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

@Composable
private fun PhotoGrid(profile: AthleteOverview, workouts: Map<String, Workout>, detail: (Workout) -> Unit, open: (Int) -> Unit) {
    val photos = profile.photos
    if (photos.isEmpty()) ProfileNotice(stringResource(R.string.photos_empty))
    if (profile.morePhotos) Text(stringResource(R.string.recent_photos, photos.size), Modifier.padding(10.dp), fontSize = 13.sp)
    LazyVerticalGrid(GridCells.Fixed(3), horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        itemsIndexed(photos, key = { _, photo -> photo.url }) { i, photo ->
            MediaTile(photo, remotePhoto(photo.url, 512), i, Modifier.aspectRatio(1f), open) {
                workouts[photo.url]?.let { workout ->
                    PhotoWorkoutButton(workout, Modifier.align(Alignment.TopEnd), detail)
                }
            }
        }
    }
}

@Composable
private fun StatsTab(stats: List<SportStats>, list: LazyListState,
                     selected: String?, sport: (String) -> Unit, year: (Int) -> Unit,
                     open: (String, String) -> Unit) {
    val current = stats.firstOrNull { it.sport == selected } ?: stats.first()
    Column(Modifier.padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        ProfileSwitch(stats.map { it.sport }, stats.indexOf(current), icons = true) { sport(stats[it].sport) }
        Text(current.sport, Modifier.padding(top = 6.dp), fontSize = 14.sp)
    }
    key(current.sport) {
        LazyColumn(state = list, contentPadding = PaddingValues(bottom = 16.dp)) {
            current.sections.forEach { section ->
                item {
                    if (section.years.isEmpty()) Text(section.title, Modifier.padding(16.dp), fontWeight = FontWeight.Bold)
                    else Box(Modifier.padding(start = 16.dp, top = 10.dp)) {
                        ProfileMenu(section.title, section.years.map { it.toString() }) { year(section.years[it]) }
                    }
                }
                itemsIndexed(section.rows) { i, metric ->
                    val id = metric.activityId
                    val action = if (id == null) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.open_workout)) {
                        open(id, current.sport)
                    }.heightIn(min = 48.dp)
                    Row(Modifier.fillMaxWidth().background(if (i % 2 == 0) Color.White.copy(.05f) else Color.Transparent)
                        .then(action).padding(horizontal = 16.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(metric.label, Modifier.weight(1f), fontSize = 15.sp)
                        Text(metric.value, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            color = if (id != null) Orange else LocalContentColor.current)
                        if (id != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
                            Modifier.size(20.dp), tint = Orange)
                    }
                }
            }
        }
    }
}
