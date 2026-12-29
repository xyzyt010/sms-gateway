package net.localgateway

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import org.json.JSONObject
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Holds API credentials and non-secret settings.
 *
 * Secrets (username/password/token) exist in plaintext only in memory; at
 * rest they are AES-256-GCM encrypted with an Android-Keystore-wrapped key
 * (alias `smsgateway_master_v1`, hardware-backed where the device supports
 * it) and stored as base64(iv || ciphertext) in private SharedPreferences.
 * Nothing is ever backed up ([android:allowBackup=false]) or transmitted:
 * credentials are handed to the Rust core in-process over JNI at start.
 *
 * Robustness: the UI must always open. Every keystore/prefs failure is caught
 * here; if secure persistence is unavailable the credentials stay valid in
 * memory for this process (never written as plaintext) and [lastError] is
 * surfaced in the UI.
 */
class CredentialStore(context: Context) {

    private val appContext = context.applicationContext
    private val securePrefs: SharedPreferences? = try {
        appContext.getSharedPreferences(PREFS_SECURE, Context.MODE_PRIVATE)
    } catch (t: Throwable) {
        Log.e(TAG, "secure preferences unavailable", t)
        null
    }
    private val plainPrefs: SharedPreferences? = try {
        appContext.getSharedPreferences(PREFS_PLAIN, Context.MODE_PRIVATE)
    } catch (t: Throwable) {
        Log.e(TAG, "preferences unavailable", t)
        null
    }

    /** Last non-fatal credential-storage problem, shown in the UI. */
    val lastError: String?
        get() = lastErrorGlobal

    data class Credentials(val username: String, val password: String, val token: String)

    data class Settings(
        /** Master switch: service may auto-start after boot. Default on. */
        val gatewayEnabled: Boolean = true,
        /** Allow the service to run (used by Start/Stop button + boot receiver). */
        val serviceWanted: Boolean = false,
        val deviceName: String = defaultDeviceName(),
        val port: Int = 8080,
        val tlsEnabled: Boolean = true,
        /** Explicitly opt-in only: include SMS body previews in the audit log. */
        val logBodies: Boolean = false,
        val rateLimitPerMin: Int = 300,
        /** Backfill older inbox SMS received while the gateway was not running. */
        val importHistory: Boolean = true,
        /** Backfill older call-log rows (requires READ_CALL_LOG). */
        val importCallLog: Boolean = true,
    )

    fun loadCredentials(): Credentials = synchronized(credentialLock) {
        memoryCache?.let { return it }
        val blob = try {
            securePrefs?.getString(KEY_CREDS, null)
        } catch (t: Throwable) {
            Log.w(TAG, "could not read stored credentials", t)
            null
        }
        if (blob != null) {
            try {
                val json = JSONObject(decrypt(blob))
                val creds = Credentials(
                    json.getString("username"),
                    json.getString("password"),
                    json.getString("token"),
                )
                memoryCache = creds
                lastErrorGlobal = null
                return creds
            } catch (t: Throwable) {
                // Corrupt/undecryptable (e.g. keystore reset): regenerate below
                // rather than crash; the user sees fresh credentials in the UI.
                Log.w(TAG, "stored credentials undecryptable, regenerating", t)
                lastErrorGlobal = "Stored credentials could not be decrypted; new ones were generated."
            }
        }
        val fresh = generateCredentials()
        memoryCache = fresh
        persistLocked(fresh)
        fresh
    }

    fun saveCredentials(creds: Credentials) = synchronized(credentialLock) {
        memoryCache = creds
        persistLocked(creds)
    }

    private fun persistLocked(creds: Credentials) {
        val prefs = securePrefs
        if (prefs == null) {
            lastErrorGlobal = "Secure storage is unavailable; credentials are valid for this session only."
            return
        }
        try {
            val json = JSONObject()
                .put("username", creds.username)
                .put("password", creds.password)
                .put("token", creds.token)
                .toString()
            prefs.edit().putString(KEY_CREDS, encrypt(json)).apply()
            // A previous transient storage failure is resolved; keep a
            // decrypt warning (if any) so the user knows credentials changed.
            if (lastErrorGlobal?.startsWith("Secure storage") == true) lastErrorGlobal = null
        } catch (t: Throwable) {
            Log.e(TAG, "secure credential save failed", t)
            lastErrorGlobal = "Secure storage unavailable (${t.javaClass.simpleName}: ${t.message}); " +
                "credentials are valid for this session only."
        }
    }

    /** Generate + persist new credentials. Returns them for display/auth. */
    fun regenerateCredentials(): Credentials = synchronized(credentialLock) {
        val fresh = generateCredentials()
        memoryCache = fresh
        persistLocked(fresh)
        fresh
    }

