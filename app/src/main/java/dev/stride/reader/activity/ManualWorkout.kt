package dev.stride.reader.activity

import dev.stride.reader.FeedParser
import okhttp3.FormBody
import org.jsoup.Jsoup
import org.jsoup.nodes.Element
import java.io.IOException
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.roundToInt

internal class ManualWorkoutException(message: String) : IOException(message)

internal data class ManualWorkoutDraft(
    val title: String,
    val sport: String,
    val date: LocalDate,
    val time: LocalTime,
    val hours: Int,
    val minutes: Int,
    val seconds: Int,
    val distanceKm: Double,
    val description: String = "",
    val visibility: String = "everyone"
) {
    val totalSeconds: Int get() = (hours.coerceAtLeast(0) * 3600) + (minutes.coerceAtLeast(0) * 60) + seconds.coerceAtLeast(0)
}

internal data class ManualWorkoutForm(
    val actionPath: String,
    val csrfToken: String,
    val sports: List<String>,
    val sportFieldName: String,
    val audiences: List<String>,
    val defaultVisibility: String,
    val nameFieldName: String,
    val descriptionFieldName: String?,
    val visibilityFieldName: String?,
    val distanceFieldName: String,
    val distanceUnitFieldName: String?,
    val distanceUnitValue: String,
    val dateFieldName: String,
    val datePattern: String,
    val timeFieldName: String,
    val timeUse12Hour: Boolean,
    val useSplitDurationFields: Boolean,
    val hoursFieldName: String,
    val minutesFieldName: String,
    val secondsFieldName: String,
    val elapsedFieldName: String,
    val preserved: List<Pair<String, String>>
) {
    fun buildBody(draft: ManualWorkoutDraft): FormBody {
        val totalSec = draft.totalSeconds
        require(totalSec > 0) { "Укажите длительность тренировки" }
        require(draft.distanceKm >= 0.0 && !draft.distanceKm.isNaN() && !draft.distanceKm.isInfinite()) {
            "Некорректная дистанция"
        }

        val normHours = totalSec / 3600
        val normMinutes = (totalSec % 3600) / 60
        val normSeconds = totalSec % 60
        val resolvedTitle = draft.title.trim().ifEmpty { ManualWorkoutParser.defaultTitleForSport(draft.sport) }
        val resolvedSport = draft.sport.takeIf { it in sports } ?: sports.firstOrNull() ?: "Run"
        val resolvedVisibility = draft.visibility.takeIf { it in audiences } ?: defaultVisibility

        val formattedDate = draft.date.format(DateTimeFormatter.ofPattern(datePattern, Locale.US))
        val formattedTime = draft.time.format(
            DateTimeFormatter.ofPattern(if (timeUse12Hour) "hh:mm a" else "HH:mm", Locale.US)
        )
        val formattedDistance = formatDistance(draft.distanceKm, distanceUnitValue)

        return FormBody.Builder().apply {
            for ((key, value) in preserved) {
                add(key, value)
            }
            add("authenticity_token", csrfToken)
            add(nameFieldName, resolvedTitle)
            add(sportFieldName, resolvedSport)
            add(distanceFieldName, formattedDistance)
            if (distanceUnitFieldName != null) {
                add(distanceUnitFieldName, distanceUnitValue)
            }
            if (useSplitDurationFields) {
                add(hoursFieldName, normHours.toString())
                add(minutesFieldName, normMinutes.toString())
                add(secondsFieldName, normSeconds.toString())
            } else {
                add(elapsedFieldName, totalSec.toString())
            }
            add(dateFieldName, formattedDate)
            add(timeFieldName, formattedTime)
            if (descriptionFieldName != null) {
                add(descriptionFieldName, draft.description.trim())
            }
            if (visibilityFieldName != null && audiences.isNotEmpty()) {
                add(visibilityFieldName, resolvedVisibility)
            }
        }.build()
    }

    private fun formatDistance(distanceKm: Double, unit: String): String {
        val converted = when (unit.lowercase(Locale.US)) {
            "m", "meter", "meters", "metre", "metres" -> return (distanceKm * 1000.0).roundToInt().toString()
            "mi", "mile", "miles" -> distanceKm * 0.621371
            "yd", "yds", "yard", "yards" -> return (distanceKm * 1093.6133).roundToInt().toString()
            else -> distanceKm
        }
        return if (converted == 0.0) "0" else String.format(Locale.US, "%.2f", converted)
            .trimEnd('0')
            .trimEnd('.')
    }
}

