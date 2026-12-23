package dev.stride.reader.feed

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Notifications
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.remoteThumbnail
import kotlinx.coroutines.CancellationException

@Composable
internal fun NotificationBell(state: TimelineState) {
    val account = LocalAccount.current
    var visible by remember(state) { mutableStateOf(false) }
    LoadOnce("notifications", state) { state.notifications.check() }
    IconButton(onClick = { visible = true }) {
        Box {
            Icon(Icons.Default.Notifications, stringResource(R.string.notifications))
            if (state.notifications.unread) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 1.dp, end = 1.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(Color(0xFFE53935))
                )
            }
        }
    }
    if (visible) {
        NotificationDialog(state.store, onLoaded = { list ->
            state.notifications.unread = false
            if (list.any { it.unread }) {
                guarded {
                    account.social.markNotificationsRead()
                }
            }
        }, close = { visible = false }, openProfile = { person ->
            visible = false
            state.nav.openAthlete(person)
        }) { item ->
            val id = item.activityId ?: return@NotificationDialog
            visible = false
            state.nav.openLinkedWorkout(Workout.ref(id, title = localized(R.string.workout)),
                openComments = item.opensComments)
        }
    }
}

@Composable
private fun NotificationDialog(store: FeedStore, onLoaded: suspend (List<FeedNotification>) -> Unit,
                               close: () -> Unit, openProfile: (Person) -> Unit, open: (FeedNotification) -> Unit) {
    val account = LocalAccount.current
    var attempt by remember { mutableIntStateOf(0) }
    var notifications by remember { mutableStateOf<List<FeedNotification>?>(null) }
    var failed by remember(attempt) { mutableStateOf(false) }
    LaunchedEffect(attempt) {
        try {
            val list = account.social.notifications()
            notifications = list
            onLoaded(list)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            close()
        } catch (_: Exception) {
            failed = true
        }
    }

    val landscape = isCompactLandscape(LocalConfiguration.current)
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.padding(horizontal = 16.dp)
            .widthIn(max = if (landscape) 560.dp else 480.dp)
            .fillMaxWidth()
            .fillMaxHeight(if (landscape) .88f else .82f),
            shape = RoundedCornerShape(24.dp)) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 18.dp, end = 6.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Notifications, null, tint = Orange)
                    Text(stringResource(R.string.notifications), Modifier.weight(1f).padding(start = 10.dp), fontSize = 20.sp,
                        fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconButton(onClick = close) { Icon(Icons.Default.Close, stringResource(R.string.close)) }
                }
                HorizontalDivider()
                val list = notifications
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    when {
                        failed -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(stringResource(R.string.notifications_failed))
                            TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.retry)) }
                        }
                        list == null -> CircularProgressIndicator(color = Orange)
                        list.isEmpty() -> Text(stringResource(R.string.notifications_empty), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 12.dp)) {
                            itemsIndexed(list) { index, item ->
                                if (index > 0) HorizontalDivider(Modifier.padding(start = 68.dp, end = 16.dp))
                                NotificationRow(item, item.avatarProfile(store.ownerId), openProfile, open)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun NotificationRow(item: FeedNotification, profile: Person?, openProfile: (Person) -> Unit, open: (FeedNotification) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val link = item.activityId
    val action = if (link == null) Modifier else Modifier.clickable(
        onClickLabel = if (item.opensComments) stringResource(R.string.open_comments) else stringResource(R.string.open_workout)
    ) { open(item) }
    Row(Modifier.fillMaxWidth().then(if (item.unread) Modifier.background(Orange.copy(alpha = .09f)) else Modifier)
        .then(action).padding(horizontal = 14.dp, vertical = 14.dp)) {
        NotificationIcon(item, profile, openProfile)
        Column(Modifier.weight(1f).padding(start = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (item.title.isNotBlank()) Text(item.title, fontSize = 15.sp, lineHeight = 19.sp,
                fontWeight = FontWeight.SemiBold)
            if (item.text.isNotBlank()) Text(item.text, fontSize = 14.sp, lineHeight = 19.sp)
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (item.unread) Text(stringResource(R.string.new_mark), color = colors.primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                if (item.date.isNotBlank()) Text(item.date, color = colors.onSurfaceVariant, fontSize = 12.sp)
            }
        }
        if (link != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
            Modifier.align(Alignment.CenterVertically).size(18.dp), tint = colors.onSurfaceVariant)
    }
}

@Composable
private fun NotificationIcon(item: FeedNotification, profile: Person?, openProfile: (Person) -> Unit) {
    val photo = remoteThumbnail(item.icon)
    val colors = MaterialTheme.colorScheme
    val action = if (profile == null) Modifier else Modifier.clickable(onClickLabel = stringResource(R.string.open_profile)) { openProfile(profile) }
    Box(Modifier.size(42.dp).clip(CircleShape).background(colors.secondaryContainer).then(action),
        contentAlignment = Alignment.Center) {
        if (photo != null) Image(photo, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else CompositionLocalProvider(LocalContentColor provides colors.primary) {
            when (item.category) {
                "gave-kudos", "reaction-received" -> Icon(painterResource(R.drawable.ic_kudos_filled), null)
                "comment-created", "comment-mentioned" -> Icon(painterResource(R.drawable.ic_comments), null)
                "after-complete", "after-complete-reward" -> Icon(Icons.Default.Star, null)
                "kom-lost" -> Icon(painterResource(R.drawable.ic_crown), null)
                "activity-pushed", "shoe-mileage-threshold-met" -> Icon(painterResource(R.drawable.ic_shoe), null)
                else -> Icon(Icons.Default.Notifications, null)
            }
        }
    }
}
