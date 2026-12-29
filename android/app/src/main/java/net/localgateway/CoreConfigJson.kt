package net.localgateway

import org.json.JSONArray
import org.json.JSONObject

/**
 * Builds the CoreConfig JSON consumed by the Rust core
 * (`backend/src/model.rs`, serde `CoreConfig`).
 *
 * Keys are snake_case because serde uses the Rust field names verbatim.
 * `MainActivityLaunchTest` pins the exact key set: an earlier camelCase
 * version was silently rejected by `nativeStart` ("missing field
 * device_name"), so pressing Start did nothing.
 */
object CoreConfigJson {
    fun build(
        deviceName: String,
        port: Int,
        username: String,
        password: String,
        token: String,
        interfaces: JSONArray,
        tlsEnabled: Boolean,
        fileLogging: Boolean,
        logBodies: Boolean,
        rateLimitPerMin: Int,
        simulate: Boolean,
        dataDir: String,
    ): JSONObject = JSONObject()
        .put("device_name", deviceName)
        .put("port", port)
        .put("username", username)
        .put("password", password)
        .put("token", token)
        .put("interfaces", interfaces)
        .put("tls_enabled", tlsEnabled)
        .put("file_logging", fileLogging)
        .put("log_bodies", logBodies)
        .put("rate_limit_per_min", rateLimitPerMin)
        .put("simulate", simulate)
        .put("data_dir", dataDir)
}
