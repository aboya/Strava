package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.FormBody
import okhttp3.RequestBody
import org.jsoup.Jsoup
import kotlin.math.roundToInt

class GearApi(private val client: StravaClient) : GearRequests {
    private val emptyPutBody: RequestBody = FormBody.Builder().build()

    private fun okhttp3.Request.Builder.gearAjaxHeaders(csrf: String) {
        desktop().xhr(JS_ACCEPT).from("$ORIGIN/settings/gear", origin = true).csrf(csrf)
        header("Accept-Language", "en-US,en;q=0.9")
    }

    override suspend fun load(): GearData = coroutineScope {
        val html = client.request("$ORIGIN/settings/gear", client = HttpTransport.profileHttp) {
            desktop()
            header("Accept-Language", "en-US,en;q=0.9")
            header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
        }
        val config = withContext(Dispatchers.Default) { GearParser.parseSettingsPage(html) }
        val ts = System.currentTimeMillis()
        val bikesJob = async {
            client.request("$ORIGIN/athletes/${config.athleteId}/gear/bikes?_=$ts", client = HttpTransport.profileHttp) {
                desktop().xhr("application/json, text/javascript, */*").from("$ORIGIN/settings/gear").csrf(config.csrfToken)
            }
        }
        val shoesJob = async {
            client.request("$ORIGIN/athletes/${config.athleteId}/gear/shoes?_=$ts", client = HttpTransport.profileHttp) {
                desktop().xhr("application/json, text/javascript, */*").from("$ORIGIN/settings/gear").csrf(config.csrfToken)
            }
        }
        val brandsJob = if (config.brands.isEmpty()) async {
            optional("Бренды кроссовок") {
                client.request("$ORIGIN/brands/running", client = HttpTransport.profileHttp) {
                    desktop().xhr().from("$ORIGIN/settings/gear")
                }
            }
        } else null

        val bikesJson = bikesJob.await()
        val shoesJson = shoesJob.await()
        val fetchedBrands = brandsJob?.await()?.let { GearParser.parseBrands(it) }.orEmpty()
        withContext(Dispatchers.Default) {
            GearData(
                athleteId = config.athleteId,
                csrfToken = config.csrfToken,
                metric = config.metric,
                bikes = GearParser.parseBikes(bikesJson, config.bikeDefaults),
                shoes = GearParser.parseShoes(shoesJson, config.shoeDefaults),
                bikeDefaultSports = config.bikeDefaultSports,
                shoeDefaultSports = config.shoeDefaultSports,
                brands = config.brands.ifEmpty { fetchedBrands }
            )
        }
    }

    override suspend fun createBike(csrf: String, draft: BikeDraft) {
        val body = GearParser.buildBikeFormBody(draft)
        val response = client.request("$ORIGIN/bikes", client = HttpTransport.profileHttp) {
            gearAjaxHeaders(csrf)
            post(body)
        }
        checkSuccess(response)
    }

    override suspend fun setBikeRetired(csrf: String, bikeId: String, retire: Boolean) {
        val action = if (retire) "retire" else "unretire"
        val response = client.request("$ORIGIN/bikes/$bikeId/$action", client = HttpTransport.profileHttp) {
            gearAjaxHeaders(csrf)
            put(emptyPutBody)
        }
        checkSuccess(response)
    }

    override suspend fun deleteBike(csrf: String, bikeId: String) {
        val response = client.request("$ORIGIN/bikes/$bikeId", client = HttpTransport.profileHttp) {
            gearAjaxHeaders(csrf)
            delete()
        }
        checkSuccess(response)
    }

    override suspend fun createShoe(athleteId: String, csrf: String, draft: ShoeDraft) {
        val body = GearParser.buildShoeFormBody(draft)
        val response = client.request("$ORIGIN/athletes/$athleteId/gear", client = HttpTransport.profileHttp) {
            gearAjaxHeaders(csrf)
            post(body)
        }
        checkSuccess(response)
    }

    override suspend fun updateShoe(athleteId: String, csrf: String, shoeId: String, draft: ShoeDraft) {
        val body = GearParser.buildShoeFormBody(draft, shoeId = shoeId)
        val response = client.request("$ORIGIN/athletes/$athleteId/gear/$shoeId", client = HttpTransport.profileHttp) {
            gearAjaxHeaders(csrf)
            put(body)
        }
        checkSuccess(response)
    }

    override suspend fun setShoeRetired(athleteId: String, csrf: String, shoeId: String, retire: Boolean) {
        val action = if (retire) "retire" else "unretire"
        val response = client.request("$ORIGIN/athletes/$athleteId/gear/$shoeId/$action", client = HttpTransport.profileHttp) {
            gearAjaxHeaders(csrf)
            put(emptyPutBody)
        }
        checkSuccess(response)
    }

    override suspend fun deleteShoe(athleteId: String, csrf: String, shoeId: String) {
        val response = client.request("$ORIGIN/athletes/$athleteId/gear/$shoeId", client = HttpTransport.profileHttp) {
            gearAjaxHeaders(csrf)
            delete()
        }
        checkSuccess(response)
    }

    private fun checkSuccess(body: String) {
        val ok = runCatching {
            JsonParser.parseString(body).asJsonObject["success"]?.asBoolean == true
        }.getOrDefault(false)
        if (!ok) throw FormRejected("gear", "success")
    }
}
