package dev.stride.reader

import dev.stride.reader.activity.ManualWorkoutDraft
import dev.stride.reader.activity.ManualWorkoutException
import dev.stride.reader.activity.ManualWorkoutParser
import dev.stride.reader.workout.parseDistanceKm
import dev.stride.reader.workout.sanitizeDecimalInput
import okhttp3.FormBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalTime

class ManualWorkoutTest {
    private fun FormBody.toMap(): Map<String, String> =
        (0 until size).associate { i -> name(i) to value(i) }

    @Test
    fun parsesRailsManualFormAndBuildsSubmissionBody() {
        val html = """
            <html>
              <head><meta name="csrf-token" content="meta_csrf" /></head>
              <body>
                <form action="/activities" method="post">
                  <input type="hidden" name="utf8" value="✓" />
                  <input type="hidden" name="authenticity_token" value="form_tok_987" />
                  <input type="text" name="activity[distance]" value="" />
                  <select name="activity[distance_unit]">
                    <option value="miles">mi</option>
                    <option value="kilometers" selected="selected">km</option>
                  </select>
                  <input type="text" name="activity[elapsed_time_hours]" value="0" />
                  <input type="text" name="activity[elapsed_time_minutes]" value="00" />
                  <input type="text" name="activity[elapsed_time_seconds]" value="00" />
                  <select name="activity[sport_type]">
                    <option value="Ride">Ride</option>
                    <option value="Run" selected="selected">Run</option>
                    <option value="Walk">Walk</option>
                  </select>
                  <input type="text" name="activity[start_date]" value="12/21/2026" />
                  <input type="text" name="activity[start_time_of_day]" value="08:00 AM" />
                  <input type="text" name="activity[name]" value="" />
                  <textarea name="activity[description]"></textarea>
                  <input type="hidden" name="activity[trainer]" value="0" />
                  <select name="activity[visibility]">
                    <option value="everyone" selected="selected">Everyone</option>
                    <option value="only_me">Only Me</option>
                  </select>
                </form>
              </body>
            </html>
        """.trimIndent()

        val form = ManualWorkoutParser.parseForm(html)
        assertEquals("/activities", form.actionPath)
        assertEquals("form_tok_987", form.csrfToken)
        assertEquals(listOf("Ride", "Run", "Walk"), form.sports)
        assertEquals("kilometers", form.distanceUnitValue)
        assertEquals("MM/dd/yyyy", form.datePattern)
        assertTrue(form.timeUse12Hour)
        assertTrue(form.useSplitDurationFields)
        assertEquals(listOf("everyone", "only_me"), form.audiences)
        val privateForm = form.copy(defaultVisibility = "only_me")
        assertEquals("only_me", privateForm.visibilityFor(null))
        assertEquals("everyone", privateForm.visibilityFor("everyone"))
        val fromSettings = form.copy(accountVisibility = "only_me")
        assertEquals("only_me", fromSettings.visibilityFor(null))
        assertEquals("everyone", fromSettings.visibilityFor("everyone"))
        assertEquals(form.defaultVisibility, form.copy(accountVisibility = "unsupported").visibilityFor(null))

        val draft = ManualWorkoutDraft(
            title = "",
            sport = "Run",
            date = LocalDate.of(2026, 12, 21),
            time = LocalTime.of(18, 45),
            hours = 0,
            minutes = 75,
            seconds = 5,
            distanceKm = 12.5,
            description = "Evening run",
            visibility = "only_me"
        )
        val params = form.buildBody(draft).toMap()
        assertEquals("✓", params["utf8"])
        assertEquals("0", params["activity[trainer]"])
        assertEquals("form_tok_987", params["authenticity_token"])
        assertEquals("Пробежка", params["activity[name]"])
        assertEquals("Run", params["activity[sport_type]"])
        assertEquals("12.5", params["activity[distance]"])
        assertEquals("kilometers", params["activity[distance_unit]"])
        assertEquals("1", params["activity[elapsed_time_hours]"])
        assertEquals("15", params["activity[elapsed_time_minutes]"])
        assertEquals("5", params["activity[elapsed_time_seconds]"])
        assertEquals("12/21/2026", params["activity[start_date]"])
        assertEquals("06:45 PM", params["activity[start_time_of_day]"])
        assertEquals("Evening run", params["activity[description]"])
        assertEquals("only_me", params["activity[visibility]"])
    }

