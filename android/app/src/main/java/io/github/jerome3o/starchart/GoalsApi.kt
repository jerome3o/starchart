package io.github.jerome3o.starchart

import android.content.Context
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.UUID

/**
 * Goals, completions, periods and pace, all on this phone (see [GoalsDb]).
 * Same shape as the old server API so the screens and widget didn't change:
 * fixed-length periods anchored to Sunday 2020-01-05 in the phone's timezone,
 * "target by now" moving smoothly through the day, and an optional grace
 * period (hours_offset) before a day counts.
 *
 * Calls touch SQLite; run them off the main thread where convenient.
 */
object GoalsApi {

    private val ANCHOR: LocalDate = LocalDate.of(2020, 1, 5) // a Sunday
    val PERIOD_CHOICES = listOf(7, 14)
    const val MAX_ACTIVE_GOALS = 30

    data class Goal(
        val id: Long,
        val name: String,
        val emoji: String?,
        val target: Double,
        val periodDays: Int,
        val hoursOffset: Double,
        val count: Int,
        val targetByNow: Double,
        val status: String,
        val daysLeft: Int,
        val periodStart: String,
        val periodEnd: String,
        /** What the goal is and why. */
        val description: String? = null,
        /** Logged failures this period (red segments; don't count towards the target). */
        val failed: Int = 0,
        /** Everything logged this period, oldest first: 'd' done, 'f' failed. */
        val sequence: String? = null,
    ) {
        val isBehind get() = status == "behind"
        val complete get() = count >= target

        /**
         * What each bar slot shows, in order (one slot per unit of target).
         * When more was logged than fits, the most recent entries win.
         */
        val slots: String get() {
            val seq = sequence ?: ("d".repeat(count) + "f".repeat(failed))
            val n = Math.ceil(target).toInt().coerceAtLeast(0)
            return if (seq.length > n) seq.takeLast(n) else seq
        }

        /** This goal after logging one more done or failed entry (for instant UI). */
        fun plusEntry(failed: Boolean): Goal = if (failed) {
            copy(failed = this.failed + 1, sequence = (sequence ?: slots) + "f")
        } else {
            copy(
                count = count + 1,
                status = if (count + 1 < targetByNow) "behind" else "on_track",
                sequence = (sequence ?: slots) + "d",
            )
        }
    }

    data class Period(val days: Int, val dayOfPeriod: Int, val fraction: Double, val startDate: String, val endDate: String)

    data class Snapshot(val timezone: String, val periods: Map<Int, Period>, val goals: List<Goal>) {
        fun withGoal(updated: Goal) = copy(goals = goals.map { if (it.id == updated.id) updated else it })
    }

    // --- Period maths ------------------------------------------------------------

    private data class Window(
        val days: Int, val startMs: Long, val endMs: Long, val start: LocalDate,
        val dayOfPeriod: Int, val daysElapsed: Double,
    ) {
        val fraction get() = daysElapsed / days
        val daysLeft get() = days - 1 - dayOfPeriod
        val endDate: LocalDate get() = start.plusDays(days - 1L)
        fun toPeriod() = Period(days, dayOfPeriod, fraction, start.toString(), endDate.toString())
    }

    private fun window(nowMs: Long, zone: ZoneId, days: Int): Window {
        val now = Instant.ofEpochMilli(nowMs).atZone(zone)
        val today = now.toLocalDate()
        val since = ChronoUnit.DAYS.between(ANCHOR, today)
        val dayOfPeriod = (((since % days) + days) % days).toInt()
        val start = today.minusDays(dayOfPeriod.toLong())
        val dayFraction = now.toLocalTime().toSecondOfDay() / 86_400.0
        return Window(
            days = days,
            startMs = start.atStartOfDay(zone).toInstant().toEpochMilli(),
            endMs = start.plusDays(days.toLong()).atStartOfDay(zone).toInstant().toEpochMilli(),
            start = start,
            dayOfPeriod = dayOfPeriod,
            daysElapsed = dayOfPeriod + dayFraction,
        )
    }

