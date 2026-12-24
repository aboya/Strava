package dev.stride.reader

import dev.stride.reader.record.*
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.Files
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class RecordingSessionTest {
    private val dir = Files.createTempDirectory("session-check").toFile()
    private var time = 1_700_000_000_000L
    private var saved: String? = null
    private val marker = RecordingMarker({ saved }) { saved = it }

    @After fun clean() { dir.deleteRecursively() }

    private val open = mutableListOf<FitFileHandle>()
    // The system closes the files of a killed process, nothing is flushed.
    private fun kill() {
        open.forEach { it.channel.close() }
        open.clear()
    }

    // Runs what was queued only when told to, as a busy disk would.
    private class Queue : CoroutineDispatcher() {
        val tasks = ArrayDeque<Runnable>()
        override fun dispatch(context: CoroutineContext, block: Runnable) { tasks += block }
        fun run() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    private inner class Disk(val failFinish: Boolean = false) : RecordingFiles {
        private val copies = FitCopies()
        override fun create(sport: WorkoutSport, atMs: Long, indoor: Boolean): OpenedRecording {
            val file = File(dir, "Stride_run_$atMs.fit")
            val raf = RandomAccessFile(file, "rw")
            val ref = FitFileRef(file.name, null, file, 0, atMs)
            val handle = FitFileHandle(ref, raf.channel, raf).also { open += it }
            return OpenedRecording(handle, FitWriter(raf.channel, sport, atMs, indoor = indoor), sport)
        }
        override fun resume(source: FitFileRef, replaces: List<FitFileRef>, atMs: Long): OpenedRecording {
            val copy = copies.resume(source, atMs)
            open += copy.handle
            return OpenedRecording(copy.handle, copy.writer, copy.previous.sport, copy.previous, listOf(source) + replaces)
        }
        override fun latest() = dir.listFiles().orEmpty().maxByOrNull { it.lastModified() }?.let { FitFileRef(it.name, null, it, it.length(), 0) }
        override fun finish(raw: FitFileRef, endMs: Long, activeMs: Long, smoothFrom: Int, count: Int, replaces: List<FitFileRef>,
                            track: RawTrack?, smooth: Boolean): FitSummary {
            if (failFinish) throw IOException("disk")
            return copies.finish(raw, endMs, activeMs, smoothFrom, count, replaces.lastOrNull()) { if (smooth) it.smoothTrack(track) }
                .also { replaces.dropLast(1).forEach(copies::retire) }
        }
        override fun count(raw: FitFileRef) = copies.count(raw)
    }

    private inner class Run(disk: RecordingFiles = Disk()) : RecordingSession.Host {
        val queue = Queue()
        val log = mutableListOf<String>()
        var error: String? = null
        val session = RecordingSession(this, disk, marker, CoroutineScope(queue), Dispatchers.Unconfined,
            RecordingClock { time }, { time }) { RecordingPipeline(false) }
        override fun started(recording: OpenedRecording, elapsedMs: Long) { log += "started $elapsedMs" }
        override fun paused(elapsedMs: Long) { log += "paused $elapsedMs" }
        override fun resumed() { log += "resumed" }
        override fun openFailed(message: String) { log += "failed"; error = message }
        override fun finished(error: String?, latest: FitFileRef?, activeMs: Long?) { log += "finished $activeMs"; this.error = error }

        fun points(count: Int) = apply {
            repeat(count) {
                time += 1000
                val at = time
                session.withFile { w -> session.writing {
                    w.appendRecord(FitRecord(at, (at % 1_000_000) * 1e-8, 0.0, null, (at % 1_000_000) / 1000.0, 1.0)) } }
            }
            queue.run()
        }
    }

    private fun files() = dir.list().orEmpty().toList()
    private fun read(name: String) = RandomAccessFile(File(dir, name), "r").use { FitReader.read(it.channel) }

    @Test fun stopFinishesTheFileAndForgetsTheMarker() {
        val run = Run()
        assertTrue(run.session.start(WorkoutSport.RUN))
        assertFalse(run.session.start(WorkoutSport.RUN))
        run.queue.run()
        assertEquals(RecordingStage.RECORDING, marker.read()?.stage)
        run.points(5).session.stop()
        assertEquals(RecordingStage.FINISHING, run.session.stage)
        run.queue.run()
        assertEquals(listOf("started 0", "finished 5000"), run.log)
        assertNull(run.error)
        assertNull(marker.read())
        assertEquals(RecordingStage.IDLE, run.session.stage)
        val done = read(files().single())
        assertTrue(done.wasFinalized)
        assertEquals(5, done.records.size)
        assertFalse(run.session.stop())
    }

    @Test fun stopPressedWhileTheFileOpensIsNotLost() {
        val run = Run()
        run.session.start(WorkoutSport.RUN)
        assertTrue(run.session.stop())
        run.queue.run()
        assertEquals(listOf("started 0", "finished 0"), run.log)
        assertEquals(RecordingStage.IDLE, run.session.stage)
    }

    // The process is gone twice; nobody closes the files. The result is one file with the first name.
    @Test fun killedRecordingGoesOnInAnotherProcess() {
        val first = Run()
        first.session.start(WorkoutSport.RUN)
        first.queue.run()
        first.points(5)
        val name = files().single()
        kill()
        time += 60_000
        val second = Run()
        assertEquals(Recovery.RESUME, recoveryOf(marker.read(), time, location = true))
        assertTrue(second.session.recover(requireNotNull(marker.read())))
        second.queue.run()
        assertEquals(1, marker.read()?.attempts)
        assertEquals(listOf(name), marker.read()?.replaces?.map { it.name })
        second.points(5)
        kill()
        time += 60_000
        val third = Run()
        third.session.recover(requireNotNull(marker.read()))
        third.queue.run()
        assertEquals(2, marker.read()?.replaces?.size)
        third.points(5).session.stop()
        third.queue.run()
        assertNull(third.error)
        assertEquals(listOf(name), files())
        val done = read(name)
        assertEquals(15, done.records.size)
        assertTrue(done.wasFinalized)
        // The minutes without the app are not moving time.
        assertTrue("${done.timerMs}", done.timerMs in 13_000..16_000)
    }

    @Test fun pausedRecordingComesBackPaused() {
        val first = Run()
        first.session.start(WorkoutSport.RUN)
        first.queue.run()
        first.points(3).session.pause()
        first.queue.run()
        assertEquals(RecordingStage.PAUSED, marker.read()?.stage)
        kill()
        time += 5000
        val second = Run()
        second.session.recover(requireNotNull(marker.read()))
        second.queue.run()
        assertEquals(RecordingStage.PAUSED, second.session.stage)
        assertEquals(listOf("started 3000", "paused 3000"), second.log)
    }

    @Test fun finishCutOffByAKillIsDoneLater() {
        val first = Run()
        first.session.start(WorkoutSport.RUN)
        first.queue.run()
        first.points(5)
        kill()
        marker.update { it.copy(stage = RecordingStage.FINISHING, endMs = time, activeMs = 5000) }
        val second = Run()
        assertEquals(Recovery.FINISH, recoveryOf(marker.read(), time + 3_600_000, location = false))
        second.session.finishInterrupted(requireNotNull(marker.read()))
        second.queue.run()
        assertNull(second.error)
        assertNull(marker.read())
        assertEquals(5000L, read(files().single()).timerMs)
    }

    @Test fun failedFinishKeepsTheRawFile() {
        val run = Run(Disk(failFinish = true))
        run.session.start(WorkoutSport.RUN)
        run.queue.run()
        run.points(4).session.stop()
        run.queue.run()
        assertTrue(run.error.orEmpty().contains("disk"))
        assertNull(marker.read())
        assertEquals(4, read(files().single()).records.size)
    }

    @Test fun serviceTakenAwayLeavesTheMarker() {
        val run = Run()
        run.session.start(WorkoutSport.RUN)
        run.queue.run()
        run.points(3)
        var told = false
        run.session.abandon { told = it == null }
        run.queue.run()
        assertTrue(told)
        assertEquals(RecordingStage.RECORDING, marker.read()?.stage)
    }

    @Test fun lostFileDoesNotTrapTheRecorder() {
        marker.write(ActiveRecording(SavedFile("gone.fit", null, File(dir, "gone.fit").path), emptyList(), WorkoutSport.RUN,
            RecordingStage.RECORDING, time))
        val run = Run()
        run.session.recover(requireNotNull(marker.read()))
        run.queue.run()
        assertEquals(listOf("failed"), run.log)
        assertNull(marker.read())
        assertTrue(run.session.start(WorkoutSport.RUN))
    }

    @Test fun recoveryAsksWhenItCannotOrShouldNotDecide() {
        val active = ActiveRecording(SavedFile("a.fit", null, "a"), emptyList(), WorkoutSport.RUN, RecordingStage.RECORDING, 1000)
        assertEquals(Recovery.NONE, recoveryOf(null, 1000, true))
        assertEquals(Recovery.RESUME, recoveryOf(active, 1000 + RECOVERY_WINDOW_MS, true))
        assertEquals(Recovery.ASK, recoveryOf(active, 1001 + RECOVERY_WINDOW_MS, true))
        assertEquals(Recovery.ASK, recoveryOf(active, 2000, false))
        assertEquals(Recovery.RESUME, recoveryOf(active.copy(indoor = true), 2000, false))
        assertEquals(Recovery.ASK, recoveryOf(active.copy(attempts = 3), 2000, true))
        // The clock was set back.
        assertEquals(Recovery.ASK, recoveryOf(active, 500, true))
    }

    @Test fun unreadableMarkerIsIgnored() {
        for (text in listOf("{}", "x", "{\"file\":{}}", "[]")) {
            saved = text
            assertNull(marker.read())
        }
    }
}