    @Test
    fun adaptsToIsoDate24hTimeMetersAndSingleElapsedField() {
        val html = """
            <html><body>
              <form action="/activities" method="post">
                <input type="hidden" name="authenticity_token" value="tok_iso" />
                <input type="text" name="activity[distance]" />
                <select name="activity[distance_unit]">
                  <option value="meters">m</option>
                </select>
                <input type="hidden" name="activity[elapsed_time]" />
                <select name="activity[type]">
                  <option value="Ride">Ride</option>
                </select>
                <input type="date" name="activity[start_date]" />
                <input type="text" name="activity[start_time_of_day]" value="14:30" />
                <input type="text" name="activity[name]" />
              </form>
            </body></html>
        """.trimIndent()

        val form = ManualWorkoutParser.parseForm(html)
        assertEquals("yyyy-MM-dd", form.datePattern)
        assertFalse(form.timeUse12Hour)
        assertFalse(form.useSplitDurationFields)
        assertEquals("activity[type]", form.sportFieldName)
        assertEquals("meters", form.distanceUnitValue)

        val params = form.buildBody(
            ManualWorkoutDraft(
                title = "Вечерний заезд",
                sport = "Ride",
                date = LocalDate.of(2026, 12, 21),
                time = LocalTime.of(19, 5),
                hours = 1,
                minutes = 20,
                seconds = 0,
                distanceKm = 32.45
            )
        ).toMap()

        assertEquals("2026-12-21", params["activity[start_date]"])
        assertEquals("19:05", params["activity[start_time_of_day]"])
        assertEquals("4800", params["activity[elapsed_time]"])
        assertEquals("32450", params["activity[distance]"])
        assertEquals("meters", params["activity[distance_unit]"])
        assertEquals("Вечерний заезд", params["activity[name]"])
    }

