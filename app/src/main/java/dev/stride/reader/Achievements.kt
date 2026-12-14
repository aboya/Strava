package dev.stride.reader

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.jsoup.Jsoup

// The order is also the order of icons in the feed summary.
enum class AwardKind { CROWN, LEGEND, TROPHY, MEDAL, BADGE }

// rank is the place on a segment for a trophy and the personal record place for a medal.
data class Award(val kind: AwardKind, val rank: Int? = null) {
    companion object {
        private val segment = Regex("""icon-at-(?:kom|qom|cr)-(\d+)""")
        private val record = Regex("""icon-at-pr-(\d+)""")

        // An entry of segAndBestEffortAchievements: icon-at-pr-1..3 and icon-at-kom-1..10.
        fun parse(element: JsonElement): Award? {
            val data = element.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            if (data.text("hidden") == "true") return null
            val sprite = data.text("sprite")
            segment.find(sprite)?.let { return place(it.groupValues[1].toInt()) }
            record.find(sprite)?.let { return Award(AwardKind.MEDAL, it.groupValues[1].toInt()) }
            return Award(AwardKind.BADGE)
        }

        internal fun place(rank: Int) = if (rank == 1) Award(AwardKind.CROWN) else Award(AwardKind.TROPHY, rank)
    }
}

// maharajAchievement other than a completed challenge: the line under the title of a feed entry.
data class Highlight(val award: Award, val text: String, val subtitle: String) {
    companion object {
        private val segment = Regex("""segment-effort-(\d+)""")
        private val record = Regex("""best-effort-(\d+)""")

        fun parse(data: JsonObject?): Highlight? {
            val type = data.text("type")
            if (type.isEmpty() || type == "challenge_completion") return null
            val text = data.text("text").plain().ifEmpty { return null }
            val image = data.text("image")
            val award = when {
                type == "local_legend" || "local-legend" in image -> Award(AwardKind.LEGEND)
                type in setOf("kom", "qom", "cr", "course_record") -> Award(AwardKind.CROWN)
                else -> segment.find(image)?.let { Award.place(it.groupValues[1].toInt()) }
                    ?: record.find(image)?.let { Award(AwardKind.MEDAL, it.groupValues[1].toInt()) }
                    ?: Award(AwardKind.BADGE)
            }
            return Highlight(award, text, data.text("subtitle").plain())
        }
    }
}

private fun JsonObject?.text(key: String) = this?.get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim().orEmpty()
private fun String.plain() = if ('<' in this || '&' in this) Jsoup.parseBodyFragment(this).text() else trim()

// Up to three kinds of icons, best first, as the Strava app shows them.
internal fun List<Award>.summary(highlight: Highlight?): List<Award> {
    val all = if (highlight?.award?.kind == AwardKind.LEGEND) this + highlight.award else this
    return all.map { if (it.kind == AwardKind.TROPHY || it.kind == AwardKind.BADGE) it.copy(rank = null) else it }
        .distinct().sortedWith(compareBy({ it.kind }, { it.rank ?: 0 })).take(3)
}

private val gold = Color(0xFFEEAF0B)
private val silver = Color(0xFF8B9699)
private val bronze = Color(0xFFC46C3B)

private fun Award.color() = when {
    kind == AwardKind.MEDAL && rank == 2 -> silver
    kind == AwardKind.MEDAL && rank == 3 -> bronze
    kind == AwardKind.MEDAL && (rank ?: 1) > 3 -> silver
    else -> gold
}

internal fun Award.label() = when (kind) {
    AwardKind.CROWN -> "Рекорд сегмента"
    AwardKind.LEGEND -> "Местная легенда"
    AwardKind.TROPHY -> rank?.let { "$it место на сегменте" } ?: "Место на сегменте"
    AwardKind.MEDAL -> when (rank) {
        1 -> "Личный рекорд"
        2 -> "Второй результат"
        3 -> "Третий результат"
        else -> "Лучший результат"
    }
    AwardKind.BADGE -> "Достижение"
}

@Composable
internal fun AwardIcon(award: Award, size: Dp, showRank: Boolean = false) {
    val color = award.color()
    if (award.kind == AwardKind.CROWN) {
        Icon(painterResource(R.drawable.ic_crown), null, Modifier.size(size), tint = color)
        return
    }
    Box(Modifier.size(size), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            when (award.kind) {
                AwardKind.TROPHY -> trophy(color)
                AwardKind.MEDAL -> medal(color)
                AwardKind.LEGEND -> laurel(color)
                else -> badge(color)
            }
        }
        val rank = award.rank
        if (showRank && rank != null && award.kind != AwardKind.LEGEND) {
            val y = if (award.kind == AwardKind.TROPHY) -size * .14f else size * .14f
            Text(rank.toString(), Modifier.offset(y = y), color = Color.White, fontWeight = FontWeight.Bold,
                fontSize = (size.value * .36f).sp, lineHeight = (size.value * .4f).sp)
        }
    }
}

