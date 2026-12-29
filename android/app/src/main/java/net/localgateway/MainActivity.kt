package net.localgateway

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.telecom.TelecomManager
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import net.localgateway.bridge.NativeBridge
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Single-activity UI (framework views only, no AndroidX).
 *
 * Layout: app bar, three bottom-navigation tabs and cards on a tinted
 * background. Dark theme is the default; a light theme is available in
 * Settings -> Appearance.
 *   - Gateway  (main): local server status, Start/Stop, API access
 *   - Settings: server, network, messages, permissions, battery, appearance,
 *     security
 *   - Logs:     messages, diagnostics, service log
 *
 * Everything shown here is read from the in-process Rust core (same process
 * as the foreground service) or from local Android APIs. Nothing in this
 * app talks to the internet.
 */
class MainActivity : Activity() {

    private lateinit var credsStore: CredentialStore
    private val handler = Handler(Looper.getMainLooper())
    private var refreshRunnable: Runnable? = null

    private var isDarkTheme = true
    private val palette: Palette
        get() = if (isDarkTheme) DARK else LIGHT
    private var restoredTab = 0

    // Tabs
    private lateinit var gatewayScroll: ScrollView
    private lateinit var settingsScroll: ScrollView
    private lateinit var logsScroll: ScrollView
    private lateinit var tabViews: List<LinearLayout>
    private lateinit var tabLabels: List<TextView>
    private lateinit var tabIndicators: List<View>
    private var currentTab = 0

    // Gateway tab
    private lateinit var serverDot: View
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var nativeErrorText: TextView
    private lateinit var startStopButton: Button
    private lateinit var urlValue: TextView
    private lateinit var userValue: TextView
    private lateinit var passValue: TextView
    private lateinit var tokenValue: TextView
    private lateinit var credentialWarningText: TextView
    private lateinit var showPassButton: Button

    // Settings tab
    private lateinit var portEdit: EditText
    private lateinit var autoStartSwitch: Switch
    private lateinit var tlsSwitch: Switch
    private lateinit var logBodiesSwitch: Switch
    private lateinit var importHistorySwitch: Switch
    private lateinit var importCallLogSwitch: Switch
    private lateinit var defaultDialerStatusText: TextView
    private lateinit var defaultDialerHintText: TextView
    private lateinit var defaultDialerButton: Button
    private lateinit var darkThemeSwitch: Switch
    private lateinit var interfacesContainer: LinearLayout
    private lateinit var simsText: TextView
    private lateinit var permStatusViews: Map<String, TextView>
    private lateinit var permHintText: TextView
    private lateinit var batteryStatusText: TextView
    private lateinit var batteryHintText: TextView
    private lateinit var batteryExemptButton: Button

    // Logs tab
    private lateinit var messagesText: TextView
    private lateinit var callsText: TextView
    private lateinit var diagnosticsText: TextView
    private lateinit var logText: TextView

    private var currentIfaces: List<NetworkInfoProvider.Iface> = emptyList()
    private var lastListeners: List<String> = emptyList()
    private var lastRunning: Boolean? = null
    private var passwordVisible = false
    private var bindingSettings = false
    private var uiReady = false