    private fun progress(db: GoalsDb, row: GoalsDb.Row, w: Window): Goal {
        val seq = db.sequence(row.id, w.startMs, w.endMs)
        val count = seq.count { it == 'd' }
        val elapsed = (w.daysElapsed - row.hoursOffset / 24).coerceAtLeast(0.0)
        val expected = row.target * (elapsed / w.days)
        return Goal(
            id = row.id, name = row.name, emoji = row.emoji, target = row.target,
            periodDays = row.periodDays, hoursOffset = row.hoursOffset,
            count = count,
            targetByNow = Math.round(expected * 100) / 100.0,
            status = if (count < expected) "behind" else "on_track",
            daysLeft = w.daysLeft,
            periodStart = w.start.toString(), periodEnd = w.endDate.toString(),
            description = row.description,
            failed = seq.count { it == 'f' },
            sequence = seq,
        )
    }

    /** Every active goal with progress for its current period. */
    fun snapshot(context: Context, nowMs: Long = System.currentTimeMillis()): Snapshot {
        val zone = ZoneId.systemDefault()
        val db = GoalsDb.get(context)
        val rows = db.listGoals()
        val windows = rows.map { it.periodDays }.distinct().associateWith { window(nowMs, zone, it) }
        return Snapshot(
            timezone = zone.id,
            periods = windows.mapValues { it.value.toPeriod() },
            goals = rows.map { progress(db, it, windows.getValue(it.periodDays)) },
        )
    }

    private fun goal(context: Context, id: Long): Goal {
        val row = GoalsDb.get(context).getGoal(id) ?: throw IllegalArgumentException("No such goal")
        return progress(GoalsDb.get(context), row, window(System.currentTimeMillis(), ZoneId.systemDefault(), row.periodDays))
    }

    // --- Reads (names kept from the server days) -------------------------------

    /** Recomputes the snapshot, stores it for the widget and refreshes widgets. */
    fun fetch(context: Context): Snapshot = snapshot(context).also { saveCache(context, it) }

    /** Persists the snapshot (read by the widget) and refreshes any widgets. */
    fun saveCache(context: Context, snapshot: Snapshot) {
        try {
            Prefs.get(context).edit()
                .putString(Prefs.KEY_GOALS_CACHE, toJson(snapshot).toString())
                .putLong(Prefs.KEY_GOALS_CACHE_TIME, System.currentTimeMillis())
                .commit()
        } catch (_: Exception) {}
        GoalsWidgetProvider.refresh(context)
    }

    fun cachedAt(context: Context): Long = Prefs.get(context).getLong(Prefs.KEY_GOALS_CACHE_TIME, 0L)

    fun cached(context: Context): Snapshot? =
        Prefs.get(context).getString(Prefs.KEY_GOALS_CACHE, null)?.let {
            try { parseSnapshot(JSONObject(it)) } catch (_: Exception) { null }
        }

    // --- Changes -------------------------------------------------------------------

    private fun validate(name: String, emoji: String?, target: Double, periodDays: Int, hoursOffset: Double, description: String?) {
        require(name.isNotBlank() && name.trim().length <= 60) { "Name must be 1–60 characters" }
        require(emoji == null || emoji.codePointCount(0, emoji.length) <= 4) { "Emoji must be at most 4 characters" }
        require(description == null || description.length <= 1000) { "Description must be at most 1000 characters" }
        require(target > 0 && target <= 500) { "Target must be between 0 and 500" }
        require(periodDays in PERIOD_CHOICES) { "Period must be 7 or 14 days" }
        require(hoursOffset in 0.0..48.0) { "Grace must be 0–48 hours" }
    }

    fun create(context: Context, name: String, emoji: String?, target: Double, periodDays: Int, hoursOffset: Double, description: String?): Goal {
        validate(name, emoji, target, periodDays, hoursOffset, description)
        val db = GoalsDb.get(context)
        require(db.listGoals().size < MAX_ACTIVE_GOALS) { "At most $MAX_ACTIVE_GOALS active goals" }
        val id = db.insertGoal(name.trim(), emoji?.trim()?.ifEmpty { null }, description?.trim()?.ifEmpty { null }, target, periodDays, hoursOffset)
        fetch(context)
        return goal(context, id)
    }

