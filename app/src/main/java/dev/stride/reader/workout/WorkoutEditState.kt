package dev.stride.reader.workout

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.stride.reader.*
import dev.stride.reader.activity.ActivityReportParser
import dev.stride.reader.activity.ReportAnswer
import dev.stride.reader.activity.ReportChoice
import dev.stride.reader.activity.ReportPrompt
import dev.stride.reader.activity.ReportQuestion

/**
 * The edit form of an activity: its page, the draft and the save with new photos and videos.
 * [demo] gives the form of the demo feed, which sends nothing.
 */
internal class WorkoutEditState(private val item: Workout, private val demo: (() -> EditForm)?, private val api: WorkoutEditRequests) {
    var version by mutableIntStateOf(0)
        private set
    var form by mutableStateOf<EditForm?>(null)
        private set
    var draft by mutableStateOf<Changes?>(null)
    // The media picker holds it too while it reads the picked files.
    var saving by mutableStateOf(false)
    var uploading by mutableStateOf<String?>(null)
        private set
    var error by mutableStateOf<String?>(null)
    private val uploads = MediaUploads()
    val changed get() = draft != form?.initial

    fun reload() {
        version++
    }

    suspend fun load() {
        error = null
        guarded { demo?.invoke() ?: api.editor(item) }.onSuccess {
            form = it
            draft = it.initial
        }.onFailure { if (it !is LoginRequired) error = "Не удалось открыть форму редактирования (${Failure.of(it).message})" }
    }

    // The accepted changes, or null. A file that has been sent is not sent again on the next try.
    suspend fun save(send: suspend (EditForm, EditMedia) -> Unit): Changes? {
        val current = form ?: return null
        val changes = draft ?: return null
        if (saving) return null
        saving = true
        error = null
        try {
            val result = guarded {
                if (demo == null) {
                    uploads.prepare(changes.media) { media, index, total ->
                        uploading = "Загрузка $index из $total"
                        send(current, media)
                    }
                    uploading = null
                    api.save(item, current, changes)
                }
                changes
            }
            result.onFailure {
                error = when {
                    it is LoginRequired -> "Сессия истекла. Скопируйте изменения перед повторным входом."
                    uploading != null -> "$uploading · Не удалось загрузить файл. Проверьте формат и подключение."
                    else -> "Strava не подтвердила сохранение. Проверьте подключение и повторите."
                }
            }
            return result.getOrNull()
        } finally {
            uploading = null
            saving = false
        }
    }
}

// Photos and videos added from the activity page. [pick] turns the chosen files into new entries.
internal suspend fun WorkoutEditRequests.addMedia(
    item: Workout,
    pick: suspend (List<EditMedia>) -> List<EditMedia>,
    send: suspend (EditForm, EditMedia, Int, Int) -> Unit
): Boolean {
    val form = editor(item)
    val existing = form.initial.media
    val additions = pick(existing)
    if (additions.isEmpty()) return false
    val media = existing + additions
    MediaUploads().prepare(media) { entry, index, total -> send(form, entry, index, total) }
    save(item, form, form.initial.copy(media = media))
    return true
}

/** A report on an activity: the questions, one after another, and the answers sent at the end. */
internal class ReportState(private val activityId: String?, private val csrf: String?, private val demo: Boolean,
                           private val api: ReportRequests) {
    var version by mutableIntStateOf(0)
        private set
    private var steps by mutableStateOf<List<Pair<ReportQuestion, ReportChoice?>>>(emptyList())
    var loadError by mutableStateOf<String?>(null)
        private set
    var sendError by mutableStateOf<String?>(null)
        private set
    var sending by mutableStateOf(false)
        private set

    val step get() = steps.size
    val question get() = steps.lastOrNull()?.first
    val selected get() = steps.lastOrNull()?.second
    val hasNext get() = selected?.nextQuestion != null

    fun reload() {
        version++
    }

    suspend fun load() {
        loadError = null
        sendError = null
        guarded {
            if (demo) ActivityReportParser.demoPrompt()
            else api.reportQuestions(ActivityId(requireNotNull(activityId)), csrf)
        }.onSuccess { steps = listOf(it.questions.first() to null) }
            .onFailure { if (it !is LoginRequired) loadError = "Не удалось загрузить типы жалоб (${Failure.of(it).message})." }
    }

    fun choose(choice: ReportChoice) {
        val current = question ?: return
        sendError = null
        steps = steps.dropLast(1) + (current to choice)
    }

    // False on the first question: the dialog closes then.
    fun back(): Boolean {
        if (steps.size <= 1) return false
        sendError = null
        steps = steps.dropLast(1)
        return true
    }

    fun next() {
        val following = selected?.nextQuestion ?: return
        sendError = null
        steps = steps + (following to null)
    }

    suspend fun send(): Boolean {
        if (sending || selected == null) return false
        sending = true
        sendError = null
        try {
            val answers = steps.mapNotNull { (question, choice) -> choice?.let { ReportAnswer(question.key, it.key) } }
            return action("Не удалось отправить жалобу", { sendError = "$it." }) {
                if (!demo) api.createAbuseReport(ActivityId(requireNotNull(activityId)), answers, csrf)
            } != null
        } finally {
            sending = false
        }
    }
}
