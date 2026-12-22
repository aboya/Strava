package dev.stride.reader

import androidx.compose.ui.unit.IntSize
import com.google.gson.Gson
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.time.ZoneOffset

class ProbesTest {
    @Test fun layoutReportsSectionTimingsWithoutPrivateData() = runBlocking {
        val item = Workout("7", "private", "private", "Бег", "", listOf(Metric("Дистанция", "5 км")), 0, 0,
            gear = "private", description = "private")
        val data = layoutProbe(item, object : DetailRequests {
            override suspend fun details(item: Workout) = ActivityPage(item, false, hasRoute = true)
            override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean) = sampleProfile()
            override suspend fun lapData(details: ActivityPage) = error("unexpected")
            override suspend fun route(item: Workout, headers: StreamHeaders?) = throw java.io.IOException("private")
            override suspend fun bestEfforts(details: ActivityPage) = listOf(ResultRow("private", "private"))
        })
        assertEquals(3, (data["initialCells"] as List<*>).size)
        assertEquals(data["initialCells"], data["loadedCells"])
        assertEquals(260, data["routeDp"])
        val rows = Gson().toJsonTree(data["requests"]).asJsonArray.map { it.asJsonObject }
        assertEquals(setOf("page", "streams", "route", "best"), rows.map { it["name"].asString }.toSet())
        assertTrue(rows.all { it["endMs"].asLong >= it["startMs"].asLong })
        assertEquals("Ошибка сети", rows.single { it["name"].asString == "route" }["error"].asString)
        assertEquals(true, data["profileReady"])
        assertEquals(false, data["routeReady"])
        assertEquals(1, data["bestCount"])
        assertFalse(Gson().toJson(data).contains("private"))
    }

    @Test fun chartsReportBarsPerViewWithoutPrivateData() = runBlocking {
        val item = Workout("7", "private", "private", "Велосипед", "", emptyList(), 0, 0, description = "private")
        val profile = sampleProfile()!!
        val data = chartsProbe(item, 1, object : DetailRequests {
            override suspend fun details(item: Workout) = ActivityPage(item, false, showLaps = true)
            override suspend fun profile(item: Workout, headers: StreamHeaders?, keepStreams: Boolean) = profile
            override suspend fun lapData(details: ActivityPage) =
                """[{"start_index":0,"end_index":250,"distance":4965,"moving_time":1100},
                   {"start_index":251,"end_index":500,"distance":4965,"moving_time":1000}]"""
            override suspend fun route(item: Workout, headers: StreamHeaders?) = error("unexpected")
            override suspend fun bestEfforts(details: ActivityPage) = error("unexpected")
        })
        val charts = Gson().toJsonTree(data["charts"]).asJsonObject
        // A ride has no pace chart.
        assertEquals(setOf("heart", "power"), charts.keySet())
        val laps = charts["heart"].asJsonObject["laps"].asJsonObject
        assertEquals(2, laps["total"].asInt)
        assertEquals(4965.0, laps["bars"].asJsonArray.single().asJsonObject["start"].asDouble, 1.0)
        assertEquals(10, charts["power"].asJsonObject["kilometers"].asJsonObject["total"].asInt)
        val curves = Gson().toJsonTree(data["curves"]).asJsonObject
        assertEquals(setOf("heart", "power"), curves.keySet())
        val powerTime = curves["power"].asJsonObject["time"].asJsonObject["high"].asJsonObject
        assertEquals(listOf("pace", "heart"), powerTime["backdrops"].asJsonArray.map { it.asString })
        assertTrue(powerTime["efforts"].asJsonArray.last().asJsonObject["heart"].asDouble > 0)
        assertEquals(listOf("power", "pace"),
            curves["heart"].asJsonObject["time"].asJsonObject["low"].asJsonObject["backdrops"].asJsonArray.map { it.asString })
        assertEquals(2, data["laps"])
        assertFalse(Gson().toJson(data).contains("private"))
        val unknown = mapOf("cmd" to "charts", "id" to "7", "sports" to "swim")
        assertEquals("sports", assertThrows(BadProbe::class.java) { runBlocking { probe(unknown::get) } }.field)
    }

    @Test fun weeklyFiltersRejectUnknownGroups() {
        val request = mapOf("cmd" to "week", "sports" to "run,unknown")
        val error = assertThrows(BadProbe::class.java) { runBlocking { probe(request::get) } }
        assertEquals("sports", error.field)
    }

    @Test fun weekReportIncludesStreakSummaryAndSevenDays() {
        val window = WeekWindow(java.time.ZonedDateTime.parse("2026-12-18T14:55:00+02:00"))
        val start = window.start.epochSecond + 3600
        val history = WeekHistory(window.now.toInstant().toEpochMilli(), window.previous.epochSecond, listOf(
            TrainingStat("10", "Run", start, start, 3600L, 10000.0, false)
        ))
        val feed = Feed(
            listOf(
                Workout("20", "Вы", "Пятница", "Бег", "", emptyList(), 0, 0, mine = true,
                    position = Position(start + 4 * 86400, null)),
                Workout("10", "Вы", "Понедельник", "Бег", "", emptyList(), 0, 0, mine = true,
                    position = Position(start, null))
            ),
            next = null,
            athlete = "17",
            athleteStats = AthleteStats(726, false, 500)
        )
        val report = weekReport(window, history, emptySet(), 0, feed.athleteStats, feed, 1)
        val streak = Gson().toJsonTree(report["streak"]).asJsonObject
        assertEquals(726, streak["weeks"].asInt)
        assertEquals(true, streak["active"].asBoolean)
        assertEquals("Недель", streak["label"].asString)
        assertEquals(true, streak["covers7Days"].asBoolean)
        assertEquals(1, streak["feedPages"].asInt)
        val days = streak["days"].asJsonArray
        assertEquals(7, days.size())
        assertEquals("run", days[0].asJsonObject["icon"].asString)
        assertEquals(1, days[0].asJsonObject["feedIndex"].asInt)
        assertEquals(true, days[5].asJsonObject["future"].asBoolean)
        assertEquals(19, days[5].asJsonObject["day"].asInt)
        assertNull(days[5].asJsonObject["feedIndex"])
    }

    @Test fun invalidRequestsFailBeforeLoadingData() {
        fun check(field: String, vararg args: Pair<String, String>) {
            val request = mapOf("cmd" to "flyby", "id" to "1", *args)
            val error = assertThrows(BadProbe::class.java) { runBlocking { probe(request::get) } }
            assertEquals(field, error.field)
        }
        check("id", "id" to "1/2")
        check("peer", "time" to "01:02:03")
        check("time", "peer" to "2", "time" to "24:00:00")
        check("offset", "offset" to "-1")
        check("cmd", "cmd" to "unknown")
        check("viewport", "cmd" to "labels", "time" to "01:02:03", "viewport" to "0x700")
    }

    @Test fun activityReportOnlyContainsDiagnosticFields() {
        val w = Workout("1", "private", "private", "Run", "", listOf(Metric("distance", "2 km")), 3, 5,
            description = "private", avatar = "private", gear = "private", device = "private")
        val data = activityReport(ActivityPage(w, true, streams = StreamHeaders("private")))
        assertEquals(3, data["kudos"])
        assertEquals(true, data["hasDevice"])
        assertEquals(w.metrics, data["metrics"])
        assertEquals(HttpTransport.timeoutSeconds, data["timeoutSeconds"])
        assertFalse(Gson().toJson(data).contains("private"))
    }

    @Test fun matchedReportExcludesPrivateTitlesAndReportsMatchedRuns() {
        val html = """<html><script>
            pageView.isPremium(true).similarActivitiesData({
              "summary":{"effort_count":2,"average_speed":3.0,"min_average_speed":2.8,"max_average_speed":3.2},
              "trend":{"direction":1,"speeds":[2.8,3.2],"current_activity_index":1},
              "efforts":[
                {"activity_id":102,"activity_name":"private run","start_date_local":1797571830,"moving_time":3837,"average_speed":3.2,"trend_speed":3.1,"activity_values":{"values":{"relative_effort":13}}},
                {"activity_id":101,"activity_name":"private older","start_date_local":1796965041,"moving_time":3982,"average_speed":2.8,"trend_speed":2.9,"activity_values":{"values":{"relative_effort":15}}}
              ]
            });
        </script></html>"""
        val data = matchedReport(html)
        assertEquals(true, data["isPremium"])
        assertEquals(true, data["hasData"])
        assertEquals(2, data["count"])
        assertEquals(1, data["trendDirection"])
        assertEquals(HttpTransport.timeoutSeconds, data["timeoutSeconds"])
        assertFalse(Gson().toJson(data).contains("private"))
    }

    @Test fun streamPagesPreserveSampleAlignmentAndExcludeUnknownFields() {
        val input = """{"time":[${(0..201).joinToString()}],"latlng":[[1,2]],"watts":[4,null,"private",8]}"""
        val first = streamPage(input, 0)["samples"] as Map<*, *>
        assertEquals(200, (first["time"] as List<*>).size)
        assertFalse(first.containsKey("latlng"))
        assertEquals("[4,null,null,8]", Gson().toJson(first["watts"]))
        val second = streamPage(input, 200)["samples"] as Map<*, *>
        assertEquals("[200,201]", Gson().toJson(second["time"]))
    }

    private fun track(lag: Int, reverse: Boolean = false): FlybyTrack {
        val stamps = listOf(86390.0, 86400.0, 86410.0, 86420.0)
        val points = stamps.indices.map { i ->
            MapPoint(.5 + (if (reverse) -i else i) * .000001, .5, i)
        }
        val times = stamps.map { it + lag }
        return FlybyTrack(Route(listOf(points)), times, stamps.zip(times, ::FlybyMatch))
    }

    @Test fun labelReportMeasuresVisibleGapsInDpAndKeepsMissingTracksSeparate() {
        val rows = flybyLabelRows(listOf(track(0), track(90), track(2)), 86405.0, 400, 700, 2f) {
            IntSize(88, 40)
        }
        assertEquals(0, rows[0]["aheadSeconds"])
        assertEquals(1.0, rows[0]["gapDp"])
        assertEquals(mapOf("status" to "missing"), rows[1])
        assertEquals(-2, rows[2]["aheadSeconds"])
        assertEquals(1.0, rows[2]["gapDp"])
    }

    @Test fun reportsSameTimeAheadAcrossMidnightAndZeroForLeader() {
        val main = track(0)
        val clock = probeClock("00:00:05")
        val result = flybyReport(main, track(2), clock, ZoneOffset.UTC)
        assertEquals("ok", result["status"])
        assertEquals(-2, result["aheadSeconds"])
        assertEquals(-2, (result["nearbyAheadSeconds"] as Map<*, *>)[0])
        assertEquals(0, flybyReport(main, main, clock, ZoneOffset.UTC)["aheadSeconds"])
        assertThrows(BadProbe::class.java) { flybyReport(main, main, probeClock("01:00:00"), ZoneOffset.UTC) }
    }

    @Test fun missingComparisonDoesNotImplyARecordingPause() {
        val main = track(0)
        val peer = track(2)
        val stamps = listOf(0.0, 30.0, 60.0, 90.0)
        val reference = FlybyTrack(main.route, stamps)
        val participant = FlybyTrack(peer.route, stamps, listOf(FlybyMatch(0.0, 0.0), FlybyMatch(90.0, 90.0)))
        val data = flybyReport(reference, participant, probeClock("00:00:45"), ZoneOffset.UTC)
        val interval = (data["intervals"] as List<*>).single() as Map<*, *>
        assertEquals("missing_match", interval["rejected"])
    }

    @Test fun missingGapIncludesTheReasonForRejectingIntervals() {
        val result = flybyReport(track(0), track(0, true), probeClock("00:00:03"), ZoneOffset.UTC)
        assertEquals("no_confirmed_passage", result["status"])
        assertNull(result["aheadSeconds"])
        val rows = result["intervals"] as List<*>
        assertEquals("direction", (rows.first() as Map<*, *>)["rejected"])
    }

    @Test fun mentionsReportFiltersWithoutReturningNames() {
        val entities = (1..10).map {
            MentionEntity("athletes/$it", "Private Name $it", if (it % 2 == 0) "https://example.org/$it.jpg" else null, if (it == 10) "City" else "")
        }
        val all = mentionsReport(entities, "activity", "42", null, 0)
        assertEquals(10, all["total"])
        assertEquals(10, all["matched"])
        assertEquals(false, all["hasQuery"])
        assertEquals(10, (all["rows"] as List<*>).size)
        assertFalse(Gson().toJson(all).contains("Private Name"))

        val filtered = mentionsReport(entities, "activity", "42", "name 1", 1)
        assertEquals(10, filtered["total"])
        assertEquals(2, filtered["matched"])
        assertEquals(true, filtered["hasQuery"])
        val rows = filtered["rows"] as List<*>
        assertEquals(1, rows.size)
        assertEquals("athletes/10", (rows.single() as Map<*, *>)["id"])
        assertEquals(true, (rows.single() as Map<*, *>)["hasAvatar"])
        assertEquals(true, (rows.single() as Map<*, *>)["hasLocation"])
    }

    @Test fun manualProbeReportOmitsSecretsAndFormatsIsoDate() {
        val form = dev.stride.reader.activity.ManualWorkoutParser.parseForm(
            """
            <form action="/activities" method="post">
              <input type="hidden" name="authenticity_token" value="secret_tok" />
              <input type="hidden" name="activity[sport_type]" value="Ride" />
              <div class="drop-down-menu" id="activity-type-dd">
                <input type="hidden" name="activity[sport_type]" value="Ride" />
                <ul class="options"><li data-value="Run"><a>Run</a></li><li data-value="Ride"><a>Ride</a></li></ul>
              </div>
              <input type="hidden" name="activity[start_date_iso_8601]" value="" />
              <input type="text" name="activity[start_date]" value="2026-12-18" />
              <input type="time" name="activity[start_time_of_day]" value="08:00" />
              <input type="number" name="activity[distance]" />
              <input type="hidden" name="activity[bike_id]" value="999999" />
            </form>
            """.trimIndent()
        )
        val report = manualProbeReport(
            form,
            "ride",
            java.time.LocalDate.of(2026, 6, 1),
            java.time.LocalTime.of(18, 20)
        )
        val json = Gson().toJson(report)
        assertFalse(json.contains("secret_tok"))
        assertFalse(json.contains("999999"))
        assertEquals("draft", report["mode"])
        assertEquals("MM/dd/yyyy", report["datePattern"])
        assertEquals("activity[start_date_iso_8601]", report["startDateIsoFieldName"])
        val formatted = report["formatted"] as Map<*, *>
        assertEquals("2026-06-01T00:00:00.000Z", formatted["activity[start_date_iso_8601]"])
        assertEquals("06/01/2026", formatted["activity[start_date]"])
        assertEquals("6:20 PM", formatted["activity[start_time_of_day]"])
        assertEquals("Ride", formatted["activity[sport_type]"])
    }

    @Test fun reportAndCompanionsProbesOmitNamesAndSecrets() {
        val report = reportProbeSummary(dev.stride.reader.activity.ActivityReportParser.demoPrompt())
        assertEquals("report_parent_category", report["rootKey"])
        assertEquals(3, report["choicesCount"])
        assertEquals(3, report["nestedCount"])
        assertEquals(true, report["hasConfirmation"])

        val companions = companionsProbeSummary(
            ActivityPage(Workout("10", "private_owner", "private_title", "Бег", "", emptyList(), 0, 0), false,
                companions = listOf(CompanionAthlete("private_name", null, "22"))),
            listOf(CompanionAthlete("private_name", "https://example.org/a.jpg", "22", "33", "private_workout", "private_city", true, false))
        )
        val json = Gson().toJson(companions)
        assertFalse(json.contains("private_name"))
        assertFalse(json.contains("private_workout"))
        assertFalse(json.contains("private_city"))
        assertEquals(1, companions["htmlCount"])
        assertEquals(1, companions["groupCount"])
    }

    @Test fun commentHeartPulsesOnceAndReturnsToOriginalSize() {
        val report = commentHeartReport()
        val scale = report["scaleByMs"] as Map<*, *>
        assertEquals(1f, scale[0L])
        assertEquals(1.25f, scale[90L])
        assertEquals(1f, scale[report["durationMs"]])
        val values = scale.values.map { it as Float }
        assertTrue(values.take(4).zipWithNext().all { (a, b) -> a < b })
        assertTrue(values.drop(3).zipWithNext().all { (a, b) -> a > b })
    }

    @Test fun notificationsAndCommentsProbesOmitNamesAndTexts() {
        val items = parseNotifications("""[
            {"category":"comment-mentioned","title":"Private Title","text":"<strong>Secret Name</strong> mentioned you",
             "icon":"https://phoots.strava.com/pictures/2/555/1/a.jpg","read":false,
             "actionable_link":"/activities/999#comments","display_date":"Today at 9:05 AM"}
        ]""")
        val notifReport = notificationsReport(items, 0)
        val notifJson = Gson().toJson(notifReport)
        assertFalse(notifJson.contains("Private Title"))
        assertFalse(notifJson.contains("Secret Name"))
        assertEquals(1, notifReport["total"])
        assertEquals(1, notifReport["unread"])
        val row = (notifReport["rows"] as List<*>).single() as Map<*, *>
        assertEquals(true, row["opensComments"])
        assertEquals("999", row["activityId"])
        assertEquals("555", row["athleteId"])

        val comment = Comment("44", "Secret Author", null, "Secret comment text", null, 2, true,
            Person("555", "Secret Author", null), listOf(0..5), deletable = false)
        val details = ActivityPage(Workout("999", "Secret Owner", "Secret Run", "Бег", "", emptyList(), 5, 1,
            commentsEnabled = true, canLike = true, thread = listOf(comment)), false)
        val commReport = commentsReport("999", details)
        val commJson = Gson().toJson(commReport)
        assertFalse(commJson.contains("Secret"))
        assertEquals(1, commReport["commentsCount"])
        assertEquals(1, commReport["threadSize"])
        assertEquals(true, commReport["commentsEnabled"])
    }

    @Test fun profileSettingsReportIncludesPrivacyWithoutPrivateAddresses() {
        val profile = ProfileSettingsData(
            athleteId = "1", csrfToken = "secret-csrf", formToken = "secret-form",
            avatarUrl = "https://example.org/a.jpg", firstName = "SecretFirst", lastName = "SecretLast",
            birthYear = "1990", birthMonth = "1", birthDay = "1", gender = "man",
            city = "SecretCity", state = "", country = "Freedonia", timezone = "UTC",
            isUpdatingZone = false, weight = "70", weightLabel = "kg",
            weightMin = 25.0, weightMax = 340.0, username = "secret_user"
        )
        val display = DisplaySettingsData("c", "meters", true, 0, true)
        val privacy = PrivacySettingsData(
            athleteId = "1",
            csrfToken = "secret-csrf",
            settings = listOf(
                PrivacyVisibilitySetting("profile_visibility", "Кто видит профиль", "everyone", listOf(PrivacyVisibilityOption("everyone", "Все"))),
                PrivacyVisibilitySetting("activity_visibility", "Тренировки", "followers_only", listOf(PrivacyVisibilityOption("followers_only", "Подписчики"))),
                PrivacyVisibilitySetting("group_activity_visibility", "Групповые тренировки", "everyone", emptyList()),
                PrivacyVisibilitySetting("flyby_visibility", "Flyby", "no_one", emptyList()),
                PrivacyVisibilitySetting("local_legend_visibility", "Локальные легенды", "everyone", emptyList()),
                PrivacyVisibilitySetting("mentions_visibility", "Упоминания", "no_one", emptyList())
            ),
            mapVisibility = MapVisibilitySettings(
                numPrivateLocations = 1,
                defaultStreamPrivacy = "disabled",
                defaultActivityMapVisibility = "only_me"
            )
        )
        val email = EmailSettingsData("c", listOf(EmailSettingGroup("G", listOf(EmailSettingItem("k", "L", true)))))
        val snap = StravaSettingsSnapshot("1", profile, display, privacy, email)
        val hideAddress = HideAddressData(
            csrfToken = "secret-csrf",
            radiiOptions = listOf(RadiusOption(200, "k1"), RadiusOption(600, "k2")),
            privateLocations = listOf(
                PrivateLocationItem(
                    id = "42",
                    address = "Secret Street 99",
                    mapUrl = "https://d3o5xota0a1fcr.cloudfront.net/v6/privacy-zone/SECRET",
                    repositionRateLimited = false,
                    regeneratePath = "/private_locations/42/regenerate",
                    deletePath = "/private_locations/42",
                    radiusMeters = 600
                )
            ),
            createPath = "/private_locations",
            isAthleteUnder18 = false,
            athleteLat = 12.3456,
            athleteLng = 65.4321
        )
        val report = profileSettingsReport(snap, hideAddress)
        val json = Gson().toJson(report)
        assertFalse(json.contains("Secret"))
        assertFalse(json.contains("12.3456"))
        assertFalse(json.contains("65.4321"))
        assertEquals(6, report["privacyCount"])
        assertEquals("only_me", report["defaultActivityMapVisibility"])
        assertEquals(1, report["hideAddressCount"])
        assertEquals(1, report["hideAddressHasMaps"])
        assertEquals(true, report["hasAthleteLocation"])
        assertEquals(listOf(200, 600), report["hideAddressRadii"])
    }
}
