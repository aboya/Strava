package dev.stride.reader

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.google.gson.JsonParser
import dev.stride.reader.activity.ActivityApi
import kotlinx.coroutines.CancellationException
import kotlin.math.abs
import kotlin.math.roundToInt

// One attempt on a segment from its own start: the path with seconds since the start, and distance against time.
// Attempts come from different days, so the replay clock counts from each start.
internal class AttemptPath(val track: FlybyTrack, private val clock: List<Point>) {
    val meters = clock.last().meters

    // Share of the segment covered this many seconds after the start. Null before the start or after the finish.
    fun fraction(at: Double): Double? {
        if (at < clock.first().value || at > clock.last().value) return null
        val i = clock.indexOfFirst { it.value >= at }
        if (i == 0) return clock[0].meters / meters
        val a = clock[i - 1]
        val b = clock[i]
        return (a.meters + (b.meters - a.meters) * (at - a.value) / (b.value - a.value)) / meters
    }

    // Seconds from the start until this share of the segment.
    fun reached(fraction: Double) = clock.interpolate(meters * fraction.coerceIn(0.0, 1.0))
}

// Streams: time, distance, latlng and privacy of the whole activity. range is the effort's samples.
internal fun attemptPath(body: String, range: IntRange): AttemptPath {
    val data = JsonParser.parseString(body).asJsonObject
    val time = data.getAsJsonArray("time").map { it.asDouble }
    val distance = data.getAsJsonArray("distance").map { it.asDouble }
    val coords = data.getAsJsonArray("latlng")
    require(time.size == distance.size && time.size == coords.size() && range.first >= 0 && range.last < time.size &&
        range.first < range.last)
    val t0 = time[range.first]
    val d0 = distance[range.first]
    val route = requireNotNull(Route.fromCoordinates(coords, data.getAsJsonArray("privacy"))?.section(range))
    // FlybyTrack looks up times by point index, so number the visible points in order.
    val times = mutableListOf<Double>()
    val lines = route.segments.map { line ->
        line.mapNotNull { p ->
            val t = time[p.index] - t0
            if (times.isNotEmpty() && t <= times.last()) return@mapNotNull null
            times += t
            p.copy(index = times.lastIndex)
        }
    }.filter { it.size > 1 }
    require(lines.isNotEmpty())
    val clock = mutableListOf<Point>()
    for (i in range) {
        val point = Point(distance[i] - d0, time[i] - t0)
        val last = clock.lastOrNull()
        if (last != null && (point.value <= last.value || point.meters < last.meters)) continue
        clock += point
    }
    require(clock.size >= 2 && clock.last().meters > 0)
    return AttemptPath(FlybyTrack(Route(lines), times), clock)
}

// Time Ahead between attempts, as in Flyby: positive when the leader reaches this attempt's place later.
// Places compare by share of the segment, since GPS lengths of the same segment differ slightly.
internal fun attemptGap(leader: AttemptPath, other: AttemptPath): (Double) -> Int? = { at ->
    other.fraction(at)?.let { share -> leader.reached(share)?.let { (it - at).roundToInt() } }
}

