package net.localgateway

import android.Manifest
import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telecom.TelecomManager
import android.telephony.TelephonyManager
import net.localgateway.bridge.NativeBridge
import org.json.JSONObject

/**
 * Safety rules for API-originated calls (the Rust core applies the same rules
 * and Android re-checks emergency numbers on-device).
 *
 * User-initiated dialing from [DialerActivity] is deliberately NOT filtered:
 * when this app is the default dialer it must always be able to place
 * emergency calls via [TelecomManager.placeCall].
 */
object CallSafety {

    /** Unambiguous common emergency numbers used as a fallback on API < 29. */
    private val COMMON_EMERGENCY = setOf(
        "112", "911", "999", "000", "08", "110", "119", "120", "122",
        "100", "101", "102", "108", "118", "113", "115",
    )

    /**
     * Same rules as Rust `util::validate_call_destination`: 3..=32 chars,
     * optional leading '+', digits and separators only, at least 3 digits and
     * never MMI / service codes ('*', '#').
     */
    fun isValidApiDestination(to: String): Boolean {
        val t = to.trim()
        if (t.length < 3 || t.length > 32) return false
        if (t.contains('*') || t.contains('#')) return false
        var digits = 0
        for ((i, c) in t.withIndex()) {
            when {
                c in '0'..'9' -> digits++
                c == '+' -> if (i != 0) return false
                c == ' ' || c == '-' || c == '.' || c == '(' || c == ')' -> {}
                else -> return false
            }
        }
        return digits >= 3
    }

    /**
     * Best-effort emergency check for API-originated calls. On API 29+ the
     * platform's own list (`isEmergencyNumber`) is authoritative; the static
     * set covers older releases and the most common numbers. Numbers in
     * international '+' format are not treated as emergencies here (the
     * platform check still runs first).
     */
    fun isEmergency(ctx: Context, to: String): Boolean {
        val t = to.trim()
        if (t.isEmpty()) return false
        if (Build.VERSION.SDK_INT >= 29) {
            try {
                val tm = ctx.getSystemService(TelephonyManager::class.java)
                if (tm != null && tm.isEmergencyNumber(t)) return true
            } catch (_: Throwable) {
                // Fall through to the static check.
            }
        }
        if (t.startsWith("+")) return false
        if (t.any { it !in '0'..'9' && it != ' ' && it != '-' && it != '.' && it != '(' && it != ')' }) return false
        val digits = t.filter { it in '0'..'9' }
        return digits in COMMON_EMERGENCY
    }
}

/**
 * Runtime phone capabilities reported by the Android frontend to the Rust
 * core (status `telephony`, and gating of hold/mute/route/DTMF commands).
 */
object PhoneStateReporter {

    data class Snapshot(
        val defaultDialer: Boolean = false,
        val canPlaceCalls: Boolean = false,
        val canAnswerCalls: Boolean = false,
        val canReadCallLog: Boolean = false,
    )

    /** True when the user selected this app as the system default dialer. */
    fun isDefaultDialer(ctx: Context): Boolean {
        val app = ctx.applicationContext
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = app.getSystemService(RoleManager::class.java)
                rm?.isRoleHeld(RoleManager.ROLE_DIALER) == true
            } else {
                @Suppress("DEPRECATION")
                val tm = app.getSystemService(TelecomManager::class.java)
                tm?.defaultDialerPackage == app.packageName
            }
        } catch (_: Throwable) {
            false
        }
    }

    fun snapshot(ctx: Context): Snapshot {
        val app = ctx.applicationContext
        fun granted(p: String): Boolean = try {
            app.checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        return Snapshot(
            defaultDialer = isDefaultDialer(app),
            canPlaceCalls = granted(Manifest.permission.CALL_PHONE),
            canAnswerCalls = granted(Manifest.permission.ANSWER_PHONE_CALLS),
            canReadCallLog = granted(Manifest.permission.READ_CALL_LOG),
        )
    }

    fun toJson(s: Snapshot): String = JSONObject()
        .put("defaultDialer", s.defaultDialer)
        .put("canPlaceCalls", s.canPlaceCalls)
        .put("canAnswerCalls", s.canAnswerCalls)
        .put("canReadCallLog", s.canReadCallLog)
        .toString()

    /** Push capabilities to the in-process Rust core. Safe to call often. */
    fun push(ctx: Context): Snapshot {
        val snap = snapshot(ctx)
        try {
            if (NativeBridge.isRunning()) NativeBridge.setPhoneState(toJson(snap))
        } catch (_: Throwable) {
        }
        return snap
    }
}

/**
 * Correlates calls placed by the gateway/dialer with the Android call object
 * that the system later reports through [CallService] or the telephony state
 * monitor. Pending entries expire after two minutes so a lost call can never
 * be matched to a much later unrelated one.
 */
object CallCorrelation {

    data class PendingPlacement(
        val rustCallId: String?,
        val peer: String,
        val subscriptionId: Int?,
        val simSlot: Int?,
        val createdAtMs: Long,
        /** "api" (queued call command) or "ui" (user dialed in [DialerActivity]). */
        val source: String,
    )

    private const val MAX_AGE_MS = 120_000L
    private val pending = mutableListOf<PendingPlacement>()

