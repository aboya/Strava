package dev.stride.reader.training

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.stride.reader.*
import dev.stride.reader.R
import java.time.LocalDate
import java.util.Locale

// The colour of a sport and the colour of text on it.
internal class SportColor(val fill: Color, val ink: Color)

internal class SportPalette(private val run: SportColor, private val ride: SportColor, private val walk: SportColor,
                            private val swim: SportColor, private val other: SportColor) {
    fun of(family: SportFamily) = when (family) {
        SportFamily.RUN -> run
        SportFamily.RIDE -> ride
        SportFamily.WALK -> walk
        SportFamily.SWIM -> swim
        SportFamily.OTHER -> other
    }
}

private val runColor = SportColor(Orange, Color(0xFF1B0A02))
private val darkPalette = SportPalette(runColor, SportColor(Color(0xFF7AA2F7), Color(0xFF0B1530)),
    SportColor(Color(0xFF5FC2B3), Color(0xFF06211D)), SportColor(Color(0xFFC79BF2), Color(0xFF1F0B33)),
    SportColor(Color(0xFFA8A8B3), Color(0xFF17171B)))
private val lightPalette = SportPalette(runColor, SportColor(Color(0xFF2B5FC7), Color.White),
    SportColor(Color(0xFF2A7A6F), Color.White), SportColor(Color(0xFF7A3FB5), Color.White),
    SportColor(Color(0xFF6E6E78), Color.White))

@Composable
internal fun sportPalette() = if (MaterialTheme.colorScheme.surface.luminance() < .5f) darkPalette else lightPalette

// Pace or speed, climb and relative effort of a list row. Distance and time have their own column.
internal fun journalNote(workout: Workout): String {
    val stats = workout.stats
    val meters = stats.distanceMeters?.takeIf { it > 0 }
    val seconds = stats.movingSeconds?.takeIf { it > 0 }
    val tempo = if (meters == null || seconds == null) null else when {
        workout.kind?.onFoot == true -> localized(R.string.pace_value, duration(seconds * 1000 / meters))
        workout.kind?.riding == true -> localized(R.string.speed_value, String.format(Locale.ROOT, "%.1f", meters / seconds * 3.6))
        else -> null
    }
    val climb = stats.elevationGainMeters?.takeIf { it >= 1 }?.let { localized(R.string.climb_value, String.format(Locale.ROOT, "%.0f", it)) }
    val effort = workout.stat(localized(ModelText.RELATIVE_EFFORT))?.let { localized(R.string.effort_value, it) }
    return listOfNotNull(tempo, climb, effort).joinToString(" · ").ifEmpty { workout.sport }
}

/** A line of the journal: the date on the left, once per day, then the workout. [month] is for lists out of date order. */
@Composable
internal fun JournalRow(date: LocalDate?, family: SportFamily, sport: String, title: String, note: String, race: Boolean,
                        month: Boolean = false, value: String? = null, extra: String? = null, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().clickable(onClickLabel = stringResource(R.string.open_workout), onClick = open)
        .height(IntrinsicSize.Min), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.width(58.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            if (date != null) {
                Text(date.dayOfMonth.toString(), fontSize = 22.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold,
                    color = if (date == LocalDate.now()) colors.primary else colors.onSurface)
                Text(if (month) monthNames[date.monthValue - 1].take(3).lowercase() + " " + date.year else weekdays[date.dayOfWeek.value - 1].lowercase(),
                    fontSize = if (month) 11.sp else 12.sp, lineHeight = 15.sp, color = colors.onSurfaceVariant, maxLines = 1)
            }
        }
        Column(Modifier.weight(1f).fillMaxHeight()) {
            Row(Modifier.weight(1f).heightIn(min = 60.dp).padding(top = 8.dp, end = 16.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Icon(painterResource(sportIcon(sport)), sport, Modifier.size(20.dp), tint = sportPalette().of(family).fill)
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(title, Modifier.weight(1f, fill = false), fontSize = 15.sp, lineHeight = 19.sp, fontWeight = FontWeight.SemiBold,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (race) Icon(painterResource(R.drawable.ic_race), stringResource(R.string.race), Modifier.size(15.dp), tint = colors.primary)
                    }
                    Text(note, Modifier.padding(top = 2.dp), fontSize = 12.sp, lineHeight = 15.sp, color = colors.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (value != null) Column(horizontalAlignment = Alignment.End) {
                    Text(value, fontSize = 16.sp, lineHeight = 19.sp, fontWeight = FontWeight.Bold, maxLines = 1, textAlign = TextAlign.End)
                    if (extra != null) Text(extra, Modifier.padding(top = 2.dp), fontSize = 13.sp, lineHeight = 16.sp,
                        color = colors.onSurfaceVariant, maxLines = 1)
                }
            }
            HorizontalDivider(color = colors.outlineVariant)
        }
    }
}
