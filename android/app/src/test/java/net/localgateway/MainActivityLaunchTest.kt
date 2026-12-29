package net.localgateway

import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/**
 * Launch smoke test on the JVM (Robolectric).
 *
 * Proves the Activity reaches onResume, shows its UI and does NOT finish or
 * throw even when:
 *  - no permissions have been granted,
 *  - the native library is unavailable on the host JVM, and
 *  - the AndroidKeyStore provider does not exist on the host JVM.
 *
 * Also asserts that first launch does NOT auto-prompt for permissions;
 * permissions are only requested when the user taps "Request permissions".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.UPSIDE_DOWN_CAKE])
class MainActivityLaunchTest {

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
    fun opensWithoutPermissionsAndWithoutAutomaticPermissionPrompt() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        try {
            assertFalse("MainActivity must not finish on launch", activity.isFinishing)
            assertFalse("MainActivity must not be destroyed", activity.isDestroyed)
            val content = activity.findViewById<View>(android.R.id.content)
            assertNotNull(content)
            val views = allViews(content)
            val texts = views.filterIsInstance<TextView>().map { it.text?.toString().orEmpty() }
            assertTrue("title missing", texts.any { it.contains("SMS Gateway (Local)") })
            assertTrue("server section missing", texts.any { it.contains("Server") })
            assertTrue("credentials section missing", texts.any { it.contains("API credentials") })
            assertTrue("permissions section missing", texts.any { it.contains("Permissions") })
            // No permission dialog should have been triggered by simply opening.
            assertNull(
                "App must not auto-request permissions on launch",
                Shadows.shadowOf(activity).lastRequestedPermission
            )
            // Tapping the button does request them (user-triggered only).
            val requestBtn = views.filterIsInstance<Button>().firstOrNull {
                it.text?.toString() == "Request permissions"
            }
            assertNotNull("Request permissions button missing", requestBtn)
            requestBtn!!.performClick()
            assertNotNull(
                "Request permissions button should trigger the system dialog",
                Shadows.shadowOf(activity).lastRequestedPermission
            )
        } finally {
            controller.pause().stop().destroy()
        }
    }

    @Test
    fun coreConfigJsonUsesRustCoreConfigFieldNames() {
        val cfg = CoreConfigJson.build(
            deviceName = "gw",
            port = 8080,
            username = "u",
            password = "p",
            token = "t",
            interfaces = JSONArray(),
            tlsEnabled = true,
            fileLogging = true,
            logBodies = false,
            rateLimitPerMin = 300,
            simulate = false,
            dataDir = "/data/user/0/net.localgateway/files",
        )
        val keys = cfg.keys().asSequence().toSet()
        // backend/src/model.rs CoreConfig (serde, no rename_all -> snake_case)
        val expected = setOf(
            "device_name", "port", "username", "password", "token", "interfaces",
            "tls_enabled", "file_logging", "log_bodies", "rate_limit_per_min",
            "simulate", "data_dir",
        )
        assertEquals(expected, keys)
        assertEquals("gw", cfg.getString("device_name"))
        assertEquals(true, cfg.getBoolean("tls_enabled"))
        assertEquals("/data/user/0/net.localgateway/files", cfg.getString("data_dir"))
    }
}
