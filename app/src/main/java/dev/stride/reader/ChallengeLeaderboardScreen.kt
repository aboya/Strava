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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun ChallengeLeaderboardScreen(
    challenge: GalleryChallenge,
    state: TimelineState,
    back: () -> Unit,
    expired: () -> Unit
) {
    var filter by remember { mutableStateOf(LeaderboardFilter.OVERALL) }
    var gender by remember { mutableStateOf(GenderFilter.ALL) }
    var context by remember { mutableStateOf<ChallengeContext?>(null) }
    var contextActions by remember { mutableStateOf(state.store.actions) }
    var selectedClub by remember { mutableStateOf<ChallengeClub?>(null) }
    var selectedCountry by remember { mutableStateOf<ChallengeCountry?>(null) }

    var entries by remember { mutableStateOf<List<LeaderboardEntry>?>(null) }
    var totalSize by remember { mutableIntStateOf(0) }
    var viewerPlace by remember { mutableStateOf<Int?>(null) }
    var hasMore by remember { mutableStateOf(false) }
    var loadingMore by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }

    var showClubMenu by remember { mutableStateOf(false) }
    var showCountryDialog by remember { mutableStateOf(false) }
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val countries = remember { ChallengeParser.allCountries() }

    suspend fun ensureContext(): ChallengeContext {
        context?.let { return it }
        val (loaded, acts) = Workouts.challengeContext(challenge)
        if (acts != null) contextActions = acts
        context = loaded
        if (selectedClub == null) selectedClub = loaded.clubs.firstOrNull()
        if (selectedCountry == null) {
            selectedCountry = loaded.countryIso3?.let { iso ->
                countries.firstOrNull { it.iso3 == iso } ?: ChallengeCountry(iso, loaded.countryName ?: iso)
            }
        }
        return loaded
    }

    LaunchedEffect(challenge.id) {
        try {
            ensureContext()
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            // Optional context; filter taps will retry if needed.
        }
    }

    LaunchedEffect(challenge.id, filter, gender, selectedClub?.id, selectedCountry?.iso3, refresh) {
        if (filter == LeaderboardFilter.CLUB && selectedClub == null) {
            try {
                val ctx = ensureContext()
                if (ctx.clubs.isEmpty()) {
                    entries = emptyList()
                    totalSize = 0
                    viewerPlace = null
                    hasMore = false
                    failed = false
                    return@LaunchedEffect
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                expired()
                return@LaunchedEffect
            } catch (_: Exception) {
                failed = true
                return@LaunchedEffect
            }
        }
        if (filter == LeaderboardFilter.COUNTRY && selectedCountry == null) {
            try {
                val ctx = ensureContext()
                if (selectedCountry == null && ctx.countryIso3 == null) {
                    selectedCountry = countries.firstOrNull()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                expired()
                return@LaunchedEffect
            } catch (_: Exception) {
                failed = true
                return@LaunchedEffect
            }
        }
        entries = null
        failed = false
        hasMore = false
        loadingMore = false
        try {
            val page = Workouts.challengeLeaderboard(
                challenge = challenge,
                filter = filter,
                gender = gender,
                clubId = selectedClub?.id,
                countryIso3 = selectedCountry?.iso3,
                after = null,
                actions = contextActions
            )
            entries = page.entries
            totalSize = page.size
            viewerPlace = page.viewerPlace
            hasMore = page.hasMore
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            failed = true
        }
    }

    val lastVisibleIndex by remember {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
    }
    LaunchedEffect(lastVisibleIndex, entries?.size, hasMore, loadingMore) {
        val current = entries ?: return@LaunchedEffect
        if (!hasMore || loadingMore || current.isEmpty()) return@LaunchedEffect
        if (lastVisibleIndex >= current.size - 5) {
            loadingMore = true
            try {
                val next = Workouts.challengeLeaderboard(
                    challenge = challenge,
                    filter = filter,
                    gender = gender,
                    clubId = selectedClub?.id,
                    countryIso3 = selectedCountry?.iso3,
                    after = current.last(),
                    actions = contextActions
                )
                val existingIds = current.mapTo(HashSet()) { it.athleteId }
                val added = next.entries.filter { it.athleteId !in existingIds }
                entries = current + added
                hasMore = next.hasMore && added.isNotEmpty()
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
                expired()
            } catch (_: Exception) {
                scope.launch { snackbar.showSnackbar("Не удалось подгрузить участников") }
            } finally {
                loadingMore = false
            }
        }
    }

    Scaffold(Modifier.fillMaxSize(), snackbarHost = { SnackbarHost(snackbar) }) { padding ->
        Box(Modifier.fillMaxSize().padding(padding)) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    BackButton(back)
                    remoteThumbnail(challenge.image)?.let { badge ->
                        Image(badge, null, Modifier.size(30.dp))
                        Spacer(Modifier.width(8.dp))
                    }
                    Text(
                        challenge.name,
                        Modifier.weight(1f),
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        lineHeight = 22.sp
                    )
                    IconButton({ refresh++ }) {
                        Icon(Icons.Default.Refresh, "Обновить")
                    }
                }

                // Rank summary & active sub-filter header
                if (entries != null && !failed) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        val rankText = when {
                            viewerPlace != null && totalSize > 0 ->
                                "Ваше место ${formatCount(viewerPlace!!)} из ${formatCount(totalSize)}"
                            totalSize > 0 -> "Участников: ${formatCount(totalSize)}"
                            else -> "Нет участников"
                        }
                        Text(
                            rankText,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )

                        when (filter) {
                            LeaderboardFilter.CLUB -> selectedClub?.let { club ->
                                Box {
                                    SubFilterChip(club.name) {
                                        if ((context?.clubs?.size ?: 0) > 1) showClubMenu = true
                                    }
                                    DropdownMenu(showClubMenu, { showClubMenu = false }) {
                                        context?.clubs.orEmpty().forEach { c ->
                                            DropdownMenuItem(
                                                text = { Text(c.name) },
                                                onClick = {
                                                    selectedClub = c
                                                    showClubMenu = false
                                                }
                                            )
                                        }
                                    }
                                }
                            }
                            LeaderboardFilter.COUNTRY -> selectedCountry?.let { country ->
                                SubFilterChip(country.name) { showCountryDialog = true }
                            }
                            LeaderboardFilter.OVERALL -> if (gender != GenderFilter.ALL) {
                                Text(
                                    gender.label,
                                    fontSize = 12.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = Orange
                                )
                            }
                            LeaderboardFilter.FOLLOWING -> Text(
                                "Подписки",
                                fontSize = 12.sp,
                                fontWeight = FontWeight.Medium,
                                color = Orange
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                }

                Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                    val list = entries
                    when {
                        failed -> TextButton({ refresh++ }) { Text("Не удалось загрузить. Повторить") }
                        list == null -> CircularProgressIndicator(color = Orange)
                        list.isEmpty() -> Text(
                            if (filter == LeaderboardFilter.CLUB && (context?.clubs?.isEmpty() == true))
                                "Вы не состоите ни в одном клубе"
                            else "Нет участников"
                        )
                        else -> LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                            contentPadding = PaddingValues(bottom = 84.dp)
                        ) {
                            item(key = "table_header") {
                                Row(
                                    Modifier.fillMaxWidth().background(Color.Black)
                                        .padding(horizontal = 14.dp, vertical = 12.dp)
                                ) {
                                    Text("RANK", Modifier.width(54.dp), fontSize = 11.sp)
                                    Text("ATHLETE", Modifier.weight(1f), fontSize = 11.sp)
                                    Text("PROGRESS", Modifier.padding(end = 16.dp), fontSize = 11.sp)
                                }
                            }
                            items(list, key = { "${filter.name}_${it.athleteId}_${it.place}" }) { entry ->
                                LeaderboardRow(entry) {
                                    state.openAthlete(Person(entry.athleteId, entry.name, entry.avatar))
                                }
                            }
                            if (loadingMore) {
                                item(key = "loading_more") {
                                    Box(
                                        Modifier.fillMaxWidth().padding(16.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Bottom semi-transparent filter bar
            LeaderboardFilterBar(
                filter = filter,
                gender = gender,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp, start = 16.dp, end = 16.dp),
                onOverall = { filter = LeaderboardFilter.OVERALL },
                onFollowing = { filter = LeaderboardFilter.FOLLOWING },
                onClubs = {
                    if (filter == LeaderboardFilter.CLUB && (context?.clubs?.size ?: 0) > 1) {
                        showClubMenu = true
                    } else {
                        filter = LeaderboardFilter.CLUB
                    }
                },
                onCountry = {
                    if (filter == LeaderboardFilter.COUNTRY) {
                        showCountryDialog = true
                    } else {
                        filter = LeaderboardFilter.COUNTRY
                    }
                },
                onGender = {
                    gender = gender.next()
                    filter = LeaderboardFilter.OVERALL
                }
            )
        }
    }

    if (showCountryDialog) {
        CountryPickerDialog(
            countries = countries,
            selected = selectedCountry,
            onSelect = {
                selectedCountry = it
                filter = LeaderboardFilter.COUNTRY
                showCountryDialog = false
            },
            onDismiss = { showCountryDialog = false }
        )
    }
}

@Composable
private fun SubFilterChip(label: String, onClick: () -> Unit) {
    Row(
        Modifier
            .clip(CircleShape)
            .background(Orange.copy(alpha = 0.14f))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            label,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = Orange,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 150.dp)
        )
        Spacer(Modifier.width(2.dp))
        Icon(Icons.Default.KeyboardArrowDown, null, Modifier.size(16.dp), tint = Orange)
    }
}

@Composable
private fun LeaderboardRow(entry: LeaderboardEntry, onClick: () -> Unit) {
    val bg = if (entry.isCurrentAthlete) Orange.copy(alpha = 0.17f) else Color.Transparent
    Row(
        Modifier
            .fillMaxWidth()
            .background(bg)
            .clickable(onClick = onClick)
            .heightIn(min = 64.dp)
            .padding(vertical = 8.dp, horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(Modifier.width(44.dp), contentAlignment = Alignment.Center) {
            if (entry.place == 1) Crown()
            else Text(entry.place.toString(), fontSize = 15.sp)
        }
        Avatar(entry.name.ifBlank { "?" }, entry.avatar.ifBlank { null }, Modifier.size(36.dp).clip(CircleShape))
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            AthleteName(entry.name.ifBlank { "Спортсмен" }, 15.sp, maxLines = 2)
            if (entry.location.isNotBlank()) {
                Text(
                    entry.location,
                    fontSize = 12.sp,
                    lineHeight = 16.sp,
                    color = Color.LightGray,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        Column(horizontalAlignment = Alignment.End) {
            Text(entry.dimensionValue, fontSize = 16.sp, lineHeight = 20.sp)
            if (entry.progressPercentage.isNotBlank()) {
                Text(entry.progressPercentage, fontSize = 12.sp, lineHeight = 16.sp, color = Color.LightGray)
            }
        }
        Spacer(Modifier.width(8.dp))
        Chevron()
    }
    HorizontalDivider()
}

@Composable
private fun LeaderboardFilterBar(
    filter: LeaderboardFilter,
    gender: GenderFilter,
    modifier: Modifier = Modifier,
    onOverall: () -> Unit,
    onFollowing: () -> Unit,
    onClubs: () -> Unit,
    onCountry: () -> Unit,
    onGender: () -> Unit
) {
    Surface(
        modifier = modifier,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.78f),
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.10f))
    ) {
        Row(
            Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterIconButton(selected = filter == LeaderboardFilter.OVERALL, onClick = onOverall) { tint ->
                GlobeIcon(tint)
            }
            FilterIconButton(selected = filter == LeaderboardFilter.FOLLOWING, onClick = onFollowing) { tint ->
                FollowingIcon(tint)
            }
            FilterIconButton(selected = filter == LeaderboardFilter.CLUB, onClick = onClubs) { tint ->
                ClubShieldIcon(tint)
            }
            FilterIconButton(selected = filter == LeaderboardFilter.COUNTRY, onClick = onCountry) { tint ->
                CountryFlagIcon(tint)
            }
            Box(
                Modifier.width(1.dp).height(22.dp)
                    .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.15f))
            )
            FilterIconButton(
                selected = filter == LeaderboardFilter.OVERALL && gender != GenderFilter.ALL,
                onClick = onGender
            ) { tint ->
                GenderIcon(gender, tint)
            }
        }
    }
}

