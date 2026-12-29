package net.localgateway

import android.Manifest
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import org.json.JSONObject
import org.junit.Assert.assertEquals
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
 * JVM test for the SMS-history backfill used to make messages from when the
 * gateway was off retrievable via the API.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class SmsInboxImporterTest {

    class FakeSmsProvider : ContentProvider() {
        data class Row(val id: Long, val address: String, val body: String, val date: Long, val subId: Int)

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor {
            val cols = projection ?: arrayOf("_id", "address", "body", "date")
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
                        "address" -> r.address
                        "body" -> r.body
                        "date" -> r.date
                        "sub_id" -> r.subId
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
        Shadows.shadowOf(app).grantPermissions(Manifest.permission.READ_SMS)
        FakeSmsProvider.rows.clear()
        context.getSharedPreferences("smsgateway_inbox", Context.MODE_PRIVATE)
            .edit().clear().commit()
        Robolectric.setupContentProvider(FakeSmsProvider::class.java, "sms")
    }

    @Test
    fun backfillsChronologicallyThenIncrementallyByProviderId() {
        // Newest provider id is not the newest timestamp (out-of-order seed).
        FakeSmsProvider.rows += FakeSmsProvider.Row(1, "+10001", "oldest", 1_000, -1)
        FakeSmsProvider.rows += FakeSmsProvider.Row(3, "+10003", "newest", 3_000, -1)
        FakeSmsProvider.rows += FakeSmsProvider.Row(2, "+10002", "middle", 2_000, -1)

        // First sync: chronological order, original timestamps, watermark = max _id.
        val first = SmsInboxImporter.readNew(context)
        assertEquals(3, first.size)
        assertEquals(listOf("oldest", "middle", "newest"), first.map { JSONObject(it).getString("body") })
        assertEquals(1_000L, JSONObject(first[0]).getLong("timestampMs"))
        assertEquals("+10001", JSONObject(first[0]).getString("sender"))

        // Second sync without new rows returns nothing (watermark persisted).
        assertTrue(SmsInboxImporter.readNew(context).isEmpty())

        // New SMS arrives while the gateway was off; only it is imported.
        FakeSmsProvider.rows += FakeSmsProvider.Row(4, "+10004", "arrived while off", 4_000, -1)
        val second = SmsInboxImporter.readNew(context)
        assertEquals(1, second.size)
        val msg = JSONObject(second[0])
        assertEquals("arrived while off", msg.getString("body"))
        assertEquals(4_000L, msg.getLong("timestampMs"))

        // Third sync is empty again.
        assertTrue(SmsInboxImporter.readNew(context).isEmpty())
    }

    @Test
    fun doesNothingWithoutReadSmsPermission() {
        Shadows.shadowOf(RuntimeEnvironment.getApplication())
            .denyPermissions(Manifest.permission.READ_SMS)
        FakeSmsProvider.rows += FakeSmsProvider.Row(1, "+10001", "secret", 1_000, -1)
        assertTrue(SmsInboxImporter.readNew(context).isEmpty())
    }
}
