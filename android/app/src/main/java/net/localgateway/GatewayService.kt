package net.localgateway

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.Log
import net.localgateway.bridge.NativeBridge
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/**
 * Foreground service hosting the Rust gateway core.
 *
 * Responsibilities (Kotlin/Android side only):
 *  - lifecycle: start/stop the Rust core via JNI, stay alive as a foreground
 *    service (START_STICKY) so SMS + API keep working with the screen off
 *  - outbound poller: Rust queue -> [SmsHelper] (SmsManager, dual-SIM) ->
 *    report sent/delivered results back to Rust
 *  - network callback: interface changes -> push fresh interface list to
 *    Rust, which rebinds its listeners per enabled interface
 *  - multicast lock for mDNS on Wi-Fi, short partial wakelocks while busy
 */
class GatewayService : Service() {

    private val credsStore by lazy { CredentialStore(this) }
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile private var nativeStarted = false
    @Volatile private var pollerRunning = false
    private var pollerThread: Thread? = null
    private var callbackThread: HandlerThread? = null
    private var callbackHandler: Handler? = null

    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    private var sentDeliveredReceiver: BroadcastReceiver? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Non-default-dialer live call monitor and the Rust id of its current call. */
    private var callMonitor: CallMonitor? = null
    private var monitorRustCallId: String? = null

