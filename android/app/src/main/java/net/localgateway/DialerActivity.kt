package net.localgateway

import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.telecom.CallAudioState
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Dial pad + in-call screen for default-dialer mode (and a simple dialer
 * otherwise). Handles `Intent.ACTION_DIAL` (with or without a `tel:` URI), the
 * incoming-call full-screen intent and the ongoing-call notification tap.
 *
 * The actual call lives in [CallService] (InCallService); this Activity is a
 * thin, permission-tolerant view over [CallCenter] so it always opens without
 * prompting for anything. Placing calls always goes through
 * `TelecomManager.placeCall()` (including emergency numbers).
 */
class DialerActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private var isDark = true
    private val colors: Colors get() = if (isDark) DARK else LIGHT

    private lateinit var numberEdit: EditText
    private lateinit var idlePanel: LinearLayout
    private lateinit var callPanel: LinearLayout
    private lateinit var peerText: TextView
    private lateinit var stateText: TextView
    private lateinit var timerText: TextView
    private lateinit var ringingControls: LinearLayout
    private lateinit var activeControls: LinearLayout
    private lateinit var dtmfPanel: LinearLayout
    private lateinit var answerButton: Button
    private lateinit var declineButton: Button
    private lateinit var endButton: Button
    private lateinit var muteButton: Button
    private lateinit var holdButton: Button
    private lateinit var speakerButton: Button
    private lateinit var keypadButton: Button

    private var launchedForCall = false
    private var wasInCall = false
    private var finishScheduled = false
    private var endedNoticeUntil = 0L
    private var keypadOpen = false
    private var uiReady = false

    private val listener: () -> Unit = { handler.post { render() } }

    private val ticker = object : Runnable {
        override fun run() {
            updateTimer()
            handler.postDelayed(this, 500)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        isDark = ThemePrefs.isDark(this)
        setTheme(if (isDark) R.style.AppTheme else R.style.AppTheme_Light)
        super.onCreate(savedInstanceState)
        try {
            if (Build.VERSION.SDK_INT >= 27) {
                setShowWhenLocked(true)
                setTurnScreenOn(true)
            } else {
                @Suppress("DEPRECATION")
                window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
            }
        } catch (_: Throwable) {
        }
        uiReady = try {
            setContentView(buildUi())
            true
        } catch (t: Throwable) {
            android.util.Log.e(TAG, "Dialer UI build failed", t)
            val tv = TextView(this).apply {
                text = "Dialer unavailable (${t.javaClass.simpleName}: ${t.message})"
                setPadding(dp(24), dp(48), dp(24), dp(24))
                setTextColor(0xFFE6ECE8.toInt())
            }
            setContentView(ScrollView(this).apply { addView(tv) })
            false
        }
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
        if (uiReady) render()
    }

    override fun onResume() {
        super.onResume()
        if (!uiReady) return
        CallCenter.addListener(listener)
        handler.removeCallbacks(ticker)
        handler.post(ticker)
        render()
    }

    override fun onPause() {
        super.onPause()
        CallCenter.removeListener(listener)
        handler.removeCallbacks(ticker)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action == ACTION_INCOMING_CALL || action == ACTION_SHOW_CALL || intent.getBooleanExtra(EXTRA_FROM_CALL, false)) {
            launchedForCall = true
        }
        if (action == Intent.ACTION_DIAL || action == Intent.ACTION_VIEW) {
            val raw = intent.data?.schemeSpecificPart?.trim().orEmpty()
            if (raw.isNotEmpty() && uiReady) {
                numberEdit.setText(raw)
                numberEdit.setSelection(numberEdit.text.length)
            }
        }
        if (intent.getBooleanExtra(EXTRA_SHOW_DIALPAD, false)) {
            keypadOpen = true
        }
    }

    // ------------------------------------------------------------ UI build

    private fun buildUi(): View {
        val c = colors
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(c.bg)
        }
        // App bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(c.appBar)
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(56))
        }
        bar.addView(label("Dialer", 19f, true, c.onAppBar), LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        bar.addView(label(if (PhoneStateReporter.isDefaultDialer(this)) "Default dialer" else "Local calls", 11.5f, false, c.appBarMuted))
        root.addView(bar)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(c.bg)
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(28))
        }

        // ---- Idle / dial pad ----
        idlePanel = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val dialCard = card()
        dialCard.addView(label("Dial pad", 15f, true, c.text))
        numberEdit = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            textSize = 22f
            typeface = Typeface.MONOSPACE
            setTextColor(c.text)
            setHintTextColor(c.muted)
            hint = "Phone number"
            setSingleLine(true)
            background = rounded(c.input, 10, 1, c.stroke)
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
                .apply { topMargin = dp(12) }
        }
        dialCard.addView(numberEdit)
        val callButton = Button(this).apply {
            text = "Call"
            isAllCaps = false
            textSize = 15f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            stateListAnimator = null
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            includeFontPadding = false
            setTextColor(c.onPrimary)
            background = ripple(rounded(c.primary, 10), c.rippleOnPrimary)
            setOnClickListener { dialFromInput() }
            layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(50)).apply { topMargin = dp(14) }
        }
        dialCard.addView(callButton)
        dialCard.addView(label(
            "Calls use this phone's SIM and normal carrier minutes. Call audio stays on the phone — it is never streamed to API clients.",
            12f, false, c.muted
        ).apply {
            setPadding(0, dp(12), 0, 0)
            setLineSpacing(dp(2).toFloat(), 1f)
        })
        idlePanel.addView(dialCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        content.addView(idlePanel)

        // ---- In-call panel ----
        callPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        val callCard = card()
        peerText = label("", 26f, true, c.text).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, 0)
        }
        callCard.addView(peerText, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        stateText = label("", 14f, false, c.primary).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(6), 0, 0)
        }
        callCard.addView(stateText)
        timerText = label("", 13f, false, c.muted).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.MONOSPACE
            setPadding(0, dp(2), 0, dp(4))
        }
        callCard.addView(timerText)

        // Ringing: Answer / Decline
        ringingControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        answerButton = actionButton("Answer", primary = true, danger = false, heightDp = 52) { perform("answer") }
        declineButton = actionButton("Decline", primary = false, danger = true, heightDp = 48) { perform("reject") }
        ringingControls.addView(answerButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)))
        ringingControls.addView(declineButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(48)).apply { topMargin = dp(10) })
        callCard.addView(ringingControls)

        // Active / held / dialing controls
        activeControls = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(10), 0, 0)
        }
        val row1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        muteButton = actionButton("Mute", primary = false, danger = false, heightDp = 44) { toggleMute() }
        holdButton = actionButton("Hold", primary = false, danger = false, heightDp = 44) { toggleHold() }
        row1.addView(muteButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(5) })
        row1.addView(holdButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(5) })
        activeControls.addView(row1)
        val row2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        speakerButton = actionButton("Speaker", primary = false, danger = false, heightDp = 44) { toggleSpeaker() }
        keypadButton = actionButton("Keypad", primary = false, danger = false, heightDp = 44) { toggleKeypad() }
        row2.addView(speakerButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { rightMargin = dp(5) })
        row2.addView(keypadButton, LinearLayout.LayoutParams(0, dp(44), 1f).apply { leftMargin = dp(5) })
        activeControls.addView(row2, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(10) })

        // DTMF keypad
        dtmfPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(0, dp(10), 0, 0)
        }
        val keys = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "*", "0", "#")
        for (rowKeys in keys.chunked(3)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            for (key in rowKeys) {
                val b = actionButton(key, primary = false, danger = false, heightDp = 42) { perform("dtmf", key) }
                b.textSize = 17f
                row.addView(b, LinearLayout.LayoutParams(0, dp(42), 1f).apply {
                    leftMargin = dp(3); rightMargin = dp(3); topMargin = dp(3); bottomMargin = dp(3)
                })
            }
            dtmfPanel.addView(row)
        }
        activeControls.addView(dtmfPanel)

        endButton = actionButton("End call", primary = false, danger = true, heightDp = 52) { perform("hangup") }
        activeControls.addView(endButton, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(52)).apply { topMargin = dp(12) })
        callCard.addView(activeControls)

        callPanel.addView(callCard, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        content.addView(callPanel)
        scroll.addView(content)
        root.addView(scroll)
        return root
    }

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = rounded(colors.surface, 14, if (isDark) 1 else 0, colors.divider)
        setPadding(dp(16), dp(16), dp(16), dp(16))
        if (!isDark) elevation = dp(1).toFloat()
    }

    private fun actionButton(text: String, primary: Boolean, danger: Boolean, heightDp: Int, onClick: () -> Unit): Button =
        Button(this).apply {
            val c = colors
            this.text = text
            isAllCaps = false
            textSize = 14f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            stateListAnimator = null
            minWidth = 0; minimumWidth = 0; minHeight = 0; minimumHeight = 0
            includeFontPadding = false
            setPadding(dp(10), 0, dp(10), 0)
            if (primary) {
                setTextColor(c.onPrimary)
                background = ripple(rounded(c.primary, 10), c.rippleOnPrimary)
            } else if (danger) {
                setTextColor(c.danger)
                background = ripple(rounded(c.surface, 10, 1, c.danger), c.rippleDanger)
            } else {
                setTextColor(c.primary)
                background = ripple(rounded(c.surface, 10, 1, c.stroke), c.rippleAccent)
            }
            setOnClickListener { onClick() }
        }

    // ------------------------------------------------------------ rendering

    private fun render() {
        if (!uiReady) return
        val s = CallCenter.snapshot
        val now = System.currentTimeMillis()
        val inCall = s.callState != "idle"
        if (inCall) wasInCall = true

        if (!inCall) {
            if (wasInCall && launchedForCall) {
                showEnded(s, "Call ended")
                if (!finishScheduled) {
                    finishScheduled = true
                    handler.postDelayed({
                        // Only leave the in-call screen if no new call started meanwhile.
                        if (!isFinishing && CallCenter.snapshot.callState == "idle") finish()
                        else finishScheduled = false
                    }, 650)
                }
                return
            }
            if (wasInCall) {
                wasInCall = false
                endedNoticeUntil = now + 1200
                handler.postDelayed({ render() }, 1300)
            }
            if (now < endedNoticeUntil) {
                showEnded(s, "Call ended")
                return
            }
            idlePanel.visibility = View.VISIBLE
            callPanel.visibility = View.GONE
            return
        }

        idlePanel.visibility = View.GONE
        callPanel.visibility = View.VISIBLE
        peerText.text = s.peer.ifEmpty { if (s.direction == "in") "Unknown caller" else "Unknown number" }
        val ringing = s.callState == "ringing"
        val active = s.callState == "active"
        val held = s.callState == "held"
        val disconnected = s.callState == "disconnected"

        ringingControls.visibility = if (ringing) View.VISIBLE else View.GONE
        activeControls.visibility = if (ringing) View.GONE else View.VISIBLE
        endButton.visibility = if (ringing || disconnected) View.GONE else View.VISIBLE
        dtmfPanel.visibility = if (active && keypadOpen) View.VISIBLE else View.GONE

        stateText.text = when (s.callState) {
            "ringing" -> "Incoming call"
            "dialing" -> "Dialing…"
            "active" -> "Active call"
            "held" -> "On hold"
            "disconnected" -> "Call ended"
            else -> s.callState
        }
        stateText.setTextColor(if (disconnected) colors.muted else colors.primary)

        muteButton.text = if (s.muted) "Unmute" else "Mute"
        holdButton.text = if (held) "Unhold" else "Hold"
        speakerButton.text = if (s.audioRoute == CallAudioState.ROUTE_SPEAKER) "Speaker on" else "Speaker"
        keypadButton.text = if (keypadOpen) "Hide keypad" else "Keypad"
        // Dialing state: only end call is meaningful.
        val canControl = active || held
        muteButton.isEnabled = canControl
        holdButton.isEnabled = canControl
        speakerButton.isEnabled = canControl
        keypadButton.isEnabled = active
        muteButton.alpha = if (canControl) 1f else 0.45f
        holdButton.alpha = if (canControl) 1f else 0.45f
        speakerButton.alpha = if (canControl) 1f else 0.45f
        keypadButton.alpha = if (active) 1f else 0.45f
        updateTimer()
    }

    private fun showEnded(s: CallCenter.Snapshot, title: String) {
        idlePanel.visibility = View.GONE
        callPanel.visibility = View.VISIBLE
        peerText.text = s.peer.ifEmpty { "Call ended" }
        stateText.text = title
        stateText.setTextColor(colors.muted)
        timerText.text = ""
        ringingControls.visibility = View.GONE
        activeControls.visibility = View.GONE
    }

    private fun updateTimer() {
        if (!uiReady) return
        val s = CallCenter.snapshot
        val label = when (s.callState) {
            "active", "held" -> {
                val from = if (s.connectedAtMs > 0) s.connectedAtMs else s.startedAtMs
                if (from > 0) {
                    val sec = ((System.currentTimeMillis() - from) / 1000).coerceAtLeast(0)
                    String.format(java.util.Locale.US, "%02d:%02d", sec / 60, sec % 60)
                } else ""
            }
            "dialing" -> "Connecting…"
            else -> ""
        }
        timerText.text = label
    }

    // ------------------------------------------------------------ actions

    private fun dialFromInput() {
        val num = numberEdit.text.toString().trim()
        if (num.isEmpty()) {
            toast("Enter a number")
            return
        }
        if (!CallCommandExecutor.placeUserCall(this, num)) {
            val snap = PhoneStateReporter.snapshot(this)
            toast(
                if (!snap.canPlaceCalls && !snap.defaultDialer) "Call permission not granted — grant it in the SMS Gateway app"
                else "Could not place the call on this device"
            )
            return
        }
        launchedForCall = true
        keypadOpen = false
    }

    private fun perform(action: String, arg: String = "") {
        val s = CallCenter.snapshot
        val ok = CallCommandExecutor.performControl(this, s.rustCallId, action, arg)
        if (!ok) {
            val msg = when (action) {
                "hold", "unhold", "mute", "unmute", "route", "dtmf" ->
                    "Not available — make this app the default dialer"
                else -> "Action not available right now"
            }
            toast(msg)
        }
        handler.postDelayed({ render() }, 200)
    }

    private fun toggleMute() {
        val s = CallCenter.snapshot
        perform(if (s.muted) "unmute" else "mute")
    }

    private fun toggleHold() {
        val s = CallCenter.snapshot
        perform(if (s.callState == "held") "unhold" else "hold")
    }

    private fun toggleSpeaker() {
        val s = CallCenter.snapshot
        val want = if (s.audioRoute == CallAudioState.ROUTE_SPEAKER) "earpiece" else "speaker"
        perform("route", want)
    }

    private fun toggleKeypad() {
        keypadOpen = !keypadOpen
        render()
    }

    // ------------------------------------------------------------ helpers

    private fun label(text: String, sizeSp: Float, bold: Boolean, color: Int): TextView = TextView(this).apply {
        this.text = text
        textSize = sizeSp
        setTextColor(color)
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun rounded(fill: Int, radiusDp: Int, strokeDp: Int = 0, strokeColor: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(fill)
            if (strokeDp > 0) setStroke(dp(strokeDp), strokeColor)
        }

    private fun ripple(content: GradientDrawable, rippleColor: Int): RippleDrawable =
        RippleDrawable(ColorStateList.valueOf(rippleColor), content, null)

    private fun dp(v: Int): Int = TypedValue.applyDimension(
        TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
    ).toInt()

    private fun toast(msg: String?) {
        if (!msg.isNullOrEmpty()) Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    private data class Colors(
        val bg: Int, val surface: Int, val input: Int, val appBar: Int,
        val onAppBar: Int, val appBarMuted: Int, val primary: Int, val onPrimary: Int,
        val text: Int, val muted: Int, val stroke: Int, val divider: Int,
        val danger: Int, val rippleOnPrimary: Int, val rippleAccent: Int, val rippleDanger: Int,
    )

    companion object {
        private const val TAG = "DialerActivity"
        const val ACTION_INCOMING_CALL = "net.localgateway.action.INCOMING_CALL"
        const val ACTION_SHOW_CALL = "net.localgateway.action.SHOW_CALL"
        const val EXTRA_FROM_CALL = "from_call"
        const val EXTRA_SHOW_DIALPAD = "show_dialpad"

        private val DARK = Colors(
            bg = 0xFF0E1311.toInt(),
            surface = 0xFF18201C.toInt(),
            input = 0xFF111814.toInt(),
            appBar = 0xFF111814.toInt(),
            onAppBar = 0xFFF2F6F3.toInt(),
            appBarMuted = 0xFF9EB0A6.toInt(),
            primary = 0xFF6ED68A.toInt(),
            onPrimary = 0xFF06210D.toInt(),
            text = 0xFFE6ECE8.toInt(),
            muted = 0xFF93A39B.toInt(),
            stroke = 0xFF33413A.toInt(),
            divider = 0xFF263029.toInt(),
            danger = 0xFFF07474.toInt(),
            rippleOnPrimary = 0x3306210D,
            rippleAccent = 0x336ED68A,
            rippleDanger = 0x33F07474,
        )

        private val LIGHT = Colors(
            bg = 0xFFF4F6F8.toInt(),
            surface = 0xFFFFFFFF.toInt(),
            input = 0xFFFFFFFF.toInt(),
            appBar = 0xFF1B5E20.toInt(),
            onAppBar = 0xFFFFFFFF.toInt(),
            appBarMuted = 0xFFC3DFC7.toInt(),
            primary = 0xFF1B5E20.toInt(),
            onPrimary = 0xFFFFFFFF.toInt(),
            text = 0xFF1F2933.toInt(),
            muted = 0xFF6B7280.toInt(),
            stroke = 0xFFD5DBE1.toInt(),
            divider = 0xFFECEFF1.toInt(),
            danger = 0xFFC62828.toInt(),
            rippleOnPrimary = 0x40FFFFFF,
            rippleAccent = 0x221B5E20,
            rippleDanger = 0x22C62828,
        )
    }
}