internal object ManualWorkoutParser {
    private val activityIdRedirect = Regex("""/activities/([1-9][0-9]{0,19})(?:[/?#]|$)""")
    private val defaultSports = listOf("Run", "Ride", "Walk", "Hike", "TrailRun", "Swim", "VirtualRide", "Workout")
    private val defaultAudiences = listOf("everyone", "followers_only", "only_me")

    fun defaultTitleForSport(sport: String): String = when (sport) {
        "Run" -> "Пробежка"
        "Ride" -> "Велозаезд"
        "Walk" -> "Прогулка"
        "Hike" -> "Поход"
        "TrailRun" -> "Трейл"
        "Swim" -> "Плавание"
        "VirtualRide" -> "Велотренажёр"
        else -> FeedParser.sports[sport] ?: "Тренировка"
    }

    fun parseForm(html: String): ManualWorkoutForm {
        val doc = Jsoup.parse(html)
        val form = doc.select("form").firstOrNull { f ->
            val action = f.attr("action").trim()
            (action == "/activities" || action.endsWith("/activities")) &&
                f.attr("method").equals("post", ignoreCase = true)
        } ?: doc.select("form").firstOrNull { f ->
            f.selectFirst("input[name*=elapsed_time], input[name*=distance]") != null
        } ?: throw ManualWorkoutException("Не удалось найти форму ручного добавления на Strava")

        val actionPath = form.attr("action").trim().ifBlank { "/activities" }.let {
            if (it.startsWith("http")) runCatching { java.net.URI(it).rawPath }.getOrNull() ?: "/activities" else it
        }

        val csrfToken = form.selectFirst("input[name=authenticity_token]")?.attr("value")?.trim()?.takeIf { it.isNotEmpty() }
            ?: doc.selectFirst("meta[name=csrf-token]")?.attr("content")?.trim()?.takeIf { it.isNotEmpty() }
            ?: throw ManualWorkoutException("Не удалось получить CSRF-токен формы")

        val inputs = form.select("input[name]")
        val selects = form.select("select[name]")
        val textareas = form.select("textarea[name]")

        fun findName(candidates: List<String>, allNames: Collection<String>): String? =
            candidates.firstOrNull { it in allNames }

        val inputNames = inputs.map { it.attr("name") }.toSet()
        val selectNames = selects.map { it.attr("name") }.toSet()
        val textareaNames = textareas.map { it.attr("name") }.toSet()
        val allFieldNames = inputNames + selectNames + textareaNames

        val sportFieldName = findName(listOf("activity[sport_type]", "activity[type]", "sport_type", "type"), selectNames)
            ?: findName(listOf("activity[sport_type]", "activity[type]", "sport_type", "type"), inputNames)
            ?: "activity[sport_type]"
        val sportSelect = selects.firstOrNull { it.attr("name") == sportFieldName }
        val parsedSports = sportSelect?.select("option[value]")
            ?.map { it.attr("value").trim() }
            ?.filter { it.isNotEmpty() }
            ?.distinct()
            .orEmpty()
        val sports = parsedSports.ifEmpty { defaultSports }

        val nameFieldName = findName(listOf("activity[name]", "name"), inputNames) ?: "activity[name]"
        val descriptionFieldName = findName(listOf("activity[description]", "description"), textareaNames + inputNames)
            ?: "activity[description]"

        val distanceFieldName = findName(listOf("activity[distance]", "distance"), inputNames) ?: "activity[distance]"
        val distanceUnitFieldName = findName(listOf("activity[distance_unit]", "distance_unit"), selectNames + inputNames)
        val distanceUnitSelect = distanceUnitFieldName?.let { unitName ->
            selects.firstOrNull { it.attr("name") == unitName }
        }
        val unitOptions = distanceUnitSelect?.select("option[value]")?.map { it.attr("value").trim() }.orEmpty()
        val distanceUnitValue = unitOptions.firstOrNull { it.equals("km", true) || it.equals("kilometers", true) }
            ?: unitOptions.firstOrNull { it.equals("meters", true) || it.equals("m", true) }
            ?: unitOptions.firstOrNull { it.equals("mi", true) || it.equals("miles", true) }
            ?: distanceUnitFieldName?.let { name ->
                inputs.firstOrNull { it.attr("name") == name }?.attr("value")?.trim()?.takeIf { it.isNotEmpty() }
            }
            ?: "km"

        val hoursFieldName = findName(listOf("activity[elapsed_time_hours]", "elapsed_time_hours"), inputNames)
            ?: "activity[elapsed_time_hours]"
        val minutesFieldName = findName(listOf("activity[elapsed_time_minutes]", "elapsed_time_minutes"), inputNames)
            ?: "activity[elapsed_time_minutes]"
        val secondsFieldName = findName(listOf("activity[elapsed_time_seconds]", "elapsed_time_seconds"), inputNames)
            ?: "activity[elapsed_time_seconds]"
        val elapsedFieldName = findName(listOf("activity[elapsed_time]", "elapsed_time"), inputNames)
            ?: "activity[elapsed_time]"
        val useSplitDurationFields = hoursFieldName in inputNames || minutesFieldName in inputNames ||
            elapsedFieldName !in inputNames

        val dateFieldName = findName(listOf("activity[start_date]", "start_date"), inputNames) ?: "activity[start_date]"
        val dateInput = inputs.firstOrNull { it.attr("name") == dateFieldName }
        val datePattern = detectDatePattern(dateInput)

        val timeFieldName = findName(listOf("activity[start_time_of_day]", "start_time_of_day"), inputNames)
            ?: "activity[start_time_of_day]"
        val timeInput = inputs.firstOrNull { it.attr("name") == timeFieldName }
        val timeUse12Hour = detect12HourTime(timeInput)

        val visibilitySelect = selects.firstOrNull {
            it.attr("name") in setOf("activity[visibility]", "visibility")
        }
        val visibilityReact = form.selectFirst("[data-react-class=VisibilitySetting]")?.let { el ->
            runCatching {
                com.google.gson.JsonParser.parseString(el.attr("data-react-props")).asJsonObject
            }.getOrNull()
        }
        val visibilityFieldName = visibilitySelect?.attr("name")
            ?: if (visibilityReact != null || "activity[visibility]" in allFieldNames) "activity[visibility]" else null
        val audiences = when {
            visibilitySelect != null -> visibilitySelect.select("option[value]").map { it.attr("value").trim() }.filter { it.isNotEmpty() }
            visibilityReact != null -> visibilityReact.getAsJsonArray("options")
                ?.mapNotNull { it.asJsonObject["value"]?.asString?.trim()?.takeIf(String::isNotEmpty) }
                .orEmpty()
            else -> emptyList()
        }.ifEmpty { if (visibilityFieldName != null) defaultAudiences else emptyList() }
        val defaultVisibility = visibilitySelect?.selectFirst("option[selected]")?.attr("value")?.trim()
            ?: visibilityReact?.get("selectedValue")?.takeIf { it.isJsonPrimitive }?.asString?.trim()
            ?: audiences.firstOrNull()
            ?: "everyone"

        val managedFields = setOfNotNull(
            "authenticity_token",
            nameFieldName,
            sportFieldName,
            distanceFieldName,
            distanceUnitFieldName,
            hoursFieldName,
            minutesFieldName,
            secondsFieldName,
            elapsedFieldName,
            dateFieldName,
            timeFieldName,
            descriptionFieldName,
            visibilityFieldName
        )

        val preserved = buildList {
            for (el in inputs) {
                val name = el.attr("name").trim()
                if (name.isEmpty() || name in managedFields || el.hasAttr("disabled")) continue
                val type = el.attr("type").lowercase(Locale.US)
                if ((type == "checkbox" || type == "radio") && !el.hasAttr("checked")) continue
                add(name to el.attr("value"))
            }
            for (select in selects) {
                val name = select.attr("name").trim()
                if (name.isEmpty() || name in managedFields || select.hasAttr("disabled")) continue
                val selected = select.selectFirst("option[selected]") ?: select.selectFirst("option[value]")
                if (selected != null) add(name to selected.attr("value"))
            }
        }

        return ManualWorkoutForm(
            actionPath = actionPath,
            csrfToken = csrfToken,
            sports = sports,
            sportFieldName = sportFieldName,
            audiences = audiences,
            defaultVisibility = defaultVisibility,
            nameFieldName = nameFieldName,
            descriptionFieldName = descriptionFieldName,
            visibilityFieldName = visibilityFieldName,
            distanceFieldName = distanceFieldName,
            distanceUnitFieldName = distanceUnitFieldName,
            distanceUnitValue = distanceUnitValue,
            dateFieldName = dateFieldName,
            datePattern = datePattern,
            timeFieldName = timeFieldName,
            timeUse12Hour = timeUse12Hour,
            useSplitDurationFields = useSplitDurationFields,
            hoursFieldName = hoursFieldName,
            minutesFieldName = minutesFieldName,
            secondsFieldName = secondsFieldName,
            elapsedFieldName = elapsedFieldName,
            preserved = preserved
        )
    }

