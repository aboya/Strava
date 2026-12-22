package dev.stride.reader

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.keyframes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private val CommentDeleteRed = Color(0xFFE5534B)
private val CommentDeleteButton = Color(0xFFD94A43)

// Overlays use the dark palette of the workout screen.
@Composable
internal fun Overlay(content: @Composable ColumnScope.() -> Unit) {
    MaterialTheme(colorScheme = WorkoutColors) {
        Surface(Modifier.fillMaxSize()) {
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally, content = content)
        }
    }
}

@Composable
internal fun TopBar(title: String, back: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    val landscape = isCompactLandscape(LocalConfiguration.current)
    Row(
        Modifier.widthIn(max = if (landscape) 860.dp else 680.dp).fillMaxWidth().heightIn(min = if (landscape) 48.dp else 56.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        BackButton(back)
        Text(title, Modifier.weight(1f).padding(start = 12.dp), fontSize = 22.sp, fontWeight = FontWeight.Bold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        actions()
    }
}

@Composable
private fun Facepile(people: List<Person>, total: Int, open: (Person) -> Unit) {
    val shown = people.take(7)
    val rest = total - shown.size
    val ring = MaterialTheme.colorScheme.surface
    Box {
        shown.forEachIndexed { i, person ->
            Avatar(person.name, person.avatar, Modifier.padding(start = (i * 24).dp).size(32.dp)
                .border(2.dp, ring, CircleShape).clip(CircleShape)
                .clickable(onClickLabel = "Открыть профиль") { open(person) })
        }
        if (shown.isNotEmpty() && rest > 0) {
            Box(Modifier.padding(start = (shown.size * 24).dp).size(32.dp).border(2.dp, ring, CircleShape)
                .clip(CircleShape).background(Color(0xFF3A3A38)), contentAlignment = Alignment.Center) {
                Text("+$rest", fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
internal fun Discussion(
    item: Workout, demo: Boolean, busy: Boolean, error: String?,
    loadingComments: Boolean = false, loadError: String? = null, retryLoad: () -> Unit = {},
    faces: suspend () -> List<Person>, back: () -> Unit, like: () -> Unit,
    likers: (Comment?) -> Unit, athlete: (Person) -> Unit, submit: (SocialAction) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val state = rememberLazyListState()
    var draft by rememberSaveable { mutableStateOf("") }
    var awaitingPostedComment by retain("awaitingPostedComment") { mutableStateOf(false) }
    var previousCount by retain("previousCount") { mutableIntStateOf(item.thread.size) }
    var deleting by retain("deleting") { mutableStateOf<Comment?>(null) }
    var preview by retain("preview") { mutableStateOf<List<Person>>(emptyList()) }
    LoadOnce("faces", item.id, item.kudos) {
        if (item.kudos == 0) {
            preview = emptyList()
            return@LoadOnce
        }
        try {
            preview = faces()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The counter stays visible without avatars.
        }
    }
    LaunchedEffect(item.thread.size) {
        val added = item.thread.size > previousCount
        previousCount = item.thread.size
        if (added) {
            if (awaitingPostedComment) {
                draft = ""
                awaitingPostedComment = false
            }
            if (state.layoutInfo.totalItemsCount > 0) {
                state.scrollToItem(state.layoutInfo.totalItemsCount - 1)
            }
        }
    }
    LaunchedEffect(busy, error) {
        if (!busy && error != null) awaitingPostedComment = false
    }
    Overlay {
        deleting?.let { message ->
            DeleteCommentDialog(
                message = message,
                busy = busy,
                onDismiss = { deleting = null },
                onConfirm = {
                    deleting = null
                    submit(SocialAction.Delete(message.id))
                }
            )
        }
        TopBar("Обсуждение", back)
        val landscape = isCompactLandscape(LocalConfiguration.current)
        val maxWidthLimit = if (landscape) 860.dp else 680.dp

        @Composable
        fun WorkoutHeaderBlock() {
            WorkoutMap(item, demo)
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
                Text(item.title, fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold)
                Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(listOf(item.author, item.date).filter(String::isNotBlank).joinToString(" • "),
                        Modifier.weight(1f, fill = false), color = colors.onSurfaceVariant, fontSize = 15.sp,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                    item.stat(MetricLabel.DISTANCE)?.let { distance ->
                        Text(" • ", color = colors.onSurfaceVariant, fontSize = 15.sp)
                        Icon(painterResource(sportIcon(item.sport)), item.sport, Modifier.size(16.dp), colors.onSurfaceVariant)
                        Text(" $distance", color = colors.onSurfaceVariant, fontSize = 15.sp, maxLines = 1)
                    }
                }
            }
            val canLike = item.canLike && !item.liked && !item.mine
            Row(Modifier.fillMaxWidth().padding(top = 8.dp)
                .clickable(onClickLabel = "Кто поставил лайк") { likers(null) }
                .padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp).clip(CircleShape)
                    .clickable(enabled = !canLike || !busy, onClickLabel = if (canLike) "Поставить лайк" else "Кто поставил лайк") {
                        if (canLike) like() else likers(null)
                    }, contentAlignment = Alignment.Center) {
                    KudosIcon(item.liked, Modifier.size(26.dp))
                }
                Text(item.kudos.toString(), Modifier.padding(end = 16.dp), fontSize = 16.sp)
                Facepile(preview, item.kudos, athlete)
            }
        }

        @Composable
        fun EmptyCommentsState() {
            when {
                loadingComments -> Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.size(24.dp), color = Orange, strokeWidth = 2.dp)
                }
                loadError != null -> TextButton(onClick = retryLoad, modifier = Modifier.padding(8.dp)) {
                    Text("$loadError · Повторить")
                }
                else -> Text(if (item.comments == 0) "Здесь пока нет комментариев." else "Тексты комментариев недоступны.",
                    Modifier.padding(16.dp), color = colors.onSurfaceVariant)
            }
        }

        @Composable
        fun CommentComposer(modifier: Modifier = Modifier) {
            if (busy || loadingComments && item.thread.isNotEmpty()) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
            if (error != null) Text(error, modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                color = MaterialTheme.colorScheme.error)
            if (item.commentsEnabled) {
                MentionCommentBox(
                    draft = draft,
                    onDraftChange = { draft = it },
                    busy = busy,
                    demo = demo,
                    parentType = "activity",
                    parentId = item.id,
                    onSend = { encoded ->
                        awaitingPostedComment = true
                        submit(SocialAction.Write(encoded))
                    }
                )
            } else if (!loadingComments) {
                Text("Комментарии отключены", Modifier.padding(16.dp), color = colors.onSurfaceVariant)
            }
        }

        BoxWithConstraints(Modifier.weight(1f).widthIn(max = maxWidthLimit).fillMaxWidth()) {
            val leftWidth = minOf(maxWidth * 0.40f, 340.dp)
            if (isCompactLandscape(maxWidth, maxHeight)) {
                Row(Modifier.fillMaxSize()) {
                    Column(Modifier.width(leftWidth).fillMaxHeight().verticalScroll(rememberScrollState()).padding(bottom = 12.dp)) {
                        WorkoutHeaderBlock()
                    }
                    VerticalDivider(color = colors.outlineVariant)
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = state,
                            contentPadding = PaddingValues(bottom = 12.dp)) {
                            if (item.thread.isEmpty()) item { EmptyCommentsState() }
                            items(item.thread, key = { it.id }) { message ->
                                CommentRow(message, busy, { likers(message) }, athlete, { deleting = message }) { submit(SocialAction.React(message.id)) }
                            }
                        }
                        CommentComposer()
                    }
                }
            } else {
                Column(Modifier.fillMaxSize()) {
                    LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = state,
                        contentPadding = PaddingValues(bottom = 16.dp)) {
                        item { WorkoutHeaderBlock() }
                        item { HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant) }
                        if (item.thread.isEmpty()) item { EmptyCommentsState() }
                        items(item.thread, key = { it.id }) { message ->
                            CommentRow(message, busy, { likers(message) }, athlete, { deleting = message }) { submit(SocialAction.React(message.id)) }
                        }
                    }
                    CommentComposer(Modifier.widthIn(max = maxWidthLimit))
                }
            }
        }
    }
}

