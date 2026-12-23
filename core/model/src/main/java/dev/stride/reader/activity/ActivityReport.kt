package dev.stride.reader.activity

import dev.stride.reader.array
import dev.stride.reader.asObj
import dev.stride.reader.field
import dev.stride.reader.ModelText
import dev.stride.reader.localized
import dev.stride.reader.obj
import dev.stride.reader.StravaIds
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import dev.stride.reader.plainDescription

data class ReportChoice(
    val key: String,
    val text: String,
    val subtext: String? = null,
    val description: String? = null,
    val nextQuestion: ReportQuestion? = null
)

data class ReportQuestion(
    val key: String,
    val questionType: String,
    val title: String,
    val subtitle: String? = null,
    val choices: List<ReportChoice>
)

data class ReportPrompt(
    val confirmationTitle: String,
    val confirmationSubtitle: String?,
    val questions: List<ReportQuestion>
)

data class ReportAnswer(val questionKey: String, val choiceKey: String)

object ActivityReportParser {
    private val numericId = StravaIds.pattern

    private fun textBlock(element: JsonElement?): String? {
        val raw = when {
            element == null || element.isJsonNull -> return null
            element.isJsonPrimitive -> element.asString
            element.isJsonObject -> element.asJsonObject.field("text") ?: return null
            else -> return null
        }.trim()
        return raw.takeIf { it.isNotEmpty() }?.let(::plainDescription)?.takeIf { it.isNotEmpty() }
    }

    private fun parseQuestion(obj: JsonObject): ReportQuestion? {
        val key = obj.field("key") ?: return null
        val title = obj.field("title") ?: return null
        val questionType = obj.field("questionType") ?: "SingleSelect"
        val subtitle = textBlock(obj.get("subtitle"))
        val choices = obj.array("choices")?.mapNotNull { el ->
            val c = el.asObj ?: return@mapNotNull null
            val cKey = c.field("key") ?: return@mapNotNull null
            val cText = c.field("text") ?: return@mapNotNull null
            val next = c.obj("nextQuestion")?.let(::parseQuestion)
            ReportChoice(
                key = cKey,
                text = cText,
                subtext = c.field("subtext"),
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
        val questions = report.array("questions")?.mapNotNull { el ->
            el.asObj?.let(::parseQuestion)
        }.orEmpty()
        require(questions.isNotEmpty()) { "Empty report questions" }
        val confirmationTitle = report.field("confirmationTitle") ?: localized(ModelText.REPORT_SENT)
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
        confirmationTitle = localized(ModelText.REPORT_THANKS),
        confirmationSubtitle = null,
        questions = listOf(
            ReportQuestion(
                key = "report_parent_category",
                questionType = "SingleSelect",
                title = localized(ModelText.REPORT_REASON),
                subtitle = null,
                choices = listOf(
                    ReportChoice(
                        key = "Questionable",
                        text = localized(ModelText.REPORT_SUSPICIOUS),
                        nextQuestion = ReportQuestion(
                            key = "report_category",
                            questionType = "SingleSelect",
                            title = localized(ModelText.REPORT_CLARIFY),
                            choices = listOf(
                                ReportChoice("ActivityInVehicle", localized(ModelText.REPORT_IN_VEHICLE)),
                                ReportChoice("WrongActivityType", localized(ModelText.REPORT_WRONG_SPORT)),
                                ReportChoice("BadGpsData", localized(ModelText.REPORT_GPS_ERRORS))
                            )
                        )
                    ),
                    ReportChoice("HateSpeech", localized(ModelText.REPORT_OFFENSIVE)),
                    ReportChoice("FalseInformation", localized(ModelText.REPORT_FALSE_INFORMATION))
                )
            )
        )
    )
}
