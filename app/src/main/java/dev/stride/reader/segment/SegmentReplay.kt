package dev.stride.reader.segment

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.google.gson.JsonParser
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.map.MapTiles
import dev.stride.reader.activity.ActivityApi
import dev.stride.reader.athlete.Avatar
import dev.stride.reader.workout.ReplayCell
import dev.stride.reader.workout.ReplayScreen
import dev.stride.reader.workout.ReplaySource
import dev.stride.reader.workout.ReplayTrack
import dev.stride.reader.workout.replayColors
import kotlin.math.abs
import kotlin.math.roundToInt

// Time Ahead between attempts, as in Flyby: positive when the leader reaches this attempt's place later.
// Places compare by share of the segment, since GPS lengths of the same segment differ slightly.
internal fun attemptGap(leader: AttemptPath, other: AttemptPath): (Double) -> Int? = { at ->
    other.fraction(at)?.let { share -> leader.reached(share)?.let { (it - at).roundToInt() } }
}

private class AttemptSource(private val segmentId: String, private val page: ActivityPage,
                            private val analysis: AnalysisState, private val activities: ActivityApi) : ReplaySource<Attempt> {
    override val title = "Analyze Effort"
    override val listTitle = localized(R.string.my_attempts)
    override val rowTitle = localized(R.string.attempt)
    override val mainLabel = localized(R.string.reference)
    override val footnote = localized(R.string.replay_note_time) +
        localized(R.string.replay_note_ahead)

    override fun avatar(track: ReplayTrack<Attempt>) = track.item.avatar

    suspend fun path(track: ReplayTrack<Attempt>): AttemptPath {
        val row = track.item.effort
        analysis.paths[row.id]?.let { return it }
        return activities.attemptPath(segmentId, row, analysis.pages[row.id] ?: page, track.item.mine) {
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
        ReplayCell(stringResource(R.string.time), width = 52)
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
internal fun AttemptReplay(segmentId: String, page: ActivityPage, sport: String, analysis: AnalysisState,
                           compared: List<Attempt>, history: List<Attempt>, tiles: MapTiles?,
                           back: () -> Unit, open: (Attempt) -> Unit) {
    val account = LocalAccount.current
    val drawer = retain("replay.drawer") { mutableStateOf(false) }
    var details by retain("replay.details") { mutableStateOf<Attempt?>(null) }
    var failed by remember { mutableStateOf<Failure?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    val source = remember(segmentId, page) { AttemptSource(segmentId, page, analysis, account.activities) }
    val rows = compared + history.filter { row -> compared.none { it.effort.id == row.effort.id } }
    // The history keeps loading while the map is open. Rows already shown keep their selection and colour.
    val known = retain("replay.known") { HashMap<String, ReplayTrack<Attempt>>() }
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
        failed = null
        guarded {
            main.track = source.load(main)
        }.onFailure { failure ->
            if (failure !is LoginRequired) failed = Failure.of(failure)
        }
    }
    BackHandler { if (drawer.value) drawer.value = false else back() }
    Overlay {
        if (main.track == null || tiles == null) {
            TopBar("Analyze Effort", back)
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (failed != null) RetryButton(stringResource(R.string.attempt_track_failed), failed) { retry++ }
                else CircularProgressIndicator(color = Orange)
            }
            return@Overlay
        }
        ReplayScreen(source, tracks, tiles, false, me = {
            Avatar(main.item.name, main.item.avatar, Modifier.fillMaxSize().border(2.dp, Color.White, CircleShape))
        }, back = back, preview = { details = it.item }, drawer = drawer)
        details?.let { attempt ->
            AttemptDialog(attempt, sport, false, { details = null }) { open(attempt) }
        }
    }
}
