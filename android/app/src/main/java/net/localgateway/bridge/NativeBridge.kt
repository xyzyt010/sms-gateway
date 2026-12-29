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
            loadError = "libsmsgateway.so failed to load (${t.javaClass.simpleName}: ${t.message}). " +
                "Rebuild with scripts/build-android.sh for your device ABI (arm64-v8a / x86_64)."
            libraryLoaded = false
        }
    }

    /** Core version string from Rust, e.g. "1.0.0". */
    fun version(): String = if (libraryLoaded) nativeVersion() ?: "?" else "?"

    fun isRunning(): Boolean = libraryLoaded && nativeIsRunning()

    /** Start the Rust core. [configJson] is a CoreConfig JSON object. */
    fun start(configJson: String): Boolean = libraryLoaded && nativeStart(configJson) == 0

    fun stop() {
        if (libraryLoaded) nativeStop()
    }

    fun setInterfaces(interfacesJson: String) {
        if (libraryLoaded) nativeSetInterfaces(interfacesJson)
    }

    fun setSims(simsJson: String) {
        if (libraryLoaded) nativeSetSims(simsJson)
    }

    fun updateCredentials(username: String, password: String, token: String) {
        if (!libraryLoaded) return
        val json = org.json.JSONObject()
            .put("username", username)
            .put("password", password)
            .put("token", token)
            .toString()
        nativeUpdateCredentials(json)
    }

    fun updateRuntimeOptions(port: Int?, tlsEnabled: Boolean?) {
        if (!libraryLoaded) return
        val json = org.json.JSONObject()
        if (port != null) json.put("port", port)
        if (tlsEnabled != null) json.put("tlsEnabled", tlsEnabled)
        nativeUpdateRuntimeOptions(json.toString())
    }

    /** Store an inbound SMS in the Rust core. Returns the message id or null. */
    fun onSmsReceived(smsJson: String): String? =
        if (libraryLoaded) nativeOnSmsReceived(smsJson) else null

    /** Queued outbound messages (JSON array) for the send poller. */
    fun takeOutbound(): String =
        if (libraryLoaded) nativeTakeOutbound() ?: "[]" else "[]"

    /** Report a telephony result. status: sending|sent|delivered|failed. */
    fun reportOutbound(id: String, status: String, resultCode: Int, detail: String) {
        if (libraryLoaded) nativeReportOutbound(id, status, resultCode, detail)
    }

    fun statusJson(): String =
        if (libraryLoaded) nativeStatusJson() ?: "{\"running\":false}" else "{\"running\":false}"

    fun logTail(limit: Int): String =
        if (libraryLoaded) nativeLogTail(limit) ?: "[]" else "[]"

    fun listMessages(limit: Int, offset: Int): String =
        if (libraryLoaded) nativeListMessages(limit, offset) ?: "{\"messages\":[],\"total\":0}"
        else "{\"messages\":[],\"total\":0}"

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
}