@Composable
private fun FilterIconButton(
    selected: Boolean,
    onClick: () -> Unit,
    icon: @Composable (Color) -> Unit
) {
    val tint = if (selected) Orange else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.65f)
    Box(
        Modifier
            .size(42.dp)
            .clip(CircleShape)
            .background(if (selected) Orange.copy(alpha = 0.15f) else Color.Transparent)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        icon(tint)
    }
}

@Composable
private fun GlobeIcon(tint: Color) {
    Canvas(Modifier.size(22.dp)) {
        val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
        val r = size.minDimension * 0.42f
        val c = center
        drawCircle(tint, radius = r, center = c, style = stroke)
        drawLine(tint, Offset(c.x - r, c.y), Offset(c.x + r, c.y), strokeWidth = stroke.width)
        drawOval(
            tint,
            topLeft = Offset(c.x - r * 0.48f, c.y - r),
            size = Size(r * 0.96f, r * 2f),
            style = stroke
        )
    }
}

@Composable
private fun FollowingIcon(tint: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Person
        drawCircle(tint, radius = w * 0.16f, center = Offset(w * 0.38f, h * 0.32f), style = stroke)
        val body = Path().apply {
            moveTo(w * 0.12f, h * 0.80f)
            quadraticBezierTo(w * 0.12f, h * 0.56f, w * 0.38f, h * 0.56f)
            quadraticBezierTo(w * 0.64f, h * 0.56f, w * 0.64f, h * 0.80f)
        }
        drawPath(body, tint, style = stroke)
        // Checkmark on the right
        val check = Path().apply {
            moveTo(w * 0.66f, h * 0.45f)
            lineTo(w * 0.76f, h * 0.55f)
            lineTo(w * 0.92f, h * 0.35f)
        }
        drawPath(check, tint, style = stroke)
    }
}