/** Extracts the active `@query` being typed at the end of a comment draft, or null. */
internal fun activeMentionQuery(draft: String): String? {
    val at = draft.lastIndexOf('@')
    if (at < 0) return null
    if (at > 0 && !draft[at - 1].isWhitespace()) return null
    val tail = draft.substring(at + 1)
    return if (tail.contains('\n')) null else tail
}

/** Filters mentionable entities by [query] without truncating scrollable results. */
internal fun filterMentionMatches(entities: List<MentionEntity>, query: String?): List<MentionEntity> {
    val q = query ?: return emptyList()
    return if (q.isEmpty()) entities else entities.filter { it.display.contains(q, ignoreCase = true) }
}

@Composable
internal fun MentionCommentBox(
    draft: String,
    onDraftChange: (String) -> Unit,
    busy: Boolean,
    demo: Boolean = false,
    parentType: String? = null,
    parentId: String? = null,
    onSend: (String) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    var entities by remember(parentType, parentId) { mutableStateOf<List<MentionEntity>?>(null) }
    val selected = remember(parentType, parentId) { mutableStateMapOf<String, String>() }
    val listState = rememberLazyListState()

    val activeQuery = remember(draft) { activeMentionQuery(draft) }

    LaunchedEffect(activeQuery != null, demo, parentType, parentId) {
        if (activeQuery == null || demo || entities != null) return@LaunchedEffect
        try {
            entities = ClubApi.mentionableEntities(parentType, parentId)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            entities = emptyList()
        }
    }

    val matches = remember(entities, activeQuery) {
        filterMentionMatches(entities.orEmpty(), activeQuery)
    }

    LaunchedEffect(activeQuery) {
        if (activeQuery != null) listState.scrollToItem(0)
    }

    val landscape = isCompactLandscape(LocalConfiguration.current)
    Column(Modifier.widthIn(max = if (landscape) 860.dp else 680.dp).fillMaxWidth()) {
        if (activeQuery != null && matches.isNotEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                tonalElevation = 4.dp
            ) {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = if (landscape) 110.dp else 220.dp)
                ) {
                    itemsIndexed(matches, key = { index, entity -> "${entity.id}:$index" }) { _, entity ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                val at = draft.lastIndexOf('@')
                                if (at >= 0) {
                                    selected[entity.display] = entity.id
                                    onDraftChange(draft.substring(0, at) + "@${entity.display} ")
                                }
                            }.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Avatar(entity.display, entity.avatar, Modifier.size(30.dp).clip(CircleShape), fontSize = 12.sp)
                            Column(Modifier.weight(1f)) {
                                Text(entity.display, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (entity.location.isNotBlank()) {
                                    Text(entity.location, fontSize = 11.sp, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
                    }
                }
            }
        }
        Surface(color = Color(0xFF1E1E1C)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                CompactTextField(draft, onDraftChange, "Добавить комментарий (@ для упоминания)",
                    Modifier.weight(1f), enabled = !busy, maxLines = 5)
                val ready = !busy && draft.isNotBlank()
                IconButton(enabled = ready, onClick = {
                    var encoded = draft
                    selected.entries.sortedByDescending { it.key.length }.forEach { (display, id) ->
                        encoded = encoded.replace("@$display", "[strava://$id]")
                    }
                    onSend(encoded)
                }) {
                    Icon(Icons.Default.Check, "Отправить", tint = if (ready) Orange else colors.outline)
                }
            }
        }
    }
}