    /** msgId -> part/result tracking for sent & delivered callbacks. */
    private data class PendingSend(
        val expectedParts: Int,
        @Volatile var sentOkParts: Int = 0,
        @Volatile var sentFailureCode: Int? = null,
        @Volatile var deliveredOkParts: Int = 0,
        @Volatile var deliveredFailureSeen: Boolean = false,
    )
    private val pendingSends = ConcurrentHashMap<String, PendingSend>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundWithNotification(initialStatusText())
        if (!NativeBridge.libraryLoaded) {
            Log.e(TAG, "libsmsgateway.so unavailable: ${NativeBridge.loadError}")
            stopSelf()
            return
        }
        startNative()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // START_STICKY: if the system kills us, we are recreated. If the Rust
        // core is already up in this process, just re-assert foreground.
        if (!nativeStarted && NativeBridge.libraryLoaded) {
            startNative()
        }
        startForegroundWithNotification(currentStatusText())
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // UI was swiped away: try to keep the gateway alive (best effort;
        // Android 12+ may reject background FGS starts — caught below, and
        // START_STICKY + the boot receiver are the fallbacks, see README).
        val settings = credsStore.loadSettings()
        if (settings.gatewayEnabled && settings.serviceWanted) {
            try {
                start(ctx = this)
            } catch (e: Exception) {
                Log.w(TAG, "restart from onTaskRemoved rejected: ${e.message}")
            }
        }
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        stopNative()
        super.onDestroy()
    }

    // ------------------------------------------------------------ native

    private fun startNative() {
        if (nativeStarted) return
        val creds = credsStore.loadCredentials()
        val settings = credsStore.loadSettings()
        val ifaces = NetworkInfoProvider.collect(this)
        val sims = SimInfoProvider.collect(this)

        val ifaceArr = JSONArray()
        ifaces.forEach { ifaceArr.put(it.toJson()) }
        val simArr = JSONArray()
        sims.forEach { simArr.put(it.toJson()) }

        // Keys MUST match Rust's CoreConfig serde field names (snake_case);
        // see CoreConfigJson and the unit/host-JNI tests that pin them.
        val config = CoreConfigJson.build(
            deviceName = settings.deviceName,
            port = settings.port,
            username = creds.username,
            password = creds.password,
            token = creds.token,
            interfaces = ifaceArr,
            tlsEnabled = settings.tlsEnabled,
            fileLogging = true,
            logBodies = settings.logBodies,
            rateLimitPerMin = settings.rateLimitPerMin,
            simulate = false,
            dataDir = filesDir.absolutePath,
        )

        if (!NativeBridge.start(config.toString())) {
            Log.e(TAG, "NativeBridge.start failed")
            return
        }
        nativeStarted = true
        NativeBridge.setSims(simArr.toString())
        // Tell the core which call capabilities are available right now
        // (default-dialer role + call permissions). Updated again by the poller.
        PhoneStateReporter.push(this)
        startCallMonitor()
        Log.i(TAG, "Rust gateway started (${ifaces.size} interfaces, ${sims.size} SIMs)")

        registerSentDeliveredReceiver()
        registerNetworkCallback()
        refreshMulticastLock(ifaces.any { it.discoveryEnabled })
        startPoller()
        startForegroundWithNotification(currentStatusText())
    }

    private fun stopNative() {
        pollerRunning = false
        pollerThread?.interrupt()
        pollerThread = null
        try {
            callMonitor?.stop()
        } catch (_: Exception) {
        }
        callMonitor = null
        monitorRustCallId = null
        CallCorrelation.clear()
        try { networkCallback?.let { (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).unregisterNetworkCallback(it) } } catch (_: Exception) {}
        networkCallback = null
        try { sentDeliveredReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        sentDeliveredReceiver = null
        try { if (multicastLock?.isHeld == true) multicastLock?.release() } catch (_: Exception) {}
        multicastLock = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
        callbackThread?.quitSafely()
        callbackThread = null
        callbackHandler = null
        if (nativeStarted) {
            NativeBridge.stop()
            nativeStarted = false
        }
        pendingSends.clear()
    }

    // ------------------------------------------------------------ poller

    private fun startPoller() {
        if (pollerRunning) return
        pollerRunning = true
        pollerThread = Thread({
            Log.i(TAG, "outbound poller started")
            var tick = 0
            while (pollerRunning) {
                try {
                    drainPendingInbound()
                    // Backfill SMS / call history that arrived while the
                    // gateway was off. Runs at start and every ~15 s so a
                    // permission granted later also takes effect.
                    if (tick % 30 == 0) {
                        syncInboxHistory()
                        syncCallLogHistory()
                    }
                    // Refresh call capabilities (default-dialer role or call
                    // permissions may change while the service is running).
                    if (tick % 10 == 0) {
                        PhoneStateReporter.push(this)
                        callMonitor?.ensureStarted()
                    }
                    pollOutboundOnce()
                    pollCallCommandsOnce()
                } catch (e: Exception) {
                    Log.w(TAG, "poller error: ${e.message}")
                }
                tick++
                try {
                    Thread.sleep(500)
                } catch (_: InterruptedException) {
                    break
                }
            }
            Log.i(TAG, "outbound poller stopped")
        }, "smsgateway-poller").also { it.isDaemon = true; it.start() }
    }

    private fun drainPendingInbound() {
        val pending = PendingSmsStore.drainAll(this)
        if (pending.isEmpty()) return
        acquireWakeLockBriefly()
        for (smsJson in pending) {
            val id = NativeBridge.onSmsReceived(smsJson)
            Log.i(TAG, "drained pending inbound SMS -> $id")
        }
    }

    private fun syncInboxHistory() {
        try {
            val settings = credsStore.loadSettings()
            if (!settings.importHistory) return
            val rows = SmsInboxImporter.readNew(this)
            if (rows.isEmpty()) return
            acquireWakeLockBriefly()
            for (smsJson in rows) {
                val id = NativeBridge.onSmsReceived(smsJson)
                Log.i(TAG, "inbox backfill -> $id")
            }
            Log.i(TAG, "inbox history sync processed ${rows.size} message(s)")
        } catch (e: Exception) {
            Log.w(TAG, "inbox history sync failed: ${e.message}")
        }
    }

    private fun syncCallLogHistory() {
        try {
            val settings = credsStore.loadSettings()
            if (!settings.importCallLog) return
            val rows = CallLogImporter.readNew(this)
            if (rows.isEmpty()) return
            acquireWakeLockBriefly()
            for (row in rows) {
                val id = NativeBridge.onCallEvent(row)
                if (id == null) Log.w(TAG, "call log row not accepted: $row")
            }
            Log.i(TAG, "call log history sync processed ${rows.size} row(s)")
        } catch (e: Exception) {
            Log.w(TAG, "call log history sync failed: ${e.message}")
        }
    }

    private fun pollCallCommandsOnce() {
        val raw = NativeBridge.takeCallCommands()
        if (raw.isBlank() || raw == "[]") return
        acquireWakeLockBriefly()
        val n = CallCommandExecutor.executeAll(this, raw)
        if (n > 0) Log.i(TAG, "executed $n call command(s)")
    }

    private fun startCallMonitor() {
        if (callMonitor != null) return
        val m = CallMonitor(this) { ev -> handleMonitorEvent(ev) }
        callMonitor = m
        m.start()
    }

    /**
     * Translates non-default-dialer telephony transitions into Rust call
     * events. The Rust core merges events without an id into the matching live
     * call, and returns the canonical call id which is reused for updates.
     */
    private fun handleMonitorEvent(ev: CallStateTracker.Event) {
        if (!nativeStarted) return
        try {
            val json = JSONObject()
            when (ev.kind) {
                CallStateTracker.Kind.RINGING -> {
                    json.put("direction", "in")
                    ev.peer?.let { json.put("peer", it) }
                    json.put("state", "ringing")
                    json.put("timestampMs", ev.timestampMs)
                    val id = NativeBridge.onCallEvent(json.toString())
                    monitorRustCallId = id
                }
                CallStateTracker.Kind.RINGING_PEER -> {
                    val cur = monitorRustCallId
                    if (cur != null) json.put("id", cur) else {
                        json.put("direction", "in")
                        json.put("timestampMs", ev.timestampMs)
                    }
                    ev.peer?.let { json.put("peer", it) }
                    json.put("state", "ringing")
                    val id = NativeBridge.onCallEvent(json.toString())
                    if (id != null) monitorRustCallId = id
                }
                CallStateTracker.Kind.ANSWERED -> {
                    if (ev.direction == "in") {
                        monitorRustCallId?.let { json.put("id", it) }
                        json.put("direction", "in")
                        ev.peer?.let { json.put("peer", it) }
                        json.put("state", "active")
                    } else {
                        val pending = CallCorrelation.takeForOutgoing(null, null)
                        if (pending?.rustCallId != null) json.put("id", pending.rustCallId) else json.put("direction", "out")
                        if (pending != null) {
                            if (pending.peer.isNotBlank()) json.put("peer", pending.peer)
                            pending.subscriptionId?.let { json.put("subscriptionId", it) }
                            pending.simSlot?.let { json.put("simSlot", it) }
                        }
                        json.put("state", "active")
                        json.put("timestampMs", pending?.createdAtMs ?: ev.timestampMs)
                    }
                    val id = NativeBridge.onCallEvent(json.toString())
                    if (id != null) monitorRustCallId = id
                }
                CallStateTracker.Kind.ENDED -> {
                    val cur = monitorRustCallId
                    if (cur != null) {
                        json.put("id", cur)
                    } else {
                        json.put("direction", ev.direction ?: "in")
                        ev.peer?.let { json.put("peer", it) }
                        if (ev.timestampMs > 0) json.put("timestampMs", ev.timestampMs)
                    }
                    json.put("state", "ended")
                    ev.durationSec?.let { json.put("durationSec", it) }
                    NativeBridge.onCallEvent(json.toString())
                    monitorRustCallId = null
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "monitor event failed: ${e.message}")
        }
    }

    private fun pollOutboundOnce() {
        val raw = NativeBridge.takeOutbound()
        val arr = try { JSONArray(raw) } catch (_: Exception) { return }
        if (arr.length() == 0) return
        val hasPermission = checkSelfPermission(android.Manifest.permission.SEND_SMS) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        for (i in 0 until arr.length()) {
            val msg = arr.getJSONObject(i)
            val id = msg.optString("id")
            val to = msg.optString("peer")
            val body = msg.optString("body")
            val subIdFromRust = msg.optInt("subscription_id", -1)
            val slotFromRust = if (msg.has("sim_slot")) msg.optInt("sim_slot", -1) else -1
            if (id.isEmpty()) continue
            if (!hasPermission) {
                NativeBridge.reportOutbound(id, "failed", 1, "SEND_SMS permission not granted")
                continue
            }
            NativeBridge.reportOutbound(id, "sending", 0, "")
            acquireWakeLockBriefly()
            val subId = resolveSubscriptionId(subIdFromRust, slotFromRust)
            val parts = SmsHelper.divide(body).size.coerceAtLeast(1)
            pendingSends[id] = PendingSend(expectedParts = parts)
            try {
                SmsHelper.send(this, id, to, body, subId, parts)
            } catch (e: Exception) {
                pendingSends.remove(id)
                NativeBridge.reportOutbound(id, "failed", 1, "SmsManager error: ${e.message}")
            }
        }
    }

    private fun resolveSubscriptionId(rustSubId: Int, rustSlot: Int): Int {
        if (rustSubId > 0) return rustSubId
        val sims = SimInfoProvider.collect(this)
        if (rustSlot >= 0) {
            sims.firstOrNull { it.slot == rustSlot }?.let { return it.subscriptionId }
        }
        sims.firstOrNull()?.let { return it.subscriptionId }
        return try {
            SubscriptionManager.getDefaultSmsSubscriptionId()
        } catch (_: Exception) {
            -1
        }
    }

    private fun acquireWakeLockBriefly() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(POWER_SERVICE) as PowerManager
                @Suppress("DEPRECATION")
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "smsgateway:busy")
                wakeLock?.setReferenceCounted(false)
            }
            wakeLock?.acquire(30_000)
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------- sent/delivered PI

    private fun registerSentDeliveredReceiver() {
        if (sentDeliveredReceiver != null) return
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val id = intent?.getStringExtra(SmsHelper.EXTRA_MSG_ID) ?: return
                val kind = intent.action ?: return
                val code = resultCode
                val pending = pendingSends[id] ?: return
                if (kind == SmsHelper.ACTION_SENT) {
                    if (code == android.app.Activity.RESULT_OK) {
                        pending.sentOkParts++
                        if (pending.sentOkParts >= pending.expectedParts && pending.sentFailureCode == null) {
                            NativeBridge.reportOutbound(id, "sent", -1, "")
                        }
                    } else if (pending.sentFailureCode == null) {
                        pending.sentFailureCode = code
                        NativeBridge.reportOutbound(id, "failed", code, SmsHelper.describeResultCode(code))
                    }
                } else if (kind == SmsHelper.ACTION_DELIVERED) {
                    if (code == android.app.Activity.RESULT_OK) {
                        pending.deliveredOkParts++
                        if (pending.deliveredOkParts >= pending.expectedParts && !pending.deliveredFailureSeen) {
                            NativeBridge.reportOutbound(id, "delivered", -1, "")
                            pendingSends.remove(id)
                        }
                    } else if (!pending.deliveredFailureSeen) {
                        // Delivery-report failure is ambiguous on Android
                        // (it can mean no report, not necessarily undelivered);
                        // Rust keeps the "sent" state and records the code.
                        pending.deliveredFailureSeen = true
                        NativeBridge.reportOutbound(id, "delivered", code, "")
                        pendingSends.remove(id)
                    }
                }
            }
        }
        val filter = IntentFilter().apply {
            addAction(SmsHelper.ACTION_SENT)
            addAction(SmsHelper.ACTION_DELIVERED)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(receiver, filter)
            }
            sentDeliveredReceiver = receiver
        } catch (e: Exception) {
            Log.e(TAG, "failed to register sent/delivered receiver: ${e.message}")
        }
    }

    // ------------------------------------------------------- network cb

    private fun registerNetworkCallback() {
        if (networkCallback != null) return
        val cm = getSystemService(CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        callbackThread = HandlerThread("smsgateway-netcb").also { it.start() }
        val handler = Handler(callbackThread!!.looper)
        callbackHandler = handler
        var pendingRefresh: Runnable? = null
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) = scheduleRefresh()
            override fun onLost(network: Network) = scheduleRefresh()
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = scheduleRefresh()
            override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) = scheduleRefresh()

            private fun scheduleRefresh() {
                val r = Runnable { refreshInterfacesAndSims() }
                pendingRefresh?.let { handler.removeCallbacks(it) }
                pendingRefresh = r
                handler.postDelayed(r, 700) // debounce bursts (VPN up/down flaps)
            }
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
            .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
            .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
            .build()
        try {
            cm.registerNetworkCallback(request, cb, handler)
            networkCallback = cb
        } catch (e: Exception) {
            Log.w(TAG, "network callback registration failed: ${e.message}")
        }
    }

    private fun refreshInterfacesAndSims() {
        if (!nativeStarted) return
        val ifaces = NetworkInfoProvider.collect(this)
        NativeBridge.setInterfaces(NetworkInfoProvider.toJsonArray(ifaces))
        val sims = SimInfoProvider.collect(this)
        NativeBridge.setSims(SimInfoProvider.toJsonArray(sims))
        PhoneStateReporter.push(this)
        refreshMulticastLock(ifaces.any { it.discoveryEnabled })
        mainHandler.post { startForegroundWithNotification(ifacesText(ifaces)) }
        Log.i(TAG, "network/SIM refresh pushed to Rust core")
    }

    private fun refreshMulticastLock(wanted: Boolean) {
        try {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager ?: return
            if (wanted) {
                if (multicastLock == null) {
                    @Suppress("DEPRECATION")
                    multicastLock = wifi.createMulticastLock("smsgateway-mdns").apply { setReferenceCounted(false) }
                }
                if (multicastLock?.isHeld != true) multicastLock?.acquire()
            } else if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "multicast lock: ${e.message}")
        }
    }

    // ------------------------------------------------------ notification

    private fun createNotificationChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            val channel = NotificationChannel(
                CHANNEL_ID, "SMS Gateway status", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "Shows that the local SMS gateway is running" }
            nm.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithNotification(text: String) {
        val notif = buildNotification(text)
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, notif)
            }
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed: ${e.message}")
        }
        // Keep the visible text fresh on later calls too.
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, notif)
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getBroadcast(
            this, 1,
            Intent(this, StopActionReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentTitle("SMS Gateway (Local)")
            .setContentText(text)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(android.R.drawable.ic_delete, "Stop", stopIntent).build())
            .build()
    }

    private fun initialStatusText(): String = "Starting local gateway…"

    private fun currentStatusText(): String {
        return try {
            val st = JSONObject(NativeBridge.statusJson())
            val listeners = st.optJSONArray("listeners")
            val n = listeners?.length() ?: 0
            if (n == 0) "Running — no network interface enabled. Open the app to pick interfaces."
            else "Listening on $n address(es) — fully local, no cloud"
        } catch (_: Exception) {
            "SMS gateway running"
        }
    }

    private fun ifacesText(ifaces: List<NetworkInfoProvider.Iface>): String {
        val enabled = ifaces.filter { it.apiEnabled && it.isActive }
        return if (enabled.isEmpty()) "Running — no interface enabled"
        else "Listening on ${enabled.size} interface(s) — fully local, no cloud"
    }

    companion object {
        private const val TAG = "GatewayService"
        const val CHANNEL_ID = "smsgateway_status"
        const val NOTIF_ID = 1001
        const val ACTION_STOP = "net.localgateway.action.STOP_GATEWAY"

        fun start(ctx: Context) {
            val intent = Intent(ctx, GatewayService::class.java)
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(intent)
            } else {
                ctx.startService(intent)
            }
            // Remember the user wants the service up (boot receiver reads this).
            CredentialStore(ctx).updateSettings { it.copy(serviceWanted = true) }
        }

        fun stop(ctx: Context) {
            CredentialStore(ctx).updateSettings { it.copy(serviceWanted = false) }
            ctx.stopService(Intent(ctx, GatewayService::class.java))
        }
    }
}