@Composable
private fun ClubShieldIcon(tint: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.7.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Center person (front)
        drawCircle(tint, radius = w * 0.13f, center = Offset(w * 0.50f, h * 0.33f), style = stroke)
        val centerBody = Path().apply {
            moveTo(w * 0.28f, h * 0.80f)
            quadraticBezierTo(w * 0.28f, h * 0.56f, w * 0.50f, h * 0.56f)
            quadraticBezierTo(w * 0.72f, h * 0.56f, w * 0.72f, h * 0.80f)
        }
        drawPath(centerBody, tint, style = stroke)
        // Left person (back)
        drawCircle(tint, radius = w * 0.10f, center = Offset(w * 0.21f, h * 0.39f), style = stroke)
        val leftBody = Path().apply {
            moveTo(w * 0.08f, h * 0.76f)
            quadraticBezierTo(w * 0.08f, h * 0.58f, w * 0.24f, h * 0.58f)
        }
        drawPath(leftBody, tint, style = stroke)
        // Right person (back)
        drawCircle(tint, radius = w * 0.10f, center = Offset(w * 0.79f, h * 0.39f), style = stroke)
        val rightBody = Path().apply {
            moveTo(w * 0.76f, h * 0.58f)
            quadraticBezierTo(w * 0.92f, h * 0.58f, w * 0.92f, h * 0.76f)
        }
        drawPath(rightBody, tint, style = stroke)
    }
}

