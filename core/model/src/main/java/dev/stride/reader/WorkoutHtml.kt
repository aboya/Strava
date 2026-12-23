package dev.stride.reader

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import org.jsoup.nodes.TextNode

/** Strips HTML tags such as `<p>` and `<br>` from activity descriptions while preserving line breaks. */
fun plainDescription(raw: String): String {
    if ('<' !in raw && '&' !in raw) return raw
    val body = Jsoup.parseBodyFragment(raw).body()
    body.select("br").forEach { it.replaceWith(TextNode("\n")) }
    val paragraphs = body.select("p")
    val text = if (paragraphs.isNotEmpty()) {
        paragraphs.joinToString("\n") { it.wholeText().trim() }
    } else {
        body.wholeText().trim()
    }
    return text.ifBlank { body.text().trim() }
}

data class CompanionAthlete(
    val name: String,
    val avatar: String?,
    val id: String? = null,
    val activityId: String? = null,
    val activityTitle: String? = null,
    val location: String = "",
    val following: Boolean? = null,
    val isPrivate: Boolean = false
)

// What only the activity page has: owner rights, the stream token, segments, laps, companions,
// Matched Runs and the elevation source. The card part is in [workout].
data class ActivityPage(val workout: Workout, val editable: Boolean, val streams: StreamHeaders? = null,
                            val showLaps: Boolean = false, val segments: List<ResultRow> = emptyList(),
                            val companions: List<CompanionAthlete> = emptyList(),
                            val hasRoute: Boolean = false, val start: java.time.Instant? = null,
                            val matched: MatchedRuns? = null,
                            val elevationSource: String? = null,
                            // Sections of the page that could not be read.
                            val issues: List<MarkupIssue> = emptyList(),
                            val reportedRace: Boolean? = null)

class StreamHeaders(private val csrf: String) {
    val token: String get() = csrf
    fun applyTo(builder: okhttp3.Request.Builder) {
        builder.header("X-CSRF-Token", csrf)
    }
}

data class Changes(
    val name: String,
    val description: String,
    val note: String,
    val visibility: String,
    val effort: Int?,
    val tags: Set<String>,
    val sport: String,
    val shoeId: String? = null,
    val media: List<EditMedia> = emptyList()
)

// Tag names from the edit form that mark a competition.
val Changes.race get() = tags.any { it == "Race" || it == "Competition" }

val shoeSports = setOf("Run", "TrailRun", "VirtualRun", "Walk", "Hike")
val Workout.usesShoes get() = kind?.code in shoeSports || sport in shoeSports

data class Tag(val value: String, val sports: Set<String>)

class EditForm(
    val initial: Changes,
    val audiences: List<String>,
    val sports: List<String>,
    val tags: List<Tag>,
    private val preserved: List<Pair<String, String>>,
    val shoes: Map<String, String> = emptyMap(),
    val uploader: MediaForm? = null,
    val headers: StreamHeaders? = null
) {
    fun body(changes: Changes): FormBody {
        require(changes.name.isNotBlank() && changes.visibility in audiences && changes.sport in sports)
        require(changes.effort == null || changes.effort in 1..10)
        require(changes.tags.all { value -> tags.any { it.value == value && changes.sport in it.sports } })
        return FormBody.Builder().apply {
            for ((key, value) in preserved) add(key, value)
            add("activity[name]", changes.name.trim())
            add("activity[description]", changes.description)
            add("activity[private_note]", changes.note)
            add("activity[visibility]", changes.visibility)
            add("activity[perceived_exertion]", changes.effort?.toString().orEmpty())
            add("activity[sport_type]", changes.sport)
            if (changes.sport in shoeSports && shoes.isNotEmpty()) {
                val id = requireNotNull(changes.shoeId)
                require(id in shoes)
                add("activity[athlete_gear_id]", id)
            }
            add("activity[tags][]", "")
            changes.tags.forEach { add("activity[tags][]", it) }
            uploader?.append(this, changes.media)
        }.build()
    }
}

object WorkoutHtml {
    private val athleteId = StravaIds.pattern

