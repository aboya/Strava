package dev.stride.reader

import java.time.LocalDate

// Only the offline example uses these fictional attempts.
internal fun sampleSegments(): List<ResultRow> {
    val result = SegmentEffort("100", 714.0, "100", LocalDate.now().toString(), "4:00 /km",
        154, 252, demoPeople.last(), range = 60..210)
    val segment = Segment("1", "Подъём к озеру", "2.98 km", 2979.0, "52 m", "1.7%", null, result)
    return listOf(ResultRow(segment.name, "2.98 km    11:54    4:00 /km", 2, segment = segment))
}

internal fun sampleComparison(source: SegmentTrace, seconds: Double): SegmentTrace {
    val factor = seconds / source.time.last().value
    return SegmentTrace(source.meters, source.time.map { it.copy(value = it.value * factor) },
        source.pace.map { it.copy(value = it.value * factor) }, source.height,
        source.heart.map { it.copy(value = it.value - 2) }, source.power.map { it.copy(value = it.value - 2) },
        false, 152, 250)
}

internal fun sampleBoard(filter: BoardFilter, current: SegmentEffort): SegmentPage {
    val rows = if (filter == BoardFilter.MINE) {
        listOf(714, 772, 690, 759, 728, 749, 798, 821).mapIndexed { i, time ->
            val id = (100 - i).toString()
            current.copy(id = id, seconds = time.toDouble(), activityId = id,
                date = LocalDate.now().minusDays(i * 12L).toString(), pace = duration(time / 2.979) + " /km",
                pulse = 154 - i, watts = if (i < 5) 252 - i else null)
        }
    } else {
        demoPeople.filter { filter == BoardFilter.ALL || (it.id == "1") == (filter == BoardFilter.MEN) }
            .mapIndexed { i, person ->
                val time = 615.0 + person.id.toInt() * 25
                current.copy(id = person.id, activityId = person.id, person = person, rank = i + 1,
                    seconds = time, pace = duration(time / 2.979) + " /km", date = LocalDate.now().minusDays(24).toString())
            }
    }
    return SegmentPage(rows, false)
}
