package dev.stride.reader

import android.graphics.BitmapFactory
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

object BaseMap {
    private val tileDownloads = Semaphore(3)

    // Base map tiles come from public sources with their own headers.
    suspend fun tile(tile: MapTile, source: TileSource) = tileDownloads.withPermit {
        withContext(Dispatchers.IO) {
            HttpTransport.execute(source.request(tile), HttpTransport.tileHttp) { response ->
                val body = response.body ?: return@execute null
                if (!response.isSuccessful || body.contentType()?.type != "image") return@execute null
                BitmapFactory.decodeStream(body.byteStream())?.asImageBitmap()
            }
        }
    }
}

class MapApi(private val client: StravaClient) {
    suspend fun home(): Camera {
        val html = client.request("$ORIGIN/maps") {
            desktop()
            header("Accept", "text/html")
        }
        return withContext(Dispatchers.Default) { mapHome(html) }
    }

    suspend fun routes(view: Viewport, sport: ExploreSport): List<ExploreLine> {
        val body = client.csrf.withActions { form ->
            client.request("$ORIGIN/api/next/data/maps/suggested-routes-by-source-geo") {
                form.read(this)
                from("$ORIGIN/maps", origin = true)
                postJson(view.query(sport))
            }
        }
        return withContext(Dispatchers.Default) { suggestedRoutes(body) }
    }

    suspend fun segmentTile(tile: MapTile, owner: String, sport: ExploreSport, top10: Boolean = false,
                            onFeature: ((String) -> Unit)? = null): List<ExploreLine> {
        StravaIds.check(owner)
        val url = "https://cdn-1.strava.com/tiles/segments/$owner/${tile.z}/${tile.x}/${tile.y}?" +
            SegmentTiles.query(sport, top10)
        return client.overlay(url) { body ->
            require(!body.source().request(4L * 1024 * 1024 + 1))
            SegmentTiles.read(tile, body.bytes(), onFeature)
        }
    }

    suspend fun heatTile(tile: MapTile) = client.overlay(
        "https://content-a.strava.com/identified/globalheat/all/grayscale/${tile.z}/${tile.x}/${tile.y}@2x.png?v=20&missing=empty"
    ) { body ->
        require(body.contentType()?.type == "image")
        val options = BitmapFactory.Options().apply { inSampleSize = 2 }
        requireNotNull(BitmapFactory.decodeStream(body.byteStream(), null, options)).asImageBitmap()
    }
}

class FlybyApi(private val client: StravaClient) {
    suspend fun matches(id: String): List<FlybyEntry> {
        require(id.matches(flybyId))
        return client.overlay("https://nene.strava.com/flyby/matches/$id", "$ORIGIN/flyby/") {
            parseFlybyMatches(it.string(), id)
        }
    }

    suspend fun track(id: String, other: String): FlybyTrack {
        require(id.matches(flybyId) && other.matches(flybyId))
        return client.overlay("https://nene.strava.com/flyby/stream_compare/$id/$other", "$ORIGIN/flyby/") {
            parseFlybyTrack(it.string())
        }
    }
}
