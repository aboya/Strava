package dev.stride.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException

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
    Row(Modifier.widthIn(max = 680.dp).fillMaxWidth().heightIn(min = 56.dp), verticalAlignment = Alignment.CenterVertically) {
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
    faces: suspend () -> List<Person>, back: () -> Unit, like: () -> Unit,
    likers: (Comment?) -> Unit, athlete: (Person) -> Unit, submit: (SocialAction) -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val state = rememberLazyListState()
    var draft by remember { mutableStateOf("") }
    var previousCount by remember { mutableIntStateOf(item.thread.size) }
    var deleting by remember { mutableStateOf<Comment?>(null) }
    var preview by remember { mutableStateOf<List<Person>>(emptyList()) }
    LaunchedEffect(item.id, item.kudos) {
        if (item.kudos == 0) {
            preview = emptyList()
            return@LaunchedEffect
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
            draft = ""
            state.scrollToItem(state.layoutInfo.totalItemsCount - 1)
        }
    }
    Overlay {
        deleting?.let { message ->
            AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Удалить комментарий?") },
                text = { Text(message.text, maxLines = 5, overflow = TextOverflow.Ellipsis) },
                confirmButton = {
                    TextButton(enabled = !busy, onClick = {
                        deleting = null
                        submit(SocialAction.Delete(message.id))
                    }) { Text("Удалить", color = colors.error) }
                },
                dismissButton = { TextButton(onClick = { deleting = null }) { Text("Отмена") } })
        }
        TopBar("Обсуждение", back)
        LazyColumn(Modifier.weight(1f).widthIn(max = 680.dp).fillMaxWidth(), state = state,
            contentPadding = PaddingValues(bottom = 16.dp)) {
            item { WorkoutMap(item, demo) }
            item {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
                    Text(item.title, fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold)
                    Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(listOf(item.author, item.date).filter(String::isNotBlank).joinToString(" • "),
                            Modifier.weight(1f, fill = false), color = colors.onSurfaceVariant, fontSize = 15.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        item.stat("Дистанция")?.let { distance ->
                            Text(" • ", color = colors.onSurfaceVariant, fontSize = 15.sp)
                            Icon(painterResource(sportIcon(item.sport)), item.sport, Modifier.size(16.dp), colors.onSurfaceVariant)
                            Text(" $distance", color = colors.onSurfaceVariant, fontSize = 15.sp, maxLines = 1)
                        }
                    }
                }
            }
            item {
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
            item { HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant) }
            if (item.thread.isEmpty()) item {
                Text(if (item.comments == 0) "Здесь пока нет комментариев." else "Тексты комментариев недоступны.",
                    Modifier.padding(16.dp), color = colors.onSurfaceVariant)
            }
            items(item.thread, key = { it.id }) { message ->
                CommentRow(message, busy, { likers(message) }, athlete, { deleting = message }) { submit(SocialAction.React(message.id)) }
            }
        }
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        if (error != null) Text(error, Modifier.widthIn(max = 680.dp).fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            color = MaterialTheme.colorScheme.error)
        if (item.commentsEnabled) Surface(color = Color(0xFF1E1E1C)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                val transparent = Color.Transparent
                TextField(draft, { draft = it }, Modifier.weight(1f), enabled = !busy, maxLines = 5,
                    placeholder = { Text("Добавить комментарий") },
                    colors = TextFieldDefaults.colors(focusedContainerColor = transparent,
                        unfocusedContainerColor = transparent, disabledContainerColor = transparent,
                        focusedIndicatorColor = transparent, unfocusedIndicatorColor = transparent,
                        disabledIndicatorColor = transparent, cursorColor = Orange))
                val ready = !busy && draft.isNotBlank()
                IconButton(enabled = ready, onClick = { submit(SocialAction.Write(draft)) }) {
                    Icon(Icons.Default.Check, "Отправить", tint = if (ready) Orange else colors.outline)
                }
            }
        } else Text("Комментарии отключены", Modifier.padding(16.dp), color = colors.onSurfaceVariant)
    }
}

@Composable
private fun CommentRow(message: Comment, busy: Boolean, likers: () -> Unit, athlete: (Person) -> Unit, delete: () -> Unit, react: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val author = message.athlete
    val profile = if (author == null) Modifier else Modifier.clickable(onClickLabel = "Открыть профиль") { athlete(author) }
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 16.dp)) {
        Avatar(message.author, message.avatar, Modifier.size(40.dp).clip(CircleShape).then(profile))
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(buildAnnotatedString {
                append(message.author)
                message.posted?.let {
                    pushStyle(SpanStyle(color = colors.onSurfaceVariant))
                    append(" • ${ago(it)}")
                    pop()
                }
            }, profile, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(buildAnnotatedString {
                append(message.text)
                for (range in message.mentions) addStyle(SpanStyle(fontWeight = FontWeight.Bold), range.first, range.last + 1)
            }, Modifier.padding(top = 4.dp), fontSize = 15.sp, lineHeight = 21.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(40.dp).clip(CircleShape)
                    .clickable(enabled = message.liked || !busy,
                        onClickLabel = if (message.liked) "Кто поставил лайк" else "Лайк комментария") {
                        if (message.liked) likers() else react()
                    }, contentAlignment = Alignment.CenterStart) {
                    Icon(if (message.liked) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                        if (message.liked) "Лайк поставлен" else "Лайк комментария",
                        Modifier.size(20.dp), if (message.liked) Orange else colors.onSurface)
                }
                if (message.deletable) {
                    TextButton(enabled = !busy, onClick = delete) { Text("Удалить", fontSize = 13.sp) }
                }
                if (message.likes > 0) Text(message.likes.toString(), Modifier.clickable(onClick = likers)
                    .padding(horizontal = 8.dp, vertical = 10.dp), fontSize = 13.sp, color = colors.onSurfaceVariant)
            }
        }
    }
}

@Composable
internal fun LikersScreen(title: String, load: suspend () -> List<Person>, expired: () -> Unit,
                          back: () -> Unit, open: (Person) -> Unit) {
    var people by remember { mutableStateOf<List<Person>?>(null) }
    var failed by remember { mutableStateOf(false) }
    var attempt by remember { mutableIntStateOf(0) }
    LaunchedEffect(attempt) {
        failed = false
        try {
            people = load()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            failed = true
        }
    }
    Overlay {
        TopBar(title, back)
        val list = people
        if (list == null && !failed) LinearProgressIndicator(Modifier.fillMaxWidth(), color = Orange)
        if (failed) TextButton(onClick = { attempt++ }, modifier = Modifier.fillMaxWidth()) {
            Text("Не удалось загрузить список. Повторить")
        }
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
            Text(person.name, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (person.location.isNotBlank()) Text(person.location, fontSize = 14.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
