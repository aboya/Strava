package dev.stride.reader

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

private enum class ClubPageTab { HOME, RECENT, POSTS }

@Composable
internal fun ClubDetailScreen(
    summary: ClubSummary,
    state: TimelineState,
    back: () -> Unit,
    expired: () -> Unit
) {
    var tab by remember { mutableStateOf(ClubPageTab.HOME) }
    var detail by remember(summary.id) { mutableStateOf<ClubDetail?>(null) }
    var detailFailed by remember(summary.id) { mutableStateOf(false) }
    var detailNonce by remember { mutableIntStateOf(0) }
    var isAdmin by remember(summary.id) { mutableStateOf(false) }

    var lastWeek by remember { mutableStateOf(false) }
    var leaderboard by remember(summary.id, lastWeek) { mutableStateOf<List<ClubLeaderboardEntry>?>(null) }
    var lbFailed by remember(summary.id, lastWeek) { mutableStateOf(false) }
    var lbNonce by remember { mutableIntStateOf(0) }
    var sortCol by remember { mutableStateOf(ClubLeaderboardSort.DISTANCE) }
    var sortAsc by remember { mutableStateOf(false) }

    var recentFeed by remember(summary.id) { mutableStateOf<Feed?>(null) }
    var recentFailed by remember(summary.id) { mutableStateOf(false) }
    var recentLoadingMore by remember { mutableStateOf(false) }
    var recentNonce by remember { mutableIntStateOf(0) }
    val recentListState = rememberLazyListState()

    var postsPage by remember(summary.id) { mutableStateOf<ClubPostsPage?>(null) }
    var postsFailed by remember(summary.id) { mutableStateOf(false) }
    var postsLoadingMore by remember { mutableStateOf(false) }
    var postsNonce by remember { mutableIntStateOf(0) }
    val postsListState = rememberLazyListState()

    var selectedPost by remember { mutableStateOf<ClubPost?>(null) }
    var showCreatePost by remember { mutableStateOf(false) }

    val clubId = detail?.id ?: summary.id
    val athleteId = detail?.athleteId ?: state.store.ownerId
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    LaunchedEffect(summary.pathSegment, detailNonce) {
        detailFailed = false
        try {
            val loaded = Workouts.clubDetail(summary.pathSegment, summary.id)
            detail = loaded
            isAdmin = runCatching { Workouts.clubAdminStatus(loaded.id, state.store.actions) }.getOrDefault(false)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            detailFailed = true
        }
    }

    LaunchedEffect(clubId, lastWeek, lbNonce) {
        lbFailed = false
        try {
            leaderboard = Workouts.clubLeaderboard(clubId, lastWeek)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            lbFailed = true
        }
    }

    LaunchedEffect(tab, clubId, recentNonce) {
        if (tab != ClubPageTab.RECENT) return@LaunchedEffect
        if (recentFeed != null && recentNonce == 0) return@LaunchedEffect
        recentFailed = false
        try {
            recentFeed = Workouts.clubRecentActivities(clubId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            recentFailed = true
        }
    }

    val nearRecentEnd by remember {
        derivedStateOf {
            val info = recentListState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
        }
    }

    LaunchedEffect(tab, nearRecentEnd, recentFeed?.next, recentLoadingMore) {
        val current = recentFeed ?: return@LaunchedEffect
        val cursor = current.next ?: return@LaunchedEffect
        if (tab != ClubPageTab.RECENT || !nearRecentEnd || recentLoadingMore) return@LaunchedEffect
        recentLoadingMore = true
        try {
            val more = Workouts.clubRecentActivities(clubId, cursor)
            recentFeed = current.append(more)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
        } finally {
            recentLoadingMore = false
        }
    }

    LaunchedEffect(tab, clubId, postsNonce) {
        if (tab != ClubPageTab.POSTS) return@LaunchedEffect
        if (postsPage != null && postsNonce == 0) return@LaunchedEffect
        postsFailed = false
        try {
            val loaded = Workouts.clubPosts(clubId, athleteId = athleteId)
            postsPage = loaded
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            postsFailed = true
        }
    }

    val nearPostsEnd by remember {
        derivedStateOf {
            val info = postsListState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
        }
    }

    LaunchedEffect(tab, nearPostsEnd, postsPage?.next, postsLoadingMore) {
        val current = postsPage ?: return@LaunchedEffect
        val cursor = current.next ?: return@LaunchedEffect
        if (tab != ClubPageTab.POSTS || !nearPostsEnd || postsLoadingMore) return@LaunchedEffect
        postsLoadingMore = true
        try {
            val more = Workouts.clubPosts(clubId, cursor, athleteId)
            val seen = current.posts.map { it.id }.toMutableSet()
            postsPage = current.copy(
                posts = current.posts + more.posts.filter { seen.add(it.id) },
                next = more.next
            )
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
        } finally {
            postsLoadingMore = false
        }
    }

    val sortedLeaderboard = remember(leaderboard, sortCol, sortAsc) {
        val list = leaderboard ?: return@remember null
        val comparator = when (sortCol) {
            ClubLeaderboardSort.DISTANCE -> compareBy<ClubLeaderboardEntry> { it.distanceMeters }
            ClubLeaderboardSort.BEST_ACTIVITY -> compareBy { it.bestActivityMeters }
            ClubLeaderboardSort.ELEVATION -> compareBy { it.elevGainMeters }
            ClubLeaderboardSort.VELOCITY -> compareBy { it.velocityMps }
            ClubLeaderboardSort.ACTIVITIES -> compareBy { it.numActivities }
            ClubLeaderboardSort.TIME -> compareBy { it.movingTimeSeconds }
            ClubLeaderboardSort.NAME -> compareBy { it.name.lowercase(Locale.getDefault()) }
        }
        val ordered = list.sortedWith(comparator)
        if (sortAsc) ordered else ordered.reversed()
    }

    fun kudoPost(post: ClubPost) {
        if (!post.canKudo || post.liked) return
        scope.launch {
            try {
                Workouts.kudoClubPost(post.id, clubId, state.store.actions)
                val updated = post.copy(liked = true, kudos = post.kudos + 1, canKudo = false)
                postsPage = postsPage?.copy(posts = postsPage?.posts?.map { if (it.id == post.id) updated else it }.orEmpty())
                if (selectedPost?.id == post.id) selectedPost = updated
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                expired()
            } catch (_: Exception) {
                snackbar.showSnackbar("Не удалось поставить кудос")
            }
        }
    }

    Scaffold(
        Modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = tab == ClubPageTab.HOME,
                    onClick = { tab = ClubPageTab.HOME },
                    icon = { ClubShieldIcon(tab == ClubPageTab.HOME) },
                    label = { Text("Клуб") }
                )
                NavigationBarItem(
                    selected = tab == ClubPageTab.RECENT,
                    onClick = { tab = ClubPageTab.RECENT },
                    icon = { ClubActivityIcon(tab == ClubPageTab.RECENT) },
                    label = { Text("Тренировки") }
                )
                NavigationBarItem(
                    selected = tab == ClubPageTab.POSTS,
                    onClick = { tab = ClubPageTab.POSTS },
                    icon = { ClubPostsIcon(tab == ClubPageTab.POSTS) },
                    label = { Text("Посты") }
                )
            }
        }
    ) { padding ->
        when (tab) {
            ClubPageTab.HOME -> {
                BoxWithConstraints(Modifier.fillMaxSize().padding(padding)) {
                    val headerHeight = (maxHeight * 0.30f).coerceIn(200.dp, 270.dp)
                    LazyColumn(Modifier.fillMaxSize()) {
                        item {
                            ClubCoverHeader(
                                name = detail?.name ?: summary.name,
                                subtitle = listOfNotNull(
                                    detail?.sport?.takeIf { it.isNotBlank() },
                                    detail?.location?.takeIf { it.isNotBlank() },
                                    detail?.membersText?.takeIf { it.isNotBlank() }
                                ).joinToString(" · "),
                                coverUrl = detail?.coverUrl,
                                avatarUrl = detail?.avatarUrl ?: summary.avatarUrl,
                                height = headerHeight,
                                back = back
                            )
                        }
                        if (detailFailed && detail == null) {
                            item {
                                TextButton({ detailNonce++ }, Modifier.padding(12.dp)) {
                                    Text("Не удалось загрузить описание клуба. Повторить")
                                }
                            }
                        }
                        val desc = detail?.description.orEmpty()
                        if (desc.isNotBlank()) {
                            item {
                                Text(
                                    desc,
                                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                                    fontSize = 14.sp,
                                    lineHeight = 20.sp,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                            }
                        }
                        item {
                            Row(
                                Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Leader Board", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                Surface(
                                    onClick = { lastWeek = !lastWeek },
                                    shape = CircleShape,
                                    color = Orange.copy(alpha = 0.14f),
                                    border = BorderStroke(1.dp, Orange.copy(alpha = 0.5f))
                                ) {
                                    Row(
                                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                                    ) {
                                        WeekToggleIcon(Orange)
                                        Text(
                                            if (lastWeek) "Прошлая" else "Эта нед.",
                                            fontSize = 12.sp,
                                            color = Orange,
                                            fontWeight = FontWeight.SemiBold
                                        )
                                    }
                                }
                            }
                        }
                        when {
                            lbFailed -> item {
                                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                    TextButton({ lbNonce++ }) { Text("Не удалось загрузить рейтинг. Повторить") }
                                }
                            }
                            leaderboard == null -> item {
                                Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                                    CircularProgressIndicator(color = Orange)
                                }
                            }
                            leaderboard.orEmpty().isEmpty() -> item {
                                Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                                    Text("Нет результатов за выбранную неделю",
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            else -> {
                                val entries = leaderboard.orEmpty()
                                item {
                                    ClubTopThreeColumns(entries) { entry ->
                                        state.openAthlete(Person(entry.athleteId, entry.name, entry.avatarUrl))
                                    }
                                    Spacer(Modifier.height(12.dp))
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                }
                                item {
                                    val isPace = isFootSport(detail?.sport.orEmpty())
                                    LeaderboardSortHeader(sortCol, sortAsc, isPace) { col ->
                                        if (sortCol == col) {
                                            sortAsc = !sortAsc
                                        } else {
                                            sortCol = col
                                            sortAsc = col == ClubLeaderboardSort.NAME
                                        }
                                    }
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                                }
                                itemsIndexed(sortedLeaderboard.orEmpty(), key = { _, e -> e.athleteId }) { index, entry ->
                                    LeaderboardTableRow(index + 1, entry, isFootSport(detail?.sport.orEmpty())) {
                                        state.openAthlete(Person(entry.athleteId, entry.name, entry.avatarUrl))
                                    }
                                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                                }
                            }
                        }
                    }
                }
            }

            ClubPageTab.RECENT -> {
                Column(Modifier.fillMaxSize().padding(padding)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BackButton(back)
                        Column(Modifier.weight(1f)) {
                            Text(detail?.name ?: summary.name, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("Последняя тренировка", fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        IconButton({ recentFeed = null; recentNonce++ }) {
                            Icon(Icons.Default.Refresh, "Обновить")
                        }
                    }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val feed = recentFeed
                        when {
                            recentFailed && feed == null -> TextButton({ recentNonce++ }) {
                                Text("Не удалось загрузить ленту. Повторить")
                            }
                            feed == null -> CircularProgressIndicator(color = Orange)
                            feed.workouts.isEmpty() -> Text("Нет последних тренировок",
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else -> LazyColumn(
                                state = recentListState,
                                modifier = Modifier.fillMaxSize(),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(feed.workouts, key = { it.id ?: it.hashCode() }) { workout ->
                                    WorkoutCard(
                                        workout = workout,
                                        demo = state.demo,
                                        busy = state.pending == workout,
                                        like = { state.submit(workout, SocialAction.Kudos) },
                                        likers = { state.openLikers(workout) },
                                        comments = { state.openComments(workout) },
                                        photos = { index -> state.openPhotos(workout, index) },
                                        author = state.author(workout),
                                        athlete = state::openAthlete,
                                        map = { state.layers += Layer.Detail(workout, mapFirst = true) },
                                        details = { state.layers += Layer.Detail(workout, mapFirst = false) }
                                    )
                                }
                                if (recentLoadingMore || feed.next != null) {
                                    item {
                                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                            CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            ClubPageTab.POSTS -> {
                Column(Modifier.fillMaxSize().padding(padding)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BackButton(back)
                        Column(Modifier.weight(1f)) {
                            Text(detail?.name ?: summary.name, fontSize = 18.sp, fontWeight = FontWeight.Bold,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("Посты", fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        if (isAdmin) {
                            TextButton({ showCreatePost = true }) {
                                Icon(Icons.Default.Add, null, Modifier.size(18.dp), tint = Orange)
                                Spacer(Modifier.width(4.dp))
                                Text("Создать пост", color = Orange)
                            }
                        }
                        IconButton({ postsPage = null; postsNonce++ }) {
                            Icon(Icons.Default.Refresh, "Обновить")
                        }
                    }
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val page = postsPage
                        when {
                            postsFailed && page == null -> TextButton({ postsNonce++ }) {
                                Text("Не удалось загрузить посты. Повторить")
                            }
                            page == null -> CircularProgressIndicator(color = Orange)
                            page.posts.isEmpty() -> Text("Нет постов",
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else -> LazyColumn(
                                state = postsListState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                items(page.posts, key = { it.id }) { post ->
                                    ClubPostCard(
                                        post = post,
                                        onClick = { selectedPost = post },
                                        onAuthorClick = {
                                            post.authorId?.let { id ->
                                                state.openAthlete(Person(id, post.authorName, post.authorAvatar))
                                            }
                                        },
                                        onKudo = { kudoPost(post) }
                                    )
                                }
                                if (postsLoadingMore || page.next != null) {
                                    item {
                                        Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                            CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    selectedPost?.let { opened ->
        ClubPostDetailOverlay(
            clubId = clubId,
            initial = opened,
            state = state,
            back = { selectedPost = null },
            expired = expired,
            onUpdated = { updated ->
                selectedPost = updated
                postsPage = postsPage?.copy(posts = postsPage?.posts?.map { if (it.id == updated.id) updated else it }.orEmpty())
            },
            onDeleted = { deletedId ->
                selectedPost = null
                postsPage = postsPage?.copy(posts = postsPage?.posts?.filterNot { it.id == deletedId }.orEmpty())
            }
        )
    }

    if (showCreatePost) {
        CreateClubPostDialog(
            clubId = clubId,
            clubName = detail?.name ?: summary.name,
            clubAvatar = detail?.avatarUrl ?: summary.avatarUrl,
            athleteId = athleteId,
            actions = state.store.actions,
            onDismiss = { showCreatePost = false },
            expired = expired,
            onCreated = {
                showCreatePost = false
                tab = ClubPageTab.POSTS
                postsPage = null
                postsNonce++
            }
        )
    }
}

@Composable
private fun ClubCoverHeader(
    name: String,
    subtitle: String,
    coverUrl: String?,
    avatarUrl: String?,
    height: androidx.compose.ui.unit.Dp,
    back: () -> Unit
) {
    val cover by produceState<ImageBitmap?>(null, coverUrl) {
        val url = coverUrl ?: return@produceState
        try {
            value = Workouts.photo(url, 1200)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
    val avatar by produceState<ImageBitmap?>(null, avatarUrl) {
        val url = avatarUrl ?: return@produceState
        try {
            value = Workouts.thumbnail(url)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
    if (coverUrl == null) {
        Column(
            Modifier.fillMaxWidth()
                .background(Brush.verticalGradient(listOf(Color(0xFF2B2D33), Color(0xFF191B1F))))
                .padding(bottom = 14.dp)
        ) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = back,
                    modifier = Modifier.size(38.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.42f))
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад", tint = Color.White)
                }
            }
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 14.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Box(
                    Modifier.size(56.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(MaterialTheme.colorScheme.surface)
                        .border(2.dp, Color.White, RoundedCornerShape(12.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    avatar?.let {
                        Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    } ?: Text(name.take(2).uppercase(), fontWeight = FontWeight.Bold, color = Orange, fontSize = 18.sp)
                }
                Text(
                    name,
                    color = Color.White,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        color = Color.White.copy(alpha = 0.85f),
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
        return
    }
    Box(
        Modifier.fillMaxWidth().height(height)
            .background(Brush.verticalGradient(listOf(Color(0xFF2B2D33), Color(0xFF191B1F))))
    ) {
        cover?.let {
            Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        }
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    listOf(Color.Black.copy(alpha = 0.45f), Color.Transparent, Color.Black.copy(alpha = 0.78f))
                )
            )
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp).align(Alignment.TopCenter),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = back,
                modifier = Modifier.size(38.dp).clip(CircleShape).background(Color.Black.copy(alpha = 0.42f))
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Назад", tint = Color.White)
            }
        }
        Column(
            Modifier.fillMaxWidth().align(Alignment.BottomStart).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(
                Modifier.size(56.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(MaterialTheme.colorScheme.surface)
                    .border(2.dp, Color.White, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center
            ) {
                avatar?.let {
                    Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } ?: Text(name.take(2).uppercase(), fontWeight = FontWeight.Bold, color = Orange, fontSize = 18.sp)
            }
            Text(
                name,
                color = Color.White,
                fontSize = 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    color = Color.White.copy(alpha = 0.85f),
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ClubTopThreeColumns(
    entries: List<ClubLeaderboardEntry>,
    openAthlete: (ClubLeaderboardEntry) -> Unit
) {
    val byDist = remember(entries) { entries.sortedByDescending { it.distanceMeters }.take(3) }
    val byBest = remember(entries) { entries.sortedByDescending { it.bestActivityMeters }.take(3) }
    val byElev = remember(entries) { entries.sortedByDescending { it.elevGainMeters }.take(3) }

    Row(
        Modifier.fillMaxWidth().padding(horizontal = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        LeaderSummaryColumn("Дистанция", byDist, { fmtKm(it.distanceMeters) }, openAthlete, Modifier.weight(1f))
        LeaderSummaryColumn("Макс.", byBest, { fmtKm(it.bestActivityMeters) }, openAthlete, Modifier.weight(1f))
        LeaderSummaryColumn("Подъём", byElev, { fmtMeters(it.elevGainMeters) }, openAthlete, Modifier.weight(1f))
    }
}

@Composable
private fun LeaderSummaryColumn(
    title: String,
    items: List<ClubLeaderboardEntry>,
    formatValue: (ClubLeaderboardEntry) -> String,
    openAthlete: (ClubLeaderboardEntry) -> Unit,
    modifier: Modifier
) {
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(10.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)
    ) {
        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, fontSize = 12.sp, fontWeight = FontWeight.Bold, color = Orange, maxLines = 1)
            items.forEachIndexed { idx, entry ->
                Row(
                    Modifier.fillMaxWidth().clickable { openAthlete(entry) },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    SmallAvatar(entry.avatarUrl, entry.name, 24.dp)
                    Column(Modifier.weight(1f)) {
                        Text(
                            "${idx + 1}. ${entry.name}",
                            fontSize = 11.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            formatValue(entry),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LeaderboardSortHeader(
    active: ClubLeaderboardSort,
    asc: Boolean,
    isPace: Boolean,
    onSelect: (ClubLeaderboardSort) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text("#", Modifier.width(18.dp), fontSize = 11.sp, fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        SortHeaderCell(ClubLeaderboardSort.NAME, active, asc, TextAlign.Start, Modifier.weight(1f), onSelect)
        SortHeaderCell(ClubLeaderboardSort.DISTANCE, active, asc, TextAlign.End, Modifier.width(42.dp), onSelect)
        SortHeaderCell(ClubLeaderboardSort.BEST_ACTIVITY, active, asc, TextAlign.End, Modifier.width(42.dp), onSelect)
        SortHeaderCell(ClubLeaderboardSort.ELEVATION, active, asc, TextAlign.End, Modifier.width(44.dp), onSelect)
        SortHeaderCell(
            ClubLeaderboardSort.VELOCITY, active, asc, TextAlign.End, Modifier.width(42.dp), onSelect,
            labelOverride = if (isPace) "Темп" else "Скор."
        )
        SortHeaderCell(ClubLeaderboardSort.ACTIVITIES, active, asc, TextAlign.End, Modifier.width(34.dp), onSelect)
    }
}

@Composable
private fun SortHeaderCell(
    col: ClubLeaderboardSort,
    active: ClubLeaderboardSort,
    asc: Boolean,
    align: TextAlign,
    modifier: Modifier,
    onSelect: (ClubLeaderboardSort) -> Unit,
    labelOverride: String? = null
) {
    val isActive = col == active
    val arrow = if (!isActive) "" else if (asc) "▲" else "▼"
    Text(
        text = (labelOverride ?: col.label) + arrow,
        modifier = modifier.clickable { onSelect(col) }.padding(vertical = 2.dp),
        textAlign = align,
        fontSize = 10.sp,
        fontWeight = if (isActive) FontWeight.Bold else FontWeight.Medium,
        color = if (isActive) Orange else MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1
    )
}

@Composable
private fun LeaderboardTableRow(
    position: Int,
    entry: ClubLeaderboardEntry,
    isPace: Boolean,
    onClick: () -> Unit
) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 8.dp, vertical = 7.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(position.toString(), Modifier.width(18.dp), fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            SmallAvatar(entry.avatarUrl, entry.name, 24.dp)
            Text(entry.name, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Text(fmtKm(entry.distanceMeters, short = true), Modifier.width(42.dp),
            textAlign = TextAlign.End, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
        Text(fmtKm(entry.bestActivityMeters, short = true), Modifier.width(42.dp),
            textAlign = TextAlign.End, fontSize = 11.sp, maxLines = 1)
        Text(fmtMeters(entry.elevGainMeters), Modifier.width(44.dp),
            textAlign = TextAlign.End, fontSize = 11.sp, maxLines = 1)
        Text(fmtVelocity(entry.velocityMps, isPace), Modifier.width(42.dp),
            textAlign = TextAlign.End, fontSize = 11.sp, maxLines = 1)
        Text(entry.numActivities.toString(), Modifier.width(34.dp),
            textAlign = TextAlign.End, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
    }
}

@Composable
private fun ClubPostCard(
    post: ClubPost,
    onClick: () -> Unit,
    onAuthorClick: () -> Unit,
    onKudo: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().clickable(enabled = post.authorId != null, onClick = onAuthorClick),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                SmallAvatar(post.authorAvatar, post.authorName, 36.dp)
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(post.authorName, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (post.announcement) {
                            Text("Важно", fontSize = 10.sp, color = Orange, fontWeight = FontWeight.Bold)
                        }
                    }
                    if (post.date.isNotBlank()) {
                        Text(post.date, fontSize = 12.sp, color = colors.onSurfaceVariant)
                    }
                }
            }
            if (post.title.isNotBlank()) {
                Text(post.title, fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
            if (post.body.isNotBlank()) {
                Text(post.body, fontSize = 14.sp, lineHeight = 20.sp)
            }
            post.photos.forEach { url ->
                val img by produceState<ImageBitmap?>(null, url) {
                    try {
                        value = Workouts.photo(url, 1000)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                    }
                }
                img?.let {
                    Image(
                        it, null,
                        Modifier.fillMaxWidth().heightIn(max = 220.dp).clip(RoundedCornerShape(8.dp)),
                        contentScale = ContentScale.Crop
                    )
                }
            }
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    Modifier.clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = post.canKudo && !post.liked, onClick = onKudo)
                        .padding(vertical = 4.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    val tint = if (post.liked) Orange else colors.onSurfaceVariant
                    KudosIcon(post.liked, Modifier.size(18.dp), tint)
                    Text(post.kudos.toString(), fontSize = 13.sp, color = tint)
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(painterResource(R.drawable.ic_comments), "Комментарии",
                        Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                    Text(post.comments.toString(), fontSize = 13.sp, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun ClubPostDetailOverlay(
    clubId: String,
    initial: ClubPost,
    state: TimelineState,
    back: () -> Unit,
    expired: () -> Unit,
    onUpdated: (ClubPost) -> Unit,
    onDeleted: (String) -> Unit
) {
    BackHandler(onBack = back)
    var post by remember(initial.id) { mutableStateOf(initial) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    var deletingComment by remember { mutableStateOf<Comment?>(null) }
    var confirmDeletePost by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme

    LaunchedEffect(initial.id) {
        try {
            val loaded = Workouts.clubPostDetail(clubId, initial)
            post = loaded
            onUpdated(loaded)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
        }
    }

    deletingComment?.let { message ->
        AlertDialog(
            onDismissRequest = { deletingComment = null },
            title = { Text("Удалить комментарий?") },
            text = { Text(message.text, maxLines = 5, overflow = TextOverflow.Ellipsis) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    val cid = message.id
                    deletingComment = null
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            Workouts.deleteFeedComment(cid, clubId, state.store.actions)
                            val updated = post.copy(
                                thread = post.thread.filterNot { it.id == cid },
                                comments = (post.comments - 1).coerceAtLeast(0)
                            )
                            post = updated
                            onUpdated(updated)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: LoginRequired) {
                            expired()
                        } catch (_: Exception) {
                            error = "Не удалось удалить комментарий"
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("Удалить", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { deletingComment = null }) { Text("Отмена") } }
        )
    }

    if (confirmDeletePost) {
        AlertDialog(
            onDismissRequest = { confirmDeletePost = false },
            title = { Text("Удалить пост?") },
            text = { Text(post.title.ifBlank { post.body }.take(120)) },
            confirmButton = {
                TextButton(enabled = !busy, onClick = {
                    confirmDeletePost = false
                    busy = true
                    scope.launch {
                        try {
                            Workouts.deleteClubPost(post.id, clubId, state.store.actions)
                            onDeleted(post.id)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: LoginRequired) {
                            expired()
                        } catch (_: Exception) {
                            error = "Не удалось удалить пост"
                        } finally {
                            busy = false
                        }
                    }
                }) { Text("Удалить", color = colors.error) }
            },
            dismissButton = { TextButton(onClick = { confirmDeletePost = false }) { Text("Отмена") } }
        )
    }

    Overlay {
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            BackButton(back)
            Text("Пост", Modifier.weight(1f), fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (post.deletable) {
                IconButton(onClick = { confirmDeletePost = true }, enabled = !busy) {
                    Icon(Icons.Default.Delete, "Удалить пост", tint = colors.error)
                }
            }
        }
        LazyColumn(Modifier.weight(1f).widthIn(max = 680.dp).fillMaxWidth(), contentPadding = PaddingValues(16.dp)) {
            item {
                Row(
                    Modifier.fillMaxWidth().clickable(enabled = post.authorId != null) {
                        post.authorId?.let { id -> state.openAthlete(Person(id, post.authorName, post.authorAvatar)) }
                    },
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    SmallAvatar(post.authorAvatar, post.authorName, 40.dp)
                    Column {
                        Text(post.authorName, fontWeight = FontWeight.Bold, fontSize = 15.sp)
                        if (post.date.isNotBlank()) Text(post.date, fontSize = 12.sp, color = colors.onSurfaceVariant)
                    }
                }
                if (post.title.isNotBlank()) {
                    Spacer(Modifier.height(10.dp))
                    Text(post.title, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                }
                if (post.body.isNotBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(post.body, fontSize = 15.sp, lineHeight = 22.sp)
                }
                post.photos.forEach { url ->
                    val img by produceState<ImageBitmap?>(null, url) {
                        try {
                            value = Workouts.photo(url, 1200)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                        }
                    }
                    img?.let {
                        Spacer(Modifier.height(10.dp))
                        Image(it, null, Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)), contentScale = ContentScale.FillWidth)
                    }
                }
                Spacer(Modifier.height(12.dp))
                Row(
                    Modifier.clip(RoundedCornerShape(8.dp))
                        .clickable(enabled = post.canKudo && !post.liked && !busy) {
                            busy = true
                            scope.launch {
                                try {
                                    Workouts.kudoClubPost(post.id, clubId, state.store.actions)
                                    val updated = post.copy(liked = true, kudos = post.kudos + 1, canKudo = false)
                                    post = updated
                                    onUpdated(updated)
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (_: LoginRequired) {
                                    expired()
                                } catch (_: Exception) {
                                    error = "Не удалось поставить кудос"
                                } finally {
                                    busy = false
                                }
                            }
                        }
                        .padding(vertical = 4.dp, horizontal = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    val tint = if (post.liked) Orange else colors.onSurfaceVariant
                    KudosIcon(post.liked, Modifier.size(22.dp), tint)
                    Text("${post.kudos}", fontSize = 15.sp, color = tint)
                }
                HorizontalDivider(Modifier.padding(vertical = 10.dp), color = colors.outlineVariant)
            }
            if (post.thread.isEmpty()) {
                item {
                    Text(
                        if (post.comments == 0) "Пока нет комментариев." else "Комментарии: ${post.comments}",
                        color = colors.onSurfaceVariant
                    )
                }
            } else {
                items(post.thread, key = { it.id }) { msg ->
                    CommentRow(
                        message = msg,
                        busy = busy,
                        likers = {},
                        athlete = state::openAthlete,
                        delete = { deletingComment = msg },
                        react = {}
                    )
                }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        if (error != null) {
            Text(error!!, Modifier.padding(horizontal = 16.dp, vertical = 6.dp), color = colors.error)
        }
        if (post.commentsEnabled) {
            MentionCommentBox(
                draft = draft,
                onDraftChange = { draft = it },
                busy = busy,
                demo = state.demo,
                onSend = { encoded ->
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            val added = Workouts.commentClubPost(post.id, clubId, encoded, state.store.actions)
                            val updated = post.copy(
                                thread = post.thread + added,
                                comments = post.comments + 1
                            )
                            post = updated
                            onUpdated(updated)
                            draft = ""
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: LoginRequired) {
                            expired()
                        } catch (_: Exception) {
                            error = "Не удалось отправить комментарий"
                        } finally {
                            busy = false
                        }
                    }
                }
            )
        }
    }
}

@Composable
private fun CreateClubPostDialog(
    clubId: String,
    clubName: String,
    clubAvatar: String?,
    athleteId: String?,
    actions: FeedActions?,
    onDismiss: () -> Unit,
    expired: () -> Unit,
    onCreated: () -> Unit
) {
    var title by remember { mutableStateOf("") }
    var body by remember { mutableStateOf("") }
    var photoUri by remember { mutableStateOf<Uri?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) photoUri = uri
    }

    AlertDialog(
        onDismissRequest = { if (!busy) onDismiss() },
        title = { Text("Создать пост") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CompactTextField(title, { title = it }, "Тема", enabled = !busy)
                CompactTextField(body, { body = it }, "Текст поста", enabled = !busy, minLines = 3, maxLines = 6)
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        enabled = !busy
                    ) {
                        Text(if (photoUri == null) "Добавить фото" else "Заменить фото")
                    }
                    if (photoUri != null) {
                        IconButton(onClick = { photoUri = null }, enabled = !busy) {
                            Icon(Icons.Default.Close, "Убрать фото")
                        }
                    }
                }
                if (photoUri != null) {
                    Text("Фото выбрано", fontSize = 12.sp, color = Orange)
                }
                if (error != null) {
                    Text(error!!, fontSize = 12.sp, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = !busy && (title.isNotBlank() || body.isNotBlank()),
                colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        var tempFile: File? = null
                        try {
                            if (photoUri != null) {
                                tempFile = withContext(Dispatchers.IO) {
                                    val f = File.createTempFile("club_post_", ".jpg", context.cacheDir)
                                    context.contentResolver.openInputStream(photoUri!!)?.use { input ->
                                        f.outputStream().use { out -> input.copyTo(out) }
                                    }
                                    f
                                }
                            }
                            Workouts.createClubPost(clubId, clubName, clubAvatar, title, body, tempFile, athleteId, actions)
                            onCreated()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: LoginRequired) {
                            expired()
                        } catch (_: Exception) {
                            error = "Не удалось опубликовать пост"
                        } finally {
                            tempFile?.delete()
                            busy = false
                        }
                    }
                }
            ) {
                if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                else Text("Опубликовать")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !busy) { Text("Отмена") }
        }
    )
}

@Composable
private fun SmallAvatar(url: String?, name: String, size: androidx.compose.ui.unit.Dp) {
    val avatar by produceState<ImageBitmap?>(null, url) {
        if (url.isNullOrBlank()) return@produceState
        try {
            value = Workouts.thumbnail(url)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
    Box(
        Modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        avatar?.let {
            Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } ?: Text(name.take(1).uppercase(), fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Orange)
    }
}

private fun fmtKm(meters: Double, short: Boolean = false): String {
    val km = meters / 1000.0
    val num = String.format(Locale.US, if (km >= 100) "%.0f" else "%.1f", km)
    return if (short) num else "$num км"
}

private fun fmtMeters(meters: Double): String = "${meters.toInt()} м"

private fun isFootSport(sport: String): Boolean {
    val s = sport.lowercase(Locale.US)
    return "run" in s || "walk" in s || "hike" in s || "бег" in s || "ходьб" in s
}

private fun fmtVelocity(mps: Double, isPace: Boolean): String {
    if (mps <= 0.0) return "—"
    return if (isPace) {
        val secPerKm = (1000.0 / mps).toInt()
        val m = secPerKm / 60
        val s = secPerKm % 60
        String.format(Locale.US, "%d:%02d", m, s)
    } else {
        String.format(Locale.US, "%.1f", mps * 3.6)
    }
}

@Composable
private fun WeekToggleIcon(tint: Color) {
    Canvas(Modifier.size(15.dp)) {
        val w = size.width
        val h = size.height
        val s = Stroke(width = w * 0.11f, cap = StrokeCap.Round, join = StrokeJoin.Round)
        drawRoundRect(tint, topLeft = Offset(w * 0.12f, h * 0.22f),
            size = androidx.compose.ui.geometry.Size(w * 0.76f, h * 0.66f),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * 0.12f), style = s)
        drawLine(tint, Offset(w * 0.32f, h * 0.10f), Offset(w * 0.32f, h * 0.28f), s.width, StrokeCap.Round)
        drawLine(tint, Offset(w * 0.68f, h * 0.10f), Offset(w * 0.68f, h * 0.28f), s.width, StrokeCap.Round)
        drawLine(tint, Offset(w * 0.15f, h * 0.44f), Offset(w * 0.85f, h * 0.44f), s.width)
    }
}

@Composable
private fun ClubShieldIcon(selected: Boolean) {
    val tint = if (selected) Orange else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.5f, h * 0.1f)
            lineTo(w * 0.85f, h * 0.24f)
            lineTo(w * 0.85f, h * 0.54f)
            quadraticBezierTo(w * 0.85f, h * 0.80f, w * 0.5f, h * 0.92f)
            quadraticBezierTo(w * 0.15f, h * 0.80f, w * 0.15f, h * 0.54f)
            lineTo(w * 0.15f, h * 0.24f)
            close()
        }
        drawPath(path, tint, style = Stroke(width = w * 0.09f, join = StrokeJoin.Round))
    }
}

@Composable
private fun ClubActivityIcon(selected: Boolean) {
    val tint = if (selected) Orange else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.08f, h * 0.54f)
            lineTo(w * 0.28f, h * 0.54f)
            lineTo(w * 0.42f, h * 0.22f)
            lineTo(w * 0.58f, h * 0.78f)
            lineTo(w * 0.72f, h * 0.54f)
            lineTo(w * 0.92f, h * 0.54f)
        }
        drawPath(path, tint, style = Stroke(width = w * 0.09f, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun ClubPostsIcon(selected: Boolean) {
    val tint = if (selected) Orange else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.14f, h * 0.20f)
            lineTo(w * 0.86f, h * 0.20f)
            lineTo(w * 0.86f, h * 0.68f)
            lineTo(w * 0.42f, h * 0.68f)
            lineTo(w * 0.22f, h * 0.86f)
            lineTo(w * 0.22f, h * 0.68f)
            lineTo(w * 0.14f, h * 0.68f)
            close()
        }
        drawPath(path, tint, style = Stroke(width = w * 0.09f, join = StrokeJoin.Round))
    }
}
