package dev.stride.reader

import com.google.gson.JsonParser
import dev.stride.reader.activity.ActivityReportParser
import dev.stride.reader.activity.ReportAnswer
import org.junit.Assert.*
import org.junit.Test

class ActivityReportTest {
    @Test fun questionsBodyAndTreeParseStripHtmlAndKeepNestedChoices() {
        val req = JsonParser.parseString(ActivityReportParser.buildQuestionsBody("123456")).asJsonObject
        assertEquals(123456L, req["entityId"].asLong)
        assertEquals("Activity", req["entityType"].asString)

        val prompt = ActivityReportParser.parseQuestions(
            """
            {
              "reportQuestions": {
                "confirmationTitle": "Thanks for helping",
                "confirmationSubtitle": {"text": "Your report is <b>anonymous</b>.", "renderHTML": true},
                "questions": [
                  {
                    "key": "report_parent_category",
                    "questionType": "SingleSelect",
                    "title": "Why are you reporting this activity?",
                    "subtitle": null,
                    "choices": [
                      {
                        "key": "Questionable",
                        "text": "Questionable activity data",
                        "description": null,
                        "nextQuestion": {
                          "key": "report_category",
                          "questionType": "SingleSelect",
                          "title": "What type of content is it?",
                          "subtitle": {"text": "Choose <a href=\"https://example.org\">one</a>.", "renderHTML": true},
                          "choices": [
                            {"key": "BadGpsData", "text": "Bad GPS data", "description": "Inaccurate <i>GPS</i>.", "nextQuestion": null}
                          ]
                        }
                      },
                      {"key": "HateSpeech", "text": "Hateful content", "description": "See <a href=\"https://example.org\">Policy</a>.", "nextQuestion": null}
                    ]
                  }
                ]
              }
            }
            """.trimIndent()
        )

        assertEquals("Thanks for helping", prompt.confirmationTitle)
        assertEquals("Your report is anonymous.", prompt.confirmationSubtitle)
        val root = prompt.questions.single()
        assertEquals("report_parent_category", root.key)
        assertEquals(2, root.choices.size)
        val nested = root.choices[0].nextQuestion!!
        assertEquals("report_category", nested.key)
        assertEquals("Choose one.", nested.subtitle)
        assertEquals("Inaccurate GPS.", nested.choices.single().description)
        assertEquals("See Policy.", root.choices[1].description)
        assertNull(root.choices[1].nextQuestion)
    }

    @Test fun submitBodyAndResponseValidation() {
        val payload = ActivityReportParser.buildSubmitBody(
            "789",
            listOf(
                ReportAnswer("report_parent_category", "Questionable"),
                ReportAnswer("report_category", "BadGpsData")
            )
        )
        val json = JsonParser.parseString(payload).asJsonObject
        assertEquals(789L, json["reportableId"].asLong)
        assertEquals("Activity", json["reportableType"].asString)
        val answers = json.getAsJsonArray("questionResponses")
        assertEquals(2, answers.size())
        assertEquals("BadGpsData", answers[1].asJsonObject["choiceKey"].asString)

        ActivityReportParser.parseSubmitResponse("""{"createAbuseReport":{"createAbuseReport":{}}}""")
        assertThrows(IllegalStateException::class.java) {
            ActivityReportParser.parseSubmitResponse("""{"errors":[{"message":"failed"}]}""")
        }
    }
}
