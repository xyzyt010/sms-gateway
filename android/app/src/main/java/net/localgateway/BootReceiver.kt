package net.localgateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

/**
 * Restarts the gateway foreground service after reboot / app update —
 * but only when the user left "auto-start" on and SMS permission is granted.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) return

        val settings = CredentialStore(context).loadSettings()
        if (!settings.gatewayEnabled || !settings.serviceWanted) {
            Log.i(TAG, "auto-start disabled; staying stopped")
            return
        }
        val hasPermission = context.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            Log.w(TAG, "BOOT_COMPLETED but RECEIVE_SMS not granted; not starting")
            return
        }
        try {
            GatewayService.start(context)
            Log.i(TAG, "gateway service started after $action")
        } catch (e: Exception) {
            Log.w(TAG, "background start rejected after $action: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
    }
}
