package net.localgateway

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.telecom.PhoneAccountHandle
import android.telecom.TelecomManager
import android.util.Log
import net.localgateway.bridge.NativeBridge
import org.json.JSONArray
import org.json.JSONObject

/**
 * Executes call control commands queued by the Rust core (HTTP API -> JNI) and
 * reports the outcome back.
 *
 * Honest limits on Android:
 *  - placing calls needs CALL_PHONE (or the default-dialer role);
 *  - answering / rejecting / ending calls without the default-dialer role is
 *    best effort via TelecomManager.acceptRingingCall()/endCall() and needs
 *    ANSWER_PHONE_CALLS (reject/end without the role requires Android 9+);
 *  - hold, mute, audio routing and DTMF only work while this app is the
 *    default dialer and bound as InCallService.
 */
object CallCommandExecutor {

    private const val TAG = "CallCommands"

    /** Result of a control attempt against the bound InCallService. */
    data class ControlResult(val handled: Boolean, val ok: Boolean, val detail: String)

    /** Executes one queued command (JSON object from `nativeTakeCallCommands`). */
    fun execute(ctx: Context, cmd: JSONObject) {
        val cmdId = cmd.optString("id")
        if (cmdId.isEmpty()) return
        val callId = cmd.optString("call_id")
        val action = cmd.optString("action")
        val arg = cmd.optString("arg")
        val subId = if (cmd.has("subscription_id") && !cmd.isNull("subscription_id")) cmd.optInt("subscription_id", -1) else -1
        val slot = if (cmd.has("sim_slot") && !cmd.isNull("sim_slot")) cmd.optInt("sim_slot", -1) else -1
        try {
            if (action == "place") {
                placeFromApi(ctx, cmdId, callId, arg, subId, slot)
                return
            }
            if (action !in CONTROL_ACTIONS) {
                report(cmdId, false, "unknown_action")
                return
            }
            // Default-dialer mode: InCallService owns the live Call objects.
            val svc = CallService.instance
            if (svc != null) {
                val r = svc.control(callId, action, arg)
                if (r.handled) {
                    if (!r.ok && r.detail == "call_not_found_on_device" && action in LEGACY_ACTIONS) {
                        val fb = telecomFallback(ctx, action)
                        report(cmdId, fb.first, fb.second)
                    } else {
                        report(cmdId, r.ok, r.detail)
                    }
                    return
                }
            }
            if (action in LEGACY_ACTIONS) {
                val fb = telecomFallback(ctx, action)
                report(cmdId, fb.first, fb.second)
            } else {
                report(cmdId, false, "default_dialer_required")
            }
        } catch (t: Throwable) {
            Log.w(TAG, "command $action failed: ${t.message}")
            report(cmdId, false, "error: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private val CONTROL_ACTIONS = setOf("answer", "reject", "hangup", "hold", "unhold", "mute", "unmute", "route", "dtmf")
    private val LEGACY_ACTIONS = setOf("answer", "reject", "hangup")

    private fun report(cmdId: String, ok: Boolean, detail: String) {
        try {
            NativeBridge.reportCallCommand(cmdId, ok, detail.take(240))
        } catch (_: Throwable) {
        }
    }

    private fun granted(ctx: Context, permission: String): Boolean = try {
        ctx.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    } catch (_: Throwable) {
        false
    }

    // ------------------------------------------------------------- placing

    // Runtime permission is checked explicitly right below (granted(...) +
    // default-dialer exemption) and every Telecom call is wrapped in try/catch.
    @SuppressLint("MissingPermission")
    private fun placeFromApi(ctx: Context, cmdId: String, callId: String, to: String, subId: Int, slot: Int) {
        if (!CallSafety.isValidApiDestination(to)) {
            report(cmdId, false, "invalid_destination")
            return
        }
        if (CallSafety.isEmergency(ctx, to)) {
            report(cmdId, false, "emergency_number_forbidden")
            return
        }
        if (!granted(ctx, Manifest.permission.CALL_PHONE) && !PhoneStateReporter.isDefaultDialer(ctx)) {
            report(cmdId, false, "CALL_PHONE permission not granted")
            return
        }
        val tm = ctx.getSystemService(TelecomManager::class.java)
        if (tm == null) {
            report(cmdId, false, "Telecom service unavailable")
            return
        }
        val pending = CallCorrelation.PendingPlacement(
            rustCallId = callId,
            peer = to.trim(),
            subscriptionId = subId.takeIf { it > 0 },
            simSlot = slot.takeIf { it >= 0 },
            createdAtMs = System.currentTimeMillis(),
            source = "api",
        )
        CallCorrelation.add(pending)
        try {
            val extras = Bundle()
            val handle = findPhoneAccountHandle(ctx, subId, slot)
            if (handle != null) extras.putParcelable(TelecomManager.EXTRA_PHONE_ACCOUNT_HANDLE, handle)
            tm.placeCall(Uri.fromParts("tel", to.trim(), null), extras)
            report(cmdId, true, "placed")
        } catch (t: Throwable) {
            CallCorrelation.remove(pending)
            report(cmdId, false, "placeCall failed: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    /**
     * User-initiated call from [DialerActivity]. Emergency numbers and MMI
     * codes are allowed here: the default dialer must be able to place
     * emergency calls, always via [TelecomManager.placeCall].
     */
    @SuppressLint("MissingPermission") // CALL_PHONE / default dialer checked below; failures caught
    fun placeUserCall(ctx: Context, rawNumber: String): Boolean {
        val number = rawNumber.trim()
        if (number.isEmpty()) return false
        if (!granted(ctx, Manifest.permission.CALL_PHONE) && !PhoneStateReporter.isDefaultDialer(ctx)) return false
        val tm = ctx.getSystemService(TelecomManager::class.java) ?: return false
        val pending = CallCorrelation.PendingPlacement(
            rustCallId = null,
            peer = number,
            subscriptionId = null,
            simSlot = null,
            createdAtMs = System.currentTimeMillis(),
            source = "ui",
        )
        CallCorrelation.add(pending)
        return try {
            tm.placeCall(Uri.fromParts("tel", number, null), Bundle())
            true
        } catch (t: Throwable) {
            CallCorrelation.remove(pending)
            Log.w(TAG, "placeUserCall failed: ${t.message}")
            false
        }
    }

    /** Resolves the call-capable PhoneAccountHandle for a SIM (null = system default). */
    @SuppressLint("MissingPermission") // READ_PHONE_STATE is optional here: SecurityException just means "use default SIM"
    fun findPhoneAccountHandle(ctx: Context, subscriptionId: Int, slot: Int): PhoneAccountHandle? {
        return try {
            val tm = ctx.getSystemService(TelecomManager::class.java) ?: return null
            val accounts = tm.callCapablePhoneAccounts
            if (accounts.isEmpty()) return null
            val subId = when {
                subscriptionId > 0 -> subscriptionId
                slot >= 0 -> SimInfoProvider.collect(ctx).firstOrNull { it.slot == slot }?.subscriptionId ?: -1
                else -> -1
            }
            if (subId <= 0) return null
            accounts.firstOrNull { it.id == subId.toString() }
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------- non-default controls

    /**
     * Best-effort answer / reject / hangup without the default-dialer role
     * (TelecomManager APIs). Returns (ok, detail).
     */
    @SuppressLint("MissingPermission") // ANSWER_PHONE_CALLS is checked dynamically; SecurityException is caught
    private fun telecomFallback(ctx: Context, action: String): Pair<Boolean, String> {
        val tm = ctx.getSystemService(TelecomManager::class.java)
            ?: return false to "Telecom service unavailable"
        val hasAnswerPerm = granted(ctx, Manifest.permission.ANSWER_PHONE_CALLS)
        return try {
            when (action) {
                "answer" -> {
                    if (!hasAnswerPerm) return false to "ANSWER_PHONE_CALLS permission not granted"
                    @Suppress("DEPRECATION")
                    tm.acceptRingingCall()
                    true to "accepted"
                }
                "reject", "hangup" -> {
                    if (!hasAnswerPerm) return false to "ANSWER_PHONE_CALLS permission not granted"
                    if (Build.VERSION.SDK_INT < 28) {
                        return false to "reject/hangup without the default dialer requires Android 9+"
                    }
                    @Suppress("DEPRECATION")
                    val ok = tm.endCall()
                    if (ok) (true to if (action == "reject") "rejected" else "ended")
                    else (false to "no active call to end (or blocked by the system)")
                }
                else -> false to "default_dialer_required"
            }
        } catch (t: Throwable) {
            false to "TelecomManager error: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    /**
     * Direct control for notification actions and the DialerActivity UI.
     * Uses the bound InCallService first, then the TelecomManager fallback.
     */
    fun performControl(ctx: Context, callId: String?, action: String, arg: String = ""): Boolean {
        try {
            val svc = CallService.instance
            if (svc != null) {
                val r = svc.control(callId, action, arg)
                if (r.handled) return r.ok
            }
            return telecomFallback(ctx, action).first
        } catch (_: Throwable) {
            return false
        }
    }

    /** Parses `nativeTakeCallCommands()` JSON and executes each command in order. */
    fun executeAll(ctx: Context, rawJson: String): Int {
        val arr = try {
            JSONArray(rawJson)
        } catch (_: Throwable) {
            return 0
        }
        var n = 0
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            execute(ctx, obj)
            n++
        }
        return n
    }
}
