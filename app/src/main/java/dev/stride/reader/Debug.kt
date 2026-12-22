package dev.stride.reader

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.flow.MutableSharedFlow
import org.jsoup.Jsoup

internal data class DebugCommand(val name: String, val id: String?, val comment: String?, val personName: String?)

// Debuggable builds only. The sender must hold android.permission.DUMP, which adb shell has
// and ordinary apps do not. Logs carry ids, counters and page structure, never cookies or tokens.
//   adb shell am broadcast -a dev.stride.reader.DEBUG --es cmd state
//   adb logcat -s StrideDebug
internal object Debug {
    const val ACTION = "dev.stride.reader.DEBUG"
    private const val TAG = "StrideDebug"
    private val numericId = Regex("[0-9]{1,20}")
    val commands = MutableSharedFlow<DebugCommand>(extraBufferCapacity = 8)

    const val USAGE = "cmd: state | feed [name=mine|following] | more [name=…] | refresh [name=…] | discussion id=A | likers id=A [comment=C] | " +
        "athlete id=P [name=N] | back | fetch_likers id=A | fetch_likers comment=C | probe_athlete id=P | my_profile | profile_tabs | workout_results | " +
        "segment_map [id=S] [name=starred|created|hidden] | segment_check | probe_streams id=A | probe_activity id=A | probe_manual | calendar [id=YEAR] | calendar_open id=A"

    fun log(text: String) {
        if (!BuildConfig.DEBUG) return
        text.chunked(3500).forEach { Log.i(TAG, it) }
    }

