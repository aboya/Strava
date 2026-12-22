package dev.stride.reader

import com.google.gson.JsonParser

fun starBody(id: String, star: Boolean): String {
    require(id.matches(Regex("[1-9][0-9]{0,18}")))
    return """{"segmentId":${id.toLong()},"star":$star}"""
}

fun starredIds(body: String): Set<String> =
    JsonParser.parseString(body).asJsonObject.getAsJsonObject("me").getAsJsonArray("starredSegmentIds")
        .mapTo(mutableSetOf()) { it.asString.also { id -> require(id.toLong() > 0) } }
