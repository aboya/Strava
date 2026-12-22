package dev.stride.reader

import com.google.gson.JsonParser
import dev.stride.reader.feed.FeedStore
import dev.stride.reader.library.gpxBaseName
import dev.stride.reader.library.writeLegacyDownload
import dev.stride.reader.map.MapBrowser
import dev.stride.reader.map.MapFix
import dev.stride.reader.map.MapViewState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.StringWriter
import java.time.Instant
import javax.xml.parsers.DocumentBuilderFactory

class ExploreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun downloadNamesStayInDownloadsAndPreserveExistingFiles() {
        val directory = temp.newFolder("Download")
        val track = GpxTrack(listOf(listOf(MapPoint(.48, .47), MapPoint(.51, .49))))
        val first = writeLegacyDownload(directory, "../Бег", track)
        val second = writeLegacyDownload(directory, "../Бег", track)
        assertEquals(directory, first.parentFile)
        assertEquals("_Бег.gpx", first.name)
        assertEquals("_Бег (1).gpx", second.name)
        assertEquals(first.readText(), second.readText())
        assertEquals("Stride", gpxBaseName("... "))
        assertThrows(IllegalArgumentException::class.java) {
            writeLegacyDownload(directory, "Broken", GpxTrack(emptyList()))
        }
        assertEquals(setOf(first, second), directory.listFiles()!!.toSet())
    }

    @Test fun routePhotoUsesFirstAvailableTrustedImageAndMarkerHasLargeHitArea() {
        val url = "https://dgtzuqphqg23d.cloudfront.net/sample.jpg"
        fun media(address: String) = """{"mediaDetails":{"imageUrlWithMetadata":{"imageUrl":"$address"}}}"""
        val item = suggestedRoutes("""{"suggestedRoutesBySourceGeo":{"routes":{"nodes":[
          {"uid":"sample","length":120,"legs":[{"paths":[{"polyline":{"data":"??AA"}}]}],
           "routePolylineData":{"media":[{},${media("https://example.org/a")},${media(url)}]}}
        ]}}}""").single()
        assertEquals(url, item.photo)
        val view = Viewport(Camera(.5, .5, 13.0), 300.0, 400.0)
        assertEquals(item, view.closest(listOf(item), 130.0, 200.0).single())
    }

    @Test fun savedViewSurvivesHomeAndLocationRefreshes() = runBlocking {
        val store = FeedStore(this, null) { _, _ -> error("offline") }
        val camera = Camera(.327654321012345, .419876543210987, 15.375, 287.25)
        val saved = MapViewState(ExploreMode.SEGMENTS, ExploreSport.RUN, true, camera, true, true)
        val browser = MapBrowser(store, MapViewState.decode(saved.encode()))
        assertEquals(saved, browser.viewState())
        assertNull(browser.location)
        browser.home = Camera(.54, .51, 13.0)
        val point = MapPoint(.45, .55)
        assertFalse(browser.showLocation(point, camera, center = false))
        assertEquals(point, browser.location)
        assertEquals(saved, browser.viewState())
    }

    @Test fun locationRefinementDoesNotUndoPan() = runBlocking {
        val browser = MapBrowser(FeedStore(this, null) { _, _ -> error("offline") })
        assertTrue(browser.showLocation(MapPoint(.41, .5), null, center = true))
        val first = browser.position.value!!
        assertTrue(browser.viewState().showLocation)
        val moved = first.copy(x = .42, zoom = 16.25)
        browser.position.value = moved
        assertFalse(browser.showLocation(MapPoint(.411, .5), first, center = true))
        assertEquals(moved, browser.viewState().camera)
    }

    @Test fun invalidSettingsAndIncompatibleFiltersUseDefaults() {
        for (invalid in listOf(null, "broken", """{"mode":"UNKNOWN"}""",
            """{"mode":"SEGMENTS","sport":"HIKE"}""", """{"camera":{"zoom":32}}""")) {
            assertEquals(MapViewState(), MapViewState.decode(invalid))
        }
    }

    @Test fun recentFixesAreRankedByAgeAndAccuracy() {
        val now = 200_000L
        val gps = MapFix(MapPoint(.5, .5), now - 2_000, 10f)
        val network = gps.copy(accuracyMeters = 80f, measuredMs = now)
        assertTrue(gps.usable(now) && gps.precise(now))
        assertTrue(gps.score(now) < network.score(now))
        assertTrue(network.score(now) < gps.copy(measuredMs = now - 60_000).score(now))
        assertFalse(gps.copy(measuredMs = now - 121_000).usable(now))
        assertFalse(gps.copy(measuredMs = now + 1).usable(now))
        assertFalse(network.precise(now))
    }

    @Test fun closingAfterPagingRestoresCameraAndRotationMode() = runBlocking {
        val browser = MapBrowser(FeedStore(this, null) { _, _ -> error("offline") })
        val original = Camera(.32, .42, 12.35, 83.0)
        browser.position.value = original
        browser.freeRotation.value = true
        val lines = listOf(listOf(MapPoint(.48, .47), MapPoint(.51, .49)))
        val item = ExploreLine("1", "Line", "Run", 10.0, null, null, "", lines, segment = true)
        browser.select(listOf(item, item.copy(id = "2")))
        val camera = Route(lines).fitSelection(360.0, 440.0)
        for (p in lines.single()) {
            assertTrue(180 + (p.x - camera.x) * camera.scale in 24.9..288.1)
            assertTrue(220 + (p.y - camera.y) * camera.scale in 83.9..384.1)
        }
        browser.position.value = camera
        browser.freeRotation.value = false
        browser.select(browser.selection, 1)
        browser.position.value = camera.copy(zoom = 14.0)
        assertEquals(original, browser.viewState().camera)
        assertTrue(browser.viewState().freeRotation)
        browser.select()
        assertEquals(original, browser.position.value)
        assertTrue(browser.freeRotation.value)
        assertNull(browser.selected)
    }

    @Test fun segmentPreviewUsesKomAndFullGeometry() {
        val info = MapSegment.parse("""<script id="__NEXT_DATA__">{"props":{"pageProps":{
          "segmentId":"1","totalAthletes":12,"totalEfforts":35,"isStarred":false,
          "measurements":{"distance":110,"avgGrade":3.6,"elevGain":4},
          "streams":{"location":[[0,0],[0,0.001]],"distance":[0,110],"elevation":[1,5]},
          "topSegmentEfforts":[{"leaderboardType":"Overall","leaderboardEffort":{
            "id":"7","timing":{"elapsedTime":9},"activity":{"id":"3"}}},
            {"leaderboardType":"Kom","leaderboardEffort":{"segmentEffortId":"9","timing":{"elapsedTime":10},
            "activity":{"id":"4"},"athlete":{"id":"6","firstName":"A","lastName":"B"}}}]
        }}}</script>""", "1")
        assertEquals(2, info.route!!.segments.single().size)
        assertEquals(12, info.athletes)
        assertEquals(35, info.attempts)
        assertEquals(Point(110.0, 5.0), info.elevations.last())
        assertEquals("4", info.leader!!.activityId)
        assertEquals("9", info.leader!!.id)
        assertEquals("A B", info.leader!!.person!!.name)
        assertEquals("0:10", info.leader!!.time)
    }

    @Test fun segmentExportPreservesLeaderSamplesAndRefusesIncompleteData() {
        val body = """{"latlng":[[0,0],[1,1],[2,2],[3,3],[4,4]],"privacy":[1,0,0,0,1],"time":[0,7,9,17,50]}"""
        val leader = SegmentEffort("5", 10.0, "4", "2026-01-02T03:04:05")
        val effort = leader.copy(range = 1..3, startInstant = Instant.parse("2026-01-02T01:04:05Z"))
        val track = effortTrack(body, effort)
        val output = StringWriter()
        writeGpx(output, "Test", track)
        val xml = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(output.toString().byteInputStream())
        val times = xml.getElementsByTagName("time")
        assertEquals(3, xml.getElementsByTagName("trkpt").length)
        assertEquals(3, times.length)
        assertEquals("2026-01-02T01:04:05Z", times.item(0).textContent)
        assertEquals("2026-01-02T01:04:07Z", times.item(1).textContent)
        assertEquals("2026-01-02T01:04:15Z", times.item(2).textContent)
        assertEquals("2026-01-02T03:04:07", effortTrack(body, effort.copy(startInstant = null)).times!![2])
        for (invalid in listOf(body.replace("1,0,0,0,1", "1,0,1,0,1"), body.replace("7,9", "7,6"),
            body.replace("17,50", "18,50"), body.replace(",50", ""))) {
            assertThrows(IllegalArgumentException::class.java) { effortTrack(invalid, effort) }
        }
    }

    @Test fun galleryHandlesGroupedAndFilteredResults() {
        val card = """{"id":7,"name":"Test","joined":false,"summaryBulletEntries":{"duration":{"title":"May"}}}"""
        val joined = """{"id":8,"name":"Other","joined":true}"""
        val rows = GalleryChallenge.parse("""{"promotedChallenge":$card,"gallerySections":{
            "recommended":{"challenges":[$card]},"joined":{"challenges":[$joined]}}}""")
        assertEquals(listOf(7L, 8L), rows.map { it.id })
        assertEquals("May", rows.first().dates)
        assertTrue(rows.first().actionUrl.endsWith("/7/join"))
        assertTrue(rows.last().actionUrl.endsWith("/8/leave"))
        assertEquals(rows.take(1), GalleryChallenge.parse("""{"challenges":[$card]}"""))
        assertTrue(ChallengeSport.RIDE.url.endsWith("filters%5B%5D=sport_ride"))
        assertTrue(GalleryChallenge.parse("""{"challenges":[]}""").isEmpty())
    }

    @Test fun mapUsesLongitudeFirstAndQueriesTheVisibleArea() {
        val camera = mapHome("""<script id="__NEXT_DATA__">{"props":{"pageProps":{"defaultLocation":[20,30]}}}</script>""")
        val view = Viewport(camera.copy(bearing = 90.0), 300.0, 600.0)
        val root = JsonParser.parseString(view.query(ExploreSport.RUN)).asJsonObject.getAsJsonObject("args")
        val types = root.getAsJsonObject("prefs").getAsJsonArray("routeTypes")
        assertEquals(listOf("Run"), types.map { it.asString })
        val geo = root.getAsJsonObject("source").getAsJsonObject("boundingBoxWithPoint")
        val center = geo.getAsJsonObject("point").getAsJsonObject("searchPoint").getAsJsonObject("point")
        assertEquals(30.0, center["lat"].asDouble, 1e-8)
        assertEquals(20.0, center["lng"].asDouble, 1e-8)
        val ne = geo.getAsJsonObject("boundingBox").getAsJsonObject("northeastCorner")
        assertEquals(20 + 300 * 360 / camera.scale, ne["lng"].asDouble, 1e-8)
        assertTrue(ne["lat"].asDouble > 30)
    }

    @Test fun routeJoinsTouchingLegsAndKeepsGapsInGpx() {
        fun leg(data: String) = """{"paths":[{"polyline":{"data":"$data"}}]}"""
        val item = suggestedRoutes("""{"suggestedRoutesBySourceGeo":{"routes":{"nodes":[
            {"uid":"sample","title":"A & <B>","routeType":"Run","length":120,"legs":[
              ${leg("??AA")},${leg("AAAA")},${leg("IIAA")}]}
        ]}}}""").single()
        assertEquals(listOf(3, 2), item.lines.map { it.size })
        val output = StringWriter()
        writeGpx(output, item.name, GpxTrack(item.lines))
        val document = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(output.toString().byteInputStream())
        assertEquals("A & <B>", document.getElementsByTagName("name").item(0).textContent)
        assertEquals(2, document.getElementsByTagName("trkseg").length)
        val points = document.getElementsByTagName("trkpt")
        assertEquals(5, points.length)
        assertEquals("0.0000200", points.item(2).attributes.getNamedItem("lat").nodeValue)
    }

    @Test fun segmentSportIsSentBeforeTheServerSelectsPopularLines() {
        val all = SegmentTiles.query(ExploreSport.ALL)
        assertFalse(all.contains("sport_types"))
        assertTrue(all.contains("&top_10=false&"))
        assertEquals(all.replace("intent=popular", "intent=popular&sport_types=Run"),
            SegmentTiles.query(ExploreSport.RUN))
        assertEquals(all.replace("intent=popular", "intent=popular&sport_types=Ride"),
            SegmentTiles.query(ExploreSport.RIDE))
        assertEquals(SegmentTiles.query(ExploreSport.RUN).replace("top_10=false", "top_10=true"),
            SegmentTiles.query(ExploreSport.RUN, top10 = true))
        assertThrows(IllegalArgumentException::class.java) { SegmentTiles.query(ExploreSport.WALK) }
    }

    @Test fun segmentTileDecodesSignedPropertiesAndLineCommands() {
        // Tiny synthetic protobuf. All lengths and field numbers fit in a byte.
        fun field(tag: Int, bytes: ByteArray) = byteArrayOf(tag.toByte(), bytes.size.toByte()) + bytes
        val feature = field(18, byteArrayOf(0, 0, 1, 1, 2, 2)) + byteArrayOf(24, 2) +
            field(34, byteArrayOf(9, 20, 40, 10, 4, 3))
        val layer = field(10, "segments".toByteArray()) + field(18, feature) +
            field(26, "segmentId".toByteArray()) + field(26, "activityType".toByteArray()) +
            field(26, "name".toByteArray()) + field(34, byteArrayOf(48, 42)) +
            field(34, byteArrayOf(48, 18)) + field(34, field(10, "Line".toByteArray())) + byteArrayOf(40, 100)
        val observed = mutableListOf<String>()
        val item = SegmentTiles.read(MapTile(1, 1, 0), field(26, layer)) { observed.add(it) }.single()
        assertEquals(listOf("21"), observed)
        assertEquals("21", item.id)
        assertEquals("Run", item.sport)
        assertEquals("Line", item.name)
        assertEquals(listOf(MapPoint(.55, .1), MapPoint(.56, .09)), item.lines.single())
    }

    @Test fun hitTestingAccountsForBearingOverlapsAndDuplicateTiles() {
        val camera = Camera(.5, .5, 12.0, 90.0)
        val view = Viewport(camera, 400.0, 400.0)
        val line = listOf(MapPoint(.5 - 100 / camera.scale, .5), MapPoint(.5 + 100 / camera.scale, .5))
        val item = ExploreLine("1", "Line", "Run", 10.0, null, null, "", listOf(line))
        val lines = listOf(item, item.copy(id = "2"), item)
        assertEquals(listOf("1", "2"), view.closest(lines, 201.0, 260.0).map { it.id })
        assertTrue(view.closest(lines, 260.0, 201.0).isEmpty())
    }
}
