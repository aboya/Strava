package dev.stride.reader.record

import android.content.Context
import android.os.Build
import android.os.SystemClock
import dev.stride.reader.Debug
import dev.stride.reader.localized
import dev.stride.reader.optional
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.coroutines.CoroutineContext

/** Moving time of a recording. Counts on the monotonic clock, so setting the phone's time does not change it. */
class RecordingClock(private val now: () -> Long = SystemClock::elapsedRealtime) {
    private var counted = 0L
    private var since: Long? = null

    fun start(countedMs: Long) {
        counted = countedMs
        since = now()
    }

    fun resume() {
        if (since == null) since = now()
    }

    fun pause(): Long {
        counted = elapsedMs()
        since = null
        return counted
    }

    fun elapsedMs(): Long = counted + (since?.let { now() - it } ?: 0L)
}

// A later successful write cannot restore a point lost earlier in this recording.
class FitWriteStatus {
    var firstFailure: String? = null
        private set

    fun attempt(block: () -> Unit): IOException? = try {
        block()
        null
    } catch (e: IOException) {
        failed(localized(R.string.recording_write_failed))
        e
    }

    fun failed(reason: String) {
        if (firstFailure == null) firstFailure = reason
    }

    fun result(finishError: String?): String? = listOfNotNull(
        firstFailure,
        finishError?.let { localized(R.string.recording_fit_unfinished, it) }
    ).joinToString("\n").ifBlank { null }
}

enum class RecordingStage { IDLE, OPENING, RECORDING, PAUSED, FINISHING }

class OpenedRecording(
    val handle: FitFileHandle,
    val writer: FitWriter,
    val sport: WorkoutSport,
    val resumed: FitSummary? = null,
    val replaces: List<FitFileRef> = emptyList()
) {
    val indoor get() = writer.indoor
}

// Where recordings are kept. Tests use a folder of their own.
interface RecordingFiles {
    // [indoor] is without GPS.
    fun create(sport: WorkoutSport, atMs: Long, indoor: Boolean): OpenedRecording
    // Works on a copy of the last of the files, [replaces] stay until it is finished.
    fun resume(source: FitFileRef, replaces: List<FitFileRef>, atMs: Long): OpenedRecording
    fun latest(): FitFileRef?
    // [smooth] runs the one-pass finish smoothing; the live smoother leaves it off, a recovery turns it on.
    // [track] carries the raw fixes and turns for that pass, null when the process that recorded it is gone.
    fun finish(raw: FitFileRef, endMs: Long, activeMs: Long, smoothFrom: Int, count: Int, replaces: List<FitFileRef>,
               track: RawTrack?, smooth: Boolean): FitSummary
    fun count(raw: FitFileRef): Int
}

internal class StoredRecordings(
    private val context: Context?,
    private val event: (String, Map<String, Any?>) -> Unit = { _, _ -> }
) : RecordingFiles {
    private val copies = FitCopies(context)

    override fun create(sport: WorkoutSport, atMs: Long, indoor: Boolean): OpenedRecording {
        val handle = FitStorage.createNew(requireNotNull(context), sport, atMs)
        // Shown as the recording device in Strava, e.g. "Stride Pixel 10 Pro".
        val productName = "$DEFAULT_PRODUCT_NAME ${Build.MODEL.orEmpty()}".trim()
        return try {
            OpenedRecording(handle, FitWriter(handle.channel, sport, atMs, resumeFrom = null, indoor = indoor,
                productName = productName), sport)
        } catch (e: Exception) {
            runCatching { handle.close() }
            throw e
        }
    }

    override fun resume(source: FitFileRef, replaces: List<FitFileRef>, atMs: Long): OpenedRecording {
        val copy = copies.resume(source, atMs)
        return OpenedRecording(copy.handle, copy.writer, copy.previous.sport, copy.previous, listOf(source) + replaces)
    }

    override fun latest() = context?.let(FitStorage::findLatest)

    override fun finish(raw: FitFileRef, endMs: Long, activeMs: Long, smoothFrom: Int, count: Int,
                        replaces: List<FitFileRef>, track: RawTrack?, smooth: Boolean): FitSummary {
        val trace = walkTrace((replaces.lastOrNull() ?: raw).displayName)
        val corrections = if (trace == null) emptyList() else readCorrections(trace)
        val result = copies.finish(raw, endMs, activeMs, smoothFrom, count, replaces.lastOrNull()) {
            if (smooth) it.smoothTrack(track)
            if (corrections.isNotEmpty()) it.correctPath(corrections)
        }
        // Only now: until the finished file is in place the recording may still be continued.
        if (trace != null) try {
            FitStorage.delete(requireNotNull(context), trace)
        } catch (e: Exception) {
            Debug.log("walk trace: ${Debug.failure(e)}")
        }
        // Copies of an interrupted continuation. Everything in them is in the finished file.
        replaces.dropLast(1).forEach(copies::retire)
        return result
    }

    private fun walkTrace(fitName: String): FitFileRef? = try {
        context?.let { FitStorage.findWalkTrace(it, fitName) }
    } catch (e: Exception) {
        Debug.log("walk trace: ${Debug.failure(e)}")
        null
    }

    // Without them the walk is saved as it was recorded.
    private fun readCorrections(trace: FitFileRef): List<CompassCorrection> = try {
        val found = FitStorage.openStream(requireNotNull(context), trace).use { WalkTrace.corrections(it) }
        event("track_compass", mapOf("stretches" to found.stretches, "refusals" to found.refusals,
            "corrections" to found.corrections.map { mapOf("fromMs" to it.fromMs, "toMs" to it.toMs) }))
        found.corrections
    } catch (e: Exception) {
        event("track_compass", mapOf("error" to e.javaClass.simpleName))
        emptyList()
    }

    override fun count(raw: FitFileRef) = copies.count(raw)
}

