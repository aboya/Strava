package dev.stride.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
internal fun WorkoutCard(workout: Workout, demo: Boolean, busy: Boolean, like: () -> Unit,
                        likers: () -> Unit, comments: () -> Unit, photos: (Int) -> Unit, author: Person?,
                        athlete: (Person) -> Unit, map: () -> Unit, details: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val openable = demo || workout.id != null
    val open = if (!openable) Modifier else Modifier.clickable(
        onClickLabel = "Открыть тренировку", onClick = details
    )
    val awarded = workout.awards.isNotEmpty() || workout.highlight?.award?.kind == AwardKind.LEGEND
    val hasSocial = demo || workout.id != null || workout.kudos > 0 || workout.comments > 0
    val hasMap = if (demo) workout.mine else workout.mapUrl != null || workout.darkMapUrl != null
    val hasMedia = hasMap || workout.photos.isNotEmpty()
    val cfg = LocalConfiguration.current
    val compactLandscape = isCompactLandscape(cfg)

    @Composable
    fun CardBody(showDividerAboveSocial: Boolean) {
        Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            AuthorAvatar(workout, author, athlete, Modifier.size(42.dp))
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                AthleteName(workout.author, 15.sp, weight = FontWeight.Bold)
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
        // Like the Strava app, achievements take the place of the third metric.
        if (workout.metrics.isNotEmpty() || awarded) {
            WorkoutStats(if (awarded) workout.metrics.take(2) else workout.metrics,
                if (awarded) ({ AwardsSummary(workout.awards, workout.highlight) }) else null)
        }
        AchievementBanner(workout, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp))
        if (!showDividerAboveSocial && hasSocial) {
            HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = colors.outlineVariant)
            Box(Modifier.padding(horizontal = 6.dp)) {
                SocialButtons(workout, busy || !demo && workout.id == null, like, likers, comments, compact = true)
            }
        }
    }

    BoxWithConstraints(Modifier.fillMaxWidth().background(colors.surface).then(open)) {
        val sideBySide = compactLandscape && hasMedia && maxWidth >= 560.dp
        if (sideBySide) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1.05f)) {
                    CardBody(showDividerAboveSocial = false)
                }
                Box(
                    Modifier
                        .weight(0.95f)
                        .padding(top = 12.dp, end = 12.dp, bottom = 12.dp)
                        .clip(RoundedCornerShape(10.dp))
                ) {
                    FeedMedia(workout, demo, photos, map.takeIf { openable })
                }
            }
        } else {
            Column(Modifier.fillMaxWidth()) {
                CardBody(showDividerAboveSocial = true)
                FeedMedia(workout, demo, photos, map.takeIf { openable })
                if (hasSocial) {
                    HorizontalDivider(color = colors.outlineVariant)
                    Box(Modifier.padding(horizontal = 6.dp)) {
                        SocialButtons(workout, busy || !demo && workout.id == null, like, likers, comments, compact = true)
                    }
                }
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
internal fun WorkoutStats(metrics: List<Metric>, trailing: (@Composable () -> Unit)? = null) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
        // Leave extra space for units. Long values can move to the next row as a group.
        val columnWidth = maxOf(84.dp, (maxWidth - 48.dp) / 3)
        Row(verticalAlignment = Alignment.Top) {
            FlowRow(
                Modifier.weight(1f),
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
            trailing?.invoke()
        }
    }
}