    fun register(context: Context, screen: () -> Screen): BroadcastReceiver? {
        if (!BuildConfig.DEBUG) return null
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return null
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                val name = intent.getStringExtra("cmd")?.trim()?.lowercase()
                if (name.isNullOrEmpty()) return log(USAGE)
                fun id(key: String) = intent.getStringExtra(key)?.trim()?.also {
                    if (!it.matches(numericId)) log("$key: ожидается число")
                }?.takeIf { it.matches(numericId) }
                if (name == "state" && context is MainActivity) {
                    log("navigation lifecycle=${context.lifecycle.currentState}")
                }
                val command = DebugCommand(name, id("id"), id("comment"), intent.getStringExtra("name")?.take(80))
                if (commands.subscriptionCount.value == 0) return log("Лента не открыта. screen=${screen()}")
                if (!commands.tryEmit(command)) log("Очередь команд занята")
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(ACTION), "android.permission.DUMP", null,
            ContextCompat.RECEIVER_EXPORTED)
        log("Отладочные команды включены. $USAGE")
        return receiver
    }

    fun failure(error: Throwable) = when (error) {
        is LoginRequired -> "требуется вход"
        is HttpFailure -> "HTTP ${error.status}"
        else -> error.javaClass.simpleName + (error.message?.let { ": ${it.take(200)}" } ?: "")
    }

    // Stream names, lengths and what the charts receive. No coordinates are requested.
    fun describeStreams(body: String, item: Workout): String {
        val data = runCatching { com.google.gson.JsonParser.parseString(body).asJsonObject }.getOrNull()
            ?: return "Ответ не JSON: ${body.length} символов"
        val keys = data.entrySet().joinToString { (key, value) ->
            "$key=" + if (value.isJsonArray) value.asJsonArray.size().toString() else value.javaClass.simpleName
        }
        val profile = runCatching {
            parseProfile(body, item.stats.movingSeconds, item.stats.elapsedSeconds)
        }
        val parsed = profile.exceptionOrNull()?.let(::failure) ?: profile.getOrNull()?.let { p ->
            "heart=${p.heart.size} pace=${p.pace.size} power=${p.power.size} estimated=${p.estimatedPower} curves=" +
                (p.curves?.let { "pace=${it.pace.size} high=${it.heartHigh.size} low=${it.heartLow.size} power=${it.power.size}" } ?: "null") +
                "\nВысота: набор=${p.gain} по км=${p.splits.map { "+${it.climb}/-${it.descent}" }} Strava=${item.stat(MetricLabel.ELEVATION)}"
        }
        return "sport=${item.sport} ряды: $keys\nРазбор: $parsed"
    }

    // Which power and sport markers an activity page carries. Short fragments around keywords only.
    fun describeActivityPage(html: String, details: ActivityPage): String {
        val keywords = listOf("watts", "power", "Power", "stryd", "Stryd", "activity_type", "\"type\"", "sport_type",
            "device_watts", "has_power", "showLaps", "streams")
        val found = keywords.joinToString("\n") { key ->
            val at = Regex(Regex.escape(key)).findAll(html).map { it.range.first }.toList()
            val sample = at.take(3).joinToString(" | ") { i ->
                html.substring((i - 60).coerceAtLeast(0), (i + 80).coerceAtMost(html.length))
                    .replace(Regex("\\s+"), " ").replace(Regex("[A-Za-z0-9+/=_-]{40,}"), "…")
            }
            "  $key: ${at.size}" + if (sample.isNotEmpty()) " → $sample" else ""
        }
        return "Страница ${details.workout.id}: ${html.length} символов, streams=${details.streams != null}, " +
            "laps=${details.showLaps}\nПоказатели: ${details.workout.metrics.joinToString { "${it.label}=${it.value}" }}\n$found"
    }

    // Shape of an athlete page for adjusting parseAthletePage. Only names of structures and counts.
    fun describeAthletePage(html: String, id: String): String {
        val page = Jsoup.parse(html)
        val selectors = listOf(".profile-heading", ".athlete-name", ".location", ".description-content",
            "meta[property=og:title]", "meta[property=og:image]", "script#__NEXT_DATA__", "[data-react-class]",
            "[data-react-props]", "a[href*=/follows]", "a[href*=/athletes/$id/follows]")
        val found = selectors.joinToString("\n") { "  $it: ${page.select(it).size}" }
        val react = page.select("[data-react-class]").map { it.attr("data-react-class") }.distinct().take(20)
        val next = page.selectFirst("script#__NEXT_DATA__")?.data()?.let { data ->
            runCatching {
                com.google.gson.JsonParser.parseString(data).asJsonObject.getAsJsonObject("props")
                    ?.getAsJsonObject("pageProps")?.keySet()?.toList()
            }.getOrNull()
        }
        val follows = page.select("a[href*=/follows]").map { it.attr("href").substringBefore('#') }.distinct().take(10)
        val classes = page.select("[class*=profile], [class*=Profile], [class*=athlete], [class*=Athlete]")
            .flatMap { it.classNames() }.filter { it.contains("rofile") || it.contains("thlete") }.distinct().take(40)
        val parsed = parseAthletePage(html, id)
        return buildString {
            appendLine("Страница /athletes/$id: ${html.length} символов, title=${page.title().length} символов")
            appendLine("Селекторы:")
            appendLine(found)
            appendLine("data-react-class: $react")
            appendLine("__NEXT_DATA__ pageProps: $next")
            appendLine("Ссылки follows: $follows")
            appendLine("Классы profile/athlete: $classes")
            append("Разбор: name=${parsed.name != null} avatar=${parsed.avatar != null} location=${parsed.location != null} " +
                "bio=${parsed.bio != null} followers=${parsed.followers} following=${parsed.following}")
        }
    }

    // Structure of /upload/manual without exposing tokens or user identifiers.
    fun describeManualUploadForm(html: String): String {
        val page = Jsoup.parse(html)
        val forms = page.select("form")
        return buildString {
            appendLine("Страница /upload/manual: ${html.length} символов, title=${page.title()}, forms=${forms.size}")
            forms.forEachIndexed { idx, f ->
                val action = f.attr("action")
                val method = f.attr("method")
                val id = f.attr("id")
                val cls = f.attr("class")
                appendLine("form[$idx] method=$method action=$action id=$id class=$cls")
                if (action.contains("activities") || forms.size <= 4) {
                    f.select("input[name]").forEach { el ->
                        val name = el.attr("name")
                        val value = if (name.contains("token", true) || name.contains("csrf", true)) "<token:${el.attr("value").length}>"
                            else el.attr("value").take(40)
                        appendLine("  input name=$name type=${el.attr("type")} val='$value' ph='${el.attr("placeholder").take(40)}' dis=${el.hasAttr("disabled")} chk=${el.hasAttr("checked")}")
                    }
                    f.select("select[name]").forEach { sel ->
                        val opts = sel.select("option[value]").map { o ->
                            (if (o.hasAttr("selected")) "*" else "") + o.attr("value")
                        }
                        appendLine("  select name=${sel.attr("name")} dis=${sel.hasAttr("disabled")} opts(${opts.size})=${opts.take(12)}")
                    }
                    f.select("textarea[name]").forEach { ta ->
                        appendLine("  textarea name=${ta.attr("name")} dis=${ta.hasAttr("disabled")}")
                    }
                    f.select("[data-react-class]").forEach { el ->
                        val clsName = el.attr("data-react-class")
                        val props = runCatching {
                            com.google.gson.JsonParser.parseString(el.attr("data-react-props")).asJsonObject.keySet().toList()
                        }.getOrNull()
                        appendLine("  react class=$clsName keys=$props")
                    }
                }
            }
            val pageReact = page.select("[data-react-class]").map { it.attr("data-react-class") }.distinct()
            appendLine("all data-react-class=$pageReact")
            val parsed = runCatching { dev.stride.reader.activity.ManualWorkoutParser.parseForm(html) }
            append(parsed.fold(
                onSuccess = { form ->
                    "parsed: action=${form.actionPath} sport=${form.sportFieldName}(${form.sports.size}:${form.sports.take(5)}) " +
                        "dist=${form.distanceFieldName} unit=${form.distanceUnitFieldName}:${form.distanceUnitValue} " +
                        "split=${form.useSplitDurationFields}(${form.hoursFieldName}/${form.minutesFieldName}/${form.secondsFieldName}/${form.elapsedFieldName}) " +
                        "date=${form.dateFieldName}(${form.datePattern}) time=${form.timeFieldName}(12h=${form.timeUse12Hour}) " +
                        "vis=${form.visibilityFieldName}:${form.defaultVisibility}(${form.audiences}) preserved=${form.preserved.map { it.first }}"
                },
                onFailure = { "parseError=${failure(it)}" }
            ))
        }
    }
}