/**
 * One recording from the first press to the finished file, without Android's service and sensors. The stage changes
 * on the main thread, everything that touches the file runs in [queue] in the order it was asked for: a stop waits
 * for the last point. The marker follows the stage, so another process can go on from it.
 */
class RecordingSession(
    private val host: Host,
    private val files: RecordingFiles,
    private val marker: RecordingMarker,
    // One thread. Outlives the service, so a started finalization finishes.
    private val queue: CoroutineScope,
    private val main: CoroutineContext = Dispatchers.Main,
    private val clock: RecordingClock = RecordingClock(),
    private val now: () -> Long = System::currentTimeMillis,
    private val pipelineFor: (FitSummary?) -> RecordingPipeline
) {
    interface Host {
        // In the queue, before the first point.
        fun fileOpened(recording: OpenedRecording) = Unit
        fun fileClosing(activeMs: Long, endMs: Long) = Unit
        fun fileClosed() = Unit
        // The turns of the phone since the start, for the smoothing.
        fun turns(): TurnTrack? = null
        // Only the turns from [fromMs], for a live window. Defaults to the whole track.
        fun turns(fromMs: Long): TurnTrack? = turns()
        fun event(type: String, payload: Map<String, Any?>) = Unit
        fun writeFailed(message: String?) = Unit
        // On the main thread.
        fun started(recording: OpenedRecording, elapsedMs: Long)
        fun paused(elapsedMs: Long)
        fun resumed()
        fun stopping() = Unit
        fun openFailed(message: String)
        fun finished(error: String?, latest: FitFileRef?, activeMs: Long?)
    }

    // On the main thread.
    var stage = RecordingStage.IDLE
        private set
    private var stopRequested = false
    private var markedAt = 0L
    private var startedAt = 0L

    // In the queue.
    private var current: OpenedRecording? = null
    private var writes = FitWriteStatus()
    // Only in memory: after the process was killed the part before it is smoothed without them.
    private val rawPositions = mutableListOf<TrackObservation>()
    // Smooths the track as it is recorded, so the file and the shown distance are already right at Stop. Lost with
    // the process; a recovered recording is smoothed in one pass instead (see [finishInterrupted]).
    private var live: LiveSmoother? = null

    // Replaced in the queue. The same pipeline replays raw logs in the recordreplay probe.
    @Volatile
    var pipeline = pipelineFor(null)
        private set

    fun elapsedMs() = clock.elapsedMs()

    fun start(sport: WorkoutSport, indoor: Boolean = false) =
        open(localized(R.string.recording_create_failed)) { files.create(sport, now(), indoor) }

    // An interrupted recording first, otherwise the latest file.
    fun resumeLast(): Boolean {
        val active = marker.read()
        return if (active != null) resume(active, paused = false, attempts = 0)
        else open(localized(R.string.recording_latest_file_failed)) {
            files.resume(files.latest() ?: error(localized(R.string.recording_no_saved_file)), emptyList(), now())
        }
    }

    /** Continues a chosen finished file: new points are appended and replace it on stop. */
    fun resumeFile(source: FitFileRef): Boolean =
        open(localized(R.string.recording_continue_failed)) { files.resume(source, emptyList(), now()) }

    fun recover(active: ActiveRecording) =
        resume(active, paused = active.stage == RecordingStage.PAUSED, attempts = active.attempts + 1)

    private fun resume(active: ActiveRecording, paused: Boolean, attempts: Int) =
        open(localized(R.string.recording_continue_failed), paused, attempts) {
            files.resume(active.file.ref(), active.replaces.map { it.ref() }, now())
        }

    private fun open(failed: String, paused: Boolean = false, attempts: Int = 0, block: () -> OpenedRecording): Boolean {
        // Start was pressed twice.
        if (stage != RecordingStage.IDLE) return false
        stage = RecordingStage.OPENING
        stopRequested = false
        queue.launch {
            val opened = try {
                block()
            } catch (e: Exception) {
                // The files stay. Without the marker the latest of them can be continued by hand.
                marker.clear()
                withContext(main) {
                    stage = RecordingStage.IDLE
                    host.openFailed(e.message ?: failed)
                }
                return@launch
            }
            current = opened
            rawPositions.clear()
            writes = FitWriteStatus()
            pipeline = pipelineFor(opened.resumed)
            // A resumed file's own points are kept as already finalized, so new indices line up with the file.
            live = LiveSmoother(opened.sport).also { opened.resumed?.records?.let(it::seed) }
            marker.write(ActiveRecording(SavedFile.of(opened.handle.ref), opened.replaces.map(SavedFile::of), opened.sport,
                RecordingStage.RECORDING, now(), attempts, indoor = opened.indoor))
            host.fileOpened(opened)
            val elapsed = opened.resumed?.timerMs ?: 0L
            withContext(main) {
                clock.start(elapsed)
                startedAt = now()
                markedAt = startedAt
                stage = RecordingStage.RECORDING
                host.started(opened, elapsed)
                if (stopRequested) stop() else if (paused) pause()
            }
        }
        return true
    }

    fun pause() {
        if (stage != RecordingStage.RECORDING) return
        val elapsed = clock.pause()
        change(RecordingStage.PAUSED)
        host.paused(elapsed)
    }

    fun resume() {
        if (stage != RecordingStage.PAUSED) return
        clock.resume()
        change(RecordingStage.RECORDING)
        host.resumed()
    }

    private fun change(to: RecordingStage) {
        stage = to
        val at = now()
        queue.launch {
            writing { current?.writer?.writeTimerEvent(at, start = to == RecordingStage.RECORDING) }
            marker.update { it.copy(stage = to, aliveMs = at) }
        }
    }

    // Every second while recording. The marker tells how long ago the process was still there.
    fun alive() {
        val at = now()
        if (at - markedAt < ALIVE_MS) return
        markedAt = at
        val settled = at - startedAt > 2 * ALIVE_MS
        queue.launch { marker.update { it.copy(aliveMs = at, attempts = if (settled) 0 else it.attempts) } }
    }

    /** Runs in the queue while the file is open. */
    fun withFile(block: (FitWriter) -> Unit) {
        queue.launch { current?.writer?.let(block) }
    }

    /** A raw GNSS fix of the running recording, whether or not it built the track. */
    fun keepRaw(position: TrackObservation) {
        queue.launch { if (current != null) rawPositions.add(position) }
    }

    /**
     * In the queue, right after the accepted record and the filter's tail rewrites reached the file. Smooths the
     * live window and returns the points to persist in place, plus the whole track and distance for the screen.
     */
    fun smoothLive(accepted: FitRecord, tailUpdates: List<Pair<Int, FitRecord>>): LiveSmoother.Result {
        val ls = live ?: return LiveSmoother.Result(emptyList(), listOf(accepted), accepted.distanceMeters)
        ls.append(accepted)
        for ((index, record) in tailUpdates) ls.update(index, record)
        return ls.advance(accepted.timestampMs, rawPositions, host.turns(accepted.timestampMs - LiveSmoother.DEFAULT_WINDOW_MS))
    }

    // A full disk must not take the recording down: the track goes on in memory and the screen says why
    // the file does not grow.
    fun writing(block: () -> Unit) {
        val error = writes.attempt(block) ?: return
        host.event("fit_write_failed", mapOf("error" to error.javaClass.simpleName))
        host.writeFailed(writes.firstFailure)
    }

    // False: there is nothing to stop.
    fun stop(): Boolean {
        when (stage) {
            RecordingStage.IDLE -> return false
            RecordingStage.OPENING -> stopRequested = true
            RecordingStage.FINISHING -> Unit
            RecordingStage.RECORDING, RecordingStage.PAUSED -> {
                val activeMs = clock.pause()
                val endMs = now()
                stage = RecordingStage.FINISHING
                host.stopping()
                queue.launch { finish(endMs, activeMs) }
            }
        }
        return true
    }

    // In the queue, after the points that were still on their way to the file.
    private suspend fun finish(endMs: Long, activeMs: Long) {
        val recording = requireNotNull(current)
        host.fileClosing(activeMs, endMs)
        // The live smoother has already finalized all but the last window; finalize that tail into the open file so
        // the finished file is complete and needs no separate smoothing pass.
        writing {
            live?.let { ls ->
                val result = ls.finish(rawPositions, host.turns(0))
                for ((index, record) in result.finalized) recording.writer.updateRecordInPlace(index, record)
                host.event("smooth_input", mapOf("finalizedTail" to result.finalized.size, "rawFixes" to rawPositions.size,
                    "turnSamples" to host.turns()?.size))
            }
        }
        val flushError = close()
        val failure = writes.result(flushError) ?: complete {
            marker.update { it.copy(stage = RecordingStage.FINISHING, endMs = endMs, activeMs = activeMs, smoothFrom = recording.writer.smoothFrom) }
            files.finish(recording.handle.ref, endMs, activeMs, recording.writer.smoothFrom, recording.writer.recordCount,
                recording.replaces, track = null, smooth = false)
        }
        done(failure, activeMs)
    }

    /** The process was killed while the file was being finished. */
    fun finishInterrupted(active: ActiveRecording): Boolean {
        if (stage != RecordingStage.IDLE) return false
        stage = RecordingStage.FINISHING
        queue.launch {
            writes = FitWriteStatus()
            val raw = active.file.ref()
            done(complete {
                // The live smoother's state went with the process, so smooth the whole file in one pass.
                files.finish(raw, active.endMs, active.activeMs, active.smoothFrom, files.count(raw), active.replaces.map { it.ref() },
                    track = null, smooth = true)
            }, null)
        }
        return true
    }

    private fun complete(block: () -> FitSummary): String? = try {
        host.event("track_smooth", mapOf("distanceAfterM" to block().totalDistanceMeters))
        null
    } catch (e: Exception) {
        host.event("fit_finish_failed", mapOf("error" to e.javaClass.simpleName))
        writes.result(e.message ?: e.javaClass.simpleName)
    }

    private suspend fun done(failure: String?, activeMs: Long?) {
        // Also after a failure: the user has stopped this recording, its raw file stays.
        marker.clear()
        host.fileClosed()
        val latest = optional("Последний файл") { files.latest() }
        withContext(main) {
            stage = RecordingStage.IDLE
            host.finished(failure, latest, activeMs)
        }
    }

    // Without a stop: the system took the service away in the middle of a recording. The marker stays.
    fun abandon(told: (String?) -> Unit) {
        stage = RecordingStage.IDLE
        val at = now()
        queue.launch {
            if (current == null) return@launch
            val failure = writes.result(close())
            marker.update { it.copy(aliveMs = at) }
            host.fileClosed()
            told(failure)
        }
    }

    /** Closes the file. Returns what went wrong. */
    private fun close(): String? {
        val recording = current ?: return null
        current = null
        val steps = listOf({ recording.writer.flushHeaderAndCrc() }, { recording.handle.close() })
        return steps.mapNotNull { step -> runCatching { step() }.exceptionOrNull() }.firstOrNull()?.let { e ->
            host.event("fit_finish_failed", mapOf("error" to e.javaClass.simpleName, "message" to e.message))
            e.message ?: e.javaClass.simpleName
        }
    }

    private companion object {
        const val ALIVE_MS = 30_000L
    }
}
