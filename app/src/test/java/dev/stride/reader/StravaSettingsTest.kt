package dev.stride.reader

import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StravaSettingsTest {
    @Test
    fun parsesProfileTemplateAndJsAttributes() {
        val html = """
            <html>
              <head>
                <meta name="csrf-token" content="csrf-profile-1" />
              </head>
              <body>
                <script id="my-profile-template" type="text/template">
                  <form class="edit_athlete" action="/athletes/100001" method="post">
                    <input name="authenticity_token" type="hidden" value="form-tok-2">
                    <div data-react-class="AvatarWrapper" data-react-props="{&quot;src&quot;:&quot;https://dgalywyr863hv.cloudfront.net/pictures/athletes/100001/1/large.jpg&quot;}"></div>
                  </form>
                </script>
                <script>
                  var athlete = new Strava.Athletes.Athlete("/athletes/100001", 100001);
                  var weight = parseFloat("72.5");
                  var athleteAttributes = {
                    firstname: "Alex",
                    lastname: "Runner",
                    'dateofbirth(1i)': "1990",
                    'dateofbirth(2i)': "5",
                    'dateofbirth(3i)': "14",
                    city: "Sample City",
                    state: "Sample Region",
                    country: "Freedonia",
                    zone: "Europe/Berlin",
                    is_updating_zone: false,
                    username: "alex_run",
                    description: "",
                    weight: convertedWeight,
                    primary_club_id: null
                  };
                  athleteAttributes['gender'] = "man";
                  var my_profile_view = new Strava.Settings.MyProfileView(
                    settings_controller,
                    renderer_factory,
                    {label: "kg", range: weight_range},
                    controlled_fields
                  );
                </script>
              </body>
            </html>
        """.trimIndent()

        val parsed = StravaSettingsParser.parseProfile(html)
        assertEquals("100001", parsed.athleteId)
        assertEquals("csrf-profile-1", parsed.csrfToken)
        assertEquals("form-tok-2", parsed.formToken)
        assertEquals("https://dgalywyr863hv.cloudfront.net/pictures/athletes/100001/1/large.jpg", parsed.avatarUrl)
        assertEquals("Alex", parsed.firstName)
        assertEquals("Runner", parsed.lastName)
        assertEquals("1990", parsed.birthYear)
        assertEquals("5", parsed.birthMonth)
        assertEquals("14", parsed.birthDay)
        assertEquals("man", parsed.gender)
        assertEquals("Sample City", parsed.city)
        assertEquals("Sample Region", parsed.state)
        assertEquals("Freedonia", parsed.country)
        assertEquals("Sample City, Sample Region, Freedonia", parsed.locationDisplay)
        assertEquals("Europe/Berlin", parsed.timezone)
        assertFalse(parsed.isUpdatingZone)
        assertEquals("72.5", parsed.weight)
        assertEquals("kg", parsed.weightLabel)
        assertEquals("alex_run", parsed.username)
    }

    @Test
    fun convertsImperialWeightWhenLabelIsLbs() {
        val html = """
            <html>
              <head><meta name="csrf-token" content="csrf-1" /></head>
              <body>
                <script>
                  var athlete = new Strava.Athletes.Athlete("/athletes/100002", 100002);
                  var weight = parseFloat("70.0");
                  var athleteAttributes = { firstname: "Sam", lastname: "Trail", username: "sam" };
                  athleteAttributes['gender'] = "unset";
                  var v = new Strava.Settings.MyProfileView(c, f, {label: "lbs", range: weight_range}, cf);
                </script>
              </body>
            </html>
        """.trimIndent()

        val parsed = StravaSettingsParser.parseProfile(html)
        assertEquals("100002", parsed.athleteId)
        assertEquals("lbs", parsed.weightLabel)
        assertEquals("154.3", parsed.weight)
        assertEquals("", parsed.gender)
        assertEquals(55.1, parsed.weightMin, 0.01)
    }

    @Test
    fun parsesDisplayPreferences() {
        val html = """
            <html>
              <head><meta name="csrf-token" content="csrf-disp" /></head>
              <body>
                <script>
                  options.measurement_preference = "feet";
                  options.temperature_show_metric = false;
                  options.date_preference = "%m/%d/%Y";
                  options.view_preference = "all";
                  options.athlete_type = 1;
                  options.default_photo_enabled = true;
                  options.prioritize_recent_activities_feed = false;
                </script>
              </body>
            </html>
        """.trimIndent()

        val parsed = StravaSettingsParser.parseDisplay(html)
        assertEquals("csrf-disp", parsed.csrfToken)
        assertEquals("feet", parsed.measurementPreference)
        assertFalse(parsed.temperatureShowMetric)
        assertEquals(1, parsed.athleteType)
        assertFalse(parsed.prioritizeRecentFeed)
    }

    @Test
    fun parsesEmailNotificationGroupsAndNewsletter() {
        val html = """
            <html>
              <head><meta name="csrf-token" content="csrf-mail" /></head>
              <body>
                <div id="my-email-preferences">
                  <div class="section setting-group setting-row">
                    <div class="setting-label"><h5>Social Emails</h5></div>
                    <div class="setting-value">
                      <ul class="setting-options">
                        <li><label><input type="checkbox" name="receive_kudos_emails" id="receive_kudos_emails" value="1" /><span>When someone kudos one of my activities</span></label></li>
                        <li><label><input type="checkbox" name="email_send_follower_notices" id="email_send_follower_notices" value="1" checked="checked" /><span>When someone follows me</span></label></li>
                      </ul>
                    </div>
                  </div>
                  <div class="section setting-group setting-row">
                    <div class="setting-label"><h5>Email Newsletter</h5></div>
                    <div class="setting-value">
                      <ul class="setting-options">
                        <li><label><input type="radio" name="receive_newsletter" id="receive_newsletter_on" value="true" checked="checked" /><span>On</span></label></li>
                        <li><label><input type="radio" name="receive_newsletter" id="receive_newsletter_off" value="false" /><span>Off</span></label></li>
                      </ul>
                    </div>
                  </div>
                </div>
              </body>
            </html>
        """.trimIndent()

        val parsed = StravaSettingsParser.parseEmail(html)
        assertEquals("csrf-mail", parsed.csrfToken)
        assertEquals(2, parsed.groups.size)
        assertEquals("Социальные уведомления", parsed.groups[0].title)
        assertEquals(2, parsed.groups[0].items.size)
        assertFalse(parsed.groups[0].items[0].checked)
        assertTrue(parsed.groups[0].items[1].checked)
        assertEquals("receive_newsletter", parsed.groups[1].items[0].key)
        assertTrue(parsed.groups[1].items[0].isNewsletter)
        assertTrue(parsed.groups[1].items[0].checked)
    }

    @Test
    fun parsesMapSearchSuggestionsAndPictureCropForm() {
        val searchJson = """
            {
              "entries": [
                {
                  "id": "1",
                  "title": "Sample Town",
                  "location_text": "Sample Town, Sample Region, Freedonia",
                  "location": {"lat": 10.5, "lng": 20.25},
                  "locality_details": {"city": "Sample Town", "region": "Sample Region", "country": "Freedonia"}
                }
              ]
            }
        """.trimIndent()
        val suggestions = StravaSettingsParser.parseMapSearchList(searchJson)
        assertEquals(1, suggestions.size)
        assertEquals("Sample Town", suggestions[0].city)
        assertEquals("Sample Region", suggestions[0].state)
        assertEquals("Freedonia", suggestions[0].country)
        assertEquals(10.5, suggestions[0].lat, 0.001)
        assertEquals(20.25, suggestions[0].lng, 0.001)

        val cropHtml = """
            <form class="edit_picture" action="/pictures/9988" method="post">
              <input name="authenticity_token" value="crop-tok" />
              <input name="from" value="new_settings" />
              <img class="cropper" src="/pictures/9988.jpg" />
            </form>
        """.trimIndent()
        val crop = StravaSettingsParser.parsePictureEdit(cropHtml, "https://www.strava.com/pictures/9988/edit?from=new_settings")
        assertEquals("/pictures/9988", crop.actionPath)
        assertEquals("crop-tok", crop.authenticityToken)
        assertEquals("new_settings", crop.from)
        assertEquals("https://www.strava.com/pictures/9988.jpg", crop.imageUrl)
    }

    @Test
    fun buildsAthleteJsonAndExtractsValidationError() {
        val body = StravaSettingsParser.buildUpdateAthleteBody(
            mapOf("measurement_preference" to "meters", "temperature_show_metric" to true, "athlete_type" to 0)
        )
        val obj = JsonParser.parseString(body).asJsonObject.getAsJsonObject("athlete")
        assertEquals("meters", obj["measurement_preference"].asString)
        assertTrue(obj["temperature_show_metric"].asBoolean)
        assertEquals(0, obj["athlete_type"].asInt)

        assertEquals(
            "has already been taken",
            StravaSettingsParser.parseErrorMessage("""{"messages":{"athlete[username]":["has already been taken"]}}""")
        )
        assertNull(StravaSettingsParser.parseErrorMessage("not json"))
    }
}
