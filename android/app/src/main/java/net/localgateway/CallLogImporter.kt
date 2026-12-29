package net.localgateway

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.CallLog
import android.util.Log
import org.json.JSONObject

/**
 * Backfills the Rust call store with rows from Android's system call log
 * (calls that happened while the gateway was off or before it was installed).
 * Requires READ_CALL_LOG; silently does nothing without it.
 *
 * Mirrors [SmsInboxImporter]: a high-water mark (newest provider `_id`
 * already scanned) is kept in private SharedPreferences; the first sync
 * imports the newest [MAX_INITIAL] rows, later syncs only newer rows. The Rust
 * store deduplicates by provider id and merges rows that overlap calls
 * already captured live.
 *
 * Everything stays on-device: the importer only reads the local call log
 * provider and hands JSON to the in-process core over JNI.
 */
object CallLogImporter {

    private const val TAG = "CallLogImporter"
    private const val PREFS = "smsgateway_calllog"
    private const val KEY_LAST_ID = "last_provider_id"
    private const val MAX_INITIAL = 300
    private const val MAX_PER_SYNC = 1000

    data class Row(
        val providerId: Long,
        val number: String,
        val dateMs: Long,
        val durationSec: Long,
        val type: Int,
        val accountId: String?,
    )

    /**
     * Reads new call-log rows and returns JSON strings for the Rust core's
     * `source: "call_log"` path. Advances the watermark for every row read.
     * Returns an empty list when READ_CALL_LOG is not granted or on error.
     */
    @Synchronized
    fun readNew(context: Context): List<String> {
        val ctx = context.applicationContext
        val granted = try {
            ctx.checkSelfPermission(Manifest.permission.READ_CALL_LOG) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        if (!granted) return emptyList()

        val prefs = try {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        } catch (_: Throwable) {
            null
        }
        val lastId = try {
            prefs?.getLong(KEY_LAST_ID, -1L) ?: -1L
        } catch (_: Throwable) {
            -1L
        }
        val firstRun = lastId < 0L

        val rows = mutableListOf<Row>()
        try {
            val uri = CallLog.Calls.CONTENT_URI
            val selection = if (firstRun) null else "_id > ?"
            val args = if (firstRun) null else arrayOf(lastId.toString())
            val sort = if (firstRun) "_id DESC" else "_id ASC"
            val limit = if (firstRun) MAX_INITIAL else MAX_PER_SYNC

            var cursor: android.database.Cursor? = null
            try {
                cursor = ctx.contentResolver.query(
                    uri,
                    arrayOf(
                        "_id", CallLog.Calls.NUMBER, CallLog.Calls.DATE,
                        CallLog.Calls.DURATION, CallLog.Calls.TYPE, CallLog.Calls.PHONE_ACCOUNT_ID,
                    ),
                    selection, args, sort,
                )
            } catch (_: Throwable) {
                cursor = null
            }
            val hasAccount: Boolean
            if (cursor == null) {
                // Some ROMs hide the subscription/account column from non-default dialers.
                hasAccount = false
                cursor = ctx.contentResolver.query(
                    uri,
                    arrayOf("_id", CallLog.Calls.NUMBER, CallLog.Calls.DATE, CallLog.Calls.DURATION, CallLog.Calls.TYPE),
                    selection, args, sort,
                )
            } else {
                hasAccount = true
            }
            cursor?.use { c ->
                val idIdx = c.getColumnIndex("_id")
                val numIdx = c.getColumnIndex(CallLog.Calls.NUMBER)
                val dateIdx = c.getColumnIndex(CallLog.Calls.DATE)
                val durIdx = c.getColumnIndex(CallLog.Calls.DURATION)
                val typeIdx = c.getColumnIndex(CallLog.Calls.TYPE)
                val acctIdx = if (hasAccount) c.getColumnIndex(CallLog.Calls.PHONE_ACCOUNT_ID) else -1
                while (c.moveToNext() && rows.size < limit) {
                    val pid = if (idIdx >= 0 && !c.isNull(idIdx)) c.getLong(idIdx) else 0L
                    val number = if (numIdx >= 0 && !c.isNull(numIdx)) c.getString(numIdx) ?: "" else ""
                    val date = if (dateIdx >= 0 && !c.isNull(dateIdx)) c.getLong(dateIdx) else 0L
                    val duration = if (durIdx >= 0 && !c.isNull(durIdx)) c.getLong(durIdx) else 0L
                    val type = if (typeIdx >= 0 && !c.isNull(typeIdx)) c.getInt(typeIdx) else -1
                    val acct = if (acctIdx >= 0 && !c.isNull(acctIdx)) c.getString(acctIdx) else null
                    rows.add(Row(pid, number, date, duration, type, acct))
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "call log query failed: ${t.message}")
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
            val mapped = mapType(r.type, r.durationSec) ?: continue
            try {
                val json = JSONObject()
                    .put("source", "call_log")
                    .put("direction", mapped.first)
                    .put("peer", r.number.trim())
                    .put("state", mapped.second)
                    .put("timestampMs", if (r.dateMs > 0) r.dateMs else System.currentTimeMillis())
                    .put("durationSec", r.durationSec.coerceAtLeast(0))
                    .put("providerId", r.providerId)
                mapped.third?.let { if (it.isNotEmpty()) json.put("disconnectCause", it) }
                val subId = r.accountId?.trim()?.toIntOrNull()
                if (subId != null && subId > 0) {
                    json.put("subscriptionId", subId)
                    sims.firstOrNull { it.subscriptionId == subId }?.let {
                        json.put("simSlot", it.slot)
                        if (it.carrier.isNotEmpty()) json.put("carrier", it.carrier)
                    }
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

    /**
     * Maps a CallLog row type/duration to (direction, state, disconnectCause).
     * Returns null for row types that are not real calls (e.g. unknown types).
     */
    fun mapType(type: Int, durationSec: Long): Triple<String, String, String?>? = when (type) {
        CallLog.Calls.INCOMING_TYPE ->
            if (durationSec > 0) Triple("in", "ended", null) else Triple("in", "missed", "missed")
        CallLog.Calls.MISSED_TYPE -> Triple("in", "missed", "missed")
        CallLog.Calls.OUTGOING_TYPE -> Triple("out", "ended", null)
        CallLog.Calls.REJECTED_TYPE -> Triple("in", "rejected", "rejected")
        CallLog.Calls.BLOCKED_TYPE -> Triple("in", "rejected", "blocked")
        CallLog.Calls.VOICEMAIL_TYPE -> Triple("in", "ended", "voicemail")
        CallLog.Calls.ANSWERED_EXTERNALLY_TYPE ->
            if (durationSec > 0) Triple("in", "ended", "answered_elsewhere") else Triple("in", "missed", "missed")
        else -> null
    }
}
