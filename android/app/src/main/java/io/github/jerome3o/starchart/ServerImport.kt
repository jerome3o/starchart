package io.github.jerome3o.starchart

import android.app.AlarmManager
import android.content.Context
import android.util.Log
import androidx.work.WorkManager
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * One-time move from the old server to this phone, run on the first launch of
 * the local-only build:
 *
 * 1. If the phone was still linked, copy every active goal and its full
 *    completion history down into [GoalsDb] (keeping ids, so the widget's
 *    placed rows still match).
 * 2. Revoke the device token on the server and delete it here.
 * 3. Cancel the old sync / schedule background jobs and forget the
 *    server-driven alarms, whose code is gone.
 *
 * If the import fails (offline, server down) it is retried on the next
 * launch; the token is only dropped after a successful copy. Nothing is ever
 * uploaded.
 */
object ServerImport {

    private const val TAG = "ServerImport"
    private const val SERVER_URL = "https://starchart.fly.dev"
    private const val KEY_DONE = "server_import_done"

    // Left over from the server-linked builds.
    private const val SYNC_PREFS = "sync"
    private const val SYNC_KEY_TOKEN = "device_token"
    private const val SCHEDULE_PREFS = "schedules"
    private val OLD_WORK = listOf("sync-fixes", "sync-now")

    @Volatile private var running = false

    fun isDone(context: Context) = Prefs.get(context).getBoolean(KEY_DONE, false)

    /** Runs the migration on a background thread if it hasn't completed; [onDone] runs on that thread. */
    fun runAsync(context: Context, onDone: (imported: Boolean) -> Unit = {}) {
        val app = context.applicationContext
        if (isDone(app) || running) return
        running = true
        Thread {
            val imported = try {
                run(app)
            } catch (e: Exception) {
                Log.w(TAG, "Import failed; will retry next launch", e)
                false
            } finally {
                running = false
            }
            onDone(imported)
        }.start()
    }

    /** Returns true if goals were copied down. Throws if a linked import fails. */
    private fun run(context: Context): Boolean {
        val sync = context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
        val token = sync.getString(SYNC_KEY_TOKEN, null)
        var imported = false
        if (!token.isNullOrEmpty() && GoalsDb.get(context).isEmpty()) {
            imported = try {
                importGoals(context, token)
                true
            } catch (_: RevokedException) {
                false // token already dead on the server: nothing we can copy
            }
        }
        if (!token.isNullOrEmpty()) {
            try { request("POST", "/api/device/unlink", token, JSONObject()) } catch (_: Exception) {}
        }
        cleanUpOldBuild(context)
        sync.edit().clear().commit()
        Prefs.get(context).edit()
            .putBoolean(KEY_DONE, true)
            .remove(Prefs.KEY_CHAT_HISTORY)
            .commit()
        GoalsApi.fetch(context)
        return imported
    }

    private fun importGoals(context: Context, token: String) {
        val tz = java.time.ZoneId.systemDefault().id
        val goals = request("GET", "/api/goals?tz=${android.net.Uri.encode(tz)}", token).getJSONArray("goals")
        // Fetch everything first, so a network failure leaves the local DB untouched.
        val now = System.currentTimeMillis() + 86_400_000L
        val history = (0 until goals.length()).map { i ->
            val g = goals.getJSONObject(i)
            g to request("GET", "/api/goals/${g.getLong("id")}/completions?from=0&to=$now", token)
                .getJSONArray("completions")
        }
        val db = GoalsDb.get(context).writableDatabase
        db.beginTransaction()
        try {
            val store = GoalsDb.get(context)
            for ((g, completions) in history) {
                val id = g.getLong("id")
                store.insertGoal(
                    name = g.getString("name"),
                    emoji = if (g.isNull("emoji")) null else g.optString("emoji").ifEmpty { null },
                    description = if (g.isNull("description")) null else g.optString("description").ifEmpty { null },
                    target = g.getDouble("target"),
                    periodDays = g.getInt("period_days"),
                    hoursOffset = g.optDouble("hours_offset", 0.0),
                    sortOrder = g.optInt("sort_order", 0),
                    id = id,
                )
                for (j in 0 until completions.length()) {
                    val c = completions.getJSONObject(j)
                    store.addCompletion(
                        goalId = id,
                        time = c.getLong("time"),
                        clientId = "import-${c.getLong("id")}",
                        failed = c.optInt("failed", 0) != 0 || c.optBoolean("failed", false),
                    )
                }
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Stops jobs and alarms whose code no longer exists in this build. */
    private fun cleanUpOldBuild(context: Context) {
        val wm = WorkManager.getInstance(context)
        OLD_WORK.forEach { wm.cancelUniqueWork(it) }
        wm.pruneWork()
        val schedules = context.getSharedPreferences(SCHEDULE_PREFS, Context.MODE_PRIVATE)
        // Old alarms pointed at a receiver that's gone, so they'd fire into nothing;
        // drop any pending ones and the notifications they may have left pinned.
        try {
            val ids = org.json.JSONArray(schedules.getString("items", "[]"))
            val nm = androidx.core.app.NotificationManagerCompat.from(context)
            val am = context.getSystemService(AlarmManager::class.java)
            for (i in 0 until ids.length()) {
                val id = ids.getJSONObject(i).getLong("id")
                nm.cancel(50_000 + (id % 1_000_000).toInt())
                val intent = android.content.Intent().setClassName(context, "${context.packageName}.ScheduleReceiver")
                val pi = android.app.PendingIntent.getBroadcast(
                    context, id.toInt(), intent,
                    android.app.PendingIntent.FLAG_NO_CREATE or android.app.PendingIntent.FLAG_IMMUTABLE,
                )
                if (pi != null) am.cancel(pi)
            }
        } catch (_: Exception) {}
        schedules.edit().clear().commit()
    }

    private class RevokedException : IOException("device token no longer valid")

    private fun request(method: String, path: String, token: String, body: JSONObject? = null): JSONObject {
        val connection = URL(SERVER_URL + path).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = method
            connection.connectTimeout = 15_000
            connection.readTimeout = 30_000
            connection.setRequestProperty("Authorization", "Bearer $token")
            if (body != null) {
                connection.setRequestProperty("Content-Type", "application/json")
                connection.doOutput = true
                connection.outputStream.use { it.write(body.toString().toByteArray()) }
            }
            val code = connection.responseCode
            if (code == 401) throw RevokedException()
            if (code !in 200..299) throw IOException("HTTP $code from $path")
            return JSONObject(connection.inputStream.use { it.readBytes().decodeToString() })
        } finally {
            connection.disconnect()
        }
    }
}
