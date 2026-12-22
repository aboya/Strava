package dev.stride.reader.activity

import dev.stride.reader.StravaIds
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.stride.reader.plainDescription

internal data class ReportChoice(
    val key: String,
    val text: String,
    val subtext: String? = null,
    val description: String? = null,
    val nextQuestion: ReportQuestion? = null
)

internal data class ReportQuestion(
    val key: String,
    val questionType: String,
    val title: String,
    val subtitle: String? = null,
    val choices: List<ReportChoice>
)

internal data class ReportPrompt(
    val confirmationTitle: String,
    val confirmationSubtitle: String?,
    val questions: List<ReportQuestion>
)

internal data class ReportAnswer(val questionKey: String, val choiceKey: String)

internal object ActivityReportParser {
    private val numericId = StravaIds.pattern

    private fun JsonObject.str(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.takeIf { it.isNotEmpty() }

    private fun textBlock(element: JsonElement?): String? {
        val raw = when {
            element == null || element.isJsonNull -> return null
            element.isJsonPrimitive -> element.asString
            element.isJsonObject -> element.asJsonObject.str("text") ?: return null
            else -> return null
        }.trim()
        return raw.takeIf { it.isNotEmpty() }?.let(::plainDescription)?.takeIf { it.isNotEmpty() }
    }

    private fun parseQuestion(obj: JsonObject): ReportQuestion? {
        val key = obj.str("key") ?: return null
        val title = obj.str("title") ?: return null
        val questionType = obj.str("questionType") ?: "SingleSelect"
        val subtitle = textBlock(obj.get("subtitle"))
        val choices = obj.getAsJsonArray("choices")?.mapNotNull { el ->
            val c = el.takeIf { it.isJsonObject }?.asJsonObject ?: return@mapNotNull null
            val cKey = c.str("key") ?: return@mapNotNull null
            val cText = c.str("text") ?: return@mapNotNull null
            val next = c.get("nextQuestion")?.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseQuestion)
            ReportChoice(
                key = cKey,
                text = cText,
                subtext = c.str("subtext"),
                description = textBlock(c.get("description")),
                nextQuestion = next
            )
        }.orEmpty()
        if (choices.isEmpty()) return null
        return ReportQuestion(key, questionType, title, subtitle, choices)
    }

    fun buildQuestionsBody(activityId: String): String {
        require(activityId.matches(numericId))
        return JsonObject().apply {
            addProperty("entityId", activityId.toLong())
            addProperty("entityType", "Activity")
        }.toString()
    }

    fun parseQuestions(body: String): ReportPrompt {
        val root = JsonParser.parseString(body).asJsonObject
        val report = requireNotNull(root.getAsJsonObject("reportQuestions")) { "Missing reportQuestions" }
        val questions = report.getAsJsonArray("questions")?.mapNotNull { el ->
            el.takeIf { it.isJsonObject }?.asJsonObject?.let(::parseQuestion)
        }.orEmpty()
        require(questions.isNotEmpty()) { "Empty report questions" }
        val confirmationTitle = report.str("confirmationTitle") ?: "Жалоба отправлена"
        val confirmationSubtitle = textBlock(report.get("confirmationSubtitle"))
        return ReportPrompt(confirmationTitle, confirmationSubtitle, questions)
    }

    fun buildSubmitBody(activityId: String, responses: List<ReportAnswer>): String {
        require(activityId.matches(numericId))
        require(responses.isNotEmpty())
        val array = JsonArray().apply {
            responses.forEach { answer ->
                add(JsonObject().apply {
                    addProperty("questionKey", answer.questionKey)
                    addProperty("choiceKey", answer.choiceKey)
                })
            }
        }
        return JsonObject().apply {
            addProperty("reportableId", activityId.toLong())
            addProperty("reportableType", "Activity")
            add("questionResponses", array)
        }.toString()
    }

    fun parseSubmitResponse(body: String) {
        val root = JsonParser.parseString(body).asJsonObject
        if (root.has("errors") && root.get("errors").isJsonArray && root.getAsJsonArray("errors").size() > 0) {
            error("Report rejected")
        }
        require(root.has("createAbuseReport")) { "Missing createAbuseReport" }
    }

    fun demoPrompt() = ReportPrompt(
        confirmationTitle = "Спасибо, жалоба отправлена.",
        confirmationSubtitle = null,
        questions = listOf(
            ReportQuestion(
                key = "report_parent_category",
                questionType = "SingleSelect",
                title = "Почему вы хотите пожаловаться на эту тренировку?",
                subtitle = null,
                choices = listOf(
                    ReportChoice(
                        key = "Questionable",
                        text = "Сомнительные данные тренировки",
                        nextQuestion = ReportQuestion(
                            key = "report_category",
                            questionType = "SingleSelect",
                            title = "Уточните тип проблемы",
                            choices = listOf(
                                ReportChoice("ActivityInVehicle", "Тренировка записана в транспорте"),
                                ReportChoice("WrongActivityType", "Неверный вид спорта"),
                                ReportChoice("BadGpsData", "Ошибки GPS-трека")
                            )
                        )
                    ),
                    ReportChoice("HateSpeech", "Оскорбительный контент"),
                    ReportChoice("FalseInformation", "Ложная информация")
                )
            )
        )
    )
}