@Composable
private fun CountryFlagIcon(tint: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        // Map pin
        val pin = Path().apply {
            moveTo(w * 0.50f, h * 0.88f)
            cubicTo(w * 0.50f, h * 0.88f, w * 0.20f, h * 0.58f, w * 0.20f, h * 0.38f)
            arcTo(
                rect = androidx.compose.ui.geometry.Rect(w * 0.20f, h * 0.12f, w * 0.80f, h * 0.64f),
                startAngleDegrees = 180f,
                sweepAngleDegrees = 180f,
                forceMoveTo = false
            )
            cubicTo(w * 0.80f, h * 0.58f, w * 0.50f, h * 0.88f, w * 0.50f, h * 0.88f)
            close()
        }
        drawPath(pin, tint, style = stroke)
        drawCircle(tint, radius = w * 0.11f, center = Offset(w * 0.50f, h * 0.38f), style = stroke)
    }
}

@Composable
private fun GenderIcon(gender: GenderFilter, tint: Color) {
    Canvas(Modifier.size(22.dp)) {
        val w = size.width
        val h = size.height
        val sw = 1.8.dp.toPx()
        val stroke = Stroke(width = sw, cap = StrokeCap.Round, join = StrokeJoin.Round)
        when (gender) {
            GenderFilter.MEN -> {
                val r = w * 0.23f
                val c = Offset(w * 0.40f, h * 0.60f)
                drawCircle(tint, radius = r, center = c, style = stroke)
                val edge = r * 0.707f
                val start = Offset(c.x + edge, c.y - edge)
                val tip = Offset(w * 0.82f, h * 0.18f)
                drawLine(tint, start, tip, strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, tip, Offset(tip.x - w * 0.20f, tip.y), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, tip, Offset(tip.x, tip.y + h * 0.20f), strokeWidth = sw, cap = StrokeCap.Round)
            }
            GenderFilter.WOMEN -> {
                val r = w * 0.23f
                val c = Offset(w * 0.50f, h * 0.37f)
                drawCircle(tint, radius = r, center = c, style = stroke)
                val topY = c.y + r
                val botY = h * 0.86f
                drawLine(tint, Offset(c.x, topY), Offset(c.x, botY), strokeWidth = sw, cap = StrokeCap.Round)
                val crossY = (topY + botY) * 0.52f
                drawLine(tint, Offset(c.x - w * 0.16f, crossY), Offset(c.x + w * 0.16f, crossY), strokeWidth = sw, cap = StrokeCap.Round)
            }
            GenderFilter.ALL -> {
                val r = w * 0.18f
                // Left/bottom female-side ring + cross
                val fc = Offset(w * 0.38f, h * 0.46f)
                drawCircle(tint, radius = r, center = fc, style = stroke)
                drawLine(tint, Offset(fc.x, fc.y + r), Offset(fc.x, h * 0.86f), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, Offset(fc.x - w * 0.13f, h * 0.74f), Offset(fc.x + w * 0.13f, h * 0.74f), strokeWidth = sw, cap = StrokeCap.Round)
                // Right/top male-side ring + arrow
                val mc = Offset(w * 0.60f, h * 0.48f)
                drawCircle(tint, radius = r, center = mc, style = stroke)
                val edge = r * 0.707f
                val tip = Offset(w * 0.86f, h * 0.16f)
                drawLine(tint, Offset(mc.x + edge, mc.y - edge), tip, strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, tip, Offset(tip.x - w * 0.16f, tip.y), strokeWidth = sw, cap = StrokeCap.Round)
                drawLine(tint, tip, Offset(tip.x, tip.y + h * 0.16f), strokeWidth = sw, cap = StrokeCap.Round)
            }
        }
    }
}