    fun parseRedirectActivityId(pathOrUrl: String): String? =
        activityIdRedirect.find(pathOrUrl)?.groupValues?.get(1)

    fun parseFormError(html: String): String? {
        val doc = Jsoup.parse(html)
        val selectors = listOf(
            ".error_explanation li",
            ".alert-message",
            ".alert-danger",
            ".alert-error",
            ".errors li",
            ".field_with_errors .message",
            "[role=alert]"
        )
        for (selector in selectors) {
            val text = doc.select(selector).map { it.text().trim() }.filter { it.isNotEmpty() }.distinct()
            if (text.isNotEmpty()) return text.joinToString("; ")
        }
        return null
    }

    private fun detectDatePattern(input: Element?): String {
        if (input == null) return "MM/dd/yyyy"
        if (input.attr("type").equals("date", ignoreCase = true)) return "yyyy-MM-dd"
        val sample = listOf(input.attr("value"), input.attr("placeholder"))
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()
        return when {
            Regex("""\d{4}-\d{2}-\d{2}""").containsMatchIn(sample) -> "yyyy-MM-dd"
            Regex("""\d{2}\.\d{2}\.\d{4}""").containsMatchIn(sample) -> "dd.MM.yyyy"
            Regex("""\d{1,2}/\d{1,2}/\d{4}""").containsMatchIn(sample) -> "MM/dd/yyyy"
            else -> "MM/dd/yyyy"
        }
    }

    private fun detect12HourTime(input: Element?): Boolean {
        if (input == null) return true
        if (input.attr("type").equals("time", ignoreCase = true)) return false
        val sample = listOf(input.attr("value"), input.attr("placeholder"))
            .firstOrNull { it.isNotBlank() }
            ?.trim()
            .orEmpty()
        if (sample.isEmpty()) return true
        if (Regex("""\b(?:am|pm)\b""", RegexOption.IGNORE_CASE).containsMatchIn(sample)) return true
        if (Regex("""^\d{1,2}:\d{2}$""").matches(sample)) return false
        return true
    }
}
