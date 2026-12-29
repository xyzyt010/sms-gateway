package net.localgateway

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.PowerManager
import android.provider.Telephony
import android.util.Log
import net.localgateway.bridge.NativeBridge
import org.json.JSONObject

/**
 * Incoming SMS entry point (manifest receiver for
 * [Telephony.Sms.Intents.SMS_RECEIVED_ACTION]).
 *
 * This runs even when the app UI is closed / the phone is locked / the
 * service was killed: the message is durably queued in [PendingSmsStore]
 * and the foreground service is (re)started so its poller hands the SMS to
 * the Rust core within ~a second. Delivery does not depend on this process
 * surviving — the pending store is on disk.
 *
 * Dual-SIM note: Android does not reliably report which subscription an
 * SMS_RECEIVED broadcast belongs to (the "subscription" intent extra works
 * on many ROMs). We attach slot/carrier only when that extra is present and
 * resolvable; otherwise the Rust core records the message with sim=null.
 * Inbound SIM attribution is therefore best-effort (documented limitation).
 */
class SmsReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val messages = try {
            Telephony.Sms.Intents.getMessagesFromIntent(intent)
        } catch (e: Exception) {
            Log.w(TAG, "could not parse SMS intent: ${e.message}")
            return
        } ?: return

        var wakeLock: PowerManager.WakeLock? = null
        try {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            @Suppress("DEPRECATION")
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smsgateway:smsrx")
                ?.apply { setReferenceCounted(false); acquire(10_000) }

            // Best-effort subscription attribution.
            val subExtra = intent.getIntExtra("subscription", -1)
            val sims = SimInfoProvider.collect(context)
            val simForSub = sims.firstOrNull { it.subscriptionId == subExtra }

            for (sms in messages) {
                val sender = sms.originatingAddress ?: "unknown"
                val body = sms.messageBody ?: ""
                val ts = if (sms.timestampMillis > 0) sms.timestampMillis else System.currentTimeMillis()
                val json = JSONObject()
                    .put("sender", sender)
                    .put("body", body)
                    .put("timestampMs", ts)
                if (simForSub != null) {
                    json.put("simSlot", simForSub.slot)
                    json.put("subscriptionId", simForSub.subscriptionId)
                    if (simForSub.carrier.isNotEmpty()) json.put("carrier", simForSub.carrier)
                }
                sms.serviceCenterAddress?.let { json.put("serviceCenter", it) }

                // Fast path: core already running in this process.
                if (NativeBridge.isRunning()) {
                    val id = NativeBridge.onSmsReceived(json.toString())
                    Log.i(TAG, "SMS from $sender (${body.length} chars) -> id=$id")
                } else {
                    PendingSmsStore.enqueue(context, json.toString())
                    Log.i(TAG, "SMS from $sender queued (service starting)")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "SMS receive failed: ${e.message}", e)
        } finally {
            try { if (wakeLock?.isHeld == true) wakeLock.release() } catch (_: Exception) {}
        }

        // (Re)start the service so pending SMS drain + API stays up.
        try {
            val store = CredentialStore(context)
            val settings = store.loadSettings()
            val hasSmsPermission = context.checkSelfPermission(android.Manifest.permission.RECEIVE_SMS) ==
                PackageManager.PERMISSION_GRANTED
            if (hasSmsPermission && settings.serviceWanted) {
                GatewayService.start(context)
            }
        } catch (e: Exception) {
            // Android 12+ can reject FGS starts from the background in some
            // states. The pending SMS is durable and drains on next start;
            // the boot receiver + START_STICKY cover the common paths.
            Log.w(TAG, "service restart after SMS rejected: ${e.message}")
        }
    }

    companion object {
        private const val TAG = "SmsReceiver"
    }
}