    private fun companionId(avatar: Element, image: String?): String? {
        val link = avatar.closest("a[href]") ?: avatar.selectFirst("a[href]")
        val url = link?.attr("href")?.let { ORIGIN.toHttpUrlOrNull()?.resolve(it) }
        if (url != null && Navigation.allowed(url.toString())) {
            val parts = url.pathSegments
            if (parts.first() == "athletes") parts.getOrNull(1)?.takeIf(athleteId::matches)?.let { return it }
        }
        val row = avatar.closest("li") ?: avatar
        row.selectFirst("[data-athlete-id]")?.attr("data-athlete-id")?.takeIf(athleteId::matches)?.let { return it }
        // The group in the activity HTML only has a title and a Strava CDN avatar.
        val photo = image?.toHttpUrlOrNull() ?: return null
        if (!photo.isHttps || photo.host != "dgalywyr863hv.cloudfront.net") return null
        val parts = photo.pathSegments
        if (parts.take(2) != listOf("pictures", "athletes")) return null
        return parts.getOrNull(2)?.takeIf(athleteId::matches)
    }

    // pageView.activity().set({ ... workout_type: 1 ... }). 1 is a run race and 11 a ride race,
    // other numbers are other run and ride types. Absent or null for other sports and some pages.
    private val workoutType = Regex("""(?<!["\w])workout_type:\s*(\d+)""")

    fun race(scripts: List<String>): Boolean? =
        scripts.firstNotNullOfOrNull { workoutType.find(it)?.groupValues?.get(1)?.toIntOrNull() }?.let { it == 1 || it == 11 }

    private val staticMap = Regex("""\.staticMapUrl\(\s*['"](https://d3o5xota0a1fcr\.cloudfront\.net/[^'"\s]+)['"]\s*\)""")

    // Segment achievements embed the activity row: "activity":{"run":{"id":…,"start_date":"…Z",…}}.
    // Absent on pages without achievements. The visible start time is rounded to the minute.
    fun start(scripts: List<String>, id: String?): java.time.Instant? {
        if (id == null) return null
        val field = Regex(""""id"\s*:\s*"?$id(?!\d)""")
        for (script in scripts) for (match in field.findAll(script)) {
            val row = objectAround(script, match.range.first)?.takeIf { it.id("id") == id && it.has("athlete_id") }
            row.field("start_date")?.let { return java.time.Instant.parse(it) }
        }
        return null
    }

    private fun stats(page: Element): List<Metric> = buildList {
        fun metric(label: String, value: String) {
            if (label.isBlank() || value.isBlank()) return
            add(Metric(FeedParser.labels[label] ?: label, siteUnits(value)))
        }
        for (li in page.select(".activity-stats .inline-stats li")) {
            metric(li.select(".label").text(), li.select("strong").text())
        }
        for (label in page.select(".activity-stats .more-stats .spans5")) {
            metric(label.text(), label.nextElementSibling()?.text().orEmpty())
        }
        for (row in page.select(".activity-stats .more-stats tbody tr")) {
            val label = row.select("th").text()
            val values = row.select("td")
            val columns = row.closest("table")?.select("thead th")
            values.forEachIndexed { index, cell ->
                val prefix = if (values.size > 1) columns?.getOrNull(index + 1)?.text().orEmpty() else ""
                metric("$prefix $label".trim(), cell.text())
            }
        }
    }

    private fun gear(page: Element): String {
        val block = page.selectFirst(".activity-stats .gear-name")
        return (block?.selectFirst("span") ?: block ?: page.selectFirst(".gear-section span"))
            ?.text()?.takeUnless { it in listOf("—", "-") }.orEmpty()
    }

    // Counters and the owner from the kudos block. An activity opened outside the feed has nothing else.
    private fun Workout.withSocial(social: JsonObject): Workout {
        val mine = social.flag("ownedByCurrentAthlete") ?: mine
        val parsed = social.array("comments")?.mapNotNull { Comment.parse(it) }
        val count = social.int("commentsCount") ?: parsed?.size ?: comments
        return copy(mine = mine,
            kudos = social.int("kudosCount") ?: kudos,
            comments = count,
            commentsEnabled = social.flag("commentsEnabled") ?: commentsEnabled,
            canLike = social.flag("canKudo")?.let { it && !mine } ?: canLike,
            thread = parsed?.takeIf { it.isNotEmpty() || count == 0 } ?: thread,
            athleteId = social.id("ownerAthleteId") ?: athleteId,
            author = social.field("ownerName") ?: author,
            avatar = social.field("ownerAvatarUrl")?.takeIf { it.startsWith("https://") } ?: avatar)
    }

    private fun companions(page: Element) = page.select(".other-athletes .avatar").mapNotNull { avatar ->
        val image = avatar.selectFirst("img")
        val name = avatar.attr("title").trim().ifEmpty { image?.attr("alt")?.trim().orEmpty() }
        if (name.isEmpty()) return@mapNotNull null
        val url = image?.attr("src")?.takeIf { it.startsWith("https://") }
        CompanionAthlete(name, url, companionId(avatar, url))
    }

