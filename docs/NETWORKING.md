# Networking

## Model

The gateway never binds `0.0.0.0`/`::`. For each interface that is
**active + API-enabled**, it binds one HTTP(S) listener per assigned address
at the configured port (default 8080). Interfaces are enumerated by Kotlin
(`NetworkInterface` + `ConnectivityManager`) and pushed to Rust whenever the
network changes (debounced callback); Rust then re-evaluates listeners.
Disabling an interface in the app closes its listener and stops its
discovery sockets.

## Interfaces you will see

- `wlan0` (Wi-Fi), `eth0` (Ethernet/USB), `rmnet*`/`ccmni*` (cellular),
  `lo` (loopback — handy for `adb forward tcp:8080 tcp:8080`), and VPN
  interfaces such as Tailscale's `tun0` (100.x.x.x) or ZeroTier's.
- Each row shows addresses, IPv4/IPv6, VPN badge, and independent
  **API access** / **Discovery** switches.

## Discovery (per interface)

1. **Unicast UDP** on `<interface-address>:53531` — send
   `{"magic":"smsgateway-discovery-v1","query":true}`; you get back device
   name, service, port, scheme, API version, listener addresses. This works
   over Tailscale/ZeroTier (just target the device's VPN IP) where broadcast
   and multicast do not cross. Python helper: `discover_unicast(ip)`.
2. **mDNS/DNS-SD** `_smsgateway._tcp` on 224.0.0.251:5353 — for LAN clients
   that browse services (Avahi, etc.). On Android this needs a Wi-Fi
   multicast lock (the app holds one while discovery is enabled anywhere).
   The mDNS socket joins the group per discovery-enabled interface address;
   unicast replies to queries are also sent, which helps on VPN-ish paths
   where multicast delivery is spotty. IPv6 mDNS is not implemented;
   unicast discovery covers IPv6-only paths.
3. **Manual**: just type the base URL from the app. Always works.

Discovery can be fully turned off per interface while keeping direct API
access on that interface.

## Android/VPN caveats

- VPN routing on Android can hairpin or take over all traffic depending on
  the VPN app's settings. If your Tailscale/ZeroTier client routes the LAN
  through the tunnel, bind expectations change — test from the client side
  with `discover_unicast(<vpn-ip>)` and `curl -k https://<vpn-ip>:8080/api/v1/health`.
- Some ROMs restrict binding to VPN interface addresses. If a bind fails, the
  app logs a `network_error` event and shows it in Diagnostics; the other
  interfaces keep serving.
- Cellular interfaces usually have carrier-grade NAT + a public-ish address.
  The API is off by default there; enabling it can expose the gateway to the
  internet (behind CGNAT usually unreachable, but do not rely on that).

## Ports

- API: **8080/TCP** (configurable in the app, 1024–65535).
- Unicast discovery: **53531/UDP** (fixed, per interface address).
- mDNS: **5353/UDP** multicast (only when discovery is enabled somewhere).
