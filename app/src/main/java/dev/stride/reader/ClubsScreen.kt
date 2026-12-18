package dev.stride.reader

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class ClubsTab { MINE, SEARCH }

@Composable
internal fun ClubsScreen(
    store: FeedStore,
    back: () -> Unit,
    expired: () -> Unit,
    openClub: (ClubSummary) -> Unit
) {
    var tab by remember { mutableStateOf(ClubsTab.MINE) }
    var mineRefresh by remember { mutableIntStateOf(0) }
    var myClubs by remember(mineRefresh) { mutableStateOf<List<ClubSummary>?>(null) }
    var mineFailed by remember(mineRefresh) { mutableStateOf(false) }

    var queryText by remember { mutableStateOf("") }
    var countryText by remember { mutableStateOf("") }
    var sport by remember { mutableStateOf(ClubSport.ALL) }
    var sportMenu by remember { mutableStateOf(false) }
    var searchNonce by remember { mutableIntStateOf(0) }
    var searchStarted by remember { mutableStateOf(false) }
    var searchResults by remember { mutableStateOf<List<ClubSummary>>(emptyList()) }
    var searchNextPage by remember { mutableStateOf<Int?>(null) }
    var searching by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var searchFailed by remember { mutableStateOf(false) }

    var pendingClubId by remember { mutableStateOf<String?>(null) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val focus = LocalFocusManager.current
    val searchListState = rememberLazyListState()

    LaunchedEffect(mineRefresh) {
        mineFailed = false
        try {
            myClubs = Workouts.myClubs()
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            mineFailed = true
        }
    }

    LaunchedEffect(searchNonce) {
        if (!searchStarted) return@LaunchedEffect
        searching = true
        searchFailed = false
        searchNextPage = null
        try {
            val page = Workouts.searchClubs(queryText, countryText, sport, page = 1)
            searchResults = page.clubs
            searchNextPage = page.nextPage
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            searchFailed = true
        } finally {
            searching = false
        }
    }

    val nearSearchEnd by remember {
        derivedStateOf {
            val info = searchListState.layoutInfo
            val last = info.visibleItemsInfo.lastOrNull()?.index ?: 0
            info.totalItemsCount > 0 && last >= info.totalItemsCount - 3
        }
    }

    LaunchedEffect(tab, nearSearchEnd, searchNextPage, loadingMore, searching) {
        val next = searchNextPage ?: return@LaunchedEffect
        if (tab != ClubsTab.SEARCH || !nearSearchEnd || loadingMore || searching) return@LaunchedEffect
        loadingMore = true
        try {
            val page = Workouts.searchClubs(queryText, countryText, sport, page = next)
            val seen = searchResults.map { it.id }.toMutableSet()
            searchResults = searchResults + page.clubs.filter { seen.add(it.id) }
            searchNextPage = page.nextPage
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            snackbar.showSnackbar("Не удалось догрузить клубы")
        } finally {
            loadingMore = false
        }
    }

    fun triggerSearch() {
        focus.clearFocus()
        searchStarted = true
        searchNonce++
    }

    fun join(club: ClubSummary) {
        if (pendingClubId != null) return
        pendingClubId = club.id
        scope.launch {
            try {
                Workouts.joinClub(club.id, store.actions)
                searchResults = searchResults.map {
                    if (it.id == club.id) it.copy(joined = true, canJoin = false) else it
                }
                mineRefresh++
                snackbar.showSnackbar("Вы вступили в клуб")
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                expired()
            } catch (_: Exception) {
                snackbar.showSnackbar("Не удалось вступить в клуб")
            } finally {
                pendingClubId = null
            }
        }
    }

    fun leave(club: ClubSummary) {
        if (pendingClubId != null) return
        pendingClubId = club.id
        scope.launch {
            try {
                val athleteId = store.ownerId
                    ?: store[FeedType.MINE].feed?.workouts?.firstNotNullOfOrNull { it.athleteId }
                    ?: Workouts.clubDetail(club.pathSegment, club.id).athleteId
                if (athleteId.isNullOrBlank()) {
                    snackbar.showSnackbar("Не определён ID профиля")
                    return@launch
                }
                Workouts.leaveClub(club.id, athleteId, store.actions)
                myClubs = myClubs?.filterNot { it.id == club.id }
                searchResults = searchResults.map {
                    if (it.id == club.id) it.copy(joined = false, canJoin = true) else it
                }
                snackbar.showSnackbar("Вы покинули клуб")
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                expired()
            } catch (_: Exception) {
                snackbar.showSnackbar("Не удалось покинуть клуб")
            } finally {
                pendingClubId = null
            }
        }
    }

    Scaffold(
        Modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = tab == ClubsTab.MINE,
                    onClick = { tab = ClubsTab.MINE },
                    icon = { MyClubsIcon(tab == ClubsTab.MINE) },
                    label = { Text("Мои клубы") }
                )
                NavigationBarItem(
                    selected = tab == ClubsTab.SEARCH,
                    onClick = { tab = ClubsTab.SEARCH },
                    icon = {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = "Поиск клубов",
                            tint = if (tab == ClubsTab.SEARCH) Orange else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    label = { Text("Поиск") }
                )
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BackButton(back)
                Text("Clubs", Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold)
                if (tab == ClubsTab.MINE) {
                    IconButton({ mineRefresh++ }, enabled = pendingClubId == null) {
                        Icon(Icons.Default.Refresh, "Обновить")
                    }
                }
            }

            if (tab == ClubsTab.MINE) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val list = myClubs
                    when {
                        mineFailed -> TextButton({ mineRefresh++ }) { Text("Не удалось загрузить. Повторить") }
                        list == null -> CircularProgressIndicator(color = Orange)
                        list.isEmpty() -> Text("Вы пока не состоите ни в одном клубе",
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else -> LazyColumn(
                            Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(list, key = { it.id }) { club ->
                                ClubRow(
                                    club = club,
                                    actionLabel = "Покинуть",
                                    actionOutlined = true,
                                    busy = pendingClubId == club.id,
                                    enabled = pendingClubId == null,
                                    onClick = { openClub(club) },
                                    onAction = { leave(club) }
                                )
                            }
                        }
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    RoundedSearch(
                        query = queryText,
                        label = "Название клуба",
                        placeholder = "Название клуба",
                        edit = { queryText = it }
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CompactTextField(
                            value = countryText,
                            onValueChange = { countryText = it },
                            label = "Страна или город",
                            placeholder = "Страна (напр. Cyprus)",
                            modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = { triggerSearch() })
                        )
                        Box {
                            OutlinedButton(
                                onClick = { sportMenu = true },
                                shape = RoundedCornerShape(18.dp),
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                            ) {
                                Text(sport.label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                                Spacer(Modifier.width(4.dp))
                                Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(18.dp))
                            }
                            DropdownMenu(expanded = sportMenu, onDismissRequest = { sportMenu = false }) {
                                ClubSport.entries.forEach { option ->
                                    DropdownMenuItem(
                                        text = { Text(option.label) },
                                        onClick = { sport = option; sportMenu = false }
                                    )
                                }
                            }
                        }
                        Button(
                            onClick = { triggerSearch() },
                            shape = RoundedCornerShape(18.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                        ) {
                            Icon(Icons.Default.Search, "Найти", Modifier.size(18.dp))
                        }
                    }

                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        when {
                            !searchStarted -> Text(
                                "Введите название или страну и нажмите поиск",
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 14.sp
                            )
                            searching -> CircularProgressIndicator(color = Orange)
                            searchFailed -> TextButton({ triggerSearch() }) { Text("Ошибка поиска. Повторить") }
                            searchResults.isEmpty() -> Text("Клубы не найдены",
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else -> LazyColumn(
                                state = searchListState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(searchResults, key = { it.id }) { club ->
                                    val label = when {
                                        club.canJoin && !club.joined -> "Вступить"
                                        else -> null
                                    }
                                    ClubRow(
                                        club = club,
                                        actionLabel = label,
                                        actionOutlined = false,
                                        busy = pendingClubId == club.id,
                                        enabled = pendingClubId == null,
                                        onClick = { openClub(club) },
                                        onAction = { join(club) }
                                    )
                                }
                                if (loadingMore) {
                                    item {
                                        Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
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
}

@Composable
private fun ClubRow(
    club: ClubSummary,
    actionLabel: String?,
    actionOutlined: Boolean,
    busy: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    onAction: () -> Unit
) {
    val avatar by produceState<ImageBitmap?>(null, club.avatarUrl) {
        val url = club.avatarUrl ?: return@produceState
        try {
            value = Workouts.thumbnail(url)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
        }
    }
    Card(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Row(
            Modifier.fillMaxWidth().padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Box(
                Modifier.size(48.dp).clip(RoundedCornerShape(10.dp))
                    .background(MaterialTheme.colorScheme.surfaceVariant),
                contentAlignment = Alignment.Center
            ) {
                avatar?.let {
                    Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                } ?: Text(
                    club.name.take(2).uppercase(),
                    fontWeight = FontWeight.Bold,
                    color = Orange
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(club.name, fontWeight = FontWeight.SemiBold, fontSize = 15.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (club.subtitle.isNotBlank()) {
                    Text(
                        club.subtitle,
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            if (actionLabel != null) {
                if (actionOutlined) {
                    OutlinedButton(
                        onClick = onAction,
                        enabled = enabled,
                        border = BorderStroke(1.dp, Orange),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Orange),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = Orange, strokeWidth = 2.dp)
                        else Text(actionLabel, fontSize = 12.sp)
                    }
                } else {
                    Button(
                        onClick = onAction,
                        enabled = enabled,
                        colors = ButtonDefaults.buttonColors(containerColor = Orange, contentColor = Color.White),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        if (busy) CircularProgressIndicator(Modifier.size(16.dp), color = Color.White, strokeWidth = 2.dp)
                        else Text(actionLabel, fontSize = 12.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun MyClubsIcon(selected: Boolean) {
    val tint = if (selected) Orange else MaterialTheme.colorScheme.onSurfaceVariant
    Canvas(Modifier.size(24.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = w * 0.085f, cap = StrokeCap.Round)
        drawCircle(tint, radius = w * 0.14f, center = Offset(w * 0.36f, h * 0.33f), style = stroke)
        drawCircle(tint, radius = w * 0.11f, center = Offset(w * 0.70f, h * 0.37f), style = stroke)
        drawArc(
            color = tint,
            startAngle = 195f,
            sweepAngle = 150f,
            useCenter = false,
            topLeft = Offset(w * 0.12f, h * 0.54f),
            size = androidx.compose.ui.geometry.Size(w * 0.48f, h * 0.34f),
            style = stroke
        )
        drawArc(
            color = tint,
            startAngle = 210f,
            sweepAngle = 135f,
            useCenter = false,
            topLeft = Offset(w * 0.48f, h * 0.58f),
            size = androidx.compose.ui.geometry.Size(w * 0.40f, h * 0.28f),
            style = stroke
        )
    }
}
