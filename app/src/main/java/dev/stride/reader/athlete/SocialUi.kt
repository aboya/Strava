package dev.stride.reader.athlete

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import kotlinx.coroutines.CancellationException

@Composable
internal fun remoteThumbnail(url: String?): ImageBitmap? {
    var image by remember(url) { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(url) {
        if (url == null) return@LaunchedEffect
        try {
            image = Images.thumbnail(url)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Keep the initials for missing and expired pictures.
        }
    }
    return image
}

@Composable
internal fun AuthorAvatar(workout: Workout, author: Person?, open: (Person) -> Unit, modifier: Modifier) {
    val clickable = if (author == null) modifier else modifier.clip(CircleShape)
        .clickable(onClickLabel = stringResource(R.string.open_profile)) { open(author) }
    Avatar(workout.author, workout.avatar, clickable)
}

@Composable
internal fun Avatar(name: String, url: String?, modifier: Modifier, fontSize: TextUnit = 15.sp) {
    val colors = MaterialTheme.colorScheme
    val photo = remoteThumbnail(url)
    Box(modifier.clip(CircleShape).background(colors.secondaryContainer), contentAlignment = Alignment.Center) {
        if (photo != null) Image(photo, stringResource(R.string.avatar), Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Text(name.split(' ').filter(String::isNotBlank).take(2).joinToString("") { it.take(1).uppercase() },
            color = colors.primary, fontWeight = FontWeight.Bold, fontSize = fontSize)
    }
}

@Composable
internal fun KudosIcon(liked: Boolean, modifier: Modifier, tint: Color = if (liked) Orange else LocalContentColor.current) {
    Icon(painterResource(if (liked) R.drawable.ic_kudos_filled else R.drawable.ic_kudos),
        if (liked) stringResource(R.string.liked) else stringResource(R.string.like), modifier, tint)
}

// A thumb that cannot add a kudo opens the list of athletes who gave one. The counter always opens the list.
@Composable
internal fun SocialButtons(item: Workout, busy: Boolean, like: () -> Unit, likers: () -> Unit, comments: () -> Unit,
                           compact: Boolean, share: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    val iconSize = if (compact) 20.dp else 25.dp
    val canLike = item.canLike && !item.liked && !item.mine
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp),
        horizontalArrangement = if (compact) Arrangement.Start else Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val tint = when {
                item.liked -> Orange
                !item.canLike || item.mine -> colors.onSurfaceVariant.copy(alpha = .65f)
                else -> colors.onSurface
            }
            val counter = compact || item.kudos > 0
            Box(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp)
                .clickable(enabled = !canLike || !busy, onClickLabel = if (canLike) stringResource(R.string.give_kudos) else stringResource(R.string.kudos_people),
                    onClick = if (canLike) like else likers)
                .padding(start = 12.dp, end = if (counter) 6.dp else 12.dp), contentAlignment = Alignment.Center) {
                KudosIcon(item.liked, Modifier.size(iconSize), tint)
            }
            if (counter) Box(Modifier.heightIn(min = 48.dp).clickable(onClickLabel = stringResource(R.string.kudos_people), onClick = likers)
                .padding(end = 12.dp), contentAlignment = Alignment.Center) {
                Text(item.kudos.toString(), fontSize = 14.sp, color = tint)
            }
        }
        Row(Modifier.heightIn(min = 48.dp).widthIn(min = 48.dp).clickable(onClick = comments)
            .padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(R.drawable.ic_comments), stringResource(R.string.comments), Modifier.size(iconSize))
            if (compact || item.comments > 0) Text(item.comments.toString(), Modifier.padding(start = 6.dp), fontSize = 14.sp)
        }
        if (share != null) IconButton(onClick = share) {
            Icon(Icons.Default.Share, stringResource(R.string.share), Modifier.size(24.dp))
        }
    }
}
