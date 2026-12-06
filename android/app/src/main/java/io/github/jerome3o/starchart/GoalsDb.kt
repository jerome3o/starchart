package io.github.jerome3o.starchart

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * Goals and their completions, stored only on this phone. Mirrors the
 * schema the server used to hold, so pace maths and the one-time import
 * ([ServerImport]) line up. One helper per process, never closed.
 */
class GoalsDb private constructor(context: Context) :
    SQLiteOpenHelper(context.applicationContext, "goals.db", null, 1) {

    companion object {
        @Volatile
        private var instance: GoalsDb? = null

        fun get(context: Context): GoalsDb =
            instance ?: synchronized(this) {
                instance ?: GoalsDb(context.applicationContext).also { instance = it }
            }
    }

    data class Row(
        val id: Long,
        val name: String,
        val emoji: String?,
        val description: String?,
        val target: Double,
        val periodDays: Int,
        val hoursOffset: Double,
        val sortOrder: Int,
        val archived: Boolean,
    )

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """
            CREATE TABLE goals (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                name TEXT NOT NULL,
                emoji TEXT,
                description TEXT,
                target REAL NOT NULL,
                period_days INTEGER NOT NULL,
                hours_offset REAL NOT NULL DEFAULT 0,
                sort_order INTEGER NOT NULL DEFAULT 0,
                archived INTEGER NOT NULL DEFAULT 0,
                created_at INTEGER NOT NULL
            )
            """.trimIndent()
        )
        db.execSQL(
            """
            CREATE TABLE completions (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                goal_id INTEGER NOT NULL REFERENCES goals(id),
                time INTEGER NOT NULL,
                client_id TEXT,
                failed INTEGER NOT NULL DEFAULT 0,
                deleted_at INTEGER,
                UNIQUE (goal_id, client_id)
            )
            """.trimIndent()
        )
        db.execSQL("CREATE INDEX idx_completions_goal_time ON completions (goal_id, time)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {}

    fun listGoals(includeArchived: Boolean = false): List<Row> {
        val where = if (includeArchived) "" else "WHERE archived = 0"
        return readableDatabase.rawQuery(
            "SELECT id, name, emoji, description, target, period_days, hours_offset, sort_order, archived FROM goals $where ORDER BY sort_order, id",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) add(
                    Row(
                        id = c.getLong(0),
                        name = c.getString(1),
                        emoji = if (c.isNull(2)) null else c.getString(2),
                        description = if (c.isNull(3)) null else c.getString(3),
                        target = c.getDouble(4),
                        periodDays = c.getInt(5),
                        hoursOffset = c.getDouble(6),
                        sortOrder = c.getInt(7),
                        archived = c.getInt(8) != 0,
                    )
                )
            }
        }
    }

    fun getGoal(id: Long): Row? = listGoals(includeArchived = true).find { it.id == id }

    /** Inserts a goal; pass [id] to keep an imported goal's id. Returns the id. */
    fun insertGoal(
        name: String, emoji: String?, description: String?, target: Double, periodDays: Int,
        hoursOffset: Double, sortOrder: Int? = null, id: Long? = null, createdAt: Long = System.currentTimeMillis(),
    ): Long {
        val db = writableDatabase
        val order = sortOrder ?: db.rawQuery("SELECT COALESCE(MAX(sort_order), -1) + 1 FROM goals", null)
            .use { it.moveToFirst(); it.getInt(0) }
        return db.insertOrThrow("goals", null, ContentValues().apply {
            if (id != null) put("id", id)
            put("name", name)
            put("emoji", emoji)
            put("description", description)
            put("target", target)
            put("period_days", periodDays)
            put("hours_offset", hoursOffset)
            put("sort_order", order)
            put("created_at", createdAt)
        })
    }

    fun updateGoal(id: Long, name: String, emoji: String?, description: String?, target: Double, periodDays: Int, hoursOffset: Double) {
        writableDatabase.update("goals", ContentValues().apply {
            put("name", name)
            put("emoji", emoji)
            put("description", description)
            put("target", target)
            put("period_days", periodDays)
            put("hours_offset", hoursOffset)
        }, "id = ?", arrayOf(id.toString()))
    }

    fun archiveGoal(id: Long) {
        writableDatabase.update("goals", ContentValues().apply { put("archived", 1) }, "id = ?", arrayOf(id.toString()))
    }

    /** Adds a completion; a repeated [clientId] for the same goal is ignored. */
    fun addCompletion(goalId: Long, time: Long, clientId: String?, failed: Boolean) {
        writableDatabase.insertWithOnConflict("completions", null, ContentValues().apply {
            put("goal_id", goalId)
            put("time", time)
            put("client_id", clientId)
            put("failed", if (failed) 1 else 0)
        }, SQLiteDatabase.CONFLICT_IGNORE)
    }

    /** Everything logged for [goalId] in [fromMs, toMs), oldest first: 'd' done, 'f' failed. */
    fun sequence(goalId: Long, fromMs: Long, toMs: Long): String =
        readableDatabase.rawQuery(
            """SELECT failed FROM completions WHERE goal_id = ? AND deleted_at IS NULL
               AND time >= ? AND time < ? ORDER BY time ASC, id ASC""",
            arrayOf(goalId.toString(), fromMs.toString(), toMs.toString()),
        ).use { c -> buildString { while (c.moveToNext()) append(if (c.getInt(0) != 0) 'f' else 'd') } }

    /** Soft-deletes the latest entry in [fromMs, toMs); false if there was none. */
    fun undoLatest(goalId: Long, fromMs: Long, toMs: Long): Boolean {
        val db = writableDatabase
        val id = db.rawQuery(
            """SELECT id FROM completions WHERE goal_id = ? AND deleted_at IS NULL
               AND time >= ? AND time < ? ORDER BY time DESC, id DESC LIMIT 1""",
            arrayOf(goalId.toString(), fromMs.toString(), toMs.toString()),
        ).use { if (it.moveToFirst()) it.getLong(0) else null } ?: return false
        db.update("completions", ContentValues().apply { put("deleted_at", System.currentTimeMillis()) }, "id = ?", arrayOf(id.toString()))
        return true
    }

    fun isEmpty(): Boolean =
        readableDatabase.rawQuery("SELECT COUNT(*) FROM goals", null).use { it.moveToFirst(); it.getLong(0) == 0L }
}
