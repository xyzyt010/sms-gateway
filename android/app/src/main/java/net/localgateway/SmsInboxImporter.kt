package net.localgateway

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Telephony
import android.util.Log
import org.json.JSONObject

/**
 * Backfills the Rust message store with SMS from Android's system inbox that
 * arrived while the gateway was not running and the broadcast receiver did
 * not capture them: app force-stopped, phone switched off, or messages that
 * predate the app install. Requires READ_SMS; silently does nothing without
 * it, so the gateway keeps working with SMS-only permissions.
 *
 * A high-water mark (the newest provider `_id` already scanned) is kept in
 * private SharedPreferences so each sync reads only newly arrived rows. The
 * very first sync imports the newest [MAX_INITIAL] inbox messages. The Rust
 * store deduplicates anything already captured by the live receiver / pending
 * queue, so importing a row twice is harmless.
 *
 * Everything stays on-device: the importer only reads the local SMS provider
 * and hands JSON to the in-process core over JNI.
 */
object SmsInboxImporter {

    private const val TAG = "SmsInboxImporter"
    private const val PREFS = "smsgateway_inbox"
    private const val KEY_LAST_ID = "last_provider_id"
    private const val MAX_INITIAL = 500
    private const val MAX_PER_SYNC = 1000

    /**
     * Reads new inbox rows and returns inbound-SMS JSON strings in the same
     * shape [SmsReceiver] sends to the core (`sender`, `body`, `timestampMs`,
     * optional SIM fields). Advances the watermark for every row read.
     * Returns an empty list when READ_SMS is not granted or on error.
     */
    @Synchronized
    fun readNew(context: Context): List<String> {
        val ctx = context.applicationContext
        val granted = try {
            ctx.checkSelfPermission(android.Manifest.permission.READ_SMS) ==
                PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (!granted) return emptyList()

        val prefs = try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
        val lastId = prefs?.getLong(KEY_LAST_ID, -1L) ?: -1L
        val firstRun = lastId < 0L

        data class Row(
            val providerId: Long,
            val sender: String,
            val body: String,
            val dateMs: Long,
            val subId: Int,
        )

        val rows = mutableListOf<Row>()
        try {
            val uri = Telephony.Sms.Inbox.CONTENT_URI
            val selection = if (firstRun) null else "_id > ?"
            val args = if (firstRun) null else arrayOf(lastId.toString())
            // Newest-first for the initial seed, oldest-first for increments
            // (keeps insertion order chronological and lets the cap resume).
            val sort = if (firstRun) "_id DESC" else "_id ASC"
            val limit = if (firstRun) MAX_INITIAL else MAX_PER_SYNC

            var hasSubId = true
            var cursor: android.database.Cursor? = try {
                ctx.contentResolver.query(
                    uri,
                    arrayOf("_id", "address", "body", "date", "sub_id"),
                    selection, args, sort
                )
            } catch (_: Throwable) {
                null
            }
            if (cursor == null) {
                // Some ROMs hide the sub_id column from non-default SMS apps.
                hasSubId = false
                cursor = ctx.contentResolver.query(
                    uri,
                    arrayOf("_id", "address", "body", "date"),
                    selection, args, sort
                )
            }
            cursor?.use { c ->
                val idIdx = c.getColumnIndex("_id")
                val addrIdx = c.getColumnIndex("address")
                val bodyIdx = c.getColumnIndex("body")
                val dateIdx = c.getColumnIndex("date")
                val subIdx = if (hasSubId) c.getColumnIndex("sub_id") else -1
                while (c.moveToNext() && rows.size < limit) {
                    val body = if (bodyIdx >= 0 && !c.isNull(bodyIdx)) c.getString(bodyIdx) else null
                    if (body == null) continue
                    val sender = if (addrIdx >= 0 && !c.isNull(addrIdx)) {
                        c.getString(addrIdx)?.takeIf { it.isNotBlank() } ?: "unknown"
                    } else "unknown"
                    val date = if (dateIdx >= 0 && !c.isNull(dateIdx)) c.getLong(dateIdx) else 0L
                    val subId = if (subIdx >= 0 && !c.isNull(subIdx)) c.getInt(subIdx) else -1
                    val pid = if (idIdx >= 0 && !c.isNull(idIdx)) c.getLong(idIdx) else 0L
                    rows.add(Row(pid, sender, body, date, subId))
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "inbox query failed: ${t.message}")
            return emptyList()
        }

        if (rows.isEmpty()) return emptyList()
        if (firstRun) rows.reverse() // chronological order

        val sims = try {
            SimInfoProvider.collect(ctx)
        } catch (_: Throwable) {
            emptyList()
        }
        val out = mutableListOf<String>()
        for (r in rows) {
            try {
                val json = JSONObject()
                    .put("sender", r.sender)
                    .put("body", r.body)
                    .put("timestampMs", if (r.dateMs > 0) r.dateMs else System.currentTimeMillis())
                val sim = if (r.subId > 0) sims.firstOrNull { it.subscriptionId == r.subId } else null
                if (sim != null) {
                    json.put("simSlot", sim.slot)
                    json.put("subscriptionId", sim.subscriptionId)
                    if (sim.carrier.isNotEmpty()) json.put("carrier", sim.carrier)
                }
                out.add(json.toString())
            } catch (_: Throwable) {
                // Skip malformed rows; continue with the rest.
            }
        }
        val maxId = rows.maxOf { it.providerId }
        if (prefs != null && maxId > 0) {
            try {
                prefs.edit().putLong(KEY_LAST_ID, maxId).apply()
            } catch (_: Throwable) {
            }
        }
        return out
    }
}
