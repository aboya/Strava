package dev.stride.reader

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.TypeAdapter
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonWriter
import java.io.File
import java.lang.reflect.Modifier
import java.time.Instant

// Loaded pages of each tab in the app's cache directory, so a restart shows them at once.
// Entries updated more than a month ago drop out, and so does a file not refreshed for a month.
// Form tokens never get here: FeedActions stays in memory.
internal class FeedCache(private val dir: File) {
    data class Snapshot(val schema: Int, val savedAt: Long, val athlete: String?, val workouts: List<Workout>,
                        val next: Cursor?, val athleteStats: AthleteStats?, val week: WeekHistory?)

    private fun file(type: FeedType) = File(dir, "feed-${type.wire}.json")

    fun read(type: FeedType): Snapshot? {
        val file = file(type)
        if (!file.isFile) return null
        val snapshot = runCatching { file.reader().use { gson.fromJson(it, Snapshot::class.java) } }.getOrNull()
        if (snapshot?.schema == schema && System.currentTimeMillis() - snapshot.savedAt < KEEP) return snapshot
        file.delete()
        return null
    }

    @Synchronized
    fun write(type: FeedType, feed: Feed, savedAt: Long, week: WeekHistory? = null) {
        val kept = feed.trim(LIMIT, (System.currentTimeMillis() - KEEP) / 1000)
        dir.mkdirs()
        val temporary = File(dir, "feed-${type.wire}.tmp")
        temporary.writer().use {
            gson.toJson(Snapshot(schema, savedAt, kept.athlete, kept.workouts, kept.next, kept.athleteStats, week), it)
        }
        if (!temporary.renameTo(file(type))) temporary.delete()
    }

    fun clear(type: FeedType) {
        file(type).delete()
    }

    fun clear() {
        FeedType.entries.forEach(::clear)
    }

    companion object {
        const val LIMIT = 200
        const val KEEP = 30L * 24 * 60 * 60 * 1000

        private val gson: Gson = GsonBuilder()
            .registerTypeAdapter(Instant::class.java, object : TypeAdapter<Instant>() {
                override fun write(out: JsonWriter, value: Instant?) {
                    if (value == null) out.nullValue() else out.value(value.toEpochMilli())
                }
                override fun read(input: JsonReader): Instant? =
                    if (input.peek() == com.google.gson.stream.JsonToken.NULL) null.also { input.nextNull() }
                    else Instant.ofEpochMilli(input.nextLong())
            })
            .registerTypeAdapter(IntRange::class.java, object : TypeAdapter<IntRange>() {
                override fun write(out: JsonWriter, value: IntRange?) {
                    if (value == null) out.nullValue() else out.beginArray().value(value.first).value(value.last).endArray()
                }
                override fun read(input: JsonReader): IntRange? {
                    if (input.peek() == com.google.gson.stream.JsonToken.NULL) return null.also { input.nextNull() }
                    input.beginArray()
                    val range = input.nextInt()..input.nextInt()
                    input.endArray()
                    return range
                }
            })
            .create()

        // Gson fills fields without constructors, so a field added to the model would come back null.
        // The layout of the stored classes is part of the key, and any change drops the old file.
        // So is the parser version: a refresh replaces only the first page, older ones stay as parsed.
        val schema = listOf(Snapshot::class.java, AthleteStats::class.java, Workout::class.java, Metric::class.java, Photo::class.java,
            Comment::class.java, Person::class.java, Challenge::class.java, Position::class.java, Cursor::class.java,
            Award::class.java, Highlight::class.java, WeekHistory::class.java, TrainingStat::class.java)
            .joinToString(";", "parser${FeedParser.VERSION};") { type ->
                type.name + type.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }
                    .sortedBy { it.name }.joinToString(",") { it.name + ":" + it.genericType }
            }.hashCode()
    }
}
