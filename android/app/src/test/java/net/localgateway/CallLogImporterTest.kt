package net.localgateway

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.provider.CallLog
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * JVM test for the call-log history backfill (call events/control while the
 * gateway was off are reconstructed from Android's call log).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class CallLogImporterTest {

    class FakeCallLogProvider : ContentProvider() {
        data class Row(
            val id: Long,
            val number: String,
            val date: Long,
            val duration: Long,
            val type: Int,
            val subId: String?,
        )

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = projection ?: arrayOf("_id", "number", "date", "duration", "type")
            var list = rows.toList()
            if (selection != null && selection.contains("_id >")) {
                val min = selectionArgs?.firstOrNull()?.toLongOrNull() ?: 0L
                list = list.filter { it.id > min }
            }
            list = if (sortOrder?.contains("DESC", ignoreCase = true) == true) {
                list.sortedByDescending { it.id }
            } else {
                list.sortedBy { it.id }
            }
            val mc = MatrixCursor(cols)
            for (r in list) {
                val values: List<Any?> = cols.map { col ->
                    when (col) {
                        "_id" -> r.id
                        CallLog.Calls.NUMBER -> r.number
                        CallLog.Calls.DATE -> r.date
                        CallLog.Calls.DURATION -> r.duration
                        CallLog.Calls.TYPE -> r.type
                        // CallLog.Calls.PHONE_ACCOUNT_ID is "subscription_id" on Android.
                        CallLog.Calls.PHONE_ACCOUNT_ID -> r.subId
                        else -> null
                    }
                }
                mc.addRow(values.toTypedArray())
            }
            return mc
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(
            uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?,
        ): Int = 0

        companion object {
            val rows = mutableListOf<Row>()
        }
    }

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        val app = RuntimeEnvironment.getApplication()
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_CALL_LOG)
        FakeCallLogProvider.rows.clear()
        context.getSharedPreferences("smsgateway_calllog", Context.MODE_PRIVATE)
            .edit().clear().commit()
        Robolectric.setupContentProvider(FakeCallLogProvider::class.java, "call_log")
    }

    @Test
    fun backfillsChronologicallyThenIncrementallyByProviderId() {
        FakeCallLogProvider.rows += FakeCallLogProvider.Row(1, "+10001", 1_000, 30, CallLog.Calls.INCOMING_TYPE, "1")
        FakeCallLogProvider.rows += FakeCallLogProvider.Row(3, "+10003", 3_000, 0, CallLog.Calls.REJECTED_TYPE, null)
        FakeCallLogProvider.rows += FakeCallLogProvider.Row(2, "+10002", 2_000, 0, CallLog.Calls.MISSED_TYPE, null)
        FakeCallLogProvider.rows += FakeCallLogProvider.Row(4, "5551234", 4_000, 12, CallLog.Calls.OUTGOING_TYPE, "2")
        FakeCallLogProvider.rows += FakeCallLogProvider.Row(5, "+10004", 5_000, 0, CallLog.Calls.BLOCKED_TYPE, null)
        FakeCallLogProvider.rows += FakeCallLogProvider.Row(6, "+10005", 6_000, 5, CallLog.Calls.VOICEMAIL_TYPE, null)

        // First sync: chronological order by _id, all rows mapped.
        val first = CallLogImporter.readNew(context)
        assertEquals(6, first.size)
        assertEquals(listOf("+10001", "+10002", "+10003", "5551234", "+10004", "+10005"), first.map { JSONObject(it).getString("peer") })

        val answered = JSONObject(first[0])
        assertEquals("call_log", answered.getString("source"))
        assertEquals("in", answered.getString("direction"))
        assertEquals("ended", answered.getString("state"))
        assertEquals(30L, answered.getLong("durationSec"))
        assertEquals(1_000L, answered.getLong("timestampMs"))
        assertEquals(1L, answered.getLong("providerId"))
        assertEquals(1, answered.getInt("subscriptionId"))
        assertFalse(answered.has("disconnectCause"))

        val missed = JSONObject(first[1])
        assertEquals("in", missed.getString("direction"))
        assertEquals("missed", missed.getString("state"))
        assertEquals("missed", missed.getString("disconnectCause"))

        val rejected = JSONObject(first[2])
        assertEquals("in", rejected.getString("direction"))
        assertEquals("rejected", rejected.getString("state"))
        assertEquals("rejected", rejected.getString("disconnectCause"))

        val outgoing = JSONObject(first[3])
        assertEquals("out", outgoing.getString("direction"))
        assertEquals("ended", outgoing.getString("state"))
        assertEquals(12L, outgoing.getLong("durationSec"))
        assertEquals(2, outgoing.getInt("subscriptionId"))

        val blocked = JSONObject(first[4])
        assertEquals("rejected", blocked.getString("state"))
        assertEquals("blocked", blocked.getString("disconnectCause"))

        val voicemail = JSONObject(first[5])
        assertEquals("ended", voicemail.getString("state"))
        assertEquals("voicemail", voicemail.getString("disconnectCause"))

        // Second sync without new rows returns nothing (watermark persisted).
        assertTrue(CallLogImporter.readNew(context).isEmpty())

        // A new call happens while the gateway was off; only it is imported.
        FakeCallLogProvider.rows += FakeCallLogProvider.Row(7, "+10007", 7_000, 0, CallLog.Calls.INCOMING_TYPE, null)
        val second = CallLogImporter.readNew(context)
        assertEquals(1, second.size)
        val miss2 = JSONObject(second[0])
        assertEquals("+10007", miss2.getString("peer"))
        assertEquals("missed", miss2.getString("state"))
        assertEquals(7_000L, miss2.getLong("timestampMs"))
        assertEquals(7L, miss2.getLong("providerId"))

        // Third sync is empty again.
        assertTrue(CallLogImporter.readNew(context).isEmpty())
    }

    @Test
    fun doesNothingWithoutReadCallLogPermission() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .denyPermissions(Manifest.permission.READ_CALL_LOG)
        FakeCallLogProvider.rows += FakeCallLogProvider.Row(1, "+10001", 1_000, 10, CallLog.Calls.INCOMING_TYPE, null)
        assertTrue(CallLogImporter.readNew(context).isEmpty())
    }

    @Test
    fun mapsCallLogTypes() {
        assertEquals(Triple("in", "ended", null), CallLogImporter.mapType(CallLog.Calls.INCOMING_TYPE, 5))
        assertEquals(Triple("in", "missed", "missed"), CallLogImporter.mapType(CallLog.Calls.INCOMING_TYPE, 0))
        assertEquals(Triple("in", "missed", "missed"), CallLogImporter.mapType(CallLog.Calls.MISSED_TYPE, 0))
        assertEquals(Triple("out", "ended", null), CallLogImporter.mapType(CallLog.Calls.OUTGOING_TYPE, 0))
        assertEquals(Triple("in", "rejected", "rejected"), CallLogImporter.mapType(CallLog.Calls.REJECTED_TYPE, 0))
        assertEquals(Triple("in", "rejected", "blocked"), CallLogImporter.mapType(CallLog.Calls.BLOCKED_TYPE, 0))
        assertEquals(Triple("in", "ended", "answered_elsewhere"), CallLogImporter.mapType(CallLog.Calls.ANSWERED_EXTERNALLY_TYPE, 3))
        assertEquals(null, CallLogImporter.mapType(999, 0))
    }
}
