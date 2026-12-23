package dev.stride.reader.club

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.feed.FeedStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private enum class ClubsTab { MINE, SEARCH }

@Composable
internal fun ClubsScreen(
    store: FeedStore,
    back: () -> Unit,
    openClub: (ClubSummary) -> Unit
) {
    val account = LocalAccount.current
    var tab by retain("tab") { mutableStateOf(ClubsTab.MINE) }
    val clubs = retain("clubs", store) {
        ClubsState({ store.ownerId ?: store[FeedType.MINE].feed?.workouts?.firstNotNullOfOrNull { it.athleteId } }, account.clubs)
    }
    var sportMenu by remember { mutableStateOf(false) }
    val pendingClubId = clubs.pending
    val snackbar = retain("snackbar") { SnackbarHostState() }
    val scope = screenScope()
    val focus = LocalFocusManager.current
    val searchListState = rememberLazyListState()

    LoadOnce("mine", clubs, clubs.mine.version) { clubs.loadMine() }
    LaunchedEffect(clubs, clubs.results.section.version) {
        if (clubs.query != null && clubs.results.page == null) clubs.results.refresh()
    }
    NearEnd(searchListState, enabled = tab == ClubsTab.SEARCH && clubs.results.canLoadMore) { clubs.results.more() }

    fun triggerSearch() {
        focus.clearFocus()
        clubs.search()
    }

    fun join(club: ClubSummary) = scope.launch { clubs.join(club)?.let { snackbar.showSnackbar(it) } }
    fun leave(club: ClubSummary) = scope.launch { clubs.leave(club)?.let { snackbar.showSnackbar(it) } }

    Scaffold(
        Modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = tab == ClubsTab.MINE,
                    onClick = { tab = ClubsTab.MINE },
                    icon = { MyClubsIcon(tab == ClubsTab.MINE) },
                    label = { Text(stringResource(R.string.my_clubs)) }
                )
                NavigationBarItem(
                    selected = tab == ClubsTab.SEARCH,
                    onClick = { tab = ClubsTab.SEARCH },
                    icon = {
                        Icon(
                            Icons.Default.Search,
                            contentDescription = stringResource(R.string.club_search),
                            tint = if (tab == ClubsTab.SEARCH) Orange else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    label = { Text(stringResource(R.string.search)) }
                )
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BackButton(back)
                Text("Clubs", Modifier.weight(1f), fontSize = 22.sp, fontWeight = FontWeight.Bold)
                if (tab == ClubsTab.MINE) {
                    IconButton({ clubs.mine.reload(clear = true) }, enabled = pendingClubId == null) {
                        Icon(Icons.Default.Refresh, stringResource(R.string.refresh))
                    }
                }
            }

            if (tab == ClubsTab.MINE) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    val list = clubs.mine.value
                    val failure = clubs.mine.failure
                    when {
                        failure != null -> RetryButton(stringResource(R.string.load_failed), failure) { clubs.mine.reload(clear = true) }
                        list == null -> CircularProgressIndicator(color = Orange)
                        list.isEmpty() -> Text(stringResource(R.string.my_clubs_empty),
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else -> LazyColumn(
                            Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(list, key = { it.id }) { club ->
                                ClubRow(
                                    club = club,
                                    actionLabel = stringResource(R.string.leave),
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
                        query = clubs.text,
                        label = stringResource(R.string.club_name),
                        placeholder = stringResource(R.string.club_name),
                        edit = { clubs.text = it }
                    )
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CompactTextField(
                            value = clubs.country,
                            onValueChange = { clubs.country = it },
                            label = stringResource(R.string.country_or_city),
                            placeholder = stringResource(R.string.country_example),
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
                                Text(clubs.sport.label, maxLines = 1, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                                Spacer(Modifier.width(4.dp))
                                Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(18.dp))
                            }
                            DropdownMenu(expanded = sportMenu, onDismissRequest = { sportMenu = false }) {
                                ClubSport.entries.forEach { option ->
                                    DropdownMenuItem(
                                        text = { Text(option.label) },
                                        onClick = { clubs.sport = option; sportMenu = false }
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
                            Icon(Icons.Default.Search, stringResource(R.string.find), Modifier.size(18.dp))
                        }
                    }

                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val searchResults = clubs.results.page?.clubs.orEmpty()
                        val searchFailure = clubs.results.section.failure
                        when {
                            clubs.query == null -> Text(
                                stringResource(R.string.club_search_hint),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                fontSize = 14.sp
                            )
                            clubs.results.section.loading -> CircularProgressIndicator(color = Orange)
                            searchFailure != null -> RetryButton(stringResource(R.string.search_failed), searchFailure) { triggerSearch() }
                            searchResults.isEmpty() -> Text(stringResource(R.string.clubs_not_found),
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            else -> LazyColumn(
                                state = searchListState,
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(12.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                items(searchResults, key = { it.id }) { club ->
                                    val label = when {
                                        club.canJoin && !club.joined -> stringResource(R.string.join)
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
                                if (clubs.results.loadingMore || clubs.results.moreFailure != null) {
                                    item { PagerEnd(clubs.results) }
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
            value = Images.thumbnail(url)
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
