package dev.stride.reader

import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** The texts of the application in unit tests, where android.content.res.Resources only throws. */
class TestTexts : TextSource {
    override fun get(id: Int, args: Array<out Any?>) = format(names[id] ?: error("No string resource with id $id"), args)

    override fun get(key: ModelText, args: Array<out Any?>) = format("model_" + key.name.lowercase(), args)

    private fun format(name: String, args: Array<out Any?>): String {
        val text = strings[name] ?: error("No string $name")
        return if (args.isEmpty()) text else String.format(Locale.ROOT, text, *args)
    }

    companion object {
        val root: File = generateSequence(File("").absoluteFile) { it.parentFile }.first { File(it, "settings.gradle").exists() }

        /** Every strings.xml of the project with its raw entries. */
        val files: Map<String, Map<String, String>> = listOf("core/model", "core/strava", "core/ui", "recording", "app").associateWith { module ->
            val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
                .parse(File(root, "$module/src/main/res/values/strings.xml")).getElementsByTagName("string")
            (0 until nodes.length).associate { nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent }
        }

        val strings: Map<String, String> = files.values.flatMap { it.entries }.associate { it.key to unescape(it.value) }

        // R classes of the modules on the class path of the running test.
        private val names: Map<Int, String> = buildMap {
            for (space in listOf("dev.stride.reader", "dev.stride.reader.strava", "dev.stride.reader.ui", "dev.stride.reader.record")) {
                val fields = try {
                    Class.forName("$space.R\$string").fields
                } catch (_: ClassNotFoundException) {
                    continue
                }
                for (field in fields) {
                    val other = put(field.getInt(null), field.name)
                    check(other == null || other == field.name) { "Strings ${field.name} and $other share an id" }
                }
            }
        }

        // The rules of Android: a quoted text keeps its spaces, a backslash escapes the next character.
        private fun unescape(raw: String): String {
            val text = raw.trim()
            val body = if (text.length > 1 && text.startsWith('"') && text.endsWith('"')) text.substring(1, text.length - 1) else text
            return Regex("""\\(.)""").replace(body) { if (it.groupValues[1] == "n") "\n" else it.groupValues[1] }
        }
    }
}