    override fun onCreate(savedInstanceState: Bundle?) {
        isDarkTheme = ThemePrefs.isDark(this)
        setTheme(if (isDarkTheme) R.style.AppTheme else R.style.AppTheme_Light)
        super.onCreate(savedInstanceState)
        restoredTab = savedInstanceState?.getInt(KEY_TAB, 0) ?: 0
        credsStore = CredentialStore(this)
        // The app must open and show its UI with NO permissions granted and
        // without prompting for anything on first launch. Permissions are
        // requested only when the user taps "Grant permissions" or
        // "Start Gateway".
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_TAB, currentTab)
    }

    /** Last-resort UI so even an unexpected UI-construction failure shows a screen. */
    private fun showFallbackUi(t: Throwable) {
        try {
            val tv = TextView(this).apply {
                setPadding(dp(24), dp(48), dp(24), dp(24))
                textSize = 14f
                setTextColor(Color.WHITE)
                text = "SMS Gateway\n\n" +
                    "The main screen failed to initialise (${t.javaClass.simpleName}: ${t.message}).\n\n" +
                    "The app is still open. Reopen it, or reinstall the latest APK."
            }
            setContentView(ScrollView(this).apply {
                setBackgroundColor(Color.parseColor("#0E1311"))
                addView(tv)
            })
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
            setBackgroundColor(palette.bg)
        }
        root.addView(buildAppBar())

        val content = FrameLayout(this).apply {
            setBackgroundColor(palette.bg)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        gatewayScroll = buildGatewayTab()
        settingsScroll = buildSettingsTab()
        logsScroll = buildLogsTab()
        content.addView(gatewayScroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        content.addView(settingsScroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        content.addView(logsScroll, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
        ))
        root.addView(content)
        root.addView(buildBottomNav())

        showTab(restoredTab.coerceIn(0, 2))
        return root
    }

    private fun buildAppBar(): View {
        val p = palette
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(p.appBar)
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(56)
            )
        }
        bar.addView(label("SMS Gateway", 19f, true, p.onAppBar),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(label("Local only", 11.5f, false, p.appBarMuted))
        return bar
    }

    private fun buildBottomNav(): View {
        val wrap = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wrap.addView(View(this).apply {
            setBackgroundColor(palette.divider)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 1)
        })
        val nav = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(palette.navBg)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(54))
        }
        val labels = listOf("Gateway", "Settings", "Logs")
        val tabs = mutableListOf<LinearLayout>()
        val labelsOut = mutableListOf<TextView>()
        val indicators = mutableListOf<View>()
        labels.forEachIndexed { index, name ->
            val indicator = View(this).apply {
                layoutParams = LinearLayout.LayoutParams(dp(28), dp(3))
            }
            val tv = label(name, 13f, false, palette.muted).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(5) }
            }
            val tab = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = true
                isFocusable = true
                contentDescription = "$name tab"
                setOnClickListener { showTab(index) }
                addView(indicator)
                addView(tv)
            }
            nav.addView(tab, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            tabs.add(tab)
            labelsOut.add(tv)
            indicators.add(indicator)
        }
        tabViews = tabs
        tabLabels = labelsOut
        tabIndicators = indicators
        wrap.addView(nav)
        return wrap
    }

    private fun showTab(index: Int) {
        currentTab = index
        gatewayScroll.visibility = if (index == 0) View.VISIBLE else View.GONE
        settingsScroll.visibility = if (index == 1) View.VISIBLE else View.GONE
        logsScroll.visibility = if (index == 2) View.VISIBLE else View.GONE
        tabViews.forEachIndexed { i, _ ->
            val selected = i == index
            tabIndicators[i].background = if (selected) rounded(palette.primary, 2) else null
            tabLabels[i].setTextColor(if (selected) palette.primary else palette.muted)
            tabLabels[i].typeface = if (selected) Typeface.DEFAULT_BOLD
                else Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        }
        if (uiReady) {
            if (index == 1) {
                guard("permissions") { refreshPermissionsAndBattery() }
                guard("interfaces") { refreshInterfaces() }
            } else if (index == 2) {
                guard("messages") { refreshMessages() }
                guard("calls") { refreshCalls() }
                guard("log") { refreshLog() }
            }
        }
    }

    // ------------------------------------------------------------ Gateway tab

    private fun buildGatewayTab(): ScrollView {
        val root = column()

        // ---- Local server ----
        val serverCard = newCard()
        addCardTitle(serverCard, "Local server")

        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, 0)
        }
        serverDot = View(this).apply {
            background = circle(palette.muted)
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10)).apply { rightMargin = dp(10) }
        }
        statusRow.addView(serverDot)
        statusTitle = label("Stopped", 18f, true, palette.text)
        statusRow.addView(statusTitle)
        serverCard.addView(statusRow)

        statusDetail = label("Not listening", 12.5f, false, palette.muted).apply {
            setPadding(dp(20), dp(5), 0, 0)
        }
        serverCard.addView(statusDetail)

        nativeErrorText = label("", 12f, false, palette.danger).apply {
            visibility = View.GONE
            setPadding(dp(20), dp(5), 0, 0)
        }
        serverCard.addView(nativeErrorText)

        startStopButton = Button(this).apply {
            text = "Start Gateway"
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            includeFontPadding = false
            setOnClickListener { onStartStopClicked() }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(16) }
        }
        applyPrimaryStyle(startStopButton)
        serverCard.addView(startStopButton)
        root.addView(serverCard, cardLayoutParams(0))

        // ---- API access ----
        val apiCard = newCard()
        addCardTitle(apiCard, "API access")
        urlValue = addKeyValue(apiCard, "URL", "—")
        urlValue.setTextColor(palette.muted)
        userValue = addKeyValue(apiCard, "Username", "—")
        passValue = addKeyValue(apiCard, "Password", "••••••••••••••••")
        tokenValue = addKeyValue(apiCard, "Token", "—")
        credentialWarningText = label("", 12f, false, palette.danger).apply {
            visibility = View.GONE
            setPadding(0, dp(4), 0, 0)
        }
        apiCard.addView(credentialWarningText)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        btnRow.addView(
            outlineButton("Copy credentials") { copyCredentials() },
            LinearLayout.LayoutParams(0, dp(42), 1f).apply { rightMargin = dp(8) }
        )
        showPassButton = outlineButton("Show password") { togglePassword() }
        btnRow.addView(showPassButton, LinearLayout.LayoutParams(0, dp(42), 1f))
        apiCard.addView(btnRow)
        root.addView(apiCard, cardLayoutParams())

        return wrapScroll(root)
    }

    // ------------------------------------------------------------ Settings tab

    private fun buildSettingsTab(): ScrollView {
        val root = column()
        val initial = credsStore.loadSettings()

        // ---- Server ----
        val serverCard = newCard()
        addCardTitle(serverCard, "Server")

        val portRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        portRow.setPadding(0, dp(12), 0, dp(6))
        portRow.addView(label("Port", 14f, false, palette.text),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        portEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText("8080")
            textSize = 14f
            setTextColor(palette.text)
            gravity = Gravity.CENTER
            setSingleLine(true)
            background = rounded(palette.input, 8, 1, palette.stroke)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        portRow.addView(portEdit, LinearLayout.LayoutParams(dp(80), LinearLayout.LayoutParams.WRAP_CONTENT))
        portRow.addView(
            outlineButton("Apply") { applyPort() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(38)).apply { leftMargin = dp(8) }
        )
        serverCard.addView(portRow)
        addDivider(serverCard)
        tlsSwitch = addSwitchRow(serverCard, "HTTPS", "Self-signed TLS certificate", initial.tlsEnabled) { checked ->
            credsStore.updateSettings { it.copy(tlsEnabled = checked) }
            if (NativeBridge.isRunning()) NativeBridge.updateRuntimeOptions(null, checked)
            toast(if (checked) "HTTPS on" else "HTTPS off")
            guard("status") { refreshStatus() }
        }
        autoStartSwitch = addSwitchRow(serverCard, "Start on boot", "After the phone restarts", initial.gatewayEnabled) { checked ->
            credsStore.updateSettings { it.copy(gatewayEnabled = checked) }
            toast(if (checked) "Start on boot enabled" else "Start on boot disabled")
        }
        logBodiesSwitch = addSwitchRow(serverCard, "Log SMS bodies", "Store message text in the local log", initial.logBodies) { checked ->
            credsStore.updateSettings { it.copy(logBodies = checked) }
            toast("Applies on next service start")
        }
        root.addView(serverCard, cardLayoutParams(0))

        // ---- Network (+ SIMs) ----
        val netCard = newCard()
        addCardTitle(netCard, "Network")
        interfacesContainer = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        netCard.addView(interfacesContainer)
        netCard.addView(
            outlineButton("Refresh interfaces") { guard("interfaces") { refreshInterfaces() } },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply {
                topMargin = dp(6)
                bottomMargin = dp(4)
            }
        )
        addDivider(netCard)
        netCard.addView(label("SIMs", 12f, true, palette.muted).apply {
            setPadding(0, dp(8), 0, dp(4))
        })
        simsText = label("—", 13f, false, palette.text).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        netCard.addView(simsText)
        root.addView(netCard, cardLayoutParams())

        // ---- Messages ----
        val msgSettingsCard = newCard()
        addCardTitle(msgSettingsCard, "Messages")
        importHistorySwitch = addSwitchRow(
            msgSettingsCard,
            "Import SMS history",
            "Backfill older messages from the phone inbox when the API was off",
            initial.importHistory
        ) { checked ->
            credsStore.updateSettings { it.copy(importHistory = checked) }
            toast(if (checked) "SMS history import on" else "SMS history import off")
        }
        root.addView(msgSettingsCard, cardLayoutParams())

        // ---- Calls ----
        val callsCard = newCard()
        addCardTitle(callsCard, "Calls")
        importCallLogSwitch = addSwitchRow(
            callsCard,
            "Import call history",
            "Backfill older calls from the phone call log (needs Call log permission)",
            initial.importCallLog
        ) { checked ->
            credsStore.updateSettings { it.copy(importCallLog = checked) }
            toast(if (checked) "Call history import on" else "Call history import off")
        }
        addDivider(callsCard)
        val ddRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        ddRow.addView(label("Default dialer", 14f, false, palette.text),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        defaultDialerStatusText = label("—", 13f, false, palette.muted)
        ddRow.addView(defaultDialerStatusText)
        callsCard.addView(ddRow)
        defaultDialerHintText = label(
            "Optional. Without it the API can still place calls, answer/reject/end them best effort and relay call events. " +
                "As default dialer this app also provides the in-call screen and supports hold, mute, speaker/Bluetooth routing and DTMF. " +
                "Cellular call audio stays on the phone — it is never streamed to API clients.",
            12f, false, palette.muted
        ).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(2), 0, dp(6))
        }
        callsCard.addView(defaultDialerHintText)
        defaultDialerButton = outlineButton("Set as default dialer") { requestOrManageDefaultDialer() }
        callsCard.addView(defaultDialerButton,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)).apply { topMargin = dp(2) })
        root.addView(callsCard, cardLayoutParams())

        // ---- Permissions ----
        val permCard = newCard()
        addCardTitle(permCard, "Permissions")
        val permRows = listOf(
            "receive" to "Receive SMS",
            "send" to "Send SMS",
            "read" to "Read SMS history",
            "phone" to "Phone state (SIM info + call events)",
            "call_phone" to "Place calls",
            "answer_calls" to "Answer / end calls",
            "call_log" to "Caller ID + call history",
            "notifications" to "Notifications",
        )
        val statusMap = mutableMapOf<String, TextView>()
        for ((key, title) in permRows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(7), 0, dp(7))
            }
            row.addView(label(title, 14f, false, palette.text),
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val status = label("—", 13f, false, palette.muted)
            row.addView(status)
            permCard.addView(row)
            statusMap[key] = status
        }
        permStatusViews = statusMap
        permHintText = label(
            "Android 13+: if SMS or call permissions stay off or are greyed out, allow restricted settings in App info.",
            12f, false, palette.muted
        ).apply {
            setPadding(0, dp(4), 0, dp(2))
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        permCard.addView(permHintText)
        permCard.addView(
            outlineButton("Grant permissions") { requestNeededPermissions() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42)).apply { topMargin = dp(10) }
        )
        root.addView(permCard, cardLayoutParams())

        // ---- Battery ----
        val batteryCard = newCard()
        addCardTitle(batteryCard, "Battery")
        val battRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, dp(4))
        }
        battRow.addView(label("Battery optimization", 14f, false, palette.text),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        batteryStatusText = label("—", 13f, false, palette.muted)
        battRow.addView(batteryStatusText)
        batteryCard.addView(battRow)
        batteryHintText = label("", 12f, false, palette.muted).apply {
            setLineSpacing(dp(2).toFloat(), 1f)
            setPadding(0, dp(2), 0, dp(4))
        }
        batteryCard.addView(batteryHintText)
        val battButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        batteryExemptButton = outlineButton("Exempt") { requestBatteryExemption() }
        battButtons.addView(batteryExemptButton,
            LinearLayout.LayoutParams(0, dp(40), 1f).apply { rightMargin = dp(8) })
        battButtons.addView(
            outlineButton("App settings") {
                tryStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            },
            LinearLayout.LayoutParams(0, dp(40), 1f)
        )
        batteryCard.addView(battButtons)
        root.addView(batteryCard, cardLayoutParams())

        // ---- Appearance ----
        val appearanceCard = newCard()
        addCardTitle(appearanceCard, "Appearance")
        darkThemeSwitch = addSwitchRow(
            appearanceCard,
            "Dark theme",
            "Use the dark interface (off = light)",
            isDarkTheme
        ) { checked ->
            if (checked != isDarkTheme) {
                ThemePrefs.setDark(this, checked)
                recreate()
            }
        }
        root.addView(appearanceCard, cardLayoutParams())

        // ---- Security ----
        val secCard = newCard()
        addCardTitle(secCard, "Security")
        secCard.addView(label(
            "Regenerating credentials immediately disconnects existing clients.",
            12.5f, false, palette.muted
        ).apply { setPadding(0, dp(6), 0, dp(10)) })
        secCard.addView(
            outlineButton("Regenerate credentials", danger = true) { confirmRegenerate() },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(42))
        )
        root.addView(secCard, cardLayoutParams())

        return wrapScroll(root)
    }

    // ------------------------------------------------------------ Logs tab

    private fun buildLogsTab(): ScrollView {
        val root = column()

        val msgCard = newCard()
        addCardTitle(msgCard, "Messages")
        messagesText = label("—", 13f, false, palette.text).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        msgCard.addView(messagesText)
        msgCard.addView(
            outlineButton("Refresh") {
                guard("messages") { refreshMessages() }
                guard("calls") { refreshCalls() }
                guard("log") { refreshLog() }
            },
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, dp(36)).apply { topMargin = dp(10) }
        )
        root.addView(msgCard, cardLayoutParams(0))

        val callsCard = newCard()
        addCardTitle(callsCard, "Calls")
        callsText = label("—", 13f, false, palette.text).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        callsCard.addView(callsText)
        root.addView(callsCard, cardLayoutParams())

        val diagCard = newCard()
        addCardTitle(diagCard, "Diagnostics")
        diagnosticsText = monoLabel("", 12f, palette.muted, selectable = true).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(dp(3).toFloat(), 1f)
        }
        diagCard.addView(diagnosticsText)
        root.addView(diagCard, cardLayoutParams())

        val logCard = newCard()
        addCardTitle(logCard, "Service log")
        logText = monoLabel("", 11.5f, palette.muted, selectable = true).apply {
            setPadding(0, dp(8), 0, 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        logCard.addView(logText)
        root.addView(logCard, cardLayoutParams())

        return wrapScroll(root)
    }

    // ------------------------------------------------------------ refresh

    private fun refreshAll() {
        if (!uiReady) return
        guard("settings") { bindSettings() }
        guard("credentials") { refreshCredentials() }
        guard("interfaces") { refreshInterfaces() }
        guard("status") { refreshStatus() }
        guard("messages") { refreshMessages() }
        guard("calls") { refreshCalls() }
        guard("permissions") { refreshPermissionsAndBattery() }
        guard("telephony") { refreshCallState() }
    }

    /** Run one UI refresh step; an unexpected failure must never kill the app. */
    private fun guard(what: String, block: () -> Unit) {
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
                    if (uiReady) {
                        refreshStatus()
                        if (currentTab == 2) {
                            refreshMessages()
                            refreshCalls()
                        }
                    }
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

    private fun bindSettings() {
        val settings = credsStore.loadSettings()
        bindingSettings = true
        try {
            tlsSwitch.isChecked = settings.tlsEnabled
            autoStartSwitch.isChecked = settings.gatewayEnabled
            logBodiesSwitch.isChecked = settings.logBodies
            importHistorySwitch.isChecked = settings.importHistory
            importCallLogSwitch.isChecked = settings.importCallLog
            darkThemeSwitch.isChecked = isDarkTheme
            if (!portEdit.hasFocus()) portEdit.setText(settings.port.toString())
        } finally {
            bindingSettings = false
        }
    }

    private fun refreshCredentials() {
        try {
            val c = credsStore.loadCredentials()
            userValue.text = c.username
            passValue.text = if (passwordVisible) c.password else "•".repeat(16)
            tokenValue.text = c.token
            showPassButton.text = if (passwordVisible) "Hide password" else "Show password"
            val err = credsStore.lastError
            if (err.isNullOrEmpty()) {
                credentialWarningText.visibility = View.GONE
            } else {
                credentialWarningText.text = err
                credentialWarningText.visibility = View.VISIBLE
            }
        } catch (t: Throwable) {
            credentialWarningText.text = "Credentials unavailable: ${t.javaClass.simpleName}: ${t.message}"
            credentialWarningText.visibility = View.VISIBLE
        }
    }

    private fun refreshInterfaces() {
        val ifaces = try {
            NetworkInfoProvider.collect(this)
        } catch (t: Throwable) {
            android.util.Log.e("MainActivity", "interface enumeration failed", t)
            interfacesContainer.removeAllViews()
            interfacesContainer.addView(label(
                "Could not read network interfaces: ${t.javaClass.simpleName}: ${t.message}",
                13f, false, palette.danger
            ).apply { setPadding(0, dp(8), 0, 0) })
            return
        }
        currentIfaces = ifaces
        interfacesContainer.removeAllViews()
        if (ifaces.isEmpty()) {
            interfacesContainer.addView(label(
                "No network interfaces found (is Wi-Fi on?)", 13f, false, palette.muted
            ).apply { setPadding(0, dp(8), 0, 0) })
            return
        }
        ifaces.forEachIndexed { index, iface ->
            interfacesContainer.addView(buildIfaceBlock(iface))
            if (index < ifaces.lastIndex) interfacesContainer.addView(divider())
        }
    }

    private fun buildIfaceBlock(iface: NetworkInfoProvider.Iface): View {
        val block = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        block.setPadding(0, dp(10), 0, dp(6))

        val titleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        titleRow.addView(label(iface.name, 14f, true, palette.text))
        val tag = buildString {
            append(kindLabel(iface.kind))
            if (iface.isVpn && iface.kind != "vpn") append(" · VPN")
            if (!iface.isActive) append(" · inactive")
        }
        titleRow.addView(label(tag, 11.5f, false, palette.muted).apply {
            setPadding(dp(8), 0, 0, 0)
        })
        block.addView(titleRow)

        block.addView(monoLabel(iface.addresses.joinToString("\n"), 12f, palette.muted).apply {
            setPadding(0, dp(3), 0, dp(2))
        })

        val publicOnly = iface.kind != "loopback" &&
            iface.addresses.none { NetworkInfoProvider.isPrivateOrLocal(it) }
        if (publicOnly) {
            block.addView(label(
                "Public IP — enabling the API exposes it to the internet.",
                12f, false, palette.danger
            ).apply { setPadding(0, dp(2), 0, dp(2)) })
        }

        val toggles = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        toggles.setPadding(0, dp(6), 0, 0)
        toggles.addView(
            compactSwitch("API access", iface.apiEnabled) { checked ->
                onIfaceToggled(iface.name, api = checked, discovery = null)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        toggles.addView(
            compactSwitch("Discovery", iface.discoveryEnabled) { checked ->
                onIfaceToggled(iface.name, api = null, discovery = checked)
            },
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        )
        block.addView(toggles)
        return block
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
            toast("Interface updated")
            guard("status") { refreshStatus() }
        }
    }

    private fun refreshStatus() {
        val running = NativeBridge.isRunning()
        if (lastRunning != running) {
            lastRunning = running
            if (running) {
                serverDot.background = circle(palette.primary)
                statusTitle.text = "Running"
                applyDangerOutlineStyle(startStopButton)
                startStopButton.text = "Stop Gateway"
            } else {
                serverDot.background = circle(palette.muted)
                statusTitle.text = "Stopped"
                applyPrimaryStyle(startStopButton)
                startStopButton.text = "Start Gateway"
            }
        }

        if (!running) {
            val err = if (!NativeBridge.libraryLoaded) {
                NativeBridge.loadError ?: "Native core unavailable"
            } else null
            if (err != null) {
                nativeErrorText.text = err
                nativeErrorText.visibility = View.VISIBLE
            } else {
                nativeErrorText.visibility = View.GONE
            }
            statusDetail.text = "Not listening"
            statusDetail.setTextColor(palette.muted)
            lastListeners = emptyList()
            urlValue.text = "—"
            urlValue.setTextColor(palette.muted)
            diagnosticsText.text = "Start the gateway to see diagnostics."
            logText.text = "No log yet — the gateway is stopped."
            return
        }

        nativeErrorText.visibility = View.GONE
        try {
            val st = JSONObject(NativeBridge.statusJson())
            val counts = st.optJSONObject("counts")
            val arr = st.optJSONArray("listeners")
            val listeners = mutableListOf<String>()
            if (arr != null) for (i in 0 until arr.length()) listeners.add(arr.optString(i))
            lastListeners = listeners
            if (listeners.isEmpty()) {
                urlValue.text = "No listeners"
                urlValue.setTextColor(palette.danger)
                statusDetail.text = "No listeners — enable API access in Settings → Network"
                statusDetail.setTextColor(palette.danger)
            } else {
                urlValue.text = listeners.joinToString("\n")
                urlValue.setTextColor(palette.text)
                val up = formatDuration(st.optLong("uptime_sec", 0))
                val inbound = counts?.optInt("inbound", 0) ?: 0
                val outbound = counts?.optInt("outbound", 0) ?: 0
                val queued = counts?.optInt("queued", 0) ?: 0
                val callsLive = counts?.optInt("calls_live", 0) ?: 0
                statusDetail.text = "Uptime $up · $inbound in · $outbound out · $queued queued" +
                    if (callsLive > 0) " · $callsLive call(s) live" else ""
                statusDetail.setTextColor(palette.muted)
            }
            val auth = st.optJSONObject("auth")
            val fp = st.optString("tls_fingerprint_sha256")
            val tel = st.optJSONObject("telephony")
            diagnosticsText.text = buildString {
                append("Listeners: ${listeners.size}\n")
                append("API requests: ${st.optLong("api_requests_total", 0)}\n")
                append("Auth: ${auth?.optLong("successes", 0) ?: 0} ok · " +
                    "${auth?.optLong("failures", 0) ?: 0} failed\n")
                append("Calls: ${counts?.optInt("calls_inbound", 0) ?: 0} in · " +
                    "${counts?.optInt("calls_outbound", 0) ?: 0} out · " +
                    "${counts?.optInt("calls_live", 0) ?: 0} live\n")
                if (tel != null) {
                    append("Phone: " + (if (tel.optBoolean("default_dialer", false)) "default dialer" else "not default dialer") +
                        " · place " + (if (tel.optBoolean("can_place_calls", false)) "yes" else "no") +
                        " · answer " + (if (tel.optBoolean("can_answer_calls", false)) "yes" else "no") +
                        " · call log " + (if (tel.optBoolean("can_read_call_log", false)) "yes" else "no") + "\n")
                }
                append("Last SMS: ${formatTs(st.optLong("last_received_sms_ms", 0))}\n")
                append("Last API request: ${formatTs(st.optLong("last_api_request_ms", 0))}")
                if (fp.isNotEmpty() && fp != "null") append("\nTLS SHA-256: $fp")
            }
        } catch (t: Throwable) {
            statusDetail.text = "Status unavailable: ${t.javaClass.simpleName}: ${t.message}"
            statusDetail.setTextColor(palette.danger)
            diagnosticsText.text = "Diagnostics unavailable."
        }
        refreshLog()
    }

    private fun refreshSims() {
        try {
            val sims = SimInfoProvider.collect(this)
            simsText.text = if (sims.isEmpty()) {
                "No SIM info yet — grant Phone permission or insert a SIM."
            } else {
                sims.joinToString("\n") {
                    "Slot ${it.slot} · ${it.carrier.ifEmpty { "Unknown carrier" }} · sub ${it.subscriptionId}"
                }
            }
        } catch (t: Throwable) {
            simsText.text = "SIM info unavailable: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun refreshMessages() {
        if (!NativeBridge.isRunning()) {
            messagesText.text = "Start the gateway to see messages."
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
                    "${formatTsShort(m.optLong("timestamp_ms", 0))}\n")
                val body = m.optString("body")
                sb.append("   ${body.take(120).replace("\n", " ")}\n")
            }
            messagesText.text = sb.toString().trim()
        } catch (t: Throwable) {
            messagesText.text = "Messages unavailable: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun refreshCalls() {
        if (!::callsText.isInitialized) return
        if (!NativeBridge.isRunning()) {
            callsText.text = "Start the gateway to see calls."
            return
        }
        try {
            val v = JSONObject(NativeBridge.listCalls(15, 0))
            val arr = v.optJSONArray("calls")
            if (arr == null || arr.length() == 0) {
                callsText.text = "No calls yet."
                return
            }
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val c = arr.optJSONObject(i) ?: continue
                val dir = if (c.optString("direction") == "in") "←" else "→"
                val peer = c.optString("peer").ifEmpty { "(unknown)" }
                val state = c.optString("state")
                val dur = c.optLong("duration_sec", 0)
                val durText = if (dur > 0) " · ${dur}s" else ""
                val src = c.optString("source")
                val srcText = if (src == "call_log") " · log" else ""
                sb.append("$dir $peer · $state$durText$srcText · ${formatTsShort(c.optLong("timestamp_ms", 0))}\n")
                val err = c.optString("error")
                if (err.isNotEmpty()) sb.append("   $err\n")
            }
            callsText.text = sb.toString().trim()
        } catch (t: Throwable) {
            callsText.text = "Calls unavailable: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun refreshCallState() {
        if (!::defaultDialerStatusText.isInitialized) return
        val snap = if (NativeBridge.isRunning()) PhoneStateReporter.push(this) else PhoneStateReporter.snapshot(this)
        defaultDialerStatusText.text = if (snap.defaultDialer) "Active" else "Off (optional)"
        defaultDialerStatusText.setTextColor(if (snap.defaultDialer) palette.primary else palette.muted)
        defaultDialerButton.text = if (snap.defaultDialer) "Default apps settings" else "Set as default dialer"
    }

    private fun refreshLog() {
        if (!NativeBridge.isRunning()) {
            logText.text = "No log yet — the gateway is stopped."
            return
        }
        try {
            val arr = JSONArray(NativeBridge.logTail(40))
            val sb = StringBuilder()
            for (i in 0 until arr.length()) {
                val line = arr.optString(i)
                if (line.isNotEmpty()) sb.append(line).append("\n")
            }
            logText.text = if (sb.isEmpty()) "No log lines yet." else sb.toString().trim()
        } catch (_: Throwable) {
            logText.text = "Log unavailable."
        }
    }

    private fun refreshPermissionsAndBattery() {
        fun granted(permission: String): Boolean = try {
            checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
        val notificationsGranted = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            granted(Manifest.permission.POST_NOTIFICATIONS)
        bindPerm("receive", granted(Manifest.permission.RECEIVE_SMS))
        bindPerm("send", granted(Manifest.permission.SEND_SMS))
        bindPerm("read", granted(Manifest.permission.READ_SMS))
        bindPerm("phone", granted(Manifest.permission.READ_PHONE_STATE))
        bindPerm("call_phone", granted(Manifest.permission.CALL_PHONE))
        bindPerm("answer_calls", granted(Manifest.permission.ANSWER_PHONE_CALLS))
        bindPerm("call_log", granted(Manifest.permission.READ_CALL_LOG))
        bindPerm("notifications", notificationsGranted)
        val smsMissing = !granted(Manifest.permission.RECEIVE_SMS) ||
            !granted(Manifest.permission.SEND_SMS)
        permHintText.visibility = if (smsMissing) View.VISIBLE else View.GONE

        val ignoring = try {
            val pm = getSystemService(PowerManager::class.java)
            pm.isIgnoringBatteryOptimizations(packageName)
        } catch (_: Throwable) {
            false
        }
        batteryStatusText.text = if (ignoring) "Unrestricted" else "Optimized"
        batteryStatusText.setTextColor(if (ignoring) palette.primary else palette.warn)
        batteryExemptButton.visibility = if (ignoring) View.GONE else View.VISIBLE
        if (ignoring) {
            batteryHintText.visibility = View.GONE
        } else {
            val manufacturer = (Build.MANUFACTURER ?: "").lowercase(Locale.US)
            val extra = when {
                manufacturer.contains("realme") || manufacturer.contains("oppo") ||
                    manufacturer.contains("oneplus") ->
                    " Also allow background activity in App info."
                manufacturer.contains("xiaomi") || manufacturer.contains("redmi") ->
                    " Also enable Autostart in App info."
                manufacturer.contains("samsung") ->
                    " Also add this app to Never sleeping apps."
                else -> ""
            }
            batteryHintText.text = "Exempt so SMS keep arriving with the screen off.$extra"
            batteryHintText.visibility = View.VISIBLE
        }
        refreshSims()
    }

    private fun bindPerm(key: String, ok: Boolean) {
        val tv = permStatusViews[key] ?: return
        tv.text = if (ok) "Granted" else "Missing"
        tv.setTextColor(if (ok) palette.primary else palette.danger)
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
                Manifest.permission.RECEIVE_SMS,
                Manifest.permission.SEND_SMS,
            ).filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
            if (missing.isNotEmpty()) {
                requestNeededPermissions()
                toast("Grant SMS permissions first, then press Start Gateway")
                return
            }
            try {
                GatewayService.start(this)
                toast("Gateway starting…")
            } catch (e: Exception) {
                toast("Start failed: ${e.message}")
                return
            }
        }
        lastRunning = null
        handler.postDelayed({
            try {
                if (uiReady) refreshAll()
            } catch (t: Throwable) {
                android.util.Log.e("MainActivity", "post-action refresh failed", t)
            }
        }, 600)
    }

    private fun togglePassword() {
        passwordVisible = !passwordVisible
        guard("credentials") { refreshCredentials() }
    }

    private fun copyCredentials() {
        try {
            val c = credsStore.loadCredentials()
            val text = buildString {
                append("SMS Gateway\n")
                if (lastListeners.isNotEmpty()) {
                    lastListeners.forEach { append("URL: ").append(it).append("\n") }
                } else {
                    append("URL: (start the gateway first)\n")
                }
                append("Username: ${c.username}\n")
                append("Password: ${c.password}\n")
                append("Token: ${c.token}")
            }
            val cm = getSystemService(ClipboardManager::class.java)
            cm.setPrimaryClip(ClipData.newPlainText("smsgateway-credentials", text))
            toast("Credentials copied")
        } catch (t: Throwable) {
            toast("Copy failed: ${t.message}")
        }
    }

    private fun applyPort() {
        val p = portEdit.text.toString().toIntOrNull()
        if (p == null || p !in 1024..65535) {
            toast("Port must be 1024–65535")
            return
        }
        credsStore.updateSettings { it.copy(port = p) }
        if (NativeBridge.isRunning()) NativeBridge.updateRuntimeOptions(p, null)
        toast("Port set to $p" + if (NativeBridge.isRunning()) "" else " (applies on start)")
        guard("status") { refreshStatus() }
    }

    private fun confirmRegenerate() {
        AlertDialog.Builder(this)
            .setTitle("Regenerate credentials?")
            .setMessage("Existing clients will stop working until you update them with the new credentials.")
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Regenerate") { _, _ ->
                try {
                    val fresh = credsStore.regenerateCredentials()
                    if (NativeBridge.isRunning()) {
                        NativeBridge.updateCredentials(fresh.username, fresh.password, fresh.token)
                    }
                    passwordVisible = false
                    guard("credentials") { refreshCredentials() }
                    toast("New credentials generated — old ones stop working immediately")
                } catch (t: Throwable) {
                    toast("Failed: ${t.message}")
                }
            }
            .show()
    }

    private fun requestNeededPermissions() {
        val needed = neededPermissions()
        if (needed.isEmpty()) {
            toast("All permissions granted")
            guard("permissions") { refreshPermissionsAndBattery() }
            return
        }
        requestPermissions(needed.toTypedArray(), REQ_PERMISSIONS)
    }

    private fun neededPermissions(): List<String> {
        val out = mutableListOf<String>()
        val all = mutableListOf(
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.READ_SMS,
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.CALL_PHONE,
            Manifest.permission.ANSWER_PHONE_CALLS,
            Manifest.permission.READ_CALL_LOG,
        )
        if (Build.VERSION.SDK_INT >= 33) all.add(Manifest.permission.POST_NOTIFICATIONS)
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
            guard("status") { refreshStatus() }
            guard("telephony") { refreshCallState() }
            val denied = permissions.filterIndexed { i, _ ->
                grantResults.getOrElse(i) { PackageManager.PERMISSION_DENIED } != PackageManager.PERMISSION_GRANTED
            }
            if (denied.isNotEmpty()) {
                toast("Denied: ${denied.joinToString { it.substringAfterLast('.') }} — SMS/call features may be limited")
            }
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_DEFAULT_DIALER && uiReady) {
            guard("telephony") { refreshCallState() }
            guard("status") { refreshStatus() }
            toast(
                if (PhoneStateReporter.isDefaultDialer(this)) "Default dialer enabled — in-call controls available"
                else "Not default dialer — call events and basic call control still work"
            )
        }
    }

    /**
     * Asks the system to make this app the default dialer (optional feature):
     * API 29+ uses RoleManager; API 26-28 uses ACTION_CHANGE_DEFAULT_DIALER.
     * When the role is already held the system default-apps screen is opened.
     */
    private fun requestOrManageDefaultDialer() {
        try {
            if (PhoneStateReporter.isDefaultDialer(this)) {
                openDefaultAppsSettings()
                return
            }
            if (Build.VERSION.SDK_INT >= 29) {
                val rm = getSystemService(RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(RoleManager.ROLE_DIALER)) {
                    startActivityForResult(rm.createRequestRoleIntent(RoleManager.ROLE_DIALER), REQ_DEFAULT_DIALER)
                    return
                }
                openDefaultAppsSettings()
            } else {
                @Suppress("DEPRECATION")
                val intent = Intent(TelecomManager.ACTION_CHANGE_DEFAULT_DIALER).putExtra(
                    TelecomManager.EXTRA_CHANGE_DEFAULT_DIALER_PACKAGE_NAME, packageName
                )
                startActivityForResult(intent, REQ_DEFAULT_DIALER)
            }
        } catch (e: Exception) {
            toast("Could not open default dialer settings: ${e.message}")
            openDefaultAppsSettings()
        }
    }

    private fun openDefaultAppsSettings() {
        try {
            startActivity(Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS))
        } catch (_: Exception) {
            tryStart(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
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

    // ------------------------------------------------------------ layout helpers

    private fun column(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(4), dp(16), dp(28))
    }

    private fun wrapScroll(inner: LinearLayout): ScrollView = ScrollView(this).apply {
        isFillViewport = true
        setBackgroundColor(palette.bg)
        clipToPadding = false
        addView(inner)
    }

    private fun newCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(
            palette.surface, 14,
            if (isDarkTheme) 1 else 0, palette.divider
        )
        setPadding(dp(16), dp(14), dp(16), dp(14))
        if (!isDarkTheme) elevation = dp(1).toFloat()
    }

    private fun addCardTitle(card: LinearLayout, title: String) {
        card.addView(label(title, 15f, true, palette.text))
    }

    private fun cardLayoutParams(topDp: Int = 12): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(topDp) }

    private fun addDivider(parent: LinearLayout) {
        parent.addView(divider())
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(palette.divider)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 1
        )
    }

    private fun addKeyValue(parent: LinearLayout, key: String, value: String): TextView {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(6), 0, dp(6))
        }
        row.addView(label(key, 12.5f, false, palette.muted),
            LinearLayout.LayoutParams(dp(78), LinearLayout.LayoutParams.WRAP_CONTENT))
        val valueView = TextView(this).apply {
            text = value
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(palette.text)
            setTextIsSelectable(true)
            setLineSpacing(dp(2).toFloat(), 1f)
        }
        row.addView(valueView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        parent.addView(row)
        return valueView
    }

    private fun addSwitchRow(
        parent: LinearLayout,
        title: String,
        subtitle: String?,
        initial: Boolean,
        onChange: (Boolean) -> Unit,
    ): Switch {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(9), 0, dp(9))
        }
        val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        texts.addView(label(title, 14f, false, palette.text))
        if (subtitle != null) texts.addView(label(subtitle, 11.5f, false, palette.muted))
        row.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val sw = Switch(this).apply {
            setShowText(false)
            styleSwitch(this)
            isChecked = initial
            setOnCheckedChangeListener { _, checked ->
                if (!bindingSettings) onChange(checked)
            }
        }
        row.addView(sw)
        parent.addView(row)
        return sw
    }

    private fun compactSwitch(labelText: String, initial: Boolean, onChange: (Boolean) -> Unit): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        row.addView(label(labelText, 12.5f, false, palette.text),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row.addView(Switch(this).apply {
            setShowText(false)
            styleSwitch(this)
            isChecked = initial
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        })
        return row
    }

    /** Explicit track/thumb colors so switches look right on every OEM skin. */
    private fun styleSwitch(sw: Switch) {
        val on = palette.primary
        val trackOn = Color.argb(
            if (isDarkTheme) 135 else 110,
            Color.red(on), Color.green(on), Color.blue(on)
        )
        sw.thumbTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(on, palette.switchThumbOff)
        )
        sw.trackTintList = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
            intArrayOf(trackOn, palette.switchTrackOff)
        )
    }

    private fun applyPrimaryStyle(button: Button) {
        button.setTextColor(palette.onPrimary)
        button.background = ripple(rounded(palette.primary, 10), palette.rippleOnPrimary)
        button.setPadding(dp(16), 0, dp(16), 0)
    }

    private fun applyDangerOutlineStyle(button: Button) {
        button.setTextColor(palette.danger)
        button.background = ripple(rounded(palette.surface, 10, 1, palette.danger), palette.rippleDanger)
        button.setPadding(dp(16), 0, dp(16), 0)
    }

    private fun outlineButton(text: String, danger: Boolean = false, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 13.5f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setTextColor(if (danger) palette.danger else palette.primary)
            background = ripple(
                rounded(palette.surface, 10, 1, if (danger) palette.danger else palette.stroke),
                if (danger) palette.rippleDanger else palette.rippleAccent
            )
            stateListAnimator = null
            minWidth = 0
            minimumWidth = 0
            minHeight = 0
            minimumHeight = 0
            includeFontPadding = false
            setPadding(dp(12), 0, dp(12), 0)
            setOnClickListener { onClick() }
        }

    private fun label(
        text: String,
        sizeSp: Float,
        bold: Boolean,
        color: Int,
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun monoLabel(
        text: String,
        sizeSp: Float,
        color: Int,
        selectable: Boolean = false,
    ): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        typeface = Typeface.MONOSPACE
        setTextColor(color)
        setTextIsSelectable(selectable)
    }

    private fun kindLabel(kind: String): String = when (kind) {
        "wifi" -> "Wi-Fi"
        "ethernet" -> "Ethernet"
        "cellular" -> "Cellular"
        "vpn" -> "VPN"
        "loopback" -> "Loopback"
        else -> kind.replaceFirstChar { it.uppercase(Locale.US) }
    }

    private fun rounded(fill: Int, radiusDp: Int, strokeDp: Int = 0, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun circle(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(color)
    }

    private fun ripple(content: GradientDrawable, rippleColor: Int): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(rippleColor), content, null)

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun toast(msg: String?) {
        if (!msg.isNullOrEmpty()) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private val tsFormat = SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
    private val tsShortFormat = SimpleDateFormat("MM-dd HH:mm", Locale.US)

    private fun formatTs(ms: Long): String = if (ms <= 0) "never" else tsFormat.format(Date(ms))

    private fun formatTsShort(ms: Long): String = if (ms <= 0) "?" else tsShortFormat.format(Date(ms))

    private fun formatDuration(sec: Long): String = when {
        sec < 60 -> "${sec}s"
        sec < 3600 -> "${sec / 60}m ${sec % 60}s"
        else -> "${sec / 3600}h ${(sec % 3600) / 60}m"
    }

    // ------------------------------------------------------------ palette

    private data class Palette(
        val isDark: Boolean,
        val bg: Int,
        val surface: Int,
        val input: Int,
        val appBar: Int,
        val navBg: Int,
        val onAppBar: Int,
        val appBarMuted: Int,
        val primary: Int,
        val onPrimary: Int,
        val text: Int,
        val muted: Int,
        val stroke: Int,
        val divider: Int,
        val danger: Int,
        val warn: Int,
        val switchThumbOff: Int,
        val switchTrackOff: Int,
        val rippleOnPrimary: Int,
        val rippleAccent: Int,
        val rippleDanger: Int,
    )

    companion object {
        private const val REQ_PERMISSIONS = 42
        private const val REQ_DEFAULT_DIALER = 43
        private const val KEY_TAB = "tab"

        private val DARK = Palette(
            isDark = true,
            bg = 0xFF0E1311.toInt(),
            surface = 0xFF18201C.toInt(),
            input = 0xFF111814.toInt(),
            appBar = 0xFF111814.toInt(),
            navBg = 0xFF141C18.toInt(),
            onAppBar = 0xFFF2F6F3.toInt(),
            appBarMuted = 0xFF9EB0A6.toInt(),
            primary = 0xFF6ED68A.toInt(),
            onPrimary = 0xFF06210D.toInt(),
            text = 0xFFE6ECE8.toInt(),
            muted = 0xFF93A39B.toInt(),
            stroke = 0xFF33413A.toInt(),
            divider = 0xFF263029.toInt(),
            danger = 0xFFF07474.toInt(),
            warn = 0xFFE6A85C.toInt(),
            switchThumbOff = 0xFF8C9A93.toInt(),
            switchTrackOff = 0xFF2C3832.toInt(),
            rippleOnPrimary = 0x3306210D,
            rippleAccent = 0x336ED68A,
            rippleDanger = 0x33F07474,
        )

        private val LIGHT = Palette(
            isDark = false,
            bg = 0xFFF4F6F8.toInt(),
            surface = 0xFFFFFFFF.toInt(),
            input = 0xFFFFFFFF.toInt(),
            appBar = 0xFF1B5E20.toInt(),
            navBg = 0xFFFFFFFF.toInt(),
            onAppBar = 0xFFFFFFFF.toInt(),
            appBarMuted = 0xFFC3DFC7.toInt(),
            primary = 0xFF1B5E20.toInt(),
            onPrimary = 0xFFFFFFFF.toInt(),
            text = 0xFF1F2933.toInt(),
            muted = 0xFF6B7280.toInt(),
            stroke = 0xFFD5DBE1.toInt(),
            divider = 0xFFECEFF1.toInt(),
            danger = 0xFFC62828.toInt(),
            warn = 0xFFB45309.toInt(),
            switchThumbOff = 0xFF8A94A0.toInt(),
            switchTrackOff = 0xFFCFD8DD.toInt(),
            rippleOnPrimary = 0x40FFFFFF,
            rippleAccent = 0x221B5E20,
            rippleDanger = 0x22C62828,
        )
    }
}
