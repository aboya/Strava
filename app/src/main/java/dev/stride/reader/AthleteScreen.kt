package dev.stride.reader

import android.content.Intent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class AthleteTab(val title: String) {
    OVERVIEW("Обзор"), FOLLOWING("Following"), TROPHIES("Трофеи"), SEGMENTS("KOMs / CRs / Top 10"),
    PHOTOS("Фото"), STATS("Статистика")
}

@Composable
private fun <T : Any> LoadTab(filter: Any, expired: () -> Unit, load: suspend () -> T, content: @Composable (T) -> Unit) {
    var value by remember(filter) { mutableStateOf<T?>(null) }
    var failure by remember(filter) { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(filter, attempt) {
        failure = null
        try {
            value = load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            expired()
        } catch (e: Exception) {
            failure = profileError(e)
        }
    }
    when {
        failure != null -> TextButton(onClick = { attempt++ }) { Text("$failure · Повторить") }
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
            Icon(Icons.Default.ArrowDropDown, "Выбрать")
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
                if (icons && label != "Все") Icon(painterResource(sportIcon(label)), label, Modifier.size(19.dp), tint)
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
internal fun AthleteScreen(layer: Layer.Athlete, state: TimelineState, expired: () -> Unit) {
    val person = layer.person
    val context = LocalContext.current
    var tab by remember { mutableStateOf(AthleteTab.OVERVIEW) }
    var overview by remember(person.id) { mutableStateOf<AthleteOverview?>(null) }
    var followState by remember(person.id) {
        mutableStateOf<FollowStatus?>(
            if (state.demo && person.id != state.store.ownerId) {
                if (person.following == true) FollowStatus.Following("demo") else FollowStatus.NotFollowing
            } else null
        )
    }
    var followBusy by remember(person.id) { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val people = remember(layer) {
        Connections.entries.associateWith { type ->
            ConnectionList(ProfilePages(scope, expired, Person::id) { Workouts.connections(person, type, it) })
        }
    }
    val trophies = remember(layer) {
        ProfilePages<Trophy>(scope, expired, { it }) { AthleteList(Workouts.trophies(person), false) }
    }
    val trophyScroll = rememberLazyGridState()
    var connections by remember { mutableStateOf(Connections.FOLLOWING) }
    var top by remember { mutableStateOf(false) }
    var sport by remember { mutableStateOf(SegmentSport.ALL) }
    var year by remember { mutableStateOf<Int?>(null) }
    var statsSport by remember { mutableStateOf<String?>(null) }
    val statsList = remember(statsSport) { LazyListState() }
    fun launch(intent: Intent) {
        try {
            context.startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(context, "Не удалось открыть Strava", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    Overlay {
        val info = overview?.info
        val isOwn = overview?.mine == true || person.id == state.store.ownerId
        val effectiveFollow = followState ?: info?.follow
        val isFollowing = effectiveFollow is FollowStatus.Following || (effectiveFollow == null && person.following == true)
        Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            BackButton(state::pop)
            Avatar(person.name, info?.avatar ?: person.avatar, Modifier.size(44.dp))
            Column(Modifier.weight(1f).padding(start = 10.dp, end = 4.dp)) {
                AthleteName(info?.name ?: person.name, 19.sp, weight = FontWeight.Bold)
                state.store.statsFor(person.id)?.let { stats ->
                    val streak = stats.streakWeeks?.let {
                        val weeks = quantity(it.toLong(), "неделя", "недели", "недель")
                        if (stats.expired) "$weeks подряд (серия завершена)" else "$weeks подряд"
                    }
                    val total = stats.activityCount?.let { quantity(it.toLong(), "тренировка", "тренировки", "тренировок") }
                    Text(listOfNotNull(streak, total).joinToString(" · "), fontWeight = FontWeight.Medium,
                        fontSize = 13.sp, lineHeight = 17.sp)
                }
                val followSubtitle = when (effectiveFollow) {
                    is FollowStatus.Following -> "Вы подписаны"
                    is FollowStatus.Requested -> "Запрос отправлен"
                    FollowStatus.NotFollowing -> null
                    null -> if (person.following == true) "Вы подписаны" else null
                }
                val subtitle = listOfNotNull(
                    (info?.location ?: person.location).ifBlank { null },
                    if (person.private) "Закрытый профиль" else followSubtitle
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
                        is FollowStatus.Following -> "Отписаться"
                        is FollowStatus.Requested -> "Отменить запрос"
                        FollowStatus.NotFollowing, null -> "Подписаться"
                    }
                    Box(
                        Modifier
                            .size(34.dp, 40.dp)
                            .clip(CircleShape)
                            .clickable(enabled = !followBusy, onClickLabel = label) {
                                val currentFollow = effectiveFollow ?: return@clickable
                                if (state.demo) {
                                    followState = when (currentFollow) {
                                        is FollowStatus.Following, is FollowStatus.Requested -> FollowStatus.NotFollowing
                                        FollowStatus.NotFollowing -> FollowStatus.Following("demo")
                                    }
                                    return@clickable
                                }
                                val viewerId = overview?.viewerId ?: state.store.ownerId
                                val csrf = overview?.csrf ?: state.store.actions?.token
                                if (viewerId == null || csrf == null) {
                                    scope.launch { snackbar.showSnackbar("Не удалось определить данные сессии.") }
                                    return@clickable
                                }
                                followBusy = true
                                scope.launch {
                                    try {
                                        followState = when (currentFollow) {
                                            is FollowStatus.Following -> {
                                                val fid = currentFollow.followId
                                                    ?: (Workouts.athlete(person).info.follow as? FollowStatus.Following)?.followId
                                                    ?: throw IllegalStateException("Missing followId")
                                                Workouts.unfollowAthlete(person.id, viewerId, fid, csrf)
                                                FollowStatus.NotFollowing
                                            }
                                            is FollowStatus.Requested -> {
                                                val fid = currentFollow.followId
                                                    ?: (Workouts.athlete(person).info.follow as? FollowStatus.Requested)?.followId
                                                    ?: throw IllegalStateException("Missing followId")
                                                Workouts.unfollowAthlete(person.id, viewerId, fid, csrf)
                                                FollowStatus.NotFollowing
                                            }
                                            FollowStatus.NotFollowing -> Workouts.followAthlete(person.id, viewerId, csrf)
                                        }
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: LoginRequired) {
                                        expired()
                                    } catch (_: Exception) {
                                        snackbar.showSnackbar("Не удалось изменить подписку.")
                                    } finally {
                                        followBusy = false
                                    }
                                }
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
                            .clickable(onClickLabel = "Поделиться") {
                                launch(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain")
                                    .putExtra(Intent.EXTRA_TEXT, person.url), "Поделиться профилем"))
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Share, "Поделиться", Modifier.size(22.dp))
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
            if (state.pending != null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            if (state.demo) {
                if (tab == AthleteTab.OVERVIEW) {
                    val workouts = state.store.tabs.flatMap { it.feed?.workouts.orEmpty() }.distinct().filter { it.athleteId == person.id }
                    LazyColumn {
                        item { ProfileNotice("Демонстрационные тренировки") }
                        items(workouts) { workout ->
                            TimelineCard(workout, state) { map -> state.layers += Layer.Detail(workout, mapFirst = map) }
                        }
                    }
                } else ProfileNotice("Войдите в Strava, чтобы увидеть этот раздел.")
                return@Column
            }
            LoadTab(person.id, expired, {
                Workouts.athlete(person).also {
                    overview = it
                    layer.graph = it.graph
                    if (followState == null) followState = it.info.follow
                }
            }) { profile ->
                when (tab) {
                    AthleteTab.OVERVIEW -> OverviewTab(profile, layer, state, expired,
                        { launch(Intent(Intent.ACTION_VIEW, person.url.toUri())) })
                    AthleteTab.TROPHIES -> {
                        LaunchedEffect(trophies) { if (trophies.failure == null) trophies.next() }
                        val failure = trophies.failure
                        if (failure != null) TextButton(onClick = { trophies.next() }) {
                            Text("$failure · Повторить")
                        } else if (trophies.more) {
                            LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
                            Text("Загружаем трофеи…", Modifier.padding(12.dp))
                        }
                        val awards = if (trophies.more) profile.recentTrophies else trophies.items
                        if (awards.isNotEmpty()) Trophies(awards, trophyScroll)
                        else if (!trophies.more) ProfileNotice("Пока нет трофеев.")
                    }
                    AthleteTab.FOLLOWING -> ConnectionsTab(profile, people, connections,
                        { connections = it }, state::openAthlete)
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
                            val tabScope = rememberCoroutineScope()
                            val segments = remember {
                                ProfilePages<SegmentResult>(tabScope, expired, { it.effortId ?: it }) {
                                    Workouts.segments(person, selectedTop, selectedSport, it)
                                }
                            }
                            fun open(item: SegmentResult, compare: Boolean) {
                                val effort = item.effort(person.copy(name = profile.info.name ?: person.name,
                                    avatar = profile.info.avatar ?: person.avatar))
                                if (item.segmentId == null || effort == null) {
                                    tabScope.launch { state.snackbar.showSnackbar("Нет данных для открытия прохождения") }
                                    return
                                }
                                state.layers += Layer.ProfileSegment(item.segmentId, item.sport, effort,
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
                    AthleteTab.PHOTOS -> PhotoGrid(profile, state::openLinkedWorkout) {
                        state.layers += Layer.Photos(profile.photos, it, profile.photoWorkouts)
                    }
                    AthleteTab.STATS -> LoadTab(year ?: 0, expired, { Workouts.stats(person, year) }) { stats ->
                        StatsTab(stats, statsList, statsSport, { statsSport = it }, { year = it }) { id, sportName ->
                            state.openLinkedWorkout(Workout(id, profile.info.name ?: person.name, "Тренировка",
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
                image = Workouts.trophyIcon(item.icon)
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
                Icon(Icons.Default.Refresh, "Повторить загрузку значка", tint = Orange)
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
private fun PhotoGrid(profile: AthleteOverview, detail: (Workout) -> Unit, open: (Int) -> Unit) {
    val photos = profile.photos
    if (photos.isEmpty()) ProfileNotice("Нет доступных фотографий.")
    if (profile.morePhotos) Text("Последние фото · ${photos.size}", Modifier.padding(10.dp), fontSize = 13.sp)
    LazyVerticalGrid(GridCells.Fixed(3), horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)) {
        itemsIndexed(photos, key = { _, photo -> photo.url }) { i, photo ->
            MediaTile(photo, remotePhoto(photo.url, 512), i, Modifier.aspectRatio(1f), open) {
                profile.photoWorkouts[photo.url]?.let { workout ->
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
                    val action = if (id == null) Modifier else Modifier.clickable(onClickLabel = "Открыть тренировку") {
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
