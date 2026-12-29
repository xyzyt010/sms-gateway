package net.localgateway.bridge

/**
 * JNI bridge to the Rust core (`libsmsgateway.so`, crate `smsgateway-core`).
 *
 * The Rust side owns: HTTP(S) server, auth, per-interface binding, discovery,
 * message store/queue, audit log. Kotlin owns everything Android-specific:
 * telephony (SMS in/out, SIMs), permissions, foreground service lifecycle,
 * interface enumeration, and secure credential storage.
 *
 * All payloads crossing this boundary are JSON strings. Return codes:
 * 0 = success, -1 = failure (see Rust `jni.rs`; every export is
 * catch_unwind-wrapped there so a Rust panic can never abort the VM).
 *
 * The UI must open even when the native core cannot: every native call is
 * wrapped so a missing symbol / ABI mismatch degrades to a safe default and
 * an error message shown in the app instead of crashing the process.
 */
object NativeBridge {

    @Volatile
    var libraryLoaded: Boolean = false
        private set

    @Volatile
    var loadError: String? = null
        private set

    init {
        try {
            System.loadLibrary("smsgateway")
            libraryLoaded = true
        } catch (t: Throwable) {
            fail("load", t)
        }
    }

    /** Record a native failure and disable further native calls this process. */
    private fun fail(stage: String, t: Throwable) {
        libraryLoaded = false
        loadError = "Native core failed ($stage: ${t.javaClass.simpleName}: ${t.message}). " +
            "Rebuild with scripts/build-android.sh for your device ABI (arm64-v8a / x86_64)."
    }

    /** Core version string from Rust, e.g. "1.0.0". */
    fun version(): String =
        if (libraryLoaded) try {
            nativeVersion() ?: "?"
        } catch (t: Throwable) {
            fail("version", t); "?"
        } else "?"

    fun isRunning(): Boolean =
        if (libraryLoaded) try {
            nativeIsRunning()
        } catch (t: Throwable) {
            fail("isRunning", t); false
        } else false

    /** Start the Rust core. [configJson] is a CoreConfig JSON object. */
    fun start(configJson: String): Boolean =
        if (libraryLoaded) try {
            nativeStart(configJson) == 0
        } catch (t: Throwable) {
            fail("start", t); false
        } else false

    fun stop() {
        if (libraryLoaded) try {
            nativeStop()
        } catch (t: Throwable) {
            fail("stop", t)
        }
    }

    fun setInterfaces(interfacesJson: String) {
        if (libraryLoaded) try {
            nativeSetInterfaces(interfacesJson)
        } catch (t: Throwable) {
            fail("setInterfaces", t)
        }
    }

    fun setSims(simsJson: String) {
        if (libraryLoaded) try {
            nativeSetSims(simsJson)
        } catch (t: Throwable) {
            fail("setSims", t)
        }
    }

    fun updateCredentials(username: String, password: String, token: String) {
        if (!libraryLoaded) return
        try {
            val json = org.json.JSONObject()
                .put("username", username)
                .put("password", password)
                .put("token", token)
                .toString()
            nativeUpdateCredentials(json)
        } catch (t: Throwable) {
            fail("updateCredentials", t)
        }
    }

    fun updateRuntimeOptions(port: Int?, tlsEnabled: Boolean?) {
        if (!libraryLoaded) return
        try {
            val json = org.json.JSONObject()
            if (port != null) json.put("port", port)
            if (tlsEnabled != null) json.put("tlsEnabled", tlsEnabled)
            nativeUpdateRuntimeOptions(json.toString())
        } catch (t: Throwable) {
            fail("updateRuntimeOptions", t)
        }
    }

    /** Store an inbound SMS in the Rust core. Returns the message id or null. */
    fun onSmsReceived(smsJson: String): String? =
        if (libraryLoaded) try {
            nativeOnSmsReceived(smsJson)
        } catch (t: Throwable) {
            fail("onSmsReceived", t); null
        } else null

