package net.localgateway

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.telephony.PhoneStateListener
import android.telephony.TelephonyManager
import android.util.Log

/**
 * Telephony state monitor for the non-default-dialer path.
 *
 * Registers a legacy [PhoneStateListener] (still the only public way to get
 * the incoming number alongside call state) and translates IDLE / RINGING /
 * OFFHOOK transitions through [CallStateTracker]. Requires READ_PHONE_STATE
 * to receive callbacks; without it no live call events are produced (the API
 * still works for commands because the command poller checks permissions and
 * reports honest failures).
 *
 * When this app is the default dialer, [CallService] (InCallService) receives
 * precise per-call callbacks and this monitor ignores telephony callbacks so
 * events are never reported twice.
 */
@Suppress("DEPRECATION")
class CallMonitor(
    context: Context,
    private val onEvent: (CallStateTracker.Event) -> Unit,
) {
    private val appContext = context.applicationContext
    private val tracker = CallStateTracker()
    private var listener: PhoneStateListener? = null

    fun start() {
        if (listener != null) return
        try {
            if (appContext.checkSelfPermission(Manifest.permission.READ_PHONE_STATE) !=
                PackageManager.PERMISSION_GRANTED
            ) return
            val tm = appContext.getSystemService(TelephonyManager::class.java) ?: return
            val l = object : PhoneStateListener() {
                override fun onCallStateChanged(state: Int, phoneNumber: String?) {
                    try {
                        if (CallCenter.inCallServiceActive) {
                            // InCallService owns call reporting while bound.
                            tracker.reset()
                            return
                        }
                        val ev = tracker.onState(state, phoneNumber)
                        if (ev != null) onEvent(ev)
                    } catch (t: Throwable) {
                        Log.w(TAG, "call state handling failed: ${t.message}")
                    }
                }
            }
            tm.listen(l, PhoneStateListener.LISTEN_CALL_STATE)
            listener = l
        } catch (t: Throwable) {
            Log.w(TAG, "call monitor unavailable: ${t.message}")
        }
    }

    /** Re-register after READ_PHONE_STATE is granted while the service runs. */
    fun ensureStarted() {
        if (listener == null) start()
    }

    fun stop() {
        val l = listener ?: return
        listener = null
        try {
            appContext.getSystemService(TelephonyManager::class.java)
                ?.listen(l, PhoneStateListener.LISTEN_NONE)
        } catch (_: Throwable) {
        }
        tracker.reset()
    }

    companion object {
        private const val TAG = "CallMonitor"
    }
}