internal val commentHeartPulse = keyframes<Float> {
    durationMillis = 240
    1f at 0 using LinearOutSlowInEasing
    1.25f at 90 using FastOutSlowInEasing
}

@Composable
private fun CommentHeart(liked: Boolean, busy: Boolean, likers: () -> Unit, react: (() -> Unit)?) {
    val scale = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    Box(
        Modifier.size(40.dp).clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            enabled = liked || (!busy && react != null),
            onClickLabel = if (liked) "Кто поставил лайк" else "Лайк комментария"
        ) {
            if (liked) likers()
            else if (react != null) {
                scope.launch { scale.animateTo(1f, commentHeartPulse) }
                react()
            }
        },
        contentAlignment = Alignment.CenterStart
    ) {
        Icon(
            if (liked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
            if (liked) "Лайк поставлен" else "Лайк комментария",
            Modifier.size(20.dp).graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            },
            if (liked) Orange else MaterialTheme.colorScheme.onSurface
        )
    }
}

@Composable
internal fun CommentRow(message: Comment, busy: Boolean, likers: () -> Unit, athlete: (Person) -> Unit, delete: () -> Unit, react: (() -> Unit)?) {
    val colors = MaterialTheme.colorScheme
    val author = message.athlete
    val profile = if (author == null) Modifier else Modifier.clickable(onClickLabel = "Открыть профиль") { athlete(author) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 16.dp)) {
        Avatar(message.author, message.avatar, Modifier.size(40.dp).clip(CircleShape).then(profile))
        Column(Modifier.weight(1f).padding(start = 14.dp, end = if (message.deletable) 0.dp else 12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AthleteName(message.author, 15.sp, Modifier.weight(1f, fill = false).then(profile))
                message.posted?.let {
                    Text(" · ${ago(it)}", Modifier.widthIn(max = 110.dp), color = colors.onSurfaceVariant,
                        fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text(buildAnnotatedString {
                append(message.text)
                for (range in message.mentions) addStyle(SpanStyle(fontWeight = FontWeight.Bold), range.first, range.last + 1)
            }, Modifier.padding(top = 4.dp), fontSize = 15.sp, lineHeight = 21.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                CommentHeart(message.liked, busy, likers, react)
                if (message.likes > 0) Text(message.likes.toString(), Modifier.clickable(onClick = likers)
                    .padding(horizontal = 8.dp, vertical = 10.dp), fontSize = 13.sp, color = colors.onSurfaceVariant)
            }
        }
        if (message.deletable) {
            IconButton(enabled = !busy, onClick = delete) {
                Icon(Icons.Default.Close, "Удалить комментарий", Modifier.size(18.dp),
                    tint = if (busy) CommentDeleteRed.copy(alpha = 0.4f) else CommentDeleteRed)
            }
        }
    }
}

/** Compact confirmation popup matching the app's rounded style and dark/light palette. */
@Composable
internal fun DeleteCommentDialog(
    message: Comment,
    busy: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val surfaceColor = if (colors.surface == WorkoutColors.surface) Color(0xFF1D1D1B) else colors.surface
    Dialog(onDismissRequest = { if (!busy) onDismiss() }) {
        Surface(
            modifier = Modifier.fillMaxWidth().widthIn(max = 340.dp),
            shape = RoundedCornerShape(20.dp),
            color = surfaceColor,
            border = BorderStroke(1.dp, colors.outlineVariant),
            tonalElevation = 6.dp
        ) {
            Column(Modifier.fillMaxWidth().padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Box(
                        Modifier.size(32.dp).clip(CircleShape).background(CommentDeleteRed.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Default.Close, null, Modifier.size(17.dp), tint = CommentDeleteRed)
                    }
                    Text(
                        "Удалить комментарий?",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        color = colors.onSurface
                    )
                }
                if (message.text.isNotBlank()) {
                    Text(
                        message.text,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(top = 12.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(colors.onSurface.copy(alpha = 0.06f))
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        fontSize = 14.sp,
                        lineHeight = 19.sp,
                        color = colors.onSurfaceVariant,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Row(
                    Modifier.fillMaxWidth().padding(top = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    OutlinedButton(
                        onClick = onDismiss,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).height(42.dp),
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, colors.outlineVariant),
                        contentPadding = PaddingValues(horizontal = 12.dp)
                    ) {
                        Text("Отмена", fontWeight = FontWeight.Medium, color = colors.onSurface)
                    }
                    Button(
                        onClick = onConfirm,
                        enabled = !busy,
                        modifier = Modifier.weight(1f).height(42.dp),
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = CommentDeleteButton,
                            contentColor = Color.White
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp)
                    ) {
                        Text("Удалить", fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

@Composable
internal fun LikersScreen(title: String, load: suspend () -> List<Person>, expired: () -> Unit,
                          back: () -> Unit, open: (Person) -> Unit) {
    var people by retain("people") { mutableStateOf<List<Person>?>(null) }
    var failed by retain("failed") { mutableStateOf<Failure?>(null) }
    var attempt by retain("attempt") { mutableIntStateOf(0) }
    LoadOnce("people.load", attempt) {
        failed = null
        guarded(expired) {
            people = load()
        }.onFailure { failure ->
            if (failure !is LoginRequired) failed = Failure.of(failure)
        }
    }
    Overlay {
        TopBar(title, back)
        val list = people
        if (list == null && failed == null) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        if (failed != null) RetryButton("Не удалось загрузить список", failed, Modifier.fillMaxWidth()) { attempt++ }
        if (list == null) return@Overlay
        val (followed, others) = list.partition { it.following == true }
        LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxSize(), contentPadding = PaddingValues(bottom = 16.dp)) {
            if (list.isEmpty()) item {
                Text("Лайков пока нет.", Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (followed.isNotEmpty()) {
                item { GroupHeader("Вы подписаны", followed.size) }
                items(followed, key = { "f" + it.id }) { PersonRow(it) { open(it) } }
            }
            if (others.isNotEmpty()) {
                item { GroupHeader(if (followed.isEmpty()) "Спортсмены" else "Другие спортсмены", others.size) }
                items(others, key = { "o" + it.id }) { PersonRow(it) { open(it) } }
            }
        }
    }
}

@Composable
private fun GroupHeader(title: String, count: Int) {
    Row(Modifier.fillMaxWidth().background(Color.Black).padding(horizontal = 16.dp, vertical = 14.dp)) {
        Text(title.uppercase(), Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.Bold, letterSpacing = .4.sp)
        Text(count.toString(), fontSize = 14.sp)
    }
}

@Composable
internal fun PersonRow(person: Person, open: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = "Открыть профиль", onClick = open)
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Avatar(person.name, person.avatar, Modifier.size(48.dp))
        Column(Modifier.weight(1f).padding(start = 16.dp)) {
            AthleteName(person.name, 17.sp)
            if (person.location.isNotBlank()) Text(person.location, fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