    /** Queued outbound messages (JSON array) for the send poller. */
    fun takeOutbound(): String =
        if (libraryLoaded) try {
            nativeTakeOutbound() ?: "[]"
        } catch (t: Throwable) {
            fail("takeOutbound", t); "[]"
        } else "[]"

    /** Report a telephony result. status: sending|sent|delivered|failed. */
    fun reportOutbound(id: String, status: String, resultCode: Int, detail: String) {
        if (!libraryLoaded) return
        try {
            nativeReportOutbound(id, status, resultCode, detail)
        } catch (t: Throwable) {
            fail("reportOutbound", t)
        }
    }

    fun statusJson(): String =
        if (libraryLoaded) try {
            nativeStatusJson() ?: "{\"running\":false}"
        } catch (t: Throwable) {
            fail("statusJson", t); "{\"running\":false}"
        } else "{\"running\":false}"

    fun logTail(limit: Int): String =
        if (libraryLoaded) try {
            nativeLogTail(limit) ?: "[]"
        } catch (t: Throwable) {
            fail("logTail", t); "[]"
        } else "[]"

    fun listMessages(limit: Int, offset: Int): String =
        if (libraryLoaded) try {
            nativeListMessages(limit, offset) ?: "{\"messages\":[],\"total\":0}"
        } catch (t: Throwable) {
            fail("listMessages", t); "{\"messages\":[],\"total\":0}"
        } else "{\"messages\":[],\"total\":0}"

    // ---- calls ----

    /** Live call event / update or historical call-log row. Returns the Rust call id or null. */
    fun onCallEvent(callJson: String): String? =
        if (libraryLoaded) try {
            nativeOnCallEvent(callJson)
        } catch (t: Throwable) {
            fail("onCallEvent", t); null
        } else null

    /** Pending call control commands (JSON array) for the call poller. */
    fun takeCallCommands(): String =
        if (libraryLoaded) try {
            nativeTakeCallCommands() ?: "[]"
        } catch (t: Throwable) {
            fail("takeCallCommands", t); "[]"
        } else "[]"

    /** Report the result of executing a call control command. */
    fun reportCallCommand(cmdId: String, ok: Boolean, detail: String) {
        if (!libraryLoaded) return
        try {
            nativeReportCallCommand(cmdId, ok, detail)
        } catch (t: Throwable) {
            fail("reportCallCommand", t)
        }
    }

    /** Push runtime phone capabilities (default dialer / permissions) to the core. */
    fun setPhoneState(json: String) {
        if (!libraryLoaded) return
        try {
            nativeSetPhoneState(json)
        } catch (t: Throwable) {
            fail("setPhoneState", t)
        }
    }

    fun listCalls(limit: Int, offset: Int): String =
        if (libraryLoaded) try {
            nativeListCalls(limit, offset) ?: "{\"calls\":[],\"total\":0}"
        } catch (t: Throwable) {
            fail("listCalls", t); "{\"calls\":[],\"total\":0}"
        } else "{\"calls\":[],\"total\":0}"

    // ---- raw JNI (implemented in Rust jni.rs) ----

    private external fun nativeVersion(): String?
    private external fun nativeStart(configJson: String): Int
    private external fun nativeStop(): Int
    private external fun nativeIsRunning(): Boolean
    private external fun nativeSetInterfaces(json: String): Int
    private external fun nativeSetSims(json: String): Int
    private external fun nativeUpdateCredentials(json: String): Int
    private external fun nativeUpdateRuntimeOptions(json: String): Int
    private external fun nativeOnSmsReceived(json: String): String?
    private external fun nativeTakeOutbound(): String?
    private external fun nativeReportOutbound(id: String, status: String, resultCode: Int, detail: String): Int
    private external fun nativeStatusJson(): String?
    private external fun nativeLogTail(limit: Int): String?
    private external fun nativeListMessages(limit: Int, offset: Int): String?
    private external fun nativeOnCallEvent(json: String): String?
    private external fun nativeTakeCallCommands(): String?
    private external fun nativeReportCallCommand(cmdId: String, ok: Boolean, detail: String): Int
    private external fun nativeSetPhoneState(json: String): Int
    private external fun nativeListCalls(limit: Int, offset: Int): String?
}