    // Only the title element is required: without it this is another page. Every other section is read on its own,
    // and one with an unexpected shape is counted in [ActivityPage.issues] and leaves what [item] had.
    fun details(source: String, item: Workout): ActivityPage {
        val page = Jsoup.parse(source)
        val heading = requireNotNull(page.selectFirst(".activity-summary .activity-name"))
        // An athlete may leave the name empty. The page is still an activity with its comments.
        val title = heading.text().ifBlank { item.title }.ifBlank { localized(ModelText.WORKOUT) }
        val issues = MarkupIssues()
        fun <T> section(name: String, read: () -> T): T? = issues.row("activity.$name", read)
        fun props(component: String) = page.selectFirst("[data-react-class=$component]")
            ?.let { it.reactProps() ?: throw MarkupError(component, "props") }

        val scripts = page.select("script").map { it.data() }
        val map = item.mapUrl ?: scripts.firstNotNullOfOrNull { staticMap.find(it)?.groupValues?.get(1) }
        val social = section("social") { props("ADPKudosAndComments")?.let { item.withSocial(it) } } ?: item
        val reportedRace = race(scripts)
        val pageMetrics = section("stats") { stats(page) }.orEmpty()
        val workout = social.copy(title = title, mapUrl = map,
            description = page.select(".activity-description-container .content p").joinToString("\n") { it.wholeText().trim() },
            gear = section("gear") { gear(page) }.orEmpty(),
            device = item.device.ifBlank { page.selectFirst(".device-section .device")?.text().orEmpty() },
            photos = section("media") { Photo.parseList(props("MediaThumbnailList")?.get("items")) }.orEmpty()
                .ifEmpty { item.photos },
            metrics = pageMetrics.ifEmpty { item.metrics },
            numbers = if (pageMetrics.isEmpty()) item.numbers else item.stats.mergePage(ActivityStats.of(pageMetrics)),
            race = reportedRace ?: item.race)
        return ActivityPage(workout,
            editable = workout.mine && item.id != null &&
                page.select("a[href]").any { it.attr("href") == "/activities/${item.id}/edit" },
            streams = page.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf { it.isNotBlank() }?.let(::StreamHeaders),
            showLaps = Regex(""""showLaps"\s*:\s*true""").containsMatchIn(source),
            segments = section("segments") {
                ResultParser.segments(scripts, page.selectFirst(".details time")?.text().orEmpty())
            }.orEmpty(),
            companions = section("companions") { companions(page) }.orEmpty(),
            hasRoute = map != null || item.darkMapUrl != null ||
                scripts.any { ".mbr([[" in it || """"has_latlng":true""" in it },
            start = section("start") { start(scripts, item.id) },
            matched = section("matched") { MatchedRuns.parse(scripts) },
            elevationSource = section("elevation") { props("CorrectElevation").field("activeSource") },
            issues = issues.items, reportedRace = reportedRace)
    }

    private val activityHref = Regex("""^/activities/([1-9][0-9]{0,19})(?:[/?#]|$)""")

    fun parseGroupAthletes(body: String): List<CompanionAthlete> {
        val root = JsonParser.parseString(body).asJsonObject
        val athletes = root.array("athletes") ?: return emptyList()
        return athletes.mapNotNull { element ->
            val obj = element.asObj ?: return@mapNotNull null
            val id = obj.text("id_str").ifEmpty { obj.text("id") }.takeIf { athleteId.matches(it) }
            val name = obj.text("name").ifEmpty { obj.text("firstname") }
            if (name.isEmpty()) return@mapNotNull null
            val avatar = obj.text("avatar_url").takeIf { it.startsWith("https://") }
            val rawLink = obj.text("activity_link")
            val linkEl = rawLink.takeIf { it.isNotEmpty() }?.let { Jsoup.parseBodyFragment(it).selectFirst("a") }
            val title = linkEl?.text()?.trim()?.ifBlank { null }
                ?: rawLink.takeIf { it.isNotEmpty() && '<' !in it }
            val activityId = obj.text("activity_id_str").ifEmpty { obj.text("activity_id") }.takeIf { athleteId.matches(it) }
                ?: linkEl?.attr("href")?.let { activityHref.find(it)?.groupValues?.get(1) }
            if (id == null && activityId == null) return@mapNotNull null
            CompanionAthlete(
                name = name,
                avatar = avatar,
                id = id,
                activityId = activityId,
                activityTitle = title,
                location = obj.text("location"),
                following = obj.flag("is_following"),
                isPrivate = obj.flag("is_private") == true
            )
        }
    }

