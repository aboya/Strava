package dev.stride.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun WorkoutCard(workout: Workout, demo: Boolean, busy: Boolean, like: () -> Unit,
                        likers: () -> Unit, comments: () -> Unit, photos: (Int) -> Unit, author: Person?,
                        athlete: (Person) -> Unit, map: (() -> Unit)? = null, details: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val openable = demo || workout.id != null
    val open = if (!openable) Modifier else Modifier.clickable(
        onClickLabel = "Открыть тренировку", onClick = details
    )
    Column(Modifier.fillMaxWidth().background(colors.surface).then(open)) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            AuthorAvatar(workout, author, athlete, Modifier.size(42.dp))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(workout.author, fontWeight = FontWeight.Bold, fontSize = 15.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(sportIcon(workout.sport)), null, Modifier.size(16.dp))
                    Spacer(Modifier.width(5.dp))
                    Text(listOf(workout.sport, workout.date).filter(String::isNotBlank).joinToString(" · "),
                        color = colors.onSurfaceVariant, fontSize = 12.sp, lineHeight = 16.sp)
                }
            }
        }
        Text(workout.title, fontSize = 21.sp, lineHeight = 26.sp, fontWeight = FontWeight.Bold,
            letterSpacing = (-0.35).sp, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
        if (workout.metrics.isNotEmpty()) WorkoutStats(workout.metrics)
        FeedMedia(workout, demo, photos, map.takeIf { openable })
        if (demo || workout.id != null || workout.kudos > 0 || workout.comments > 0) {
            HorizontalDivider(color = colors.outlineVariant)
            Box(Modifier.padding(horizontal = 6.dp)) {
                SocialButtons(workout, busy || !demo && workout.id == null, like, likers, comments, compact = true)
            }
        }
    }
}

internal fun sportIcon(sport: String) = when (sport) {
    "Бег", "Трейл" -> R.drawable.ic_run
    "Велосипед", "Велотренажёр" -> R.drawable.ic_ride
    "Ходьба", "Поход" -> R.drawable.ic_walk
    "Плавание" -> R.drawable.ic_swim
    else -> R.drawable.ic_sport
}

private val units = Regex("""[\p{L}/%]+""")

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WorkoutStats(metrics: List<Metric>) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        // Leave extra space for units. Long values can move to the next row as a group.
        val columnWidth = maxOf(84.dp, (maxWidth - 48.dp) / 3)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp), maxItemsInEachRow = 3
        ) {
            for (metric in metrics) {
                Column(Modifier.widthIn(min = columnWidth)) {
                    Text(metric.label, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        fontSize = 12.sp, lineHeight = 17.sp)
                    Text(buildAnnotatedString {
                        append(metric.value)
                        units.findAll(metric.value).forEach {
                            addStyle(SpanStyle(fontWeight = FontWeight.Normal, fontSize = 14.sp),
                                it.range.first, it.range.last + 1)
                        }
                    }, fontSize = 20.sp, lineHeight = 25.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
    }
}
