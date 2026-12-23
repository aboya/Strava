package dev.stride.reader

import com.google.gson.JsonElement
import com.google.gson.JsonObject

// The order is also the order of icons in the feed summary.
enum class AwardKind { CROWN, LEGEND, TROPHY, MEDAL, BADGE }

// rank is the place on a segment for a trophy and the personal record place for a medal.
data class Award(val kind: AwardKind, val rank: Int? = null) {
    companion object {
        private val segment = Regex("""icon-at-(?:kom|qom|cr)-(\d+)""")
        private val record = Regex("""icon-at-pr-(\d+)""")

        // An entry of segAndBestEffortAchievements: icon-at-pr-1..3 and icon-at-kom-1..10.
        fun parse(element: JsonElement): Award? {
            val data = element.asObj ?: return null
            if (data.text("hidden") == "true") return null
            val sprite = data.text("sprite")
            segment.find(sprite)?.let { return place(it.groupValues[1].toInt()) }
            record.find(sprite)?.let { return Award(AwardKind.MEDAL, it.groupValues[1].toInt()) }
            return Award(AwardKind.BADGE)
        }

        fun place(rank: Int) = if (rank == 1) Award(AwardKind.CROWN) else Award(AwardKind.TROPHY, rank)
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

// Up to three kinds of icons, best first, as the Strava app shows them.
fun List<Award>.summary(highlight: Highlight?): List<Award> {
    val all = if (highlight?.award?.kind == AwardKind.LEGEND) this + highlight.award else this
    return all.map { if (it.kind == AwardKind.TROPHY || it.kind == AwardKind.BADGE) it.copy(rank = null) else it }
        .distinct().sortedWith(compareBy({ it.kind }, { it.rank ?: 0 })).take(3)
}

fun Award.label() = when (kind) {
    AwardKind.CROWN -> localized(ModelText.SEGMENT_RECORD)
    AwardKind.LEGEND -> localized(ModelText.LOCAL_LEGEND)
    AwardKind.TROPHY -> rank?.let { localized(ModelText.SEGMENT_PLACE, it) } ?: localized(ModelText.SEGMENT_PLACE_UNKNOWN)
    AwardKind.MEDAL -> when (rank) {
        1 -> localized(ModelText.PERSONAL_RECORD)
        2 -> localized(ModelText.SECOND_RESULT)
        3 -> localized(ModelText.THIRD_RESULT)
        else -> localized(ModelText.BEST_RESULT)
    }
    AwardKind.BADGE -> localized(ModelText.ACHIEVEMENT)
}
