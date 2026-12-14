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
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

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
internal fun CompanionList(people: List<CompanionAthlete>, athlete: (Person) -> Unit, close: () -> Unit) {
    BackHandler(onBack = close)
    Overlay {
        TopBar("Вместе с вами · ${people.size}", close)
        LazyColumn(Modifier.widthIn(max = 680.dp).fillMaxSize()) {
            items(people) { person ->
                val link = person.id?.let { id ->
                    Modifier.clickable(onClickLabel = "Открыть профиль") {
                        athlete(Person(id, person.name, person.avatar))
                    }
                } ?: Modifier
                Row(Modifier.fillMaxWidth().then(link).padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Avatar(person.name, person.avatar, Modifier.size(48.dp))
                    AthleteName(person.name, 17.sp, Modifier.weight(1f).padding(start = 16.dp), maxLines = 2)
                    if (person.id != null) Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}