    // Only carry controls belonging to this activity's live edit form.
    fun edit(source: String, id: String): EditForm {
        val page = Jsoup.parse(source)
        val form = requireNotNull(page.select("form").singleOrNull {
            it.attr("method").equals("post", true) && it.attr("action") == "/activities/$id"
        })
        val inputs = form.select("input[name]")
        fun input(name: String) = inputs.single { it.attr("name") == name }
        fun component(name: String) = JsonParser.parseString(
            form.select("[data-react-class=$name]").single().attr("data-react-props")
        ).asJsonObject
        fun options(name: String) = form.select("select").single {
            it.attr("name") == "activity[$name]"
        }.select("option")
        fun Element.value() = attr("value")
        fun selected(name: String) = options(name).single { it.hasAttr("selected") }.value()

        require(input("_method").value() == "patch")
        require(input("authenticity_token").value().isNotBlank())
        val description = component("ActivityDescriptionEdit")
        require(description["entityId"].asString == id)
        val visibility = component("VisibilitySetting")
        val tagData = component("ActivityTagInput")
        val options = tagData.getAsJsonArray("tagOptions").map { it.asJsonObject }
        val tags = options.map { option ->
            Tag(option["gqlString"].asString, option.getAsJsonArray("sportTypes").map { it.asString }.toSet())
        }
        val audiences = visibility.getAsJsonArray("options").map { it.asJsonObject["value"].asString }
        val sport = selected("sport_type")
        // Strava enables the run selector in JavaScript after the sport has been chosen.
        val shoeSelect = form.select("select[name]").singleOrNull { it.attr("name") == "activity[athlete_gear_id]" }
        val shoeOptions = shoeSelect?.select("option[value]").orEmpty()
        val shoeId = shoeOptions.firstOrNull { it.hasAttr("selected") }?.value()
        val shoes = shoeOptions.filter { !it.hasAttr("disabled") || it.hasAttr("selected") }
            .associate { it.value() to if (it.value().isBlank()) localized(ModelText.NOT_SPECIFIED_PLURAL) else it.text() }
        val uploader = form.selectFirst("[data-react-class=MediaUploader]")?.let { element: Element ->
            MediaForm.parse(requireNotNull(element.reactProps()), id, description["viewingAthleteId"].asString)
        }
        val initial = Changes(
            input("activity[name]").value(),
            description["activityDescription"].takeUnless { it.isJsonNull }?.asString.orEmpty(),
            form.select("textarea").single { it.attr("name") == "activity[private_note]" }.wholeText(),
            visibility["selectedValue"].asString,
            component("PerceivedExertionInput")["perceivedExertion"].takeUnless { it.isJsonNull }?.asInt,
            options.filter { it["selected"].asBoolean }.map { it["gqlString"].asString }.toSet(),
            sport, shoeId ?: shoes.keys.firstOrNull(), uploader?.entries.orEmpty()
        )
        require(initial.visibility in audiences)
        val preserved = buildList {
            for (el in inputs) {
                val key = el.attr("name")
                if (key !in setOf("utf8", "_method", "authenticity_token", "commit", "activity[hide_from_home]") &&
                    !key.startsWith("activity[stats_visibility][")) continue
                if (el.hasAttr("disabled") || el.attr("type") == "checkbox" && !el.hasAttr("checked")) continue
                add(key to el.value())
            }
            val trainer = tagData.getAsJsonObject("trainerOption")["selected"].asBoolean
            add("activity[trainer]" to if (trainer) "1" else "0")
            for (select in form.select("select[name]")) {
                val key = select.attr("name")
                if (key !in setOf("activity[bike_id]", "activity[selected_polyline_style]")) continue
                val value = select.selectFirst("option[selected]")?.value().orEmpty()
                if (!select.hasAttr("disabled") || value.isNotEmpty()) {
                    add(key to value)
                }
            }
        }
        val headers = page.selectFirst("meta[name=csrf-token]")?.attr("content")?.takeIf { it.isNotBlank() }?.let(::StreamHeaders)
        return EditForm(initial, audiences, options("sport_type").map { it.value() }, tags, preserved, shoes, uploader, headers)
    }
}