@Composable
private fun CountryPickerDialog(
    countries: List<ChallengeCountry>,
    selected: ChallengeCountry?,
    onSelect: (ChallengeCountry) -> Unit,
    onDismiss: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(query, countries) {
        val q = query.trim()
        if (q.isEmpty()) countries
        else countries.filter { it.name.contains(q, ignoreCase = true) || it.iso3.contains(q, ignoreCase = true) }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Страна") },
        text = {
            Column(Modifier.fillMaxWidth().heightIn(max = 380.dp)) {
                RoundedSearch(
                    query = query,
                    label = "Поиск страны",
                    placeholder = "Поиск страны",
                    modifier = Modifier.fillMaxWidth()
                ) { query = it }
                Spacer(Modifier.height(6.dp))
                LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                    items(filtered, key = { it.iso3 }) { country ->
                        val isSel = selected?.iso3 == country.iso3
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { onSelect(country) }
                                .padding(horizontal = 8.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                country.name,
                                Modifier.weight(1f),
                                fontWeight = if (isSel) FontWeight.Bold else FontWeight.Normal,
                                color = if (isSel) Orange else MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                country.iso3,
                                fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Закрыть") }
        }
    )
}

private fun formatCount(n: Int): String = n.toString()
    .reversed()
    .chunked(3)
    .joinToString(" ")
    .reversed()
