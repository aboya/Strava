package dev.stride.reader

import java.nio.ByteBuffer
import java.nio.ByteOrder

// Only the LineString geometry and display attributes of the MVT segments layer are needed.
// Geometry is clipped at tile boundaries. The selected segment uses the full page geometry.
object SegmentTiles {
    // Strava selects a different set of segments for each sport before sending the tile.
    fun query(sport: ExploreSport, top10: Boolean = false): String {
        require(sport == ExploreSport.ALL || sport.segmentType != null)
        val filter = if (sport == ExploreSport.ALL) "" else "&sport_types=${sport.wire}"
        return "intent=popular$filter&elevation_filter=all&surface_types=0&distance_min=0" +
            "&creator=false&starred=false&top_10=$top10&overall=false&verified=false"
    }

    fun read(tile: MapTile, bytes: ByteArray, onFeature: ((String) -> Unit)? = null): List<ExploreLine> = buildList {
        val input = Proto(ByteBuffer.wrap(bytes))
        input.fields { field ->
            if (field == 3) addAll(layer(tile, input.message(), onFeature)) else input.skip()
        }
    }

    private fun layer(tile: MapTile, layer: Proto, onFeature: ((String) -> Unit)?): List<ExploreLine> {
        val features = mutableListOf<Proto>()
        val keys = mutableListOf<String>()
        val values = mutableListOf<Any?>()
        var name = ""
        var extent = 4096
        layer.fields { field ->
            when (field) {
                1 -> name = layer.text()
                2 -> features.add(layer.message())
                3 -> keys.add(layer.text())
                4 -> values.add(layer.message().value())
                5 -> extent = layer.int()
                else -> layer.skip()
            }
        }
        if (name != "segments" || extent <= 0) return emptyList()
        return features.mapNotNull { feature ->
            val tags = mutableMapOf<String, Any?>()
            var type = 0
            var geometry: Proto? = null
            feature.fields { field ->
                when (field) {
                    2 -> {
                        val indices = feature.message()
                        while (indices.more) tags[keys[indices.int()]] = values[indices.int()]
                    }
                    3 -> type = feature.int()
                    4 -> geometry = feature.message()
                    else -> feature.skip()
                }
            }
            // Diagnostics count tagged features before rejecting unsupported or empty geometry.
            if (onFeature != null) tags["segmentId"]?.let { onFeature(it.toString()) }
            if (type != 2) return@mapNotNull null
            fun number(key: String) = tags[key] as? Number
            val id = number("segmentId")?.toLong()?.takeIf { it > 0 } ?: return@mapNotNull null
            val sport = ExploreSport.entries.find { it.segmentType == number("activityType")?.toInt() }
            val lines = geometry?.lines(tile, extent)?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val participants = number("athletesAllTime")?.let { localized(ModelText.ATHLETES_COUNT, it) }.orEmpty()
            ExploreLine(id.toString(), tags["name"] as? String ?: localized(ModelText.SEGMENT), sport?.wire.orEmpty(),
                number("distance")?.toDouble() ?: 0.0, number("elevGain")?.toDouble(),
                number("avgGrade")?.toDouble(), participants, lines, segment = true)
        }
    }

    private class Proto(private val data: ByteBuffer) {
        private var wire = 0
        val more get() = data.hasRemaining()

        private fun varint(): Long {
            var n = 0L
            for (shift in 0..63 step 7) {
                val b = data.get().toInt()
                n = n or ((b and 127).toLong() shl shift)
                if (b >= 0) return n
            }
            error("Invalid varint")
        }

        fun int() = varint().toInt()
        private fun signed(): Long {
            val n = varint()
            return (n ushr 1) xor -(n and 1L)
        }

        fun fields(read: (Int) -> Unit) {
            while (more) {
                val tag = int()
                wire = tag and 7
                read(tag ushr 3)
            }
        }

        fun message(): Proto {
            val size = int()
            require(size in 0..data.remaining())
            val child = data.slice().order(ByteOrder.LITTLE_ENDIAN)
            child.limit(size)
            data.position(data.position() + size)
            return Proto(child)
        }

        fun text() = Charsets.UTF_8.decode(message().data).toString()

        fun skip() {
            when (wire) {
                0 -> varint()
                1 -> data.long
                2 -> message()
                5 -> data.int
                else -> error("Invalid wire type")
            }
        }

        fun value(): Any? {
            var result: Any? = null
            fields { field ->
                result = when (field) {
                    1 -> text()
                    2 -> data.float
                    3 -> data.double
                    4, 5 -> varint()
                    6 -> signed()
                    7 -> int() != 0
                    else -> { skip(); null }
                }
            }
            return result
        }

        fun lines(tile: MapTile, extent: Int): List<List<MapPoint>> {
            val result = mutableListOf<MutableList<MapPoint>>()
            val n = (1 shl tile.z).toDouble()
            var x = 0
            var y = 0
            while (more) {
                val command = int()
                val op = command and 7
                require(op == 1 || op == 2)
                repeat(command ushr 3) {
                    if (op == 1) result.add(mutableListOf())
                    x += signed().toInt()
                    y += signed().toInt()
                    result.last().add(MapPoint((tile.x + x.toDouble() / extent) / n,
                        (tile.y + y.toDouble() / extent) / n))
                }
            }
            return result.filter { it.size > 1 }
        }
    }
}
