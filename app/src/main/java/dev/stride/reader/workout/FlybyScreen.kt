package dev.stride.reader.workout

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import dev.stride.reader.*
import dev.stride.reader.R
import dev.stride.reader.athlete.Avatar
import dev.stride.reader.map.rememberTileSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt

private typealias Runner = ReplayTrack<FlybyEntry>

// Flyby participants on the shared replay map. Stream times are absolute, so one wall clock fits everyone.
private class FlybySource(private val demo: Boolean, private val flyby: FlybyApi, private val avatars: Avatars) : ReplaySource<FlybyEntry> {
    override val title = "Flyby"
    override val listTitle = localized(R.string.participants)
    override val rowTitle = localized(R.string.athlete)
    override val mainLabel = localized(R.string.main_track)
    override val footnote = localized(R.string.flyby_legend)
    private val format = DateTimeFormatter.ofPattern("HH:mm:ss").withZone(ZoneId.systemDefault())

    override fun avatar(track: Runner) = avatars[track.item.athleteId]

    override suspend fun load(track: Runner) = flyby.track(main.item.id, track.item.id)

    override suspend fun picture(track: Runner) = avatars.flyby(track.item.athleteId)

    lateinit var main: Runner

    override fun leader(main: Runner, visible: List<Runner>): Runner? {
        val reference = flybyLeader(requireNotNull(main.track), visible.mapNotNull { it.track })
        return visible.firstOrNull { it.track === reference }
    }

    override suspend fun compare(leader: Runner, track: Runner): (Double) -> Int? {
        val reference = requireNotNull(leader.track)
        val own = requireNotNull(track.track)
        // After a leader change use a direct comparison, even on paths the original owner never took.
        val other = when {
            demo -> FlybyTrack(own.route, own.times, reference.times.zip(own.times, ::FlybyMatch))
            leader === main -> own
            else -> flyby.track(leader.item.id, track.item.id)
        }
        val gaps = withContext(Dispatchers.Default) { FlybyGaps(reference, other) }
        return gaps::ahead
    }

    override fun clock(seconds: Double): String = format.format(Instant.ofEpochSecond(seconds.toLong()))

    @Composable override fun ColumnTitles() {
        for (title in listOf("F", "C", "S", "D")) ReplayCell(title)
    }

    @Composable override fun Columns(track: Runner) {
        val entry = track.item
        if (entry.crossing) Icon(Icons.Default.Check, stringResource(R.string.meeting), Modifier.width(32.dp).size(18.dp))
        else ReplayCell("")
        fun percent(value: Double?) = value?.let { (it * 100).toInt().coerceIn(0, 99).toString() } ?: "–"
        ReplayCell(percent(entry.correlation), Color(0xFF3ADD84), entry.correlation)
        ReplayCell(percent(entry.spatial), Color(0xFF638EFF), entry.spatial)
        ReplayCell(entry.meters?.let { (it / METERS_PER_MILE).toInt().toString() } ?: "–", Color(0xFFFF736A), .35)
    }
}

// The matched athletes. Only the first one, the workout itself, comes with its track.
private suspend fun AccountSession.flybyRunners(item: Workout): List<Runner> {
    val id = requireNotNull(item.id)
    val entries = flyby.matches(id)
    val main = flyby.track(id, id)
    avatars.keep(item)
    return entries.mapIndexed { i, entry ->
        Runner(entry, entry.id, entry.name, replayColors[i % replayColors.size], main.takeIf { i == 0 })
    }
}

@Composable
internal fun FlybyScreen(item: Workout, timeline: TimelineState, back: () -> Unit) {
    val account = LocalAccount.current
    val demo = timeline.demo
    val ownerId = timeline.store.ownerId
    val drawer = retain("drawer") { mutableStateOf(false) }
    var preview by retain("preview") { mutableStateOf<Runner?>(null) }
    var attempt by retain("attempt") { mutableIntStateOf(0) }
    var runners by retain("runners") { mutableStateOf(emptyList<Runner>()) }
    var error by retain("error") { mutableStateOf<String?>(null) }
    val source = retain("source", demo) { FlybySource(demo, account.flyby, account.avatars) }
    val tiles = if (demo) null else rememberTileSource()
    BackHandler { if (drawer.value) drawer.value = false else back() }
    LoadOnce("runners.load", item.id, attempt) {
        error = null
        try {
            runners = if (demo) sampleRunners() else account.flybyRunners(item)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            error = when {
                e is HttpFailure && e.status in listOf(401, 403, 404) || e is IllegalArgumentException ->
                    localized(R.string.flyby_no_track)
                else -> localized(R.string.flyby_failed)
            }
        }
    }
    val main = runners.firstOrNull()
    Overlay {
        if (main?.track == null || !demo && tiles == null) {
            TopBar("Flyby", back)
            Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                val message = error
                if (message == null) CircularProgressIndicator(color = Orange)
                else {
                    Text(message, textAlign = TextAlign.Center)
                    TextButton(onClick = { attempt++ }) { Text(stringResource(R.string.retry)) }
                }
            }
            return@Overlay
        }
        source.main = main
        val me = ownerId ?: main.item.athleteId.takeIf { item.mine }
        if (!demo && me != null) LaunchedEffect(me) {
            try {
                account.avatars.flyby(me)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Initials remain usable without a picture.
            }
        }
        ReplayScreen(source, runners, tiles, demo, me = {
            Avatar(stringResource(R.string.tab_mine), me?.let { account.avatars[it] } ?: item.avatar.takeIf { item.mine },
                Modifier.fillMaxSize().border(2.dp, Color.White, CircleShape))
        }, back = back, preview = { preview = it }, drawer = drawer)
        preview?.let { runner ->
            val workout = runner.item.workout(source.avatar(runner), me)
            FlybyPreview(workout, runner.color, dismiss = { preview = null }, profile = {
                preview = null
                timeline.nav.openAthlete(Person(runner.item.athleteId, runner.item.name, source.avatar(runner)))
            }, details = {
                preview = null
                if (runner === main) back() else timeline.nav.openLinkedWorkout(workout)
            })
        }
    }
}

// Offline examples have no activity IDs or network access.
private fun sampleRunners(): List<Runner> {
    val start = 7 * 3600 + 15 * 60 - ZoneId.systemDefault().rules.getOffset(Instant.EPOCH).totalSeconds
    return listOf("Анна", "Максим", "Ира").mapIndexed { i, name ->
        val points = (0..100).map { j ->
            val angle = j * Math.PI / 50
            MapPoint(.5 + .00004 * kotlin.math.sin(angle), .5 + (.00004 + i * .00000025) * kotlin.math.cos(angle), j)
        }
        val times = points.indices.map { start + (20.96 + i) * it - i * 120.0 }
        val entry = FlybyEntry("$i", if (i == 0) "3" else "$i", name, 9930.0, if (i == 0) 1.0 else .1, 1.0 - i * .12, i != 0,
            "Круг по парку", localized(R.string.run), elapsed = (times.last() - times.first()).roundToInt())
        Runner(entry, entry.id, name, replayColors[i], FlybyTrack(Route(listOf(points)), times))
    }
}
