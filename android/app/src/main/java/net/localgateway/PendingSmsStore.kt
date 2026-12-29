package net.localgateway

import android.content.Context
import org.json.JSONArray

/**
 * Durable hand-off between [SmsReceiver] (fires even when the service is
 * dead) and [GatewayService] (drains into the Rust core once running).
 *
 * The receiver only enqueues + (re)starts the service; the service's poller
 * drains continuously. The Rust core deduplicates (same sender/body within
 * 3 s), so a message can safely arrive via both paths.
 */
object PendingSmsStore {

    private const val PREFS = "pending_sms_v1"
    private const val KEY = "queue_json"

    @Synchronized
    fun enqueue(context: Context, smsJson: String) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val arr = JSONArray(prefs.getString(KEY, "[]") ?: "[]")
        arr.put(org.json.JSONObject(smsJson))
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    /** Returns all queued SMS JSON objects and clears the queue. */
    @Synchronized
    fun drainAll(context: Context): List<String> {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY, "[]") ?: "[]"
        prefs.edit().putString(KEY, "[]").apply()
        val out = mutableListOf<String>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                out.add(arr.getJSONObject(i).toString())
            }
        } catch (_: Exception) {
        }
        return out
    }

    @Synchronized
    fun pendingCount(context: Context): Int {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return try {
            JSONArray(prefs.getString(KEY, "[]") ?: "[]").length()
        } catch (_: Exception) {
            0
        }
    }
}
