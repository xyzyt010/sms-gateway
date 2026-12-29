package net.localgateway

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.util.TypedValue
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import net.localgateway.bridge.NativeBridge
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single-activity UI (framework views only, no AndroidX).
 *
 * Everything shown here is read from the in-process Rust core (same process
 * as the foreground service) or from local Android APIs. Nothing in this
 * app talks to the internet.
 */
class MainActivity : Activity() {

    private lateinit var credsStore: CredentialStore
    private val handler = Handler(Looper.getMainLooper())
    private var refreshRunnable: Runnable? = null

    // View refs updated by refresh()
    private lateinit var statusText: TextView
    private lateinit var listenersText: TextView
    private lateinit var simsText: TextView
    private lateinit var messagesText: TextView
    private lateinit var transparencyText: TextView
    private lateinit var logText: TextView
    private lateinit var credentialsText: TextView
    private lateinit var startStopButton: Button
    private lateinit var interfacesContainer: LinearLayout
    private lateinit var autoStartSwitch: Switch
    private lateinit var tlsSwitch: Switch
    private lateinit var logBodiesSwitch: Switch
    private lateinit var portEdit: EditText
    private lateinit var permText: TextView
    private lateinit var batteryText: TextView

    private var currentIfaces: List<NetworkInfoProvider.Iface> = emptyList()
    private var passwordVisible = false
    private var uiReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        credsStore = CredentialStore(this)
        // The app must open and show its UI with NO permissions granted and
        // without prompting for anything on first launch. Permissions are
        // requested only when the user taps "Request permissions" or "Start".
        uiReady = try {
            setContentView(buildUi())
            true
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "UI build failed", t)
            showFallbackUi(t)
            false
        }

        if (!NativeBridge.libraryLoaded) {
            Toast.makeText(
                this,
                NativeBridge.loadError ?: "Native core unavailable — UI only",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    /** Last-resort UI so even an unexpected UI-construction failure shows a screen. */
    private fun showFallbackUi(t: Throwable) {
        try {
            val tv = TextView(this).apply {
                setPadding(dp(24), dp(48), dp(24), dp(24))
                textSize = 14f
                setTextColor(Color.BLACK)
                text = "SMS Gateway (Local)\n\n" +
                    "The main screen failed to initialise (${t.javaClass.simpleName}: ${t.message}).\n\n" +
                    "The app is still open. Reopen it, or reinstall the latest APK."
            }
            setContentView(ScrollView(this).apply { addView(tv) })
        } catch (t2: Throwable) {
            android.util.Log.e("MainActivity", "fallback UI failed", t2)
        }
    }

    override fun onResume() {
        super.onResume()
        if (!uiReady) return
        try {
            refreshAll()
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "refreshAll failed", t)
        }
        startPeriodicRefresh()
    }

    override fun onPause() {
        super.onPause()
        stopPeriodicRefresh()
    }

    // ------------------------------------------------------------ UI build

    private fun buildUi(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(24))
        }
        val scroll = ScrollView(this).apply { addView(root) }

        // Header
        root.addView(label("SMS Gateway (Local)", 22f, true))
        root.addView(label(
            "Fully local: SMS in/out + authenticated LAN API on this phone. " +
                "No cloud, no account, no relay, no telemetry. Works with the " +
                "internet completely blocked.", 13f, false))
        root.addView(spacer())

        if (!NativeBridge.libraryLoaded) {
            val err = label("⚠ ${NativeBridge.loadError}", 13f, true, Color.RED)
            root.addView(err)
            root.addView(spacer())
        }

        // ---- Status / controls ----
        root.addView(sectionTitle("Server"))
        statusText = bodyText("")
        root.addView(statusText)
        listenersText = monoText("")
        root.addView(listenersText)

        startStopButton = Button(this).apply {
            setOnClickListener { onStartStopClicked() }
        }
        root.addView(startStopButton)

        val initialSettings = credsStore.loadSettings()
        autoStartSwitch = switchRow("Start automatically after reboot", initialSettings.gatewayEnabled) { checked ->
            credsStore.updateSettings { it.copy(gatewayEnabled = checked) }
            toast(if (checked) "Auto-start on" else "Auto-start off")
        }
        root.addView(autoStartSwitch)

        tlsSwitch = switchRow("HTTPS (self-signed certificate)", initialSettings.tlsEnabled) { checked ->
            credsStore.updateSettings { it.copy(tlsEnabled = checked) }
            if (NativeBridge.isRunning()) NativeBridge.updateRuntimeOptions(null, checked)
            toast(if (checked) "HTTPS on" else "HTTPS off — API is plain HTTP on your LAN only")
            refreshStatus()
        }
        root.addView(tlsSwitch)

        logBodiesSwitch = switchRow("Log SMS bodies in audit log (not recommended)", initialSettings.logBodies) { checked ->
            credsStore.updateSettings { it.copy(logBodies = checked) }
            toast("Applies on next service start")
        }
        root.addView(logBodiesSwitch)

        val portRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        portRow.addView(label("Port:", 14f, false).apply {
            setPadding(0, dp(8), dp(8), 0)
        })
        portEdit = EditText(this).apply {
            inputType = android.text.InputType.TYPE_CLASS_NUMBER
            setText("8080")
            layoutParams = LinearLayout.LayoutParams(dp(96), LinearLayout.LayoutParams.WRAP_CONTENT)
        }
        portRow.addView(portEdit)
        portRow.addView(Button(this).apply {
            text = "Apply"
            setOnClickListener {
                val p = portEdit.text.toString().toIntOrNull()
                if (p == null || p !in 1024..65535) {
                    toast("Port must be 1024–65535")
                    return@setOnClickListener
                }
                credsStore.updateSettings { it.copy(port = p) }
                if (NativeBridge.isRunning()) NativeBridge.updateRuntimeOptions(p, null)
                toast("Port $p (applies ${if (NativeBridge.isRunning()) "now" else "on next start"})")
                refreshStatus()
            }
        })
        root.addView(portRow)
        root.addView(spacer())

        // ---- Credentials ----
        root.addView(sectionTitle("API credentials"))
        root.addView(bodyText(
            "Clients authenticate with these (HTTP Basic or Bearer token). " +
                "Stored encrypted with Android Keystore; shown only here; " +
                "never sent anywhere except to clients you give them to."))
        credentialsText = monoText("")
        root.addView(credentialsText)
        val credRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        credRow.addView(smallButton("Copy all") { copyCredentials() })
        credRow.addView(smallButton("Show password") { btn ->
            passwordVisible = !passwordVisible
            btn.text = if (passwordVisible) "Hide password" else "Show password"
            refreshCredentials()
        })
        credRow.addView(smallButton("Regenerate") {
            val fresh = credsStore.regenerateCredentials()
            if (NativeBridge.isRunning()) {
                NativeBridge.updateCredentials(fresh.username, fresh.password, fresh.token)
            }
            refreshCredentials()
            toast("New credentials generated — old ones stop working immediately")
        })
        root.addView(credRow)
        root.addView(spacer())

        // ---- Interfaces ----
        root.addView(sectionTitle("Network interfaces"))
        root.addView(bodyText(
            "API access and discovery are independent per interface. " +
                "VPN interfaces (Tailscale, ZeroTier…) are off until you enable " +
                "them. Nothing listens on an interface you disabled."))
        interfacesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(interfacesContainer)
        root.addView(smallButton("Refresh interfaces") { refreshInterfaces() })
        root.addView(spacer())

        // ---- SIMs ----
        root.addView(sectionTitle("SIMs"))
        simsText = bodyText("")
        root.addView(simsText)
        root.addView(spacer())

        // ---- Messages ----
        root.addView(sectionTitle("Latest messages"))
        messagesText = bodyText("")
        root.addView(messagesText)
        root.addView(smallButton("Refresh messages") { refreshMessages() })
        root.addView(spacer())

        // ---- Permissions & battery ----
        root.addView(sectionTitle("Permissions & background reliability"))
        permText = bodyText("")
        root.addView(permText)
        root.addView(smallButton("Request permissions") { requestNeededPermissions() })
        batteryText = bodyText("")
        root.addView(batteryText)
        root.addView(smallButton("Exempt from battery optimization") { requestBatteryExemption() })
        root.addView(smallButton("Battery settings") {
            tryStart(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        })
        root.addView(smallButton("App settings") {
            tryStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
        })
        root.addView(spacer())

        // ---- Transparency / diagnostics ----
        root.addView(sectionTitle("Transparency & diagnostics"))
        transparencyText = monoText("")
        root.addView(transparencyText)
        root.addView(label("Local service log (newest last):", 12f, true))
        logText = monoText("")
        root.addView(logText)
        root.addView(smallButton("Refresh diagnostics") { refreshStatus(); refreshLog() })
        root.addView(spacer())
        root.addView(bodyText(
            "Offline check: turn airplane mode on (keeping Wi-Fi/other LAN on) or " +
                "block internet at your router — the API, discovery and SMS keep " +
                "working, because none of them use the internet. This app makes " +
                "no outbound connections at all."))

        return scroll
    }

    // ------------------------------------------------------------ refresh

    private fun refreshAll() {
        if (!uiReady) return
        guard("settings") {
            val settings = credsStore.loadSettings()
            autoStartSwitch.isChecked = settings.gatewayEnabled
            tlsSwitch.isChecked = settings.tlsEnabled
            logBodiesSwitch.isChecked = settings.logBodies
            portEdit.setText(settings.port.toString())
        }
        guard("credentials") { refreshCredentials() }
        guard("interfaces") { refreshInterfaces() }
        guard("status") { refreshStatus() }
        guard("messages") { refreshMessages() }
        guard("permissions") { refreshPermissionsAndBattery() }
    }

    /** Run one UI refresh step; an unexpected failure must never kill the app. */
    private inline fun guard(what: String, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "refresh($what) failed", t)
        }
    }

    private fun startPeriodicRefresh() {
        stopPeriodicRefresh()
        val r = object : Runnable {
            override fun run() {
                try {
                    if (uiReady) refreshStatus()
                } catch (t: Throwable) {
                    android.util.Log.e("MainActivity", "periodic refresh failed", t)
                }
                handler.postDelayed(this, 3000)
            }
        }
        refreshRunnable = r
        handler.postDelayed(r, 3000)
    }

    private fun stopPeriodicRefresh() {
        refreshRunnable?.let { handler.removeCallbacks(it) }
        refreshRunnable = null
    }

    private fun refreshCredentials() {
        try {
            val c = credsStore.loadCredentials()
            val pw = if (passwordVisible) c.password else "•".repeat(minOf(c.password.length, 24))
            val warning = credsStore.lastError?.let { "\n\n⚠ $it" } ?: ""
            credentialsText.text = "Username: ${c.username}\nPassword: $pw\nToken:    ${c.token}$warning"
        } catch (t: Throwable) {
            credentialsText.text = "Credentials unavailable: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun refreshInterfaces() {
        val ifaces = try {
            NetworkInfoProvider.collect(this)
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "interface enumeration failed", t)
            interfacesContainer.removeAllViews()
            interfacesContainer.addView(bodyText(
                "Could not read network interfaces: ${t.javaClass.simpleName}: ${t.message}"
            ))
            return
        }
        currentIfaces = ifaces
        interfacesContainer.removeAllViews()
        if (currentIfaces.isEmpty()) {
            interfacesContainer.addView(bodyText("No network interfaces found (is Wi-Fi on?)"))
            return
        }
        for (iface in currentIfaces) {
            val block = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, dp(10), 0, dp(10))
            }
            val publicOnly = iface.addresses.none { NetworkInfoProvider.isPrivateOrLocal(it) } &&
                iface.kind != "loopback"
            val badge = buildString {
                append(iface.name)
                append(" · ").append(iface.kind)
                if (iface.isVpn) append(" · VPN")
                if (!iface.isActive) append(" · inactive")
                if (publicOnly) append(" · ⚠ public address")
            }
            block.addView(label(badge, 14f, true))
            block.addView(monoText(iface.addresses.joinToString("\n")))
            if (publicOnly) {
                block.addView(label(
                    "Only public IP addresses — enabling the API here exposes it " +
                        "to the internet. Leave off unless you understand the risk.",
                    12f, false, Color.RED))
            }
            val apiSwitch = switchRow("API access", iface.apiEnabled) { checked ->
                onIfaceToggled(iface.name, api = checked, discovery = null)
            }
            val discSwitch = switchRow("Discovery (mDNS + UDP)", iface.discoveryEnabled) { checked ->
                onIfaceToggled(iface.name, api = null, discovery = checked)
            }
            block.addView(apiSwitch)
            block.addView(discSwitch)
            interfacesContainer.addView(block)
            interfacesContainer.addView(separator())
        }
    }

    private fun onIfaceToggled(name: String, api: Boolean?, discovery: Boolean?) {
        val prefs = credsStore.ifacePrefs()
        val cur = prefs[name] ?: (false to false)
        prefs[name] = (api ?: cur.first) to (discovery ?: cur.second)
        credsStore.saveIfacePrefs(prefs)
        // Reflect immediately in the Rust core if running (listeners rebind).
        val updated = currentIfaces.map { iface ->
            if (iface.name == name) {
                iface.copy(
                    apiEnabled = api ?: iface.apiEnabled,
                    discoveryEnabled = discovery ?: iface.discoveryEnabled,
                )
            } else iface
        }
        currentIfaces = updated
        if (NativeBridge.isRunning()) {
            NativeBridge.setInterfaces(NetworkInfoProvider.toJsonArray(updated))
            toast("Interface updated — listeners rebound")
            refreshStatus()
        }
    }

    private fun refreshStatus() {
        val running = NativeBridge.isRunning()
        startStopButton.text = if (running) "Stop gateway" else "Start gateway"
        if (!running) {
            val coreError = if (!NativeBridge.libraryLoaded) {
                "\n⚠ ${NativeBridge.loadError ?: "Native core unavailable"}"
            } else ""
            statusText.text = "Server: stopped\nCore version: ${NativeBridge.version()}$coreError\n" +
                "Press Start to begin listening. SMS received while stopped is " +
                "queued by Android and imported on start."
            listenersText.text = ""
            transparencyText.text = "(start the gateway to see live diagnostics)"
            logText.text = "(no log — service not running)"
            return
        }
        try {
            val st = JSONObject(NativeBridge.statusJson())
            val counts = st.optJSONObject("counts")
            val listeners = st.optJSONArray("listeners")
            val listenerLines = if (listeners != null) {
                (0 until listeners.length()).joinToString("\n") { listeners.optString(it) }
            } else ""
            val lastRx = st.optLong("last_received_sms_ms", 0)
            statusText.text = buildString {
                append("Server: running · uptime ${formatDuration(st.optLong("uptime_sec", 0))}\n")
                append("Scheme: ${st.optString("scheme")} · auth: " +
                    (if (st.optBoolean("auth_configured")) "configured" else "⚠ NOT configured") + "\n")
                append("Messages: ${counts?.optInt("inbound", 0) ?: 0} in · " +
                    "${counts?.optInt("outbound", 0) ?: 0} out · " +
                    "${counts?.optInt("queued", 0) ?: 0} queued\n")
                append("Last SMS: ${formatTs(lastRx)}\n")
                append("Last API request: ${formatTs(st.optLong("last_api_request_ms", 0))}\n")
                append("Last network change: ${formatTs(st.optLong("last_network_change_ms", 0))}")
            }
            listenersText.text = if (listenerLines.isEmpty()) {
                "⚠ No listeners — enable API access on an interface above."
            } else {
                "Base URLs (give these to your clients):\n$listenerLines"
            }
            val auth = st.optJSONObject("auth")
            val fp = st.optString("tls_fingerprint_sha256")
            transparencyText.text = buildString {
                append("Offline mode: ON (all processing is on-device)\n")
                append("Listeners: ${listeners?.length() ?: 0}\n")
                if (fp.isNotEmpty() && fp != "null") append("TLS SHA-256: $fp\n")
                append("API requests: ${st.optLong("api_requests_total", 0)}\n")
                append("Auth successes: ${auth?.optLong("successes", 0) ?: 0} · " +
                    "failures: ${auth?.optLong("failures", 0) ?: 0}\n")
                append("Last auth attempt: ${formatTs(st.optLong("last_auth_attempt_ms", 0))}\n")
                val recent = st.optJSONArray("recent_events")
                if (recent != null && recent.length() > 0) {
                    append("\nRecent events:\n")
                    for (i in 0 until recent.length()) {
                        val e = recent.optJSONObject(i) ?: continue
                        append("• ${formatTs(e.optLong("ts_ms", 0))} " +
                            "[${e.optString("type")}] ${e.optString("detail")}\n")
                    }
                }
            }
            refreshLog()
        } catch (t: Throwable) {
            statusText.text = "Server: running (status unavailable: ${t.javaClass.simpleName}: ${t.message})"
        }
        refreshSims()
    }

    private fun refreshSims() {
        try {
            val sims = SimInfoProvider.collect(this)
            simsText.text = if (sims.isEmpty()) {
                "No SIM info (grant Phone permission, or device has no readable subscription)."
            } else {
                sims.joinToString("\n") {
                    "• Slot ${it.slot}: ${it.carrier.ifEmpty { "unknown carrier" }} (subscription ${it.subscriptionId})"
                }
            }
        } catch (t: Throwable) {
            simsText.text = "SIM info unavailable: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun refreshMessages() {
        if (!NativeBridge.isRunning()) {
            messagesText.text = "(start the gateway to see messages)"
            return
        }
        try {
            val v = JSONObject(NativeBridge.listMessages(15, 0))
            val arr = v.optJSONArray("messages")
            if (arr == null || arr.length() == 0) {
                messagesText.text = "No messages yet."
                return
            }
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val dir = if (m.optString("direction") == "in") "←" else "→"
                sb.append("$dir ${m.optString("peer")} · ${m.optString("status")} · " +
                    "${formatTsSum(m.optLong("timestamp_ms", 0))}\n")
                val body = m.optString("body")
                sb.append("   ${body.take(120).replace("\n", " ")}\n")
            }
            messagesText.text = sb.toString().trim()
        } catch (t: Throwable) {
            messagesText.text = "Messages unavailable: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun refreshLog() {
        try {
            val arr = org.json.JSONArray(NativeBridge.logTail(40))
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                sb.append(arr.optString(i)).append("\n")
            }
            logText.text = if (sb.isEmpty()) "(no log lines yet)" else sb.toString().trim()
        } catch (_: Throwable) {
            logText.text = "(log unavailable)"
        }
    }

    private fun refreshPermissionsAndBattery() {
        fun granted(p: String) = try {
            checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        val lines = listOf(
            "RECEIVE_SMS" to android.Manifest.permission.RECEIVE_SMS,
            "SEND_SMS" to android.Manifest.permission.SEND_SMS,
            "READ_PHONE_STATE (SIM info)" to android.Manifest.permission.READ_PHONE_STATE,
            "POST_NOTIFICATIONS" to android.Manifest.permission.POST_NOTIFICATIONS,
        )
        val sb = StringBuilder()
        for ((labelName, perm) in lines) {
            sb.append(if (granted(perm)) "✓ " else "✗ ").append(labelName).append("\n")
        }
        permText.text = sb.toString().trim()

        val ignoring = try {
            val pm = getSystemService(PowerManager::class.java)
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Throwable) {
            false
        }
        val manufacturer = (Build.MANUFACTURER ?: "").lowercase(Locale.US)
        val extra = when {
            manufacturer.contains("realme") || manufacturer.contains("oppo") ||
                manufacturer.contains("oneplus") ->
                "Realme/OPPO phones are aggressive: also enable “Allow background activity”, " +
                    "disable “Battery saver” for this app, and lock it in Recents. " +
                    "Then test with the screen off for a few minutes."
            manufacturer.contains("xiaomi") || manufacturer.contains("redmi") ->
                "Xiaomi: enable “Autostart” for this app in Security settings, and " +
                    "set Battery saver to “No restrictions”."
            manufacturer.contains("samsung") ->
                "Samsung: exclude this app from “Sleeping apps” / put it in “Never sleeping apps”."
            else ->
                "If SMS stop arriving with the screen off, exempt this app from " +
                    "battery optimization (button below) — some manufacturers " +
                    "kill background apps aggressively. Android may still suspend " +
                    "the service; delivery cannot be guaranteed against the OS."
        }
        batteryText.text = buildString {
            append(if (ignoring) "Battery optimization: exempt ✓\n" else "Battery optimization: NOT exempt\n")
            append(extra)
        }
    }

    // ------------------------------------------------------------ actions

    private fun onStartStopClicked() {
        if (!NativeBridge.libraryLoaded) {
            toast(NativeBridge.loadError ?: "Native library unavailable")
            return
        }
        if (NativeBridge.isRunning()) {
            GatewayService.stop(this)
            toast("Gateway stopped")
        } else {
            val missing = listOf(
                android.Manifest.permission.RECEIVE_SMS,
                android.Manifest.permission.SEND_SMS,
            ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (missing.isNotEmpty()) {
                requestNeededPermissions()
                toast("Grant SMS permissions first, then press Start")
                return
            }
            try {
                GatewayService.start(this)
                toast("Gateway starting…")
            } catch (e: Exception) {
                toast("Start failed: ${e.message}")
            }
        }
        handler.postDelayed({ refreshAll() }, 600)
    }

    private fun copyCredentials() {
        try {
            val c = credsStore.loadCredentials()
            val text = "SMS Gateway\nURL: (see app → Server → Base URLs)\n" +
                "Username: ${c.username}\nPassword: ${c.password}\nToken: ${c.token}"
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("smsgateway-credentials", text))
            toast("Credentials copied")
        } catch (t: Throwable) {
            toast("Copy failed: ${t.message}")
        }
    }

    private fun requestNeededPermissions() {
        val needed = neededPermissions()
        if (needed.isEmpty()) {
            toast("All permissions granted")
            refreshPermissionsAndBattery()
            return
        }
        requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
    }

    private fun neededPermissions(): List<String> {
        val out = mutableListOf<String>()
        val all = mutableListOf(
            android.Manifest.permission.RECEIVE_SMS,
            android.Manifest.permission.SEND_SMS,
            android.Manifest.permission.READ_PHONE_STATE,
        )
        if (Build.VERSION.SDK_INT >= 33) all.add(android.Manifest.permission.POST_NOTIFICATIONS)
        for (p in all) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) out.add(p)
        }
        return out
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMISSIONS && uiReady) {
            guard("permissions") { refreshPermissionsAndBattery() }
            guard("interfaces") { refreshInterfaces() }
            guard("sims") { refreshSims() }
            val denied = permissions.filterIndexed { i, _ ->
                grantResults.getOrElse(i) { PackageManager.PERMISSION_DENIED } != PackageManager.PERMISSION_GRANTED
            }
            if (denied.isNotEmpty()) {
                toast("Denied: ${denied.joinToString { it.substringAfterLast('.') }} — SMS features need these")
            }
        }
    }

    private fun requestBatteryExemption() {
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (e: Exception) {
            toast("Could not open battery exemption: ${e.message}")
        }
    }

    private fun tryStart(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: Exception) {
            toast("No activity for this settings screen (${e.message})")
        }
    }

    // ------------------------------------------------------------ helpers

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun sectionTitle(text: String): TextView = label(text, 17f, true).apply {
        setPadding(0, dp(18), 0, dp(6))
    }

    private fun label(text: String, sizeSp: Float, bold: Boolean, color: Int = Color.BLACK): TextView =
        TextView(this).apply {
            this.text = text
            textSize = sizeSp
            setTextColor(color)
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun bodyText(text: String): TextView = label(text, 13.5f, false)

    private fun monoText(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 12f
        typeface = Typeface.MONOSPACE
        setTextColor(Color.DKGRAY)
        setTextIsSelectable(true)
    }

    private fun spacer(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(10))
    }

    private fun separator(): View = View(this).apply {
        setBackgroundColor(Color.LTGRAY)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 1
        ).apply { topMargin = dp(4); bottomMargin = dp(4) }
    }

    private fun smallButton(text: String, onClick: (Button) -> Unit): Button = Button(this).apply {
        this.text = text
        setOnClickListener { onClick(this) }
    }

    private fun switchRow(
        text: String,
        initial: Boolean?,
        onChange: (Boolean) -> Unit,
    ): Switch = Switch(this).apply {
        this.text = text
        textSize = 14f
        if (initial != null) isChecked = initial
        setOnCheckedChangeListener { _, checked -> onChange(checked) }
    }

    private fun toast(msg: String?) {
        if (!msg.isNullOrEmpty()) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private val tsFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    private val tsFullFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private fun formatTs(ms: Long): String = if (ms <= 0) "never" else tsFormat.format(Date(ms))

    private fun formatTsSum(ms: Long): String = if (ms <= 0) "?" else tsFullFormat.format(Date(ms))

    private fun formatDuration(sec: Long): String = when {
        sec < 60 -> "${sec}s"
        sec < 3600 -> "${sec / 60}m ${sec % 60}s"
        else -> "${sec / 3600}h ${(sec % 3600) / 60}m"
    }

    companion object {
        private const val REQ_PERMISSIONS = 42
    }
}
