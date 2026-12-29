package net.localgateway

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * Enumerates network interfaces for the per-interface API/discovery toggles.
 *
 * Sources: [NetworkInterface] (addresses) cross-checked with
 * [ConnectivityManager] (transports, VPN-ness). VPN interfaces (Tailscale,
 * ZeroTier, ProtonVPN, ...) appear here like any other interface, but are
 * default-disabled for API access and must be opted into by the user —
 * VPN routing on Android can hairpin unpredictably (see docs/NETWORKING.md).
 *
 * Default policy (overridden by saved user toggles):
 *  - loopback: API on, discovery off
 *  - Wi-Fi / Ethernet with a private address: API on, discovery on
 *  - Wi-Fi / Ethernet with only a public address: API off (warned in UI)
 *  - VPN: API off, discovery off (user opt-in; unicast discovery then works)
 *  - cellular: API off, discovery off (carrier NAT / public exposure risk)
 */
object NetworkInfoProvider {

    data class Iface(
        val name: String,
        val kind: String, // wifi|ethernet|vpn|cellular|loopback|other
        val addresses: List<String>,
        val isActive: Boolean,
        val isVpn: Boolean,
        var apiEnabled: Boolean,
        var discoveryEnabled: Boolean,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("name", name)
            .put("kind", kind)
            .put("addresses", JSONArray(addresses))
            .put("is_active", isActive)
            .put("is_vpn", isVpn)
            .put("api_enabled", apiEnabled)
            .put("discovery_enabled", discoveryEnabled)
    }

    private const val TAG = "NetworkInfoProvider"

    fun collect(context: Context): List<Iface> {
        return try {
            collectUnsafe(context)
        } catch (t: Throwable) {
            // Interface enumeration must never crash the UI or the service.
            android.util.Log.w(TAG, "interface enumeration failed; using loopback fallback", t)
            val saved = try { CredentialStore(context).ifacePrefs()["lo"] } catch (_: Throwable) { null }
            listOf(
                Iface("lo", "loopback", listOf("127.0.0.1"), true, false,
                    saved?.first ?: true, saved?.second ?: false)
            )
        }
    }

