package net.localgateway

import android.os.Handler
import android.os.Looper
import android.telecom.CallAudioState
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Process-wide view of the live call for [DialerActivity] and the
 * [CallService] InCallService binding. Everything runs in one app process, so
 * a small singleton with main-thread listeners is enough (no broadcasts, no
 * external state).
 */
object CallCenter {

    data class Snapshot(
        /** idle | ringing | dialing | active | held | disconnected */
        val callState: String = "idle",
        val peer: String = "",
        /** "in" | "out" | "" */
        val direction: String = "",
        val rustCallId: String? = null,
        val muted: Boolean = false,
        val audioRoute: Int = CallAudioState.ROUTE_EARPIECE,
        val supportedRoutes: Int = 0,
        val startedAtMs: Long = 0L,
        val connectedAtMs: Long = 0L,
        val endedAtMs: Long = 0L,
        val disconnectCause: String = "",
        val hasInCallService: Boolean = false,
        val callCount: Int = 0,
    )

    @Volatile
    var snapshot: Snapshot = Snapshot()
        private set

    /** True while the system has this app bound as the default dialer's InCallService. */
    @Volatile
    var inCallServiceActive: Boolean = false

    private val listeners = CopyOnWriteArrayList<() -> Unit>()
    private val mainHandler = Handler(Looper.getMainLooper())

    fun update(s: Snapshot) {
        snapshot = s
        notifyListeners()
    }

    fun addListener(l: () -> Unit) {
        listeners.add(l)
        try {
            l()
        } catch (_: Throwable) {
        }
    }

    fun removeListener(l: () -> Unit) {
        listeners.remove(l)
    }

    fun notifyListeners() {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            for (l in listeners) {
                try {
                    l()
                } catch (_: Throwable) {
                }
            }
        } else {
            mainHandler.post {
                for (l in listeners) {
                    try {
                        l()
                    } catch (_: Throwable) {
                    }
                }
            }
        }
    }
}