    fun update(context: Context, id: Long, name: String, emoji: String?, target: Double, periodDays: Int, hoursOffset: Double, description: String?): Goal {
        validate(name, emoji, target, periodDays, hoursOffset, description)
        GoalsDb.get(context).updateGoal(id, name.trim(), emoji?.trim()?.ifEmpty { null }, description?.trim()?.ifEmpty { null }, target, periodDays, hoursOffset)
        fetch(context)
        return goal(context, id)
    }

    fun archive(context: Context, id: Long) {
        GoalsDb.get(context).archiveGoal(id)
        fetch(context)
    }

    /**
     * Logs a completion, or with [failed] a failure. [clientId] makes repeats
     * idempotent; pass the same one for the same slide.
     */
    fun logCompletion(context: Context, id: Long, clientId: String? = null, failed: Boolean = false): Goal {
        val db = GoalsDb.get(context)
        val row = db.getGoal(id)
        require(row != null && !row.archived) { "No such goal" }
        db.addCompletion(id, System.currentTimeMillis(), clientId ?: UUID.randomUUID().toString(), failed)
        fetch(context)
        return goal(context, id)
    }

    /** Removes whatever was logged last this period (a completion or a failure). */
    fun undo(context: Context, id: Long): Goal {
        val db = GoalsDb.get(context)
        val row = db.getGoal(id) ?: throw IllegalArgumentException("No such goal")
        val w = window(System.currentTimeMillis(), ZoneId.systemDefault(), row.periodDays)
        db.undoLatest(id, w.startMs, w.endMs)
        fetch(context)
        return goal(context, id)
    }

    // --- Cache (de)serialisation ---------------------------------------------------

    private fun parseSnapshot(json: JSONObject): Snapshot {
        val periods = mutableMapOf<Int, Period>()
        val pObj = json.optJSONObject("periods") ?: JSONObject()
        for (key in pObj.keys()) {
            val p = pObj.getJSONObject(key)
            periods[key.toInt()] = Period(
                days = p.getInt("periodDays"),
                dayOfPeriod = p.getInt("dayOfPeriod"),
                fraction = p.getDouble("fraction"),
                startDate = p.getString("startDate"),
                endDate = p.getString("endDate"),
            )
        }
        val arr = json.getJSONArray("goals")
        val goals = (0 until arr.length()).map { parseGoal(arr.getJSONObject(it)) }
        return Snapshot(json.optString("timezone", "UTC"), periods, goals)
    }

    private fun parseGoal(g: JSONObject) = Goal(
        id = g.getLong("id"),
        name = g.getString("name"),
        emoji = if (g.isNull("emoji")) null else g.optString("emoji").ifEmpty { null },
        target = g.getDouble("target"),
        periodDays = g.getInt("period_days"),
        hoursOffset = g.optDouble("hours_offset", 0.0),
        count = g.getInt("count"),
        targetByNow = g.getDouble("target_by_now"),
        status = g.getString("status"),
        daysLeft = g.getInt("days_left"),
        periodStart = g.getString("period_start"),
        periodEnd = g.getString("period_end"),
        description = if (g.isNull("description")) null else g.optString("description").ifEmpty { null },
        failed = g.optInt("failed", 0),
        sequence = if (g.has("sequence") && !g.isNull("sequence")) g.optString("sequence") else null,
    )

    private fun toJson(s: Snapshot): JSONObject {
        val periods = JSONObject()
        for ((days, p) in s.periods) {
            periods.put(days.toString(), JSONObject()
                .put("periodDays", p.days).put("dayOfPeriod", p.dayOfPeriod).put("fraction", p.fraction)
                .put("startDate", p.startDate).put("endDate", p.endDate))
        }
        val goals = org.json.JSONArray()
        for (g in s.goals) {
            goals.put(JSONObject()
                .put("id", g.id).put("name", g.name).put("emoji", g.emoji ?: JSONObject.NULL)
                .put("target", g.target).put("period_days", g.periodDays).put("hours_offset", g.hoursOffset)
                .put("count", g.count).put("target_by_now", g.targetByNow).put("status", g.status)
                .put("days_left", g.daysLeft).put("period_start", g.periodStart).put("period_end", g.periodEnd)
                .put("description", g.description ?: JSONObject.NULL)
                .put("failed", g.failed)
                .put("sequence", g.sequence ?: JSONObject.NULL))
        }
        return JSONObject().put("timezone", s.timezone).put("periods", periods).put("goals", goals)
    }
}
