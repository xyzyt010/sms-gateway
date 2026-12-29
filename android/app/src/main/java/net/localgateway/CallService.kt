package net.localgateway

import android.annotation.TargetApi
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.telecom.Call
import android.telecom.CallAudioState
import android.telecom.DisconnectCause
import android.telecom.InCallService
import android.util.Log
import net.localgateway.CallCommandExecutor.ControlResult
import net.localgateway.bridge.NativeBridge
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Optional default-dialer implementation (`InCallService`).
 *
 * The system only binds this service when the user explicitly selects this
 * app as the default dialer (Settings -> Calls -> Set as default dialer, or
 * the system's default-apps screen). It receives the live [Call] objects,
 * reports precise call state to the Rust core, shows the incoming-call /
 * ongoing-call notifications and exposes hold, mute, audio route and DTMF
 * controls. Without the default-dialer role the rest of the gateway (API,
 * placing calls, best-effort answer/reject/hangup, call events) keeps working
 * through [CallMonitor] and [CallCommandExecutor].
 *
 * Cellular call audio stays on the phone's own telephony audio path. Android
 * provides no public API to capture or stream in-call audio to another device.
 */
@Suppress("DEPRECATION")
class CallService : InCallService() {

    private class Tracked(
        val call: Call,
        var rustId: String? = null,
        var direction: String = "in",
        var peer: String = "",
        var simSlot: Int? = null,
        var subscriptionId: Int? = null,
        var carrier: String? = null,
        var startMs: Long = 0L,
        var connectedMs: Long = 0L,
        var wasActive: Boolean = false,
        var wasRinging: Boolean = false,
        var terminalSent: Boolean = false,
        var lastKey: String = "",
        var lastCause: String = "",
    )

    private val tracked = LinkedHashMap<Call, Tracked>()
    private val callbacks = HashMap<Call, Call.Callback>()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var audioMuted = false
    private var audioRoute = CallAudioState.ROUTE_EARPIECE
    private var supportedRoutes = 0
    private var ringtone: Ringtone? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        CallCenter.inCallServiceActive = true
        try {
            createCallChannels()
        } catch (t: Throwable) {
            Log.w(TAG, "could not create call channels: ${t.message}")
        }
    }

    override fun onDestroy() {
        tracked.keys.toList().forEach { c ->
            callbacks.remove(c)?.let { cb ->
                try {
                    c.unregisterCallback(cb)
                } catch (_: Throwable) {
                }
            }
        }
        tracked.clear()
        callbacks.clear()
        mainHandler.removeCallbacksAndMessages(null)
        stopRinger()
        cancelCallNotifications()
        if (instance === this) instance = null
        CallCenter.inCallServiceActive = false
        val prev = CallCenter.snapshot
        CallCenter.update(
            CallCenter.Snapshot(
                callState = "idle",
                peer = prev.peer,
                direction = prev.direction,
                disconnectCause = prev.disconnectCause,
                endedAtMs = prev.endedAtMs,
                hasInCallService = false,
            )
        )
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = super.onBind(intent)

    // ------------------------------------------------------------ callbacks

    override fun onCallAdded(call: Call) {
        super.onCallAdded(call)
        if (tracked.containsKey(call)) return
        try {
            val now = System.currentTimeMillis()
            val details = call.details
            val peer = extractPeer(details)
            val incoming = isIncoming(call, details)
            val t = Tracked(
                call = call,
                direction = if (incoming) "in" else "out",
                peer = peer,
            )
            val created = try {
                details.creationTimeMillis
            } catch (_: Throwable) {
                0L
            }
            t.startMs = if (created > 0) created else now
            val acct = try {
                details.accountHandle
            } catch (_: Throwable) {
                null
            }
            val subId = acct?.id?.toIntOrNull()
            if (subId != null && subId > 0) {
                t.subscriptionId = subId
                try {
                    SimInfoProvider.collect(this).firstOrNull { it.subscriptionId == subId }?.let { sim ->
                        t.simSlot = sim.slot
                        if (sim.carrier.isNotEmpty()) t.carrier = sim.carrier
                    }
                } catch (_: Throwable) {
                }
            }
            if (!incoming) {
                val pending = CallCorrelation.takeForOutgoing(t.peer, t.subscriptionId)
                if (pending != null) {
                    t.rustId = pending.rustCallId
                    if (t.peer.isEmpty()) t.peer = pending.peer
                    if (t.simSlot == null) t.simSlot = pending.simSlot
                    if (t.subscriptionId == null) t.subscriptionId = pending.subscriptionId
                    if (t.startMs <= 0L) t.startMs = pending.createdAtMs
                }
            }
            tracked[call] = t
            val cb = object : Call.Callback() {
                override fun onStateChanged(call: Call, state: Int) = onCallChanged(call)
                override fun onDetailsChanged(call: Call, details: Call.Details) = onCallChanged(call)
            }
            call.registerCallback(cb, mainHandler)
            callbacks[call] = cb
            val st = call.state
            if (st == Call.STATE_RINGING || st == STATE_SIMULATED_RINGING) t.wasRinging = true
            if (st == Call.STATE_ACTIVE) markActive(t)
            if (st == Call.STATE_DISCONNECTED) {
                val info = terminalInfo(t)
                t.lastCause = info.second
                sendTerminal(t, info.first, info.second, System.currentTimeMillis())
            } else {
                publish(t, force = true)
            }
            updateCallUi()
        } catch (t: Throwable) {
            Log.w(TAG, "onCallAdded failed: ${t.message}")
        }
    }

    override fun onCallRemoved(call: Call) {
        super.onCallRemoved(call)
        val t = tracked.remove(call) ?: return
        callbacks.remove(call)?.let { cb ->
            try {
                call.unregisterCallback(cb)
            } catch (_: Throwable) {
            }
        }
        try {
            if (!t.terminalSent) {
                val raw = call.state
                if (raw == Call.STATE_DISCONNECTED) {
                    val info = terminalInfo(t)
                    t.lastCause = info.second
                    sendTerminal(t, info.first, info.second, System.currentTimeMillis())
                } else {
                    t.lastCause = "removed"
                    sendTerminal(t, if (t.wasActive) "ended" else if (t.direction == "in") "missed" else "ended", "removed", System.currentTimeMillis())
                }
            }
        } catch (e: Throwable) {
            Log.w(TAG, "final call event failed: ${e.message}")
        }
        updateCallUi()
    }

    override fun onCallAudioStateChanged(audioState: CallAudioState?) {
        super.onCallAudioStateChanged(audioState)
        if (audioState != null) {
            audioMuted = audioState.isMuted
            audioRoute = audioState.route
            supportedRoutes = audioState.supportedRouteMask
        }
        // Mute changes made from the in-call UI (not via the API) should reach the core too.
        tracked.values.firstOrNull { !it.terminalSent }?.let { publish(it, force = true) }
        updateCallUi()
    }

    override fun onMuteStateChanged(muted: Boolean) {
        super.onMuteStateChanged(muted)
        audioMuted = muted
        tracked.values.firstOrNull { !it.terminalSent }?.let { publish(it, force = true) }
        updateCallUi()
    }

    override fun onSilenceRinger() {
        super.onSilenceRinger()
        stopRinger()
    }

    override fun onBringToForeground(showDialpad: Boolean) {
        super.onBringToForeground(showDialpad)
        try {
            startActivity(
                Intent(this, DialerActivity::class.java).apply {
                    action = DialerActivity.ACTION_SHOW_CALL
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                    putExtra(DialerActivity.EXTRA_FROM_CALL, true)
                    putExtra(DialerActivity.EXTRA_SHOW_DIALPAD, showDialpad)
                }
            )
        } catch (t: Throwable) {
            Log.w(TAG, "could not bring call UI to foreground: ${t.message}")
        }
    }

    // ------------------------------------------------------------ reporting

    private fun markActive(t: Tracked) {
        t.wasActive = true
        if (t.connectedMs <= 0L) {
            val ct = try {
                t.call.details.connectTimeMillis
            } catch (_: Throwable) {
                0L
            }
            t.connectedMs = if (ct > 0) ct else System.currentTimeMillis()
        }
    }

    private fun onCallChanged(call: Call) {
        val t = tracked[call] ?: return
        try {
            val raw = call.state
            if (raw == Call.STATE_DISCONNECTED) {
                val info = terminalInfo(t)
                t.lastCause = info.second
                sendTerminal(t, info.first, info.second, System.currentTimeMillis())
            } else {
                if (raw == Call.STATE_RINGING || raw == STATE_SIMULATED_RINGING) t.wasRinging = true
                if (raw == Call.STATE_ACTIVE) markActive(t)
                publish(t)
            }
        } catch (e: Throwable) {
            Log.w(TAG, "call state handling failed: ${e.message}")
        }
        updateCallUi()
    }

    /** Non-terminal state event. Deduplicated by content. */
    private fun publish(t: Tracked, force: Boolean = false) {
        if (t.terminalSent) return
        val j = baseEvent(t)
        val state = t.call.state
        val mapped = when (state) {
            Call.STATE_NEW -> if (t.direction == "in") "ringing" else "dialing"
            Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT -> "dialing"
            Call.STATE_RINGING, STATE_SIMULATED_RINGING -> "ringing"
            Call.STATE_ACTIVE -> "active"
            Call.STATE_HOLDING -> "held"
            Call.STATE_DISCONNECTING -> if (t.wasActive) "active" else "dialing"
            else -> if (t.wasActive) "active" else "dialing"
        }
        j.put("state", mapped)
        val key = j.toString()
        if (!force && key == t.lastKey) return
        t.lastKey = key
        val id = NativeBridge.onCallEvent(key)
        if (id != null && t.rustId == null) t.rustId = id
    }

    private fun sendTerminal(t: Tracked, state: String, cause: String, now: Long) {
        if (t.terminalSent) return
        t.terminalSent = true
        val j = baseEvent(t)
        j.put("state", state)
        if (cause.isNotEmpty()) j.put("disconnectCause", cause)
        j.put("endedAtMs", now)
        val dur = if (t.wasActive) {
            val from = if (t.connectedMs > 0) t.connectedMs else t.startMs
            ((now - from) / 1000).coerceAtLeast(0)
        } else {
            0L
        }
        j.put("durationSec", dur)
        NativeBridge.onCallEvent(j.toString())
    }

    private fun baseEvent(t: Tracked): JSONObject {
        val j = JSONObject()
        t.rustId?.let { j.put("id", it) }
        j.put("direction", t.direction)
        if (t.peer.isNotEmpty() || t.rustId == null) j.put("peer", t.peer)
        t.simSlot?.let { j.put("simSlot", it) }
        t.subscriptionId?.let { j.put("subscriptionId", it) }
        t.carrier?.let { j.put("carrier", it) }
        if (t.startMs > 0) j.put("timestampMs", t.startMs)
        j.put("muted", audioMuted)
        j.put("source", "incall")
        return j
    }

    private fun terminalInfo(t: Tracked): Pair<String, String> {
        val dc: DisconnectCause? = try {
            t.call.details.disconnectCause
        } catch (_: Throwable) {
            null
        }
        val code = try {
            dc?.code ?: DisconnectCause.UNKNOWN
        } catch (_: Throwable) {
            DisconnectCause.UNKNOWN
        }
        val cause = when (code) {
            DisconnectCause.LOCAL -> "local_hangup"
            DisconnectCause.REMOTE -> "remote_hangup"
            DisconnectCause.CANCELED -> "canceled"
            DisconnectCause.MISSED -> "missed"
            DisconnectCause.REJECTED -> "rejected"
            DisconnectCause.BUSY -> "busy"
            DisconnectCause.ERROR -> "error"
            DisconnectCause.RESTRICTED -> "restricted"
            DisconnectCause.ANSWERED_ELSEWHERE -> "answered_elsewhere"
            else -> {
                val reason = try {
                    dc?.reason.orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                reason.ifBlank { "" }
            }
        }
        val state = when {
            t.wasActive -> "ended"
            t.direction == "in" && (code == DisconnectCause.REJECTED || code == DisconnectCause.LOCAL) -> "rejected"
            t.direction == "in" -> "ended" // Rust maps a call that never left ringing to "missed"
            code == DisconnectCause.ERROR || code == DisconnectCause.BUSY -> "failed"
            else -> "ended"
        }
        return state to cause
    }

    private fun extractPeer(details: Call.Details): String {
        return try {
            val handle: Uri? = details.handle
            val fromHandle = handle?.schemeSpecificPart?.trim().orEmpty()
            if (fromHandle.isNotEmpty()) return fromHandle
            val extras = details.intentExtras
            // TelephonyManager.EXTRA_INCOMING_NUMBER ("incoming_number"), the
            // legacy extra some OEM builds still put into the call intent.
            extras?.getString("incoming_number")?.trim().orEmpty()
        } catch (_: Throwable) {
            ""
        }
    }

    private fun isIncoming(call: Call, details: Call.Details): Boolean {
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                when (details.callDirection) {
                    Call.Details.DIRECTION_INCOMING -> return true
                    Call.Details.DIRECTION_OUTGOING -> return false
                    else -> Unit
                }
            } catch (_: Throwable) {
            }
        }
        // API 26-28 (or unknown direction): Telecom adds incoming calls in the
        // RINGING state; outgoing calls appear as NEW/DIALING/ACTIVE/HOLDING.
        return when (call.state) {
            Call.STATE_RINGING, STATE_SIMULATED_RINGING -> true
            else -> false
        }
    }

    // ------------------------------------------------------------ controls

    private fun controlOnMain(rustCallId: String?, action: String, arg: String): ControlResult {
        val all = tracked.values.toList()
        fun findTarget(): Tracked? {
            if (!rustCallId.isNullOrEmpty()) {
                all.firstOrNull { it.rustId == rustCallId }?.let { return it }
            }
            return when (action) {
                "answer", "reject" -> all.firstOrNull {
                    it.call.state == Call.STATE_RINGING || it.call.state == STATE_SIMULATED_RINGING
                }
                "hold" -> all.firstOrNull { it.call.state == Call.STATE_ACTIVE }
                "unhold" -> all.firstOrNull { it.call.state == Call.STATE_HOLDING }
                "dtmf" -> all.firstOrNull { it.call.state == Call.STATE_ACTIVE }
                else -> all.firstOrNull { !it.terminalSent }
            }
        }
        val t = findTarget() ?: return ControlResult(true, false, "call_not_found_on_device")
        val call = t.call
        return try {
            when (action) {
                "answer" -> {
                    if (call.state != Call.STATE_RINGING && call.state != STATE_SIMULATED_RINGING) {
                        ControlResult(true, false, "call_not_ringing")
                    } else {
                        call.answer(0)
                        ControlResult(true, true, "answered")
                    }
                }
                "reject" -> {
                    if (call.state != Call.STATE_RINGING && call.state != STATE_SIMULATED_RINGING) {
                        ControlResult(true, false, "call_not_ringing")
                    } else {
                        if (Build.VERSION.SDK_INT >= 30) {
                            call.reject(Call.REJECT_REASON_DECLINED)
                        } else {
                            call.reject(false, null)
                        }
                        ControlResult(true, true, "rejected")
                    }
                }
                "hangup" -> {
                    if (call.state == Call.STATE_DISCONNECTED) {
                        ControlResult(true, false, "call_not_live")
                    } else {
                        call.disconnect()
                        ControlResult(true, true, "ended")
                    }
                }
                "hold" -> {
                    if (call.state != Call.STATE_ACTIVE) ControlResult(true, false, "call_not_active")
                    else {
                        call.hold()
                        ControlResult(true, true, "held")
                    }
                }
                "unhold" -> {
                    if (call.state != Call.STATE_HOLDING) ControlResult(true, false, "call_not_held")
                    else {
                        call.unhold()
                        ControlResult(true, true, "resumed")
                    }
                }
                "mute" -> {
                    setMuted(true)
                    ControlResult(true, true, "muted")
                }
                "unmute" -> {
                    setMuted(false)
                    ControlResult(true, true, "unmuted")
                }
                "route" -> routeTo(arg)
                "dtmf" -> {
                    if (call.state != Call.STATE_ACTIVE) ControlResult(true, false, "call_not_active")
                    else {
                        playDtmf(call, arg)
                        ControlResult(true, true, "dtmf $arg")
                    }
                }
                else -> ControlResult(true, false, "unknown_action")
            }
        } catch (e: Throwable) {
            ControlResult(true, false, "control failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    /**
     * Executes a control action for the call matching [rustCallId] (or the most
     * relevant live call when null). Thread-safe: marshals onto the main looper
     * where Telecom callbacks and Call methods live.
     */
    fun control(rustCallId: String?, action: String, arg: String): ControlResult {
        if (Looper.myLooper() == Looper.getMainLooper()) return controlOnMain(rustCallId, action, arg)
        val latch = CountDownLatch(1)
        var result: ControlResult? = null
        val posted = mainHandler.post {
            try {
                result = controlOnMain(rustCallId, action, arg)
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return ControlResult(true, false, "service unavailable")
        return if (latch.await(3, TimeUnit.SECONDS)) {
            result ?: ControlResult(true, false, "no result")
        } else {
            ControlResult(true, false, "timeout")
        }
    }

    private fun routeTo(route: String): ControlResult {
        val want = when (route) {
            "earpiece" -> CallAudioState.ROUTE_EARPIECE
            "speaker" -> CallAudioState.ROUTE_SPEAKER
            "bluetooth" -> CallAudioState.ROUTE_BLUETOOTH
            "wired" -> CallAudioState.ROUTE_WIRED_HEADSET
            else -> return ControlResult(true, false, "invalid_route")
        }
        if (supportedRoutes != 0 && (supportedRoutes and want) == 0) {
            return ControlResult(true, false, "route_not_supported")
        }
        setAudioRoute(want)
        audioRoute = want
        return ControlResult(true, true, "route $route")
    }

    private fun playDtmf(call: Call, digits: String) {
        var delay = 0L
        for (c in digits) {
            mainHandler.postDelayed({
                try {
                    call.playDtmfTone(c)
                    mainHandler.postDelayed({
                        try {
                            call.stopDtmfTone()
                        } catch (_: Throwable) {
                        }
                    }, 110)
                } catch (_: Throwable) {
                }
            }, delay)
            delay += 180
        }
    }

    // ------------------------------------------------------------ UI state

    private fun updateCallUi() {
        val live = tracked.values.toList()
        val ringingStates = setOf(Call.STATE_RINGING, STATE_SIMULATED_RINGING)
        val chosen = live.firstOrNull { it.call.state in ringingStates || (it.call.state == Call.STATE_NEW && it.direction == "in") }
            ?: live.firstOrNull { it.call.state == Call.STATE_ACTIVE }
            ?: live.firstOrNull { it.call.state == Call.STATE_HOLDING }
            ?: live.firstOrNull {
                it.call.state == Call.STATE_DIALING || it.call.state == Call.STATE_CONNECTING ||
                    it.call.state == Call.STATE_SELECT_PHONE_ACCOUNT || it.call.state == Call.STATE_NEW
            }
            ?: live.firstOrNull { it.call.state == Call.STATE_DISCONNECTING }
            ?: live.firstOrNull()

        if (chosen != null) {
            val state = when (chosen.call.state) {
                Call.STATE_RINGING, STATE_SIMULATED_RINGING -> "ringing"
                Call.STATE_NEW -> if (chosen.direction == "in") "ringing" else "dialing"
                Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT -> "dialing"
                Call.STATE_ACTIVE -> "active"
                Call.STATE_HOLDING -> "held"
                Call.STATE_DISCONNECTED, Call.STATE_DISCONNECTING -> "disconnected"
                else -> if (chosen.wasActive) "active" else "dialing"
            }
            val ended = if (state == "disconnected") System.currentTimeMillis() else 0L
            CallCenter.update(
                CallCenter.Snapshot(
                    callState = state,
                    peer = chosen.peer,
                    direction = chosen.direction,
                    rustCallId = chosen.rustId,
                    muted = audioMuted,
                    audioRoute = audioRoute,
                    supportedRoutes = supportedRoutes,
                    startedAtMs = chosen.startMs,
                    connectedAtMs = chosen.connectedMs,
                    endedAtMs = ended,
                    disconnectCause = chosen.lastCause,
                    hasInCallService = true,
                    callCount = live.size,
                )
            )
        } else {
            val prev = CallCenter.snapshot
            val now = System.currentTimeMillis()
            CallCenter.update(
                CallCenter.Snapshot(
                    callState = "idle",
                    peer = prev.peer,
                    direction = prev.direction,
                    rustCallId = null,
                    endedAtMs = if (prev.callState != "idle") now else prev.endedAtMs,
                    disconnectCause = prev.disconnectCause,
                    hasInCallService = true,
                    callCount = 0,
                )
            )
        }
        updateNotifications(live)
    }

    // ------------------------------------------------------------ notifications

    private fun createCallChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_INCOMING) == null) {
            val ch = NotificationChannel(CHANNEL_INCOMING, "Incoming calls", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Incoming call alerts while this app is the default dialer"
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                // Ringtone playback is managed by CallService so it loops
                // reliably for the whole ringing period.
                setSound(null, null)
                enableVibration(false)
            }
            nm.createNotificationChannel(ch)
        }
        if (nm.getNotificationChannel(CHANNEL_ONGOING) == null) {
            val ch = NotificationChannel(CHANNEL_ONGOING, "Ongoing calls", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Ongoing call status while this app is the default dialer"
                setShowBadge(false)
            }
            nm.createNotificationChannel(ch)
        }
    }

    private fun updateNotifications(live: List<Tracked>) {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            val ringing = live.firstOrNull {
                it.call.state == Call.STATE_RINGING || it.call.state == STATE_SIMULATED_RINGING ||
                    (it.call.state == Call.STATE_NEW && it.direction == "in")
            }
            val ongoing = live.firstOrNull {
                it !== ringing && it.call.state != Call.STATE_DISCONNECTED && it.call.state != Call.STATE_DISCONNECTING
            }
            if (ringing != null) {
                nm.notify(NOTIF_INCOMING, buildIncomingNotification(ringing.peer))
                updateRinger(true)
            } else {
                nm.cancel(NOTIF_INCOMING)
                updateRinger(false)
            }
            if (ongoing != null) {
                nm.notify(NOTIF_ONGOING, buildOngoingNotification(ongoing))
            } else {
                nm.cancel(NOTIF_ONGOING)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "notification update failed: ${t.message}")
        }
    }

    private fun cancelCallNotifications() {
        try {
            val nm = getSystemService(NotificationManager::class.java) ?: return
            nm.cancel(NOTIF_INCOMING)
            nm.cancel(NOTIF_ONGOING)
        } catch (_: Throwable) {
        }
    }

    private fun openCallUiIntent(fromCall: Boolean = true): Intent =
        Intent(this, DialerActivity::class.java).apply {
            action = DialerActivity.ACTION_SHOW_CALL
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(DialerActivity.EXTRA_FROM_CALL, fromCall)
        }

    private fun contentPi(): PendingIntent = PendingIntent.getActivity(
        this, 30, openCallUiIntent(),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun actionPi(requestCode: Int, action: String): PendingIntent = PendingIntent.getBroadcast(
        this, requestCode,
        Intent(this, CallActionReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    /** Notification.CallStyle (API 31+) requires a Person; only called on API 31+. */
    @TargetApi(Build.VERSION_CODES.S)
    private fun personFor(peer: String): Person {
        val name = peer.ifEmpty { "Unknown caller" }
        return Person.Builder().setName(name).setImportant(true).build()
    }

    private fun buildIncomingNotification(peer: String): Notification {
        val answerPi = actionPi(31, CallActionReceiver.ACTION_ANSWER)
        val declinePi = actionPi(32, CallActionReceiver.ACTION_REJECT)
        val content = contentPi()
        val b = Notification.Builder(this, CHANNEL_INCOMING)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle(if (peer.isEmpty()) "Incoming call" else "Incoming call · $peer")
            .setContentText(if (peer.isEmpty()) "Unknown caller" else peer)
            .setContentIntent(content)
            .setFullScreenIntent(content, true)
            .setOngoing(true)
            .setAutoCancel(false)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (Build.VERSION.SDK_INT >= 31) {
            b.setStyle(Notification.CallStyle.forIncomingCall(personFor(peer), declinePi, answerPi))
        } else {
            b.addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "Decline", declinePi).build())
            b.addAction(Notification.Action.Builder(android.R.drawable.ic_menu_call, "Answer", answerPi).build())
        }
        return b.build()
    }

    private fun buildOngoingNotification(t: Tracked): Notification {
        val hangupPi = actionPi(33, CallActionReceiver.ACTION_HANGUP)
        val content = contentPi()
        val label = when (t.call.state) {
            Call.STATE_HOLDING -> "On hold"
            Call.STATE_DIALING, Call.STATE_CONNECTING, Call.STATE_SELECT_PHONE_ACCOUNT, Call.STATE_NEW -> "Calling"
            else -> "In call"
        }
        val peer = t.peer.ifEmpty { "Unknown" }
        val b = Notification.Builder(this, CHANNEL_ONGOING)
            .setSmallIcon(android.R.drawable.stat_sys_phone_call)
            .setContentTitle("$label · $peer")
            .setContentText("Tap to open the in-call screen")
            .setContentIntent(content)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setCategory(Notification.CATEGORY_CALL)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        if (Build.VERSION.SDK_INT >= 31) {
            b.setStyle(Notification.CallStyle.forOngoingCall(personFor(t.peer), hangupPi))
        } else {
            b.addAction(Notification.Action.Builder(android.R.drawable.ic_menu_close_clear_cancel, "End call", hangupPi).build())
        }
        return b.build()
    }

    private fun updateRinger(ringing: Boolean) {
        try {
            if (ringing) {
                if (ringtone == null) {
                    val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE) ?: return
                    val rt = RingtoneManager.getRingtone(applicationContext, uri) ?: return
                    rt.audioAttributes = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    if (Build.VERSION.SDK_INT >= 28) rt.isLooping = true
                    rt.play()
                    ringtone = rt
                }
            } else {
                stopRinger()
            }
        } catch (_: Throwable) {
            ringtone = null
        }
    }

    private fun stopRinger() {
        try {
            ringtone?.let { if (it.isPlaying) it.stop() }
        } catch (_: Throwable) {
        }
        ringtone = null
    }

    companion object {
        private const val TAG = "CallService"
        /** Value of Call.STATE_SIMULATED_RINGING (API 30 constant, inlined). */
        private const val STATE_SIMULATED_RINGING = 13
        const val CHANNEL_INCOMING = "smsgateway_calls_incoming"
        const val CHANNEL_ONGOING = "smsgateway_calls_ongoing"
        const val NOTIF_INCOMING = 2001
        const val NOTIF_ONGOING = 2002

        @Volatile
        var instance: CallService? = null
            private set
    }
}

/**
 * Handles notification actions (Answer / Decline / End call). Prefers the
 * bound InCallService, then falls back to TelecomManager for the
 * non-default-dialer path. Not exported: only our own PendingIntents target it.
 */
class CallActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        when (intent?.action) {
            ACTION_ANSWER -> CallCommandExecutor.performControl(context, null, "answer")
            ACTION_REJECT -> CallCommandExecutor.performControl(context, null, "reject")
            ACTION_HANGUP -> CallCommandExecutor.performControl(context, null, "hangup")
        }
    }

    companion object {
        const val ACTION_ANSWER = "net.localgateway.action.CALL_ANSWER"
        const val ACTION_REJECT = "net.localgateway.action.CALL_REJECT"
        const val ACTION_HANGUP = "net.localgateway.action.CALL_HANGUP"
    }
}