private class AttemptSource(private val segmentId: String, private val page: Details,
                            private val analysis: AnalysisState) : ReplaySource<Attempt> {
    override val title = "Analyze Effort"
    override val listTitle = "Мои попытки"
    override val rowTitle = "Попытка"
    override val mainLabel = "Эталон"
    override val footnote = "Время — на сегменте. Δ — разница на финише с эталоном, первой строкой списка.\n" +
        "Time Ahead сравнивает попытки в одну и ту же секунду от старта каждой."

    override fun avatar(track: ReplayTrack<Attempt>) = track.item.avatar

    suspend fun path(track: ReplayTrack<Attempt>): AttemptPath {
        val row = track.item.effort
        analysis.paths[row.id]?.let { return it }
        return ActivityApi.attemptPath(segmentId, row, analysis.pages[row.id] ?: page, track.item.mine) {
            analysis.pages[row.id] = it
        }.also { analysis.paths[row.id] = it }
    }

    override suspend fun load(track: ReplayTrack<Attempt>) = path(track).track

    // The reference is the first selected attempt in the list.
    override fun leader(main: ReplayTrack<Attempt>, visible: List<ReplayTrack<Attempt>>) = visible.firstOrNull()

    override suspend fun compare(leader: ReplayTrack<Attempt>, track: ReplayTrack<Attempt>) = attemptGap(path(leader), path(track))

    override fun clock(seconds: Double) = duration(seconds.coerceAtLeast(0.0))

    override fun span(main: FlybyTrack, visible: List<FlybyTrack>): ClosedFloatingPointRange<Double> {
        val all = visible + main
        return all.minOf { it.start }..all.maxOf { it.end }
    }

    lateinit var reference: SegmentEffort

    @Composable override fun ColumnTitles() {
        ReplayCell("Время", width = 52)
        ReplayCell("Δ", width = 48)
    }

    @Composable override fun Columns(track: ReplayTrack<Attempt>) {
        val row = track.item.effort
        ReplayCell(row.time, width = 52, color = if (track.item.record) recordGold else Color.Unspecified)
        val delta = row.seconds - reference.seconds
        ReplayCell(when {
            row.id == reference.id -> ""
            abs(delta) < .5 -> "="
            delta < 0 -> "−" + duration(-delta)
            else -> "+" + duration(delta)
        }, width = 48, color = if (delta < 0) Color(0xFF66CF98) else Color(0xFFFFAC87))
    }
}

// The Analyze Effort map full screen, with the Flyby controls. The side list holds the athlete's own attempts:
// the compared ones first and selected, then the rest of the history.
@Composable
internal fun AttemptReplay(segmentId: String, page: Details, sport: String, analysis: AnalysisState,
                           compared: List<Attempt>, history: List<Attempt>, tiles: TileSource?,
                           expired: () -> Unit, back: () -> Unit, open: (Attempt) -> Unit) {
    val drawer = remember { mutableStateOf(false) }
    var details by remember { mutableStateOf<Attempt?>(null) }
    var failed by remember { mutableStateOf(false) }
    var retry by remember { mutableIntStateOf(0) }
    val source = remember(segmentId, page) { AttemptSource(segmentId, page, analysis) }
    val rows = compared + history.filter { row -> compared.none { it.effort.id == row.effort.id } }
    // The history keeps loading while the map is open. Rows already shown keep their selection and colour.
    val known = remember { HashMap<String, ReplayTrack<Attempt>>() }
    val tracks = remember(rows.map { it.effort.id }) {
        rows.mapIndexed { i, attempt ->
            known.getOrPut(attempt.effort.id) {
                val name = listOf(attempt.effort.day, attempt.label).filter(String::isNotBlank).distinct().joinToString(" · ")
                ReplayTrack(attempt, attempt.effort.id, name, replayColors[i % replayColors.size],
                    analysis.paths[attempt.effort.id]?.track, selected = i < compared.size)
            }
        }
    }
    val main = tracks.first()
    source.reference = main.item.effort
    LaunchedEffect(main.key, retry) {
        if (main.track != null) return@LaunchedEffect
        failed = false
        try {
            main.track = source.load(main)
        } catch (e: CancellationException) {
            throw e
        } catch (_: LoginRequired) {
            expired()
        } catch (_: Exception) {
            failed = true
        }
    }
    BackHandler { if (drawer.value) drawer.value = false else back() }
    Overlay {
        if (main.track == null || tiles == null) {
            TopBar("Analyze Effort", back)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (failed) TextButton({ retry++ }) { Text("Не удалось загрузить трек попытки · Повторить") }
                else CircularProgressIndicator(color = Orange)
            }
            return@Overlay
        }
        ReplayScreen(source, tracks, tiles, false, me = {
            Avatar(main.item.name, main.item.avatar, Modifier.fillMaxSize().border(2.dp, Color.White, CircleShape))
        }, back = back, preview = { details = it.item }, drawer = drawer)
        details?.let { attempt ->
            AttemptDialog(attempt, sport, false, expired, { details = null }) { open(attempt) }
        }
    }
}
