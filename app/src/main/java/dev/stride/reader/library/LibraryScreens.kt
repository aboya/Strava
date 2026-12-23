package dev.stride.reader.library

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.feed.NotificationBell
import dev.stride.reader.segment.LocalSegmentStars
import dev.stride.reader.segment.SegmentStar
import dev.stride.reader.segment.SegmentStars
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

internal class SegmentCollection(val tab: SegmentTab) {
    val scroll = LazyListState()
    var rows by mutableStateOf(emptyList<SavedSegment>())
    var complete by mutableStateOf(false)
    var loadedRevision = -1
    var error by mutableStateOf<String?>(null)
    var retry by mutableIntStateOf(0)
    val tracks = mutableStateMapOf<String, MapSegment>()

    /** Reads all pages of the tab. [stars] belongs to the starred tab: stars given or taken here show at once. */
    suspend fun load(stars: SegmentStars?, revision: Int, fetch: suspend (SegmentTab, Int) -> SegmentListPage) {
        if (complete && loadedRevision == revision) return
        fun shown(list: List<SavedSegment>) = stars?.retained(list) ?: list
        if (stars != null && complete && !stars.missingAdditions(rows)) {
            rows = shown(rows)
            loadedRevision = revision
            return
        }
        val refreshing = complete
        complete = false
        error = null
        guarded {
            rows = shown(loadSegmentList(tab, fetch = fetch, update = { if (!refreshing) rows = shown(it) }))
            loadedRevision = revision
            complete = true
        }.onFailure { if (it !is LoginRequired) error = detailError(it) }
    }
}