/** Notification "Stop" action (the only exported entry point of the service). */
class StopActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == GatewayService.ACTION_STOP) {
            GatewayService.stop(context)
        }
    }
}

/** Sends SMS through [SmsManager] with per-part sent/delivered intents. */
object SmsHelper {
    const val ACTION_SENT = "net.localgateway.SMS_SENT"
    const val ACTION_DELIVERED = "net.localgateway.SMS_DELIVERED"
    const val EXTRA_MSG_ID = "msg_id"
    const val EXTRA_PART = "part"

    /** Divide using the default SmsManager's encoding rules (part counting). */
    fun divide(body: String): ArrayList<String> {
        return try {
            SmsManager.getDefault().divideMessage(body)
        } catch (_: Exception) {
            arrayListOf(body)
        }
    }

    private fun smsManagerFor(ctx: Context, subscriptionId: Int): SmsManager {
        // getSmsManagerForSubscriptionId is deprecated in favour of
        // SubscriptionManager#getSmsManager (hidden API), but remains the
        // only public per-subscription factory — use it for dual-SIM.
        @Suppress("DEPRECATION")
        return if (subscriptionId > 0) SmsManager.getSmsManagerForSubscriptionId(subscriptionId)
        else SmsManager.getDefault()
    }

    /**
     * Queue [body] to [to] via the given subscription (dual-SIM aware).
     * [expectedParts] is unused for sending itself (SmsManager divides);
     * part results come back through PendingIntents to GatewayService.
     */
    fun send(ctx: Context, msgId: String, to: String, body: String, subscriptionId: Int, expectedParts: Int) {
        val manager = smsManagerFor(ctx, subscriptionId)
        val parts = manager.divideMessage(body)
        val count = parts.size
        val sentIntents = ArrayList<PendingIntent>(count)
        val deliveredIntents = ArrayList<PendingIntent>(count)
        // Results are delivered to GatewayService's dynamically registered
        // receiver (registered for ACTION_SENT / ACTION_DELIVERED in-process).
        for (part in 0 until count) {
            val reqCode = (msgId.hashCode() and 0x3FFFFFFF) * 4 + part
            val sentPi = PendingIntent.getBroadcast(
                ctx, reqCode * 2,
                Intent(ACTION_SENT).apply {
                    setPackage(ctx.packageName)
                    putExtra(EXTRA_MSG_ID, msgId)
                    putExtra(EXTRA_PART, part)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val deliveredPi = PendingIntent.getBroadcast(
                ctx, reqCode * 2 + 1,
                Intent(ACTION_DELIVERED).apply {
                    setPackage(ctx.packageName)
                    putExtra(EXTRA_MSG_ID, msgId)
                    putExtra(EXTRA_PART, part)
                },
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            sentIntents.add(sentPi)
            deliveredIntents.add(deliveredPi)
        }
        manager.sendMultipartTextMessage(to, null, parts, sentIntents, deliveredIntents)
    }

    fun describeResultCode(code: Int): String = when (code) {
        SmsManager.RESULT_ERROR_GENERIC_FAILURE -> "RESULT_ERROR_GENERIC_FAILURE"
        SmsManager.RESULT_ERROR_RADIO_OFF -> "RESULT_ERROR_RADIO_OFF"
        SmsManager.RESULT_ERROR_NULL_PDU -> "RESULT_ERROR_NULL_PDU"
        SmsManager.RESULT_ERROR_NO_SERVICE -> "RESULT_ERROR_NO_SERVICE"
        SmsManager.RESULT_ERROR_LIMIT_EXCEEDED -> "RESULT_ERROR_LIMIT_EXCEEDED"
        6 -> "RESULT_ERROR_FD_LIMIT_EXCEEDED" // hidden constant on API 34
        else -> "SmsManager result $code"
    }
}
