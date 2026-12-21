package dev.stride.reader

import okhttp3.FormBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GearTest {
    private fun FormBody.toPairs(): List<Pair<String, String>> =
        (0 until size).map { i -> name(i) to value(i) }

    @Test
    fun parsesGearSettingsPageBikesAndShoes() {
        val html = """
            <html>
              <head><meta name="csrf-token" content="csrf-gear" /></head>
              <body>
                <script id="bike-dialog" type="text/template">
                  <form>
                    <input type="checkbox" value="Ride" class="default_sports" />
                    <input type="checkbox" value="GravelRide" class="default_sports" />
                    <input type="checkbox" value="VirtualRide" class="default_sports" />
                  </form>
                </script>
                <script>
                  window._measurement_preference = "meters";
                  var shoesController = new Strava.AthleteGears.ShoesController({
                    el: null,
                    currentAthleteId: 100001,
                    defaultShoeSports: ["VirtualRun", "TrailRun", "Run"],
                    currentDefaultGear: {"0":{"501":["GravelRide","VirtualRide"]},"1":{"601":["Run"],"602":["TrailRun"]}}
                  });
                  var shoeDialog = new Strava.AthleteGears.ShoeDialogView({
                    el: null,
                    brands: ["AlphaRun","BetaShoes"],
                    controller: shoesController
                  });
                </script>
              </body>
            </html>
        """.trimIndent()

        val config = GearParser.parseSettingsPage(html)
        assertEquals("100001", config.athleteId)
        assertEquals("csrf-gear", config.csrfToken)
        assertTrue(config.metric)
        assertEquals(listOf("GravelRide", "VirtualRide"), config.bikeDefaults["501"])
        assertEquals(listOf("Run"), config.shoeDefaults["601"])
        assertEquals(listOf("Ride", "GravelRide", "VirtualRide"), config.bikeDefaultSports)
        assertEquals(listOf("VirtualRun", "TrailRun", "Run"), config.shoeDefaultSports)
        assertEquals(listOf("AlphaRun", "BetaShoes"), config.brands)

        val bikesJson = """
            [
              {"id":501,"default":false,"active":true,"display_name":"Gravel Pro","total_distance":"1,234.5","description":"Winter bike"},
              {"id":502,"default":false,"active":false,"display_name":"Old Road","total_distance":"500.0","description":null}
            ]
        """.trimIndent()
        val bikes = GearParser.parseBikes(bikesJson, config.bikeDefaults)
        assertEquals(2, bikes.size)
        assertTrue(bikes[0].active)
        assertEquals("Gravel Pro", bikes[0].name)
        assertEquals(listOf("GravelRide", "VirtualRide"), bikes[0].defaultSports)
        assertFalse(bikes[1].active)
        assertTrue(bikes[1].defaultSports.isEmpty())

        val shoesJson = """
            [
              {"id":601,"default":true,"active":true,"display_name":"AlphaRun Tempo","brand_name":"AlphaRun","model_name":"Tempo","name":"","total_distance":"320.4","description":"Daily","notification_distance":650000},
              {"id":603,"default":false,"active":false,"display_name":"BetaShoes Old","brand_name":"BetaShoes","model_name":"Old","name":"Trail","total_distance":"800.0","description":"","notification_distance":null}
            ]
        """.trimIndent()
        val shoes = GearParser.parseShoes(shoesJson, config.shoeDefaults)
        assertEquals(2, shoes.size)
        assertEquals("AlphaRun", shoes[0].brandName)
        assertEquals(650000, shoes[0].notificationDistanceMeters)
        assertEquals(listOf("Run"), shoes[0].defaultSports)
        assertNull(shoes[1].notificationDistanceMeters)
        assertFalse(shoes[1].active)
    }

    @Test
    fun buildsBikeAndShoeFormBodiesWithDefaultSports() {
        val bikeBody = GearParser.buildBikeFormBody(
            BikeDraft(
                name = "Commuter",
                frameType = 5,
                weight = 10.5,
                brandName = "BrandA",
                modelName = "ModelB",
                notes = "City",
                defaultSports = listOf("Ride", "GravelRide")
            )
        ).toPairs()

        assertTrue(("name" to "Commuter") in bikeBody)
        assertTrue(("frame_type" to "5") in bikeBody)
        assertTrue(("weight" to "10.5") in bikeBody)
        assertTrue(("default_sports[]" to "Ride") in bikeBody)
        assertTrue(("default_sports[]" to "GravelRide") in bikeBody)

        val shoeBody = GearParser.buildShoeFormBody(
            ShoeDraft(
                brandName = "AlphaRun",
                modelName = "Runner 2",
                nickname = "Fast",
                description = "Track",
                notificationDistanceMeters = 800_000,
                defaultSports = listOf("Run", "TrailRun")
            ),
            shoeId = "601"
        ).toPairs()

        assertTrue(("brandName" to "AlphaRun") in shoeBody)
        assertTrue(("modelName" to "Runner 2") in shoeBody)
        assertTrue(("name" to "Fast") in shoeBody)
        assertTrue(("notification_distance" to "800000") in shoeBody)
        assertTrue(("default_sports[]" to "Run") in shoeBody)
        assertTrue(("default_sports[]" to "TrailRun") in shoeBody)
        assertTrue(("shoeId" to "601") in shoeBody)
    }

    @Test
    fun parsesFallbackBrandsJson() {
        val brands = GearParser.parseBrands("""{"brands":["BrandOne","BrandTwo"]}""")
        assertEquals(listOf("BrandOne", "BrandTwo"), brands)
    }
}
