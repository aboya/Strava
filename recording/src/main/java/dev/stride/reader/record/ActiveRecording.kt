package dev.stride.reader.record

import android.annotation.SuppressLint
import android.content.Context
import android.net.Uri
import com.google.gson.Gson
import java.io.File

/** A file of a recording that has to be found again by another process. */
data class SavedFile(val name: String, val uri: String?, val path: String?) {
    fun ref() = FitFileRef(name, uri?.let(Uri::parse), path?.let(::File), 0L, 0L)

    companion object {
        fun of(ref: FitFileRef) = SavedFile(ref.displayName, ref.uri?.toString(), ref.file?.path)
    }
}

/**
 * The recording that is going on, written down so that it can go on after the process was killed.
 * [replaces] are the files that the finished one takes the place of: copies made by earlier continuations and, last,
 * the file that gives its name. [attempts] counts restarts that did not live long.
 */
data class ActiveRecording(
    val file: SavedFile, val replaces: List<SavedFile>, val sport: WorkoutSport, val stage: RecordingStage,
    val aliveMs: Long, val attempts: Int = 0,
    // Only while finishing.
    val endMs: Long = 0L, val activeMs: Long = 0L, val smoothFrom: Int = 0,
    // Without GPS. Absent, that is false, in the marker of an earlier version.
    val indoor: Boolean = false,
    // The lane the track is laid on. Null for the other recordings.
    val stadium: StadiumLane? = null,
    // Only while finishing a run on a stadium.
    val laps: LapRule? = null
) {
    /** Whether the recording still needs this file. */
    fun uses(ref: FitFileRef) = (replaces + file).any {
        it.name == ref.displayName || it.uri != null && it.uri == ref.uri?.toString()
    }
}

class RecordingMarker(private val load: () -> String?, private val save: (String?) -> Unit) {
    @Synchronized fun read(): ActiveRecording? = try {
        // Gson leaves absent fields null whatever their type says.
        load()?.let { gson.fromJson(it, ActiveRecording::class.java) }?.takeIf {
            @Suppress("SENSELESS_COMPARISON")
            it.file != null && it.file.name != null && it.replaces != null && it.sport != null && it.stage != null
        }?.let { if (it.stadium?.type == null) it.copy(stadium = null) else it }
    } catch (_: RuntimeException) {
        null
    }

    @Synchronized fun write(active: ActiveRecording) = save(gson.toJson(active))
    @Synchronized fun update(change: (ActiveRecording) -> ActiveRecording) {
        read()?.let { write(change(it)) }
    }
    @Synchronized fun clear() = save(null)

    companion object {
        private val gson = Gson()

        // Committed at once: the process may be killed right after.
        @SuppressLint("ApplySharedPref")
        fun of(context: Context): RecordingMarker {
            val prefs = context.applicationContext.getSharedPreferences("recording", Context.MODE_PRIVATE)
            return RecordingMarker({ prefs.getString("active", null) }) { prefs.edit().putString("active", it).commit() }
        }
    }
}

enum class Recovery { NONE, RESUME, FINISH, ASK }

// After a longer break the user decides: the workout is probably over.
const val RECOVERY_WINDOW_MS = 10 * 60_000L
private const val RECOVERY_ATTEMPTS = 3

/**
 * What to do with a recording left by a killed process. [location]: may the service use GPS when started now.
 * A recording without GPS does not need it.
 */
fun recoveryOf(active: ActiveRecording?, nowMs: Long, location: Boolean): Recovery = when {
    active == null -> Recovery.NONE
    active.stage == RecordingStage.FINISHING -> Recovery.FINISH
    !location && !active.indoor || active.attempts >= RECOVERY_ATTEMPTS || nowMs - active.aliveMs !in 0..RECOVERY_WINDOW_MS -> Recovery.ASK
    else -> Recovery.RESUME
}
