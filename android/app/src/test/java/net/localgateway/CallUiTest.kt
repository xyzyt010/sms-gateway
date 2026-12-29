package net.localgateway

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * JVM smoke tests (Robolectric) for the dialer/in-call screen, the call
 * settings and the call log view: everything must open and render with zero
 * permissions and without prompting.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class CallUiTest {

    @After
    fun tearDown() {
        CallCenter.update(CallCenter.Snapshot())
        CallCorrelation.clear()
    }

    private fun allViews(root: View): List<View> {
        val out = mutableListOf<View>()
        fun walk(v: View) {
            out.add(v)
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    @Test
    fun dialerActivityOpensWithNoPermissionsAndWithoutPrompt() {
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(app, DialerActivity::class.java).apply {
            action = Intent.ACTION_DIAL
            data = Uri.parse("tel:+15551234567")
        }
        val controller = Robolectric.buildActivity(DialerActivity::class.java, intent).setup()
        val activity = controller.get()
        try {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse("DialerActivity must not finish on launch", activity.isFinishing)
            val views = allViews(activity.findViewById(android.R.id.content))
            val texts = views.filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }
            assertTrue("Dialer title missing: $texts", texts.any { it == "Dialer" })
            assertTrue("Dial pad card missing", texts.any { it == "Dial pad" })
            val edit = views.filterIsInstance<EditText>().firstOrNull()
            assertNotNull("number field missing", edit)
            assertEquals("+15551234567", edit!!.text.toString())
            val callButton = views.filterIsInstance<Button>().firstOrNull { it.text?.toString() == "Call" }
            assertNotNull("Call button missing", callButton)
            assertNull("Dialer must not auto-request permissions", Shadows.shadowOf(activity).lastRequestedPermission)
            // Tapping Call on the host JVM (no telephony/permissions) must never crash.
            callButton!!.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(activity.isFinishing)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun incomingCallRendersAnswerAndDeclineControls() {
        CallCenter.update(
            CallCenter.Snapshot(
                callState = "ringing",
                peer = "+15550001111",
                direction = "in",
                rustCallId = "rust-call-1",
                hasInCallService = true,
                callCount = 1,
            )
        )
        val app = RuntimeEnvironment.getApplication()
        val intent = Intent(app, DialerActivity::class.java).apply {
            action = DialerActivity.ACTION_INCOMING_CALL
            putExtra(DialerActivity.EXTRA_FROM_CALL, true)
        }
        val controller = Robolectric.buildActivity(DialerActivity::class.java, intent).setup()
        val activity = controller.get()
        try {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val views = allViews(activity.findViewById(android.R.id.content))
            val texts = views.filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }
            assertTrue("caller number missing: $texts", texts.any { it == "+15550001111" })
            assertTrue("incoming state missing: $texts", texts.any { it == "Incoming call" })
            val buttons = views.filterIsInstance<Button>().map { it.text?.toString() }.filterNotNull()
            assertTrue("Answer button missing: $buttons", buttons.contains("Answer"))
            assertTrue("Decline button missing: $buttons", buttons.contains("Decline"))
            // Tapping Decline / Answer without a live Telecom call must be safe.
            views.filterIsInstance<Button>().first { it.text?.toString() == "Decline" }.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            assertFalse(activity.isFinishing)
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun activeCallRendersInCallControls() {
        val start = System.currentTimeMillis() - 5_000
        CallCenter.update(
            CallCenter.Snapshot(
                callState = "active",
                peer = "+15550002222",
                direction = "out",
                rustCallId = "rust-call-2",
                startedAtMs = start,
                connectedAtMs = start,
                hasInCallService = true,
                callCount = 1,
            )
        )
        val app = RuntimeEnvironment.getApplication()
        val controller = Robolectric.buildActivity(
            DialerActivity::class.java,
            Intent(app, DialerActivity::class.java).apply { action = DialerActivity.ACTION_SHOW_CALL }
        ).setup()
        val activity = controller.get()
        try {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val views = allViews(activity.findViewById(android.R.id.content))
            val texts = views.filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }
            assertTrue("outgoing number missing", texts.any { it == "+15550002222" })
            assertTrue("active state missing: $texts", texts.any { it == "Active call" })
            val buttons = views.filterIsInstance<Button>().map { it.text?.toString() }.filterNotNull()
            listOf("Mute", "Hold", "Speaker", "Keypad", "End call").forEach { label ->
                assertTrue("in-call button $label missing: $buttons", buttons.contains(label))
            }
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun mainActivityHasCallsSettingsPermissionsAndLogs() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            val content = activity.findViewById<View>(android.R.id.content)
            var views = allViews(content)
            val settingsTab = views.first { it.contentDescription == "Settings tab" }
            settingsTab.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            views = allViews(content)
            val texts = views.filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }
            assertTrue("Calls settings card missing", texts.any { it == "Calls" })
            assertTrue("Import call history toggle missing", texts.any { it == "Import call history" })
            assertTrue("Default dialer row missing", texts.any { it == "Default dialer" })
            assertTrue("Place calls permission row missing", texts.any { it == "Place calls" })
            assertTrue("Answer/end call permission row missing", texts.any { it == "Answer / end calls" })
            assertTrue("Call log permission row missing", texts.any { it == "Caller ID + call history" })
            val buttons = views.filterIsInstance<Button>().map { it.text?.toString() }
            assertTrue("Set as default dialer button missing: $buttons", buttons.contains("Set as default dialer"))
            // Merely opening Settings must not prompt for permissions.
            assertNull(Shadows.shadowOf(activity).lastRequestedPermission)

            val logsTab = views.first { it.contentDescription == "Logs tab" }
            logsTab.performClick()
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            val logTexts = allViews(content).filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }
            assertTrue("Logs screen must show a Calls section", logTexts.count { it == "Calls" } >= 1)
        } finally {
            controller.pause().stop().destroy()
        }
    }
}
