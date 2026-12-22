package dev.stride.reader

import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.stream.JsonReader
import org.jsoup.Jsoup
import org.jsoup.nodes.Element

// The one way to read JSON of the website. A field that is absent, null or of another type gives null, never
// an exception. Strava sends the same number as 5, 5.0 or "5" on different pages: all of them are read.

internal val JsonElement?.asObj: JsonObject? get() = this?.takeIf { it.isJsonObject }?.asJsonObject
internal val JsonElement?.asList: JsonArray? get() = this?.takeIf { it.isJsonArray }?.asJsonArray
// Trimmed, null when blank.
internal val JsonElement?.asText: String? get() = this?.takeIf { it.isJsonPrimitive }?.asString?.trim()?.ifEmpty { null }

internal fun JsonObject?.obj(key: String): JsonObject? = this?.get(key).asObj
internal fun JsonObject?.array(key: String): JsonArray? = this?.get(key).asList
// The objects of an array, other elements are left out.
internal fun JsonObject?.rows(key: String): List<JsonObject> = array(key)?.mapNotNull { it.asObj }.orEmpty()

internal fun JsonObject?.field(key: String): String? = this?.get(key).asText
internal fun JsonObject?.text(key: String): String = field(key).orEmpty()
internal fun JsonObject?.id(key: String): String? = field(key)?.takeIf(StravaIds.pattern::matches)
internal fun JsonObject?.number(key: String): Double? = field(key)?.toDoubleOrNull()?.takeIf(Double::isFinite)
internal fun JsonObject?.int(key: String): Int? = number(key)?.toInt()
internal fun JsonObject?.flag(key: String): Boolean? = field(key)?.lowercase()?.toBooleanStrictOrNull()

// Text that may come with tags or entities.
internal fun String.plain() = if ('<' in this || '&' in this) Jsoup.parseBodyFragment(this).text() else trim()

// Data that the pages carry inside HTML and scripts.

private val nextScript = Regex("""<script\b[^>]*\sid\s*=\s*["']__NEXT_DATA__["'][^>]*>""", RegexOption.IGNORE_CASE)

// pageProps of a Next.js page, null on other pages. Reads the script only, without a DOM of the whole page.
internal fun nextProps(html: String): JsonObject? {
    val start = nextScript.find(html)?.range?.last?.plus(1) ?: return null
    val end = html.indexOf("</script>", start, ignoreCase = true)
    if (end < 0) return null
    return JsonParser.parseString(html.substring(start, end)).asObj.obj("props").obj("pageProps")
}

internal fun Element.reactProps(): JsonObject? = runCatching {
    JsonParser.parseString(attr("data-react-props")).asJsonObject
}.getOrNull()

// Props of the first component with this name.
internal fun Element.react(name: String): JsonObject? = selectFirst("[data-react-class=$name]")?.reactProps()

// One JSON value that starts at [at]. JavaScript may follow it.
internal fun jsonAt(script: String, at: Int): JsonElement? = runCatching {
    JsonReader(script.reader().also { it.skip(at.toLong()) }).use { JsonParser.parseReader(it) }
}.getOrNull()

// The first JSON argument of the call that begins with [call], as in "pageView.segmentEfforts().reset(".
// Null when no script has the call. A call with something else inside is an error.
internal fun callArgument(scripts: List<String>, call: String): JsonElement? {
    val script = scripts.firstOrNull { call in it } ?: return null
    return JsonReader(script.substringAfter(call).reader()).use { JsonParser.parseReader(it) }
}

// The object around [at], a position between its fields. Null when the braces do not match.
internal fun objectAround(script: String, at: Int): JsonObject? {
    var depth = 0
    for (i in at downTo 0) when (script[i]) {
        '}' -> depth++
        '{' -> if (depth-- == 0) return jsonAt(script, i).asObj
    }
    return null
}