@Composable
private fun ListStatus(error: String?, empty: Boolean, more: Boolean, message: String, retry: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
        when {
            error != null -> TextButton(retry) { Text(stringResource(R.string.failure_retry, error)) }
            more -> CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
            empty -> Text(message, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun SavedSegmentsScreen(state: TimelineState) {
    val account = LocalAccount.current
    val tabs = retain("tabs") { SegmentTab.entries.map { SegmentCollection(it) } }
    var selected by androidx.compose.runtime.saveable.rememberSaveable { mutableIntStateOf(0) }
    val current = tabs[selected]
    val stars = LocalSegmentStars.current
    // Let an open tab finish paging while another tab is selected.
    for (group in tabs) key(group) {
        val starred = group.tab == SegmentTab.STARRED
        val revision = if (starred) stars.revision else 0
        if (group == current || group.rows.isNotEmpty()) LoadOnce("list.${group.tab}", group.retry, revision) {
            group.load(if (starred) stars else null, revision, account.segments::saved)
        }
    }
    Overlay {
        TopBar(stringResource(R.string.segments), state.nav::pop) {
            IconButton({ state.nav.layers += Layer.SegmentMap(current) }, enabled = current.rows.isNotEmpty()) {
                Icon(painterResource(R.drawable.ic_folded_map), stringResource(R.string.on_map, current.tab.label),
                    tint = if (current.rows.isEmpty()) LocalContentColor.current else Orange)
            }
            NotificationBell(state)
        }
        Column(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
            TabRow(selected) {
                tabs.forEachIndexed { index, group ->
                    Tab(index == selected, { selected = index }, selectedContentColor = Orange,
                        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant) {
                        Text(group.tab.label, Modifier.padding(vertical = 13.dp), fontWeight = FontWeight.SemiBold,
                            fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            LazyColumn(state = current.scroll) {
                items(current.rows, key = { it.id }) { row ->
                    SegmentListRow(row, current.tab) { state.nav.layers += Layer.SegmentMap(current, row) }
                }
                item {
                    ListStatus(current.error, current.rows.isEmpty(), !current.complete, stringResource(R.string.segments_empty)) {
                        current.retry++
                    }
                }
            }
        }
    }
}

@Composable
private fun SegmentListRow(row: SavedSegment, tab: SegmentTab, open: () -> Unit) {
    val sport = routeSports[row.sport] ?: row.sport
    Row(Modifier.fillMaxWidth().clickable(onClick = open).padding(horizontal = 16.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(36.dp).background(Orange.copy(alpha = .12f), CircleShape), contentAlignment = Alignment.Center) {
            Icon(painterResource(sportIcon(sport)), sport, Modifier.size(21.dp), tint = Orange)
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(row.name, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 16.sp,
                lineHeight = 19.sp, fontWeight = FontWeight.SemiBold)
            val facts = listOf(row.distance, row.elevation.takeIf { it.isNotBlank() }?.let { "Δ $it" }, row.grade)
                .filterNot { it.isNullOrBlank() }
            Text(facts.joinToString("  ·  ").ifBlank { sport }, color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp, lineHeight = 16.sp)
        }
        if (row.record.isNotBlank()) Column(horizontalAlignment = Alignment.End) {
            Text(stringResource(R.string.my_pr), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, lineHeight = 13.sp)
            Text(row.record, color = Orange, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        }
        SegmentStar(row.id, true.takeIf { tab == SegmentTab.STARRED })
    }
    HorizontalDivider(Modifier.padding(start = 64.dp), color = MaterialTheme.colorScheme.outlineVariant)
}

@Composable
internal fun SavedRoutesScreen(state: TimelineState) {
    val account = LocalAccount.current
    var query by retain("query") { mutableStateOf("") }
    var sport by retain("sport") { mutableStateOf<String?>(null) }
    val filter = RouteFilter(query.trim(), sport)
    val context = LocalContext.current
    val scope = screenScope()
    var pending by retain("pending") { mutableStateOf<SavedRoute?>(null) }
    fun notify(message: String) {
        scope.launch { state.snackbar.showSnackbar(message) }
    }
    val export = rememberGpxExport({ pending = null; notify(it) }) {
        val route = pending ?: return@rememberGpxExport
        scope.launch {
            try {
                val file = account.routes.gpx(route.id)
                val uri = context.downloadGpx(route.name) { it.write(file.xml) }
                try {
                    context.openGpx(uri)
                } catch (_: Exception) {
                    notify(localized(R.string.gpx_saved_not_opened))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: LoginRequired) {
            // Reported by the client.
        } catch (e: Exception) {
                notify(localized(R.string.gpx_export_failed, detailError(e)))
            } finally {
                pending = null
            }
        }
    }
    Overlay {
        TopBar(stringResource(R.string.routes), state.nav::pop) { NotificationBell(state) }
        Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            RoundedSearch(query, stringResource(R.string.routes_search), stringResource(R.string.by_name), modifier = Modifier.weight(1.35f)) { query = it }
            Box(Modifier.weight(1f)) {
                var expanded by remember { mutableStateOf(false) }
                Surface({ expanded = true }, shape = CircleShape,
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .07f)) {
                    Row(Modifier.fillMaxWidth().heightIn(min = 36.dp).padding(start = 12.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(routeSports[sport] ?: stringResource(R.string.all_sports), Modifier.weight(1f), fontSize = 14.sp,
                            color = if (sport == null) MaterialTheme.colorScheme.onSurface else Orange,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Icon(Icons.Default.ArrowDropDown, stringResource(R.string.sport), Modifier.size(20.dp))
                    }
                }
                DropdownMenu(expanded, { expanded = false }, Modifier.heightIn(max = 390.dp)) {
                    for (type in listOf(null) + routeSports.keys) DropdownMenuItem(
                        text = { Text(routeSports[type] ?: stringResource(R.string.all_sports)) },
                        trailingIcon = { if (sport == type) Icon(Icons.Default.Check, null, tint = Orange) },
                        onClick = { sport = type; expanded = false })
                }
            }
        }
        key(filter) {
            RouteTiles(filter, pending?.id) {
                if (pending == null) {
                    pending = it
                    export()
                }
            }
        }
    }
}

@Composable
private fun RouteTiles(filter: RouteFilter,
                       exporting: String?, export: (SavedRoute) -> Unit) {
    val account = LocalAccount.current
    val scroll = retain("tiles.scroll", filter) { LazyListState() }
    val pager = retain("tiles.pager", filter) { RoutePager(filter, account.routes) }
    val rows = retain("tiles.rows", filter) { mutableStateListOf<SavedRoute>() }
    var error by retain("tiles.error", filter) { mutableStateOf<String?>(null) }
    var retry by retain("tiles.retry", filter) { mutableIntStateOf(0) }
    var more by retain("tiles.more", filter) { mutableStateOf(true) }
    LoadOnce("tiles", filter, retry) {
        error = null
        if (filter.query.isNotEmpty()) delay(300)
        try {
            while (pager.more) {
                if (rows.isNotEmpty()) snapshotFlow { scroll.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1 }
                    .first { it >= rows.size - 3 }
                rows.addAll(pager.next())
                more = pager.more
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            // Reported by the client.
        } catch (e: Exception) {
            error = detailError(e)
        }
    }
    BoxWithConstraints(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
        val tileHeight = ((maxHeight - 28.dp) / 2).coerceIn(212.dp, 430.dp)
        LazyColumn(Modifier.fillMaxSize(), state = scroll, contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            items(rows, key = { it.id }) { route ->
                Surface(Modifier.fillMaxWidth().height(tileHeight), shape = RoundedCornerShape(18.dp),
                    color = MaterialTheme.colorScheme.onSurface.copy(alpha = .07f)) {
                    Column {
                        RoutePreview(route.preview, Modifier.weight(1f).fillMaxWidth())
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            val sport = routeSports[route.sport] ?: route.sport
                            Icon(painterResource(sportIcon(sport)), sport, Modifier.size(24.dp), tint = Orange)
                            Column(Modifier.weight(1f)) {
                                Text(route.name, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.Bold,
                                    fontSize = 16.sp, lineHeight = 21.sp)
                                val stats = listOfNotNull(route.meters?.kilometres(), route.gain?.let { stringResource(R.string.climb_value, it.roundToInt()) },
                                    route.seconds?.takeIf { it > 0 }?.let(::duration))
                                Text(stats.joinToString("  ·  ").ifEmpty { sport }, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    fontSize = 13.sp, lineHeight = 19.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            if (route.starred) Icon(Icons.Default.Star, stringResource(R.string.starred_state), Modifier.size(18.dp), tint = Orange)
                            TextButton({ export(route) }, enabled = exporting == null,
                                contentPadding = PaddingValues(4.dp), modifier = Modifier.width(48.dp)) {
                                if (exporting == route.id) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                                else Text("GPX", color = Orange, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
            if (more || error != null || rows.isEmpty()) item {
                ListStatus(error, rows.isEmpty(), more, stringResource(R.string.routes_not_found)) { retry++ }
            }
        }
    }
}

@Composable
private fun RoutePreview(url: String?, modifier: Modifier) {
    var retry by remember { mutableIntStateOf(0) }
    var image by remember(url) { mutableStateOf<ImageBitmap?>(url?.let(Images::cachedMap)) }
    var failed by remember(url, retry) { mutableStateOf(false) }
    LaunchedEffect(url, retry) {
        if (url == null || image != null) return@LaunchedEffect
        try {
            image = Images.map(url)
            failed = image == null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = true
        }
    }
    Box(modifier.background(MaterialTheme.colorScheme.onSurface.copy(alpha = .04f)), contentAlignment = Alignment.Center) {
        val map = image
        when {
            map != null -> Image(map, stringResource(R.string.route_sketch), Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            url == null -> Text(stringResource(R.string.map_unavailable))
            failed -> TextButton({ retry++ }) { Text(stringResource(R.string.map_retry)) }
            else -> CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Orange)
        }
    }
}
