package net.localgateway

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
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
 */
class CredentialStore(context: Context) {

    private val appContext = context.applicationContext
    private val securePrefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_SECURE, Context.MODE_PRIVATE)
    private val plainPrefs: SharedPreferences =
        appContext.getSharedPreferences(PREFS_PLAIN, Context.MODE_PRIVATE)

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
    )

    fun loadCredentials(): Credentials {
        val blob = securePrefs.getString(KEY_CREDS, null)
        if (blob != null) {
            try {
                val json = JSONObject(decrypt(blob))
                return Credentials(
                    json.getString("username"),
                    json.getString("password"),
                    json.getString("token"),
                )
            } catch (e: Exception) {
                // Corrupt/undecryptable (e.g. keystore reset): regenerate below
                // rather than crash; the user sees fresh credentials in the UI.
                android.util.Log.w(TAG, "stored credentials undecryptable, regenerating", e)
            }
        }
        val fresh = generateCredentials()
        saveCredentials(fresh)
        return fresh
    }

    fun saveCredentials(creds: Credentials) {
        val json = JSONObject()
            .put("username", creds.username)
            .put("password", creds.password)
            .put("token", creds.token)
            .toString()
        securePrefs.edit().putString(KEY_CREDS, encrypt(json)).apply()
    }

    /** Generate + persist new credentials. Returns them for display/auth. */
    fun regenerateCredentials(): Credentials {
        val fresh = generateCredentials()
        saveCredentials(fresh)
        return fresh
    }

    fun loadSettings(): Settings = Settings(
        gatewayEnabled = plainPrefs.getBoolean("gateway_enabled", true),
        serviceWanted = plainPrefs.getBoolean("service_wanted", false),
        deviceName = plainPrefs.getString("device_name", null) ?: defaultDeviceName(),
        port = plainPrefs.getInt("port", 8080),
        tlsEnabled = plainPrefs.getBoolean("tls_enabled", true),
        logBodies = plainPrefs.getBoolean("log_bodies", false),
        rateLimitPerMin = plainPrefs.getInt("rate_limit_per_min", 300),
    )

    fun saveSettings(settings: Settings) {
        plainPrefs.edit()
            .putBoolean("gateway_enabled", settings.gatewayEnabled)
            .putBoolean("service_wanted", settings.serviceWanted)
            .putString("device_name", settings.deviceName)
            .putInt("port", settings.port)
            .putBoolean("tls_enabled", settings.tlsEnabled)
            .putBoolean("log_bodies", settings.logBodies)
            .putInt("rate_limit_per_min", settings.rateLimitPerMin)
            .apply()
    }

    fun updateSettings(transform: (Settings) -> Settings) {
        saveSettings(transform(loadSettings()))
    }

    /** Per-interface toggles, keyed by interface name. */
    fun ifacePrefs(): MutableMap<String, Pair<Boolean, Boolean>> {
        val raw = plainPrefs.getString("iface_prefs", null) ?: return mutableMapOf()
        val out = mutableMapOf<String, Pair<Boolean, Boolean>>()
        try {
            val obj = JSONObject(raw)
            for (name in obj.keys()) {
                val v = obj.getJSONObject(name)
                out[name] = v.optBoolean("api", false) to v.optBoolean("discovery", false)
            }
        } catch (_: Exception) {
        }
        return out
    }

    fun saveIfacePrefs(prefs: Map<String, Pair<Boolean, Boolean>>) {
        val obj = JSONObject()
        for ((k, v) in prefs) {
            obj.put(k, JSONObject().put("api", v.first).put("discovery", v.second))
        }
        plainPrefs.edit().putString("iface_prefs", obj.toString()).apply()
    }

    // ------------------------------------------------------------- crypto

    private fun masterKey(): SecretKey {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType())
        ks.load(null)
        (ks.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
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
        private const val TRANSFORMATION = "AES/GCM/NoPadding"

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