    fun loadSettings(): Settings {
        val p = plainPrefs
        fun bool(key: String, default: Boolean): Boolean =
            try { p?.getBoolean(key, default) ?: default } catch (_: Throwable) { default }
        fun int(key: String, default: Int): Int =
            try { p?.getInt(key, default) ?: default } catch (_: Throwable) { default }
        val storedName = try { p?.getString("device_name", null) } catch (_: Throwable) { null }
        return Settings(
            gatewayEnabled = bool("gateway_enabled", true),
            serviceWanted = bool("service_wanted", false),
            deviceName = if (storedName.isNullOrBlank()) defaultDeviceName() else storedName,
            port = int("port", 8080).let { if (it in 1024..65535) it else 8080 },
            tlsEnabled = bool("tls_enabled", true),
            logBodies = bool("log_bodies", false),
            rateLimitPerMin = int("rate_limit_per_min", 300),
            importHistory = bool("import_history", true),
            importCallLog = bool("import_call_log", true),
        )
    }

    fun saveSettings(settings: Settings) {
        val p = plainPrefs ?: return
        try {
            p.edit()
                .putBoolean("gateway_enabled", settings.gatewayEnabled)
                .putBoolean("service_wanted", settings.serviceWanted)
                .putString("device_name", settings.deviceName)
                .putInt("port", settings.port)
                .putBoolean("tls_enabled", settings.tlsEnabled)
                .putBoolean("log_bodies", settings.logBodies)
                .putInt("rate_limit_per_min", settings.rateLimitPerMin)
                .putBoolean("import_history", settings.importHistory)
                .putBoolean("import_call_log", settings.importCallLog)
                .apply()
        } catch (t: Throwable) {
            Log.w(TAG, "could not save settings", t)
        }
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        saveSettings(transform(loadSettings()))
    }

    /** Per-interface toggles, keyed by interface name. */
    fun ifacePrefs(): MutableMap<String, Pair<Boolean, Boolean>> {
        val out = mutableMapOf<String, Pair<Boolean, Boolean>>()
        val raw = try { plainPrefs?.getString("iface_prefs", null) } catch (_: Throwable) { null } ?: return out
        try {
            val obj = JSONObject(raw)
            for (name in obj.keys()) {
                val v = obj.getJSONObject(name)
                out[name] = v.optBoolean("api", false) to v.optBoolean("discovery", false)
            }
        } catch (_: Throwable) {
        }
        return out
    }

    fun saveIfacePrefs(prefs: Map<String, Pair<Boolean, Boolean>>) {
        val p = plainPrefs ?: return
        try {
            val obj = JSONObject()
            for ((k, v) in prefs) {
                obj.put(k, JSONObject().put("api", v.first).put("discovery", v.second))
            }
            p.edit().putString("iface_prefs", obj.toString()).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "could not save interface preferences", t)
        }
    }

    // ------------------------------------------------------------- crypto

    private fun masterKey(): SecretKey {
        // Always use the AndroidKeyStore provider explicitly. (KeyStore.getDefaultType()
        // returns "jks"/"pkcs12" on some Android versions, which cannot see
        // AndroidKeyStore entries and would regenerate/overwrite the key.)
        val ks = KeyStore.getInstance(ANDROID_KEYSTORE)
        ks.load(null)
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        gen.init(spec)
        return gen.generateKey()
    }

    private fun encrypt(plaintext: String): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, masterKey())
        val iv = cipher.iv
        val ct = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + ct, Base64.NO_WRAP)
    }

    private fun decrypt(blob: String): String {
        val raw = Base64.decode(blob, Base64.NO_WRAP)
        require(raw.size > 12) { "credential blob too short" }
        val iv = raw.copyOfRange(0, 12)
        val ct = raw.copyOfRange(12, raw.size)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(128, iv))
        return String(cipher.doFinal(ct), Charsets.UTF_8)
    }

    companion object {
        private const val TAG = "CredentialStore"
        private const val PREFS_SECURE = "smsgateway_secure"
        private const val PREFS_PLAIN = "smsgateway_prefs"
        private const val KEY_CREDS = "credentials_v1"
        private const val KEY_ALIAS = "smsgateway_master_v1"
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

        /**
         * Process-wide copy so the Activity, Service and receivers agree on the
         * same credentials even if secure persistence failed at runtime.
         */
        private val credentialLock = Any()

        @Volatile
        private var memoryCache: Credentials? = null

        @Volatile
        private var lastErrorGlobal: String? = null

        fun defaultDeviceName(): String {
            val model = android.os.Build.MODEL ?: "sms-gateway"
            val cleaned = model.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
            return if (cleaned.isEmpty()) "sms-gateway" else "sms-$cleaned".take(32)
        }

        /** Strong random credentials (same scheme as the Rust/host side). */
        fun generateCredentials(): Credentials {
            val rnd = SecureRandom()
            fun alnum(len: Int): String {
                val chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
                return (1..len).map { chars[rnd.nextInt(chars.length)] }.joinToString("")
            }
            val username = "user-" + alnum(12).lowercase()
            val symbols = "!#$%&*+-=?@_"
            val pw = StringBuilder(alnum(20))
            repeat(4) {
                pw.insert(rnd.nextInt(pw.length + 1), symbols[rnd.nextInt(symbols.length)])
            }
            val tokenBytes = ByteArray(32).also { rnd.nextBytes(it) }
            val token = tokenBytes.joinToString("") { "%02x".format(it) }
            return Credentials(username, pw.toString(), token)
        }
    }
}