    private fun collectUnsafe(context: Context): List<Iface> {
        val ctx = context.applicationContext
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

        // Map interface name -> (isVpn, transports) from live networks.
        val vpnIfaces = mutableSetOf<String>()
        val transportKind = mutableMapOf<String, String>()
        var internetReachableIface = false
        try {
            cm?.allNetworks?.forEach { network ->
                val caps = cm.getNetworkCapabilities(network) ?: return@forEach
                val lp = cm.getLinkProperties(network) ?: return@forEach
                val ifaceName = lp.interfaceName ?: return@forEach
                if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) vpnIfaces.add(ifaceName)
                if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
                    internetReachableIface = true
                }
                val kind = when {
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                    else -> null
                }
                if (kind != null && !transportKind.containsKey(ifaceName)) {
                    transportKind[ifaceName] = kind
                }
            }
        } catch (_: SecurityException) {
            // ACCESS_NETWORK_STATE not granted yet (first-run UI): fall back
            // to interface-name heuristics below.
        }
        @Suppress("UNUSED_VARIABLE") val unusedInternetFlag = internetReachableIface

        val prefs = CredentialStore(ctx).ifacePrefs()
        val result = mutableListOf<Iface>()

        val enumerations: List<NetworkInterface> = try {
            val e = NetworkInterface.getNetworkInterfaces()
            val list = mutableListOf<NetworkInterface>()
            while (e != null && e.hasMoreElements()) {
                list.add(e.nextElement())
            }
            list
        } catch (_: Exception) {
            emptyList()
        }

        for (ni in enumerations) {
            val name = try { ni.name } catch (_: Throwable) { null } ?: continue
            val isLoopback = try { ni.isLoopback } catch (_: Throwable) { false }
            val up = try { ni.isUp } catch (_: Throwable) { false }
            if (!up && !isLoopback) continue

            val addrs = mutableListOf<String>()
            try {
                ni.interfaceAddresses.forEach { ia ->
                    val addr = ia.address ?: return@forEach
                    when (addr) {
                        is Inet4Address -> addrs.add(addr.hostAddress ?: return@forEach)
                        is Inet6Address -> {
                            // Skip link-local (needs a zone id to bind) — mDNS/
                            // unicast discovery covers link-local peers anyway.
                            if (addr.isLinkLocalAddress) return@forEach
                            addrs.add(addr.hostAddress?.substringBefore('%') ?: return@forEach)
                        }
                        else -> {}
                    }
                }
            } catch (_: Exception) {
                continue
            }
            if (addrs.isEmpty()) continue

            val heuristicVpn = name.startsWith("tun") || name.startsWith("ppp") ||
                name.startsWith("ipsec") || name.contains("tailscale") || name.contains("zt")
            val isVpn = vpnIfaces.contains(name) || heuristicVpn
            val kind = when {
                isLoopback -> "loopback"
                isVpn -> "vpn"
                transportKind[name] != null -> transportKind[name]!!
                name.startsWith("wlan") || name.startsWith("wifi") -> "wifi"
                name.startsWith("eth") -> "ethernet"
                name.startsWith("rmnet") || name.startsWith("ccmni") ||
                    name.startsWith("pdp") || name.startsWith("wwan") -> "cellular"
                else -> "other"
            }
            val (defApi, defDiscovery) = defaultToggles(kind, addrs)
            val saved = prefs[name]
            result.add(
                Iface(
                    name = name,
                    kind = kind,
                    addresses = addrs,
                    isActive = up || isLoopback,
                    isVpn = isVpn,
                    apiEnabled = saved?.first ?: defApi,
                    discoveryEnabled = saved?.second ?: defDiscovery,
                )
            )
        }

        // Ensure loopback is present even on odd ROMs (useful for adb forward).
        if (result.none { it.kind == "loopback" }) {
            val saved = prefs["lo"]
            result.add(
                Iface("lo", "loopback", listOf("127.0.0.1"), true, false,
                    saved?.first ?: true, saved?.second ?: false)
            )
        }
        return result.sortedBy { it.name }
    }

    fun toJsonArray(ifaces: List<Iface>): String {
        val arr = JSONArray()
        ifaces.forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    /** RFC1918 / ULA / CGNAT(100.64/10, e.g. Tailscale) / loopback. */
    fun isPrivateOrLocal(ip: String): Boolean {
        return try {
            val a = java.net.InetAddress.getByName(ip)
            when (a) {
                is Inet4Address -> {
                    // Bytes are signed in Kotlin/Java: mask to unsigned first.
                    val o = a.address.map { it.toInt() and 0xFF }
                    (o[0] == 10) ||
                        (o[0] == 192 && o[1] == 168) ||
                        (o[0] == 172 && (o[1] and 0xF0) == 16) ||
                        (o[0] == 100 && (o[1] and 0xC0) == 64) ||
                        (o[0] == 127) ||
                        (o[0] == 169 && o[1] == 254)
                }
                is Inet6Address -> a.isSiteLocalAddress || a.isLoopbackAddress
                else -> false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun defaultToggles(kind: String, addrs: List<String>): Pair<Boolean, Boolean> = when (kind) {
        "loopback" -> true to false
        "vpn" -> false to false          // opt-in (Tailscale/ZeroTier/etc.)
        "cellular" -> false to false     // never expose on a carrier/public IP by default
        "wifi", "ethernet" -> {
            val hasPrivate = addrs.any { isPrivateOrLocal(it) }
            if (hasPrivate) true to true else false to false
        }
        else -> (addrs.any { isPrivateOrLocal(it) }) to false
    }
}

/** SIM information for dual-SIM selection (slot index -> subscription id). */
object SimInfoProvider {

    data class Sim(
        val slot: Int,
        val subscriptionId: Int,
        val carrier: String,
        val state: String,
        val phoneNumber: String? = null,
    ) {
        fun toJson(): JSONObject = JSONObject()
            .put("slot", slot)
            .put("subscription_id", subscriptionId)
            .put("carrier", carrier)
            .put("state", state)
            .apply { phoneNumber?.let { put("phone_number", it) } }
    }

    fun collect(context: Context): List<Sim> {
        if (android.content.pm.PackageManager.PERMISSION_GRANTED !=
            context.checkSelfPermission(android.Manifest.permission.READ_PHONE_STATE)
        ) {
            return emptyList()
        }
        val out = mutableListOf<Sim>()
        try {
            val sm = context.getSystemService(Context.TELEPHONY_SUBSCRIPTION_SERVICE)
                as? android.telephony.SubscriptionManager ?: return emptyList()
            @Suppress("MissingPermission")
            val subs = sm.activeSubscriptionInfoList.orEmpty()
            for ((idx, info) in subs.withIndex()) {
                val slot = if (android.os.Build.VERSION.SDK_INT >= 28) {
                    try { info.simSlotIndex } catch (_: Exception) { idx }
                } else idx
                val carrier = try {
                    info.carrierName?.toString().orEmpty()
                } catch (_: Exception) {
                    ""
                }
                out.add(
                    Sim(
                        slot = slot,
                        subscriptionId = info.subscriptionId,
                        carrier = carrier,
                        state = "ready",
                    )
                )
            }
        } catch (_: Exception) {
            // Permission revoked mid-flight etc. — UI surfaces "unknown SIMs".
        }
        return out.sortedBy { it.slot }
    }

    fun toJsonArray(sims: List<Sim>): String {
        val arr = JSONArray()
        sims.forEach { arr.put(it.toJson()) }
        return arr.toString()
    }

    /** slot index for a subscription id (-1 if unknown). */
    fun slotForSubscription(context: Context, subscriptionId: Int): Int {
        return collect(context).firstOrNull { it.subscriptionId == subscriptionId }?.slot ?: -1
    }
}
