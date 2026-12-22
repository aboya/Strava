package dev.stride.reader.activity

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import dev.stride.reader.Debug
import dev.stride.reader.Workout
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

// What one response tells about an activity. Null means the response says nothing about the field,
// so a known value stays. False is an explicit answer and replaces true.
internal data class ActivityFacts(val id: String, val race: Boolean? = null)

// A stored activity. updated is the wall clock in milliseconds of the last change.
internal data class ActivityRecord(val id: String, val race: Boolean?, val updated: Long)

// Plain rows by numeric ID. The merge rules live in ActivityStore, so a test table behaves like SQLite.
internal interface ActivityTable {
    fun read(ids: Collection<Long>): Map<Long, ActivityRecord>
    fun write(rows: List<ActivityRecord>)
    fun clear()
}

internal class MemoryActivityTable : ActivityTable {
    private val rows = mutableMapOf<Long, ActivityRecord>()
    @Synchronized override fun read(ids: Collection<Long>) = ids.mapNotNull { id -> rows[id]?.let { id to it } }.toMap()
    @Synchronized override fun write(rows: List<ActivityRecord>) = rows.forEach { this.rows[it.id.toLong()] = it }
    @Synchronized override fun clear() = rows.clear()
}

private class SqliteActivityTable(context: Context) : SQLiteOpenHelper(context, "activities.db", null, 1), ActivityTable {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE activity (id INTEGER PRIMARY KEY, race INTEGER, updated INTEGER NOT NULL)")
    }

    // A new column gets a step here: if (old < 2) db.execSQL("ALTER TABLE activity ADD COLUMN ...").
    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) = Unit

    override fun read(ids: Collection<Long>): Map<Long, ActivityRecord> {
        val result = mutableMapOf<Long, ActivityRecord>()
        // Stay below SQLite's 999 bound parameters on old Android versions.
        for (chunk in ids.distinct().chunked(500)) {
            val marks = chunk.joinToString(",") { "?" }
            readableDatabase.rawQuery("SELECT id, race, updated FROM activity WHERE id IN ($marks)",
                chunk.map(Long::toString).toTypedArray()).use { cursor ->
                while (cursor.moveToNext()) {
                    val id = cursor.getLong(0)
                    val race = if (cursor.isNull(1)) null else cursor.getInt(1) != 0
                    result[id] = ActivityRecord(id.toString(), race, cursor.getLong(2))
                }
            }
        }
        return result
    }

    override fun write(rows: List<ActivityRecord>) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            for (row in rows) {
                db.insertWithOnConflict("activity", null, ContentValues().apply {
                    put("id", row.id.toLong())
                    if (row.race == null) putNull("race") else put("race", if (row.race) 1 else 0)
                    put("updated", row.updated)
                }, SQLiteDatabase.CONFLICT_REPLACE)
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    override fun clear() {
        writableDatabase.delete("activity", null, null)
    }
}

// Facts about activities from every response that carries them, by activity ID. The file lives in the
// app's database directory, survives updates and is removed on logout.
internal object ActivityStore {
    private val lock = Mutex()
    @Volatile private var table: ActivityTable = MemoryActivityTable()
    private val revision = MutableStateFlow(0)
    // Grows after a stored value changes. Screens read again when it moves.
    val changes: StateFlow<Int> = revision.asStateFlow()

    fun attach(context: Context) = synchronized(this) {
        if (table !is SqliteActivityTable) table = SqliteActivityTable(context.applicationContext)
    }

    internal fun use(replacement: ActivityTable) {
        table = replacement
        revision.value++
    }

    private fun key(id: String) = id.takeIf { it.matches(Regex("[1-9][0-9]{0,18}")) }?.toLongOrNull()

    // Returns the number of rows created or changed.
    suspend fun record(facts: List<ActivityFacts>, now: Long = System.currentTimeMillis()): Int = lock.withLock {
        withContext(Dispatchers.IO) {
            // The last fact about an ID in one batch wins, as in the response order.
            val incoming = facts.mapNotNull { fact -> key(fact.id)?.let { it to fact } }.toMap()
            if (incoming.isEmpty()) return@withContext 0
            val stored = table.read(incoming.keys)
            var visible = false
            val rows = incoming.mapNotNull { (id, fact) ->
                val old = stored[id]
                when {
                    old == null -> ActivityRecord(id.toString(), fact.race, now).also { visible = visible || fact.race != null }
                    fact.race != null && fact.race != old.race -> old.copy(race = fact.race, updated = now).also { visible = true }
                    else -> null
                }
            }
            if (rows.isNotEmpty()) table.write(rows)
            if (visible) revision.value++
            rows.size
        }
    }

    // What a response said about its workouts. A failed write must not fail the response that has arrived.
    suspend fun remember(workouts: Collection<Workout>) =
        rememberFacts(workouts.mapNotNull { item -> item.id?.let { ActivityFacts(it, item.race) } })

    suspend fun rememberFacts(facts: List<ActivityFacts>) {
        try {
            record(facts)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Debug.log("Хранилище тренировок: ${Debug.failure(e)}")
        }
    }

    suspend fun read(ids: Collection<String>): Map<String, ActivityRecord> = withContext(Dispatchers.IO) {
        table.read(ids.mapNotNull(::key)).mapKeys { it.key.toString() }
    }

    suspend fun get(id: String) = read(listOf(id))[id]

    suspend fun races(ids: Collection<String>) = read(ids).filterValues { it.race == true }.keys

    suspend fun clear() = lock.withLock {
        withContext(Dispatchers.IO) { table.clear() }
        revision.value++
    }
}