    @Test
    fun parsesCurrentStravaDropDownFormWithIsoDateAnd12hTime() {
        val html = """
            <html>
              <body>
                <form accept-charset="UTF-8" action="/activities" class="activity-ride" id="new_activity" method="post">
                  <input name="utf8" type="hidden" value="✓" />
                  <input name="authenticity_token" type="hidden" value="form_tok_modern" />
                  <input id="after_create_path" name="after_create_path" type="hidden" />
                  <input id="activity_distance" name="activity[distance]" type="number" />
                  <div class="drop-down-menu" id="distance-unit-dd">
                    <input id="activity_distance_unit" name="activity[distance_unit]" type="hidden" value="km" />
                    <ul class="options">
                      <li data-value="km" selected=""><a>kilometers</a></li>
                      <li data-value="m"><a>meters</a></li>
                      <li data-value="mi"><a>miles</a></li>
                      <li data-value="yd"><a>yards</a></li>
                    </ul>
                  </div>
                  <input id="activity_elapsed_time_hours" name="activity[elapsed_time_hours]" type="number" value="01" />
                  <input id="activity_elapsed_time_minutes" name="activity[elapsed_time_minutes]" type="number" value="00" />
                  <input id="activity_elapsed_time_seconds" name="activity[elapsed_time_seconds]" type="number" value="00" />
                  <input id="activity_elev_gain" name="activity[elev_gain]" type="number" />
                  <input id="activity_elevation_unit" name="activity[elevation_unit]" type="hidden" value="m" />
                  <div class="drop-down-menu" id="activity-type-dd">
                    <input id="activity_sport_type" name="activity[sport_type]" type="hidden" value="Ride" />
                    <ul class="options">
                      <li data-value="Run"><a>Run</a></li>
                      <li data-value="Ride"><a>Ride</a></li>
                      <li data-value="GravelRide"><a>Gravel Ride</a></li>
                      <li data-value="Workout"><a>Workout</a></li>
                    </ul>
                  </div>
                  <input id="activity_start_date_iso_8601" name="activity[start_date_iso_8601]" type="hidden" />
                  <input id="activity_start_date" name="activity[start_date]" type="text" value="2026-12-18" />
                  <label for="activity_start_time_of_day">Time <span class="small time-format">HH:MM (AM/PM)</span></label>
                  <input id="activity_start_time_of_day" name="activity[start_time_of_day]" type="time" value="08:00" />
                  <input id="activity_name" name="activity[name]" type="text" />
                  <div data-react-class="ActivityDescriptionEdit" data-react-props='{"inputName":"activity[description]"}'></div>
                  <div data-react-class="ActivityTagInput" data-react-props='{"sportType":"Ride"}'></div>
                  <input id="activity_bike_id" name="activity[bike_id]" type="hidden" value="1001" />
                  <input id="activity_athlete_gear_id" name="activity[athlete_gear_id]" type="hidden" value="2002" />
                  <textarea id="activity_private_note" name="activity[private_note]"></textarea>
                  <div data-react-class="PerceivedExertionInput" data-react-props='{"inputName":"activity[perceived_exertion]"}'></div>
                  <div data-react-class="VisibilitySetting" data-react-props='{"name":"activity[visibility]","selectedValue":"everyone","options":[{"value":"everyone"},{"value":"followers_only"},{"value":"only_me"}]}'></div>
                  <input type="hidden" name="activity[stats_visibility][start_time]" value="everyone" />
                  <input type="checkbox" name="activity[stats_visibility][start_time]" value="only_me" />
                </form>
              </body>
            </html>
        """.trimIndent()

        val form = ManualWorkoutParser.parseForm(html)
        assertEquals(listOf("Run", "Ride", "GravelRide", "Workout"), form.sports)
        assertEquals("Gravel Ride", form.sportLabels["GravelRide"])
        assertEquals("km", form.distanceUnitValue)
        assertEquals("MM/dd/yyyy", form.datePattern)
        assertEquals("activity[start_date_iso_8601]", form.startDateIsoFieldName)
        assertTrue(form.timeUse12Hour)
        assertEquals(listOf("everyone", "followers_only", "only_me"), form.audiences)

        val params = form.buildBody(
            ManualWorkoutDraft(
                title = "Evening Ride",
                sport = "Ride",
                date = LocalDate.of(2026, 6, 1),
                time = LocalTime.of(18, 20),
                hours = 1,
                minutes = 0,
                seconds = 0,
                distanceKm = 10.0,
                description = "test",
                visibility = "everyone"
            )
        ).toMap()

        assertEquals("2026-06-01T00:00:00.000Z", params["activity[start_date_iso_8601]"])
        assertEquals("06/01/2026", params["activity[start_date]"])
        assertEquals("6:20 PM", params["activity[start_time_of_day]"])
        assertEquals("Ride", params["activity[sport_type]"])
        assertEquals("10", params["activity[distance]"])
        assertEquals("km", params["activity[distance_unit]"])
        assertEquals("", params["activity[tags][]"])
        assertEquals("0", params["activity[trainer]"])
        assertEquals("", params["activity[private_note]"])
        assertEquals("", params["activity[perceived_exertion]"])
        assertEquals("1001", params["activity[bike_id]"])
        assertEquals("2002", params["activity[athlete_gear_id]"])
        assertEquals("everyone", params["activity[stats_visibility][start_time]"])
    }

    @Test
    fun extractsRedirectIdAndFormValidationErrors() {
        assertEquals("1234567890", ManualWorkoutParser.parseRedirectActivityId("/activities/1234567890"))
        assertEquals("987654321", ManualWorkoutParser.parseRedirectActivityId("https://www.strava.com/activities/987654321?new=true"))
        assertNull(ManualWorkoutParser.parseRedirectActivityId("/upload/manual"))

        val errorHtml = """
            <html><body>
              <div class="error_explanation">
                <ul>
                  <li>Distance can't be blank</li>
                  <li>Elapsed time must be greater than 0</li>
                </ul>
              </div>
            </body></html>
        """.trimIndent()
        assertEquals(
            "Distance can't be blank; Elapsed time must be greater than 0",
            ManualWorkoutParser.parseFormError(errorHtml)
        )
    }

    @Test(expected = ManualWorkoutException::class)
    fun failsWhenManualFormIsMissing() {
        ManualWorkoutParser.parseForm("<html><body><p>Not a form</p></body></html>")
    }

    @Test
    fun sanitizesAndParsesDecimalDistanceInput() {
        assertEquals("12.5", sanitizeDecimalInput("12,5abc"))
        assertEquals("5.25", sanitizeDecimalInput("5.2.5"))
        assertEquals(12.5, parseDistanceKm(" 12,5 ") ?: -1.0, 0.001)
        assertEquals(0.0, parseDistanceKm("0") ?: -1.0, 0.001)
        assertNull(parseDistanceKm(""))
        assertNull(parseDistanceKm("."))
    }
}