private fun DrawScope.trophy(color: Color) {
    val u = size.width / 24
    val cup = Path().apply {
        moveTo(5 * u, 2 * u); lineTo(19 * u, 2 * u); lineTo(19 * u, 8 * u)
        cubicTo(19 * u, 12.5f * u, 16 * u, 15 * u, 12 * u, 15 * u)
        cubicTo(8 * u, 15 * u, 5 * u, 12.5f * u, 5 * u, 8 * u); close()
    }
    drawPath(cup, color)
    val handle = androidx.compose.ui.graphics.drawscope.Stroke(1.8f * u)
    drawArc(color, 90f, 180f, false, Offset(1.2f * u, 4 * u), Size(5.6f * u, 6 * u), style = handle)
    drawArc(color, -90f, 180f, false, Offset(17.2f * u, 4 * u), Size(5.6f * u, 6 * u), style = handle)
    drawRect(color, Offset(10.5f * u, 14.5f * u), Size(3 * u, 4 * u))
    drawRoundRect(color, Offset(6.5f * u, 18.5f * u), Size(11 * u, 3.5f * u),
        androidx.compose.ui.geometry.CornerRadius(u, u))
}

private fun DrawScope.medal(color: Color) {
    val u = size.width / 24
    val ribbon = Path().apply {
        moveTo(5 * u, 1 * u); lineTo(10 * u, 1 * u); lineTo(13 * u, 8 * u); lineTo(9 * u, 10 * u); close()
        moveTo(19 * u, 1 * u); lineTo(14 * u, 1 * u); lineTo(11 * u, 8 * u); lineTo(15 * u, 10 * u); close()
    }
    drawPath(ribbon, color.copy(alpha = .75f))
    drawCircle(color, 7.5f * u, Offset(12 * u, 15.5f * u))
}

private fun DrawScope.badge(color: Color) {
    val u = size.width / 24
    val hexagon = Path().apply {
        moveTo(12 * u, 1 * u); lineTo(21.5f * u, 6.5f * u); lineTo(21.5f * u, 17.5f * u)
        lineTo(12 * u, 23 * u); lineTo(2.5f * u, 17.5f * u); lineTo(2.5f * u, 6.5f * u); close()
    }
    drawPath(hexagon, color)
}

private fun DrawScope.laurel(color: Color) {
    val u = size.width / 24
    val center = Offset(12 * u, 11 * u)
    for (side in listOf(-1f, 1f)) {
        for (i in 0 until 5) {
            // Leaves along the lower arc of a circle, tilted outwards.
            val angle = Math.toRadians(90.0 + side * (40.0 + i * 26.0))
            val leaf = Offset(center.x + 9 * u * Math.cos(angle).toFloat(), center.y + 9 * u * Math.sin(angle).toFloat())
            rotate(Math.toDegrees(angle).toFloat() + side * 70f, leaf) {
                drawOval(color, Offset(leaf.x - 3 * u, leaf.y - 1.4f * u), Size(6 * u, 2.8f * u))
            }
        }
    }
    drawCircle(color, 2.2f * u, Offset(12 * u, 21 * u))
}

// The column next to the workout metrics: icons of the best kinds and the total.
@Composable
internal fun AwardsSummary(awards: List<Award>, highlight: Highlight?, modifier: Modifier = Modifier) {
    val icons = awards.summary(highlight)
    if (icons.isEmpty()) return
    val count = awards.size
    Column(modifier.semantics { contentDescription = "Достижения: $count" }, horizontalAlignment = Alignment.End) {
        Text("Достижения", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, lineHeight = 17.sp)
        Row(Modifier.heightIn(min = 25.dp), verticalAlignment = Alignment.CenterVertically) {
            icons.forEach { AwardIcon(it, 18.dp) }
            if (count > 0) Text(count.toString(), Modifier.padding(start = 3.dp), fontSize = 20.sp,
                lineHeight = 25.sp, fontWeight = FontWeight.Bold)
        }
    }
}

// The rounded line under the metrics: a local legend, a segment place, a record or a finished challenge.
@Composable
internal fun AchievementBanner(workout: Workout, modifier: Modifier = Modifier) {
    val challenge = workout.challenge
    val highlight = workout.highlight
    if (challenge == null && highlight == null) return
    val colors = MaterialTheme.colorScheme
    Row(modifier.fillMaxWidth().background(colors.onSurface.copy(alpha = .07f), RoundedCornerShape(12.dp))
        .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        if (challenge != null) {
            Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                remoteThumbnail(challenge.image)?.let { Image(it, null, Modifier.fillMaxSize()) }
                    ?: AwardIcon(Award(AwardKind.BADGE), 32.dp)
            }
        } else if (highlight != null) {
            AwardIcon(highlight.award, 38.dp, showRank = true)
        }
        val text = challenge?.text ?: highlight?.text.orEmpty()
        val subtitle = challenge?.subtitle ?: highlight?.subtitle.orEmpty()
        Column(Modifier.weight(1f)) {
            Text(text, fontSize = 15.sp, lineHeight = 20.sp, fontWeight = FontWeight.Bold,
                maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) Text(subtitle, color = colors.onSurfaceVariant, fontSize = 13.sp, lineHeight = 17.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
    }
}