    @Synchronized
    fun add(p: PendingPlacement) {
        prune(p.createdAtMs)
        pending.add(p)
        while (pending.size > 8) pending.removeAt(0)
    }

    @Synchronized
    fun remove(p: PendingPlacement?) {
        if (p != null) pending.remove(p)
    }

    @Synchronized
    fun clear() = pending.clear()

    @Synchronized
    fun size(): Int = pending.size

    private fun prune(now: Long) {
        pending.removeAll { now - it.createdAtMs > MAX_AGE_MS }
    }

    private fun digits(s: String): String = s.filter { it in '0'..'9' }

    /** Compares two numbers allowing country-code prefixes (last 6-9 digits). */
    fun peerMatches(a: String, b: String): Boolean {
        if (a.isBlank() || b.isBlank()) return false
        val da = digits(a)
        val db = digits(b)
        if (da.isEmpty() || db.isEmpty()) return false
        if (da == db) return true
        val n = minOf(da.length, db.length, 9)
        return n >= 6 && da.takeLast(n) == db.takeLast(n)
    }

    /**
     * Takes (removes) the pending placement belonging to an outgoing call that
     * just started. [peer] may be null/empty when the platform does not expose
     * the number to a non-default dialer (OFFHOOK transition); then the newest
     * pending placement within the window is used.
     */
    @Synchronized
    fun takeForOutgoing(peer: String?, subscriptionId: Int?, now: Long = System.currentTimeMillis()): PendingPlacement? {
        prune(now)
        if (pending.isEmpty()) return null
        val chosen = if (!peer.isNullOrBlank()) {
            pending
                .filter { peerMatches(it.peer, peer) && it.createdAtMs <= now + 5_000 }
                .maxByOrNull { it.createdAtMs }
                ?: pending.filter { it.createdAtMs <= now + 5_000 }.maxByOrNull { it.createdAtMs }
        } else {
            pending.maxByOrNull { it.createdAtMs }
        } ?: return null
        pending.remove(chosen)
        return chosen
    }
}

/**
 * Pure (Android-free) state machine translating the three-state telephony
 * callback (IDLE / RINGING / OFFHOOK) into gateway call events. Used only
 * when this app is NOT the default dialer; as default dialer [CallService]
 * reports precise per-call state from [android.telecom.InCallService].
 *
 * State values match `TelephonyManager.CALL_STATE_*` (0/1/2) so this class
 * stays testable without the Android framework.
 */
class CallStateTracker(private val clock: () -> Long = { System.currentTimeMillis() }) {

    enum class Kind { RINGING, RINGING_PEER, ANSWERED, ENDED }

    data class Event(
        val kind: Kind,
        /** Non-null when the platform exposed the remote number. */
        val peer: String?,
        /** "in" | "out" | null (null = let the Rust core merge). */
        val direction: String?,
        val timestampMs: Long,
        val durationSec: Long?,
    )

    private var lastState = STATE_IDLE
    private var ringing = false
    private var active = false
    private var directionIn = false
    private var rangAt = 0L
    private var activeAt = 0L
    private var startedAt = 0L
    private var peer: String? = null

    fun reset() {
        lastState = STATE_IDLE
        ringing = false
        active = false
        directionIn = false
        rangAt = 0L
        activeAt = 0L
        startedAt = 0L
        peer = null
    }

    fun onState(state: Int, phoneNumber: String?): Event? {
        val now = clock()
        val number = phoneNumber?.trim()?.takeIf { it.isNotEmpty() }
        if (state == lastState) {
            // Duplicate callback. Only useful when ringing and the number
            // became available in a later callback.
            if (state == STATE_RINGING && ringing && number != null && number != peer) {
                peer = number
                return Event(Kind.RINGING_PEER, number, "in", rangAt, null)
            }
            return null
        }
        lastState = state
        return when (state) {
            STATE_RINGING -> {
                ringing = true
                active = false
                directionIn = true
                rangAt = now
                startedAt = now
                activeAt = 0L
                peer = number
                Event(Kind.RINGING, number, "in", now, null)
            }
            STATE_OFFHOOK -> {
                if (ringing) {
                    ringing = false
                    active = true
                    directionIn = true
                    activeAt = now
                    Event(Kind.ANSWERED, peer, "in", rangAt, null)
                } else {
                    ringing = false
                    active = true
                    directionIn = false
                    activeAt = now
                    startedAt = now
                    peer = null
                    Event(Kind.ANSWERED, null, "out", now, null)
                }
            }
            STATE_IDLE -> {
                if (ringing) {
                    // Caller gave up / call rejected while ringing.
                    ringing = false
                    active = false
                    val p = peer
                    peer = null
                    Event(Kind.ENDED, p, "in", rangAt, 0)
                } else if (active) {
                    active = false
                    val wasIn = directionIn
                    val dur = ((now - activeAt) / 1000).coerceAtLeast(0)
                    val p = if (wasIn) peer else null
                    peer = null
                    Event(
                        Kind.ENDED,
                        p,
                        if (wasIn) "in" else "out",
                        if (wasIn) rangAt else startedAt,
                        dur,
                    )
                } else {
                    null
                }
            }
            else -> null
        }
    }

    companion object {
        const val STATE_IDLE = 0
        const val STATE_RINGING = 1
        const val STATE_OFFHOOK = 2
    }
}
