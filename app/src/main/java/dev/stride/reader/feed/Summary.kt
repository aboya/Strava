package dev.stride.reader.feed

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.net.toUri
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.AuthorAvatar
import dev.stride.reader.athlete.SocialButtons
import dev.stride.reader.athlete.remoteThumbnail
import dev.stride.reader.workout.CompanionFaces
import dev.stride.reader.workout.WorkoutGallery

internal fun Context.shareUrl(url: String, title: String, onUnavailable: () -> Unit) {
    try {
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url), title))
    } catch (_: android.content.ActivityNotFoundException) {
        onUnavailable()
    }
}

@Composable
internal fun SectionBlock(content: @Composable ColumnScope.() -> Unit) {
    HorizontalDivider(thickness = 8.dp, color = Color(0xFF080808))
    Column(Modifier.fillMaxWidth().padding(16.dp), content = content)
}

@Composable
internal fun Summary(item: Workout, profile: Profile?, pending: Boolean, busy: Boolean, like: () -> Unit, likers: () -> Unit,
                     comments: () -> Unit, author: Person?, athlete: (Person) -> Unit,
                     companions: List<CompanionAthlete>, openPhoto: (Int) -> Unit, flyby: () -> Unit, showGroup: () -> Unit) {
    val context = LocalContext.current
    val url = item.id?.let { "$ORIGIN/activities/$it" }
    fun open(link: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, link.toUri()))
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(context, localized(R.string.strava_open_error), android.widget.Toast.LENGTH_SHORT).show()
        }
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 16.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            AuthorAvatar(item, author.takeUnless { pending }, athlete, Modifier.size(48.dp))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                AthleteName(item.author, 14.sp, weight = FontWeight.Bold, maxLines = 2)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(sportIcon(item.sport)), null, Modifier.size(17.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(listOf(item.date, item.location).filter { it.isNotBlank() }.joinToString(" · "),
                        fontSize = 12.sp, lineHeight = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Text(item.title, Modifier.padding(top = 24.dp, bottom = 16.dp), fontSize = 22.sp,
            letterSpacing = (-.3).sp, lineHeight = 27.sp, fontWeight = FontWeight.Bold)
        if (pending && item.photos.isNotEmpty()) Spacer(Modifier.height(88.dp))
        else if (item.photos.isNotEmpty()) WorkoutGallery(item.photos, openPhoto)
        val description = remember(item.description) { plainDescription(item.description) }
        if (description.isNotBlank()) Text(description, Modifier.padding(bottom = 16.dp))
        item.challenge?.let { challenge ->
            Row(Modifier.fillMaxWidth().background(Color(0xFF222220), ButtonShape).padding(10.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Box(Modifier.size(36.dp)) {
                    remoteThumbnail(challenge.image)?.let { Image(it, null, Modifier.fillMaxSize()) }
                }
                Column(Modifier.weight(1f)) {
                    Text(challenge.text, fontSize = 13.sp, lineHeight = 17.sp, fontWeight = FontWeight.Bold)
                    if (challenge.subtitle.isNotBlank()) Text(challenge.subtitle, fontSize = 12.sp, lineHeight = 15.sp)
                }
                if (challenge.url.startsWith("$ORIGIN/challenges/")) {
                    Button(onClick = { open(challenge.url) }, enabled = !pending, colors = ButtonDefaults.buttonColors(
                        containerColor = Orange, contentColor = Color.White), contentPadding = PaddingValues(horizontal = 12.dp)) {
                        Text(stringResource(R.string.more), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
        val metrics = summaryMetrics(item, profile)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val columns = when {
                maxWidth >= 560.dp -> 4
                maxWidth >= 420.dp -> 3
                else -> 2
            }
            Column(Modifier.fillMaxWidth()) {
                for (row in metrics.chunked(columns)) {
                    Row(Modifier.fillMaxWidth().padding(top = 14.dp)) {
                        for (metric in row) Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(metric.label, fontSize = 12.sp, lineHeight = 16.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(metric.value, fontSize = 18.sp, lineHeight = 22.sp, fontWeight = FontWeight.Bold,
                                maxLines = if (item.usesShoes) 1 else Int.MAX_VALUE, overflow = TextOverflow.Ellipsis)
                        }
                        if (row.size < columns) Spacer(Modifier.weight((columns - row.size).toFloat()))
                    }
                }
            }
        }
        // The HTML determines the presence of gear, photos, companions and free-form text.
        // Keep actions off the provisional layout until their positions are known.
        if (pending) {
            if (metrics.isEmpty()) repeat(3) {
                Row(Modifier.fillMaxWidth().height(52.dp), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceAround) {
                    repeat(2) { Spacer(Modifier.size(92.dp, 24.dp).background(Color(0xFF282826), RoundedCornerShape(6.dp))) }
                }
            }
            repeat(2) {
                Spacer(Modifier.padding(top = 24.dp).fillMaxWidth().height(32.dp)
                    .background(Color(0xFF232321), RoundedCornerShape(12.dp)))
            }
            return@Column
        }
        if (companions.isNotEmpty()) {
            Box(Modifier.fillMaxWidth().padding(top = 8.dp)) { CompanionFaces(companions, showGroup) }
        }
        @Composable fun equipment(icon: Int, name: String, recording: Boolean = false) {
            if (name.isBlank() && !recording) return
            Row(Modifier.fillMaxWidth().heightIn(min = 60.dp), verticalAlignment = Alignment.CenterVertically) {
                if (name.isNotBlank()) Icon(painterResource(icon), null, Modifier.size(24.dp))
                Text(name, Modifier.weight(1f).padding(horizontal = 12.dp), fontSize = 15.sp)
                if (recording) OutlinedButton(onClick = flyby, shape = CircleShape,
                    border = BorderStroke(1.dp, Orange), contentPadding = PaddingValues(horizontal = 18.dp)) {
                    Text("Flyby", fontWeight = FontWeight.Bold)
                }
            }
        }
        equipment(if (item.usesShoes) R.drawable.ic_shoe else sportIcon(item.sport), item.gear)
        equipment(R.drawable.ic_sensor, item.device, recording = true)
        Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp)) {
            SocialButtons(item, busy, like, likers, comments, compact = false, share = if (url == null) null else ({
                val intent = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, url)
                context.startActivity(Intent.createChooser(intent, localized(R.string.share_workout)))
            }))
        }
    }
}
