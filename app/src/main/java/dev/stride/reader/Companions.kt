package dev.stride.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.CancellationException

internal data class FaceLayout(val shown: Int, val step: Float, val count: Int?)

internal fun faceLayout(total: Int, width: Float, diameter: Float): FaceLayout {
    val step = if (total <= 1) diameter else (width - diameter) / (total - 1)
    return if (total > 3 && step < diameter * .6f) FaceLayout(3, diameter * .65f, total)
    else FaceLayout(total, step.coerceIn(0f, diameter), null)
}

@Composable
internal fun CompanionFaces(people: List<CompanionAthlete>, open: () -> Unit) {
    BoxWithConstraints(Modifier.widthIn(max = 132.dp).fillMaxWidth().height(48.dp)
        .semantics { contentDescription = "Вместе с вами · ${people.size}" }
        .clickable(onClickLabel = "Показать участников", onClick = open), contentAlignment = Alignment.CenterStart) {
        val diameter = minOf(36.dp, maxWidth / 3)
        val layout = faceLayout(people.size, maxWidth.value, diameter.value)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box {
                people.take(layout.shown).forEachIndexed { index, person ->
                    Avatar(person.name, person.avatar, Modifier.padding(start = (index * layout.step).dp).size(diameter)
                        .border(1.5.dp, MaterialTheme.colorScheme.surface, CircleShape))
                }
            }
            layout.count?.let { Text("+$it", Modifier.padding(start = 5.dp), fontWeight = FontWeight.Bold, fontSize = 14.sp) }
        }
    }
}

@Composable
internal fun CompanionList(
    activityId: String?,
    sport: String,
    date: String,
    headers: StreamHeaders?,
    people: List<CompanionAthlete>,
    demo: Boolean,
    expired: () -> Unit,
    athlete: (Person) -> Unit,
    workout: (Workout) -> Unit,
    close: () -> Unit
) {
    var loaded by remember(activityId) { mutableStateOf<List<CompanionAthlete>?>(null) }
    var loading by remember(activityId) { mutableStateOf(!demo && activityId != null) }
    var failed by remember(activityId) { mutableStateOf(false) }
    var retry by remember(activityId) { mutableIntStateOf(0) }

    LaunchedEffect(activityId, demo, retry) {
        if (demo || activityId == null) {
            loading = false
            return@LaunchedEffect
        }
        loading = true
        failed = false
        try {
            val result = Workouts.groupAthletes(activityId, headers)
            if (result.isNotEmpty()) loaded = result
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            failed = true
        } finally {
            loading = false
        }
    }

    val list = loaded ?: people
    BackHandler(onBack = close)
    MaterialTheme(colorScheme = WorkoutColors) {
        Overlay {
            TopBar("Вместе с вами · ${list.size}", close)
            if (loading) LinearProgressIndicator(Modifier.widthIn(max = 680.dp).fillMaxWidth(), color = Orange)
            if (failed) {
                TextButton(onClick = { retry++ }) {
                    Text("Не удалось загрузить названия тренировок · Повторить")
                }
            }
            LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
                items(list, key = { it.activityId ?: it.id ?: it.name }) { person ->
                    val avatarClick = person.id?.let { id ->
                        Modifier.clickable(onClickLabel = "Открыть профиль") {
                            athlete(Person(id, person.name, person.avatar, person.location, person.following, person.isPrivate))
                        }
                    } ?: Modifier
                    val rowClick = person.activityId?.let { actId ->
                        Modifier.clickable(onClickLabel = "Открыть тренировку") {
                            workout(
                                Workout(
                                    id = actId,
                                    author = person.name,
                                    title = person.activityTitle ?: "Тренировка",
                                    sport = sport,
                                    date = date,
                                    metrics = emptyList(),
                                    kudos = 0,
                                    comments = 0,
                                    avatar = person.avatar,
                                    athleteId = person.id
                                )
                            )
                        }
                    } ?: Modifier
                    val borderColor = if (person.id != null) Orange else MaterialTheme.colorScheme.outlineVariant
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .then(rowClick)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Avatar(
                            person.name,
                            person.avatar,
                            Modifier
                                .size(44.dp)
                                .border(2.dp, borderColor, CircleShape)
                                .clip(CircleShape)
                                .then(avatarClick)
                        )
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(
                                person.activityTitle ?: if (loading) "Загрузка тренировки…" else "Тренировка",
                                fontSize = 15.sp,
                                lineHeight = 19.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                person.name,
                                fontSize = 13.sp,
                                lineHeight = 17.sp,
                                color = Color.LightGray,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            val meta = listOfNotNull(
                                person.location.ifBlank { null },
                                if (person.following == true) "Вы подписаны" else null
                            ).joinToString(" · ")
                            if (meta.isNotEmpty()) {
                                Text(
                                    meta,
                                    fontSize = 12.sp,
                                    lineHeight = 15.sp,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.75f),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                        if (person.activityId != null) {
                            Icon(
                                Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                "Открыть тренировку",
                                tint = Orange
                            )
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
            }
        }
    }
}
