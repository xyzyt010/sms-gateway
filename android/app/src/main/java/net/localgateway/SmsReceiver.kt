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
        data class Incoming(
            val sender: String,
            val timestampMs: Long,
            var body: String,
            var serviceCenter: String?,
        )
        val incoming = try {
            val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
            // A concatenated (multipart) SMS arrives as several SmsMessage
            // parts with the same sender + timestamp. Store it as ONE message
            // with the full body, matching the row Android keeps in the SMS
            // inbox provider (the inbox backfill then deduplicates it cleanly).
            val fallbackTs = System.currentTimeMillis()
            val byKey = LinkedHashMap<String, Incoming>()
            for (sms in parts) {
                val sender = sms.originatingAddress ?: "unknown"
                val ts = if (sms.timestampMillis > 0) sms.timestampMillis else fallbackTs
                val key = "$sender|$ts"
                val part = sms.messageBody ?: ""
                val existing = byKey[key]
                if (existing != null) {
                    existing.body += part
                    if (existing.serviceCenter == null) existing.serviceCenter = sms.serviceCenterAddress
                } else {
                    byKey[key] = Incoming(sender, ts, part, sms.serviceCenterAddress)
                }
            }
            byKey.values.toList()
        } catch (e: Exception) {
            Log.w(TAG, "could not parse SMS intent: ${e.message}")
            return
        }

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

            for (msg in incoming) {
                val json = JSONObject()
                    .put("sender", msg.sender)
                    .put("body", msg.body)
                    .put("timestampMs", msg.timestampMs)
                if (simForSub != null) {
                    json.put("simSlot", simForSub.slot)
                    json.put("subscriptionId", simForSub.subscriptionId)
                    if (simForSub.carrier.isNotEmpty()) json.put("carrier", simForSub.carrier)
                }
                msg.serviceCenter?.let { json.put("serviceCenter", it) }

                // Fast path: core already running in this process.
                if (NativeBridge.isRunning()) {
                    val id = NativeBridge.onSmsReceived(json.toString())
                    Log.i(TAG, "SMS from ${msg.sender} (${msg.body.length} chars) -> id=$id")
                } else {
                    PendingSmsStore.enqueue(context, json.toString())
                    Log.i(TAG, "SMS from ${msg.sender} queued (service starting)")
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
