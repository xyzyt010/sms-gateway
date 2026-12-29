#!/usr/bin/env python3
"""Fully-local SMS Gateway client (Python standard library only).

Works against the Android app (or the desktop host binary) on your LAN,
Wi-Fi, Tailscale, ZeroTier or any private network — no internet, no account.

Examples:
    from smsgateway_client import SmsGatewayClient, discover_unicast

    gw = SmsGatewayClient("https://192.168.1.50:8080", username="user-...", password="...")
    print(gw.health())
    print(gw.send("+15550001111", "hello from Linux", sim_slot=0))
    for msg in gw.list_messages(limit=10)["messages"]:
        print(msg["timestamp_ms"], msg["peer"], msg["body"])
    gw.stream_events(lambda ev: print(ev))

TLS: the gateway uses a locally generated self-signed certificate.
Pass verify=False (default for https) and pin via fingerprint, or fetch the
cert with gw.tls_cert() and use it as `ca`. See docs/SECURITY.md.
"""

import base64
import json
import socket
import ssl
import sys
import urllib.error
import urllib.parse
import urllib.request

DISCOVERY_PORT = 53531
DISCOVERY_MAGIC = "smsgateway-discovery-v1"


class SmsGatewayError(Exception):
    def __init__(self, status, body):
        self.status = status
        self.body = body
        super().__init__(f"HTTP {status}: {body}")


class SmsGatewayClient:
    def __init__(self, base_url, username=None, password=None, token=None,
                 verify=False, timeout=15):
        self.base_url = base_url.rstrip("/")
        self.username = username
        self.password = password
        self.token = token
        self.timeout = timeout
        self._ssl_ctx = None
        if self.base_url.startswith("https") and not verify:
            self._ssl_ctx = ssl._create_unverified_context()
            # NOTE: self-signed local cert. Use tls_cert()+pinning in
            # sensitive setups; see docs/SECURITY.md.

    # -- low level ---------------------------------------------------------
    def _request(self, method, path, body=None, params=None, raw=False):
        url = self.base_url + path
        if params:
            url += "?" + urllib.parse.urlencode(params)
        data = None
        headers = {"Accept": "application/json"}
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        elif self.username is not None:
            creds = base64.b64encode(f"{self.username}:{self.password or ''}".encode()).decode()
            headers["Authorization"] = f"Basic {creds}"
        req = urllib.request.Request(url, data=data, headers=headers, method=method)
        try:
            with urllib.request.urlopen(req, timeout=self.timeout, context=self._ssl_ctx) as resp:
                payload = resp.read().decode()
                return payload if raw else json.loads(payload or "{}")
        except urllib.error.HTTPError as e:
            raise SmsGatewayError(e.code, e.read().decode(errors="replace")) from e

    # -- API ---------------------------------------------------------------
    def health(self):
        return self._request("GET", "/api/v1/health")

    def status(self):
        return self._request("GET", "/api/v1/status")

    def interfaces(self):
        return self._request("GET", "/api/v1/interfaces")

    def config(self):
        return self._request("GET", "/api/v1/config")

    def diagnostics(self):
        return self._request("GET", "/api/v1/diagnostics")

    def tls_cert(self):
        """Authenticated bootstrap: {cert_pem, fingerprint_sha256}."""
        return self._request("GET", "/api/v1/tls-cert")

    def sims(self):
        return self._request("GET", "/api/v1/sim")

    def openapi(self):
        return self._request("GET", "/api/v1/openapi.json")

    def list_messages(self, limit=None, offset=None, sender=None, direction=None,
                      status=None, sim=None, since=None, before=None):
        params = {k: v for k, v in {
            "limit": limit, "offset": offset, "sender": sender,
            "direction": direction, "status": status, "sim": sim, "since": since,
            "before": before,
        }.items() if v is not None}
        return self._request("GET", "/api/v1/messages", params=params)

    def get_message(self, msg_id):
        return self._request("GET", f"/api/v1/messages/{msg_id}")

    def message_status(self, msg_id):
        return self._request("GET", f"/api/v1/messages/{msg_id}/status")

    def mark_read(self, msg_id):
        return self._request("POST", f"/api/v1/messages/{msg_id}/read", body={})

    def send(self, to, body, sim_slot=None):
        payload = {"to": to, "body": body}
        if sim_slot is not None:
            payload["simSlot"] = sim_slot
        return self._request("POST", "/api/v1/messages/send", body=payload)

    def events(self, limit=None, offset=None, since=None, type=None):
        params = {k: v for k, v in {
            "limit": limit, "offset": offset, "since": since, "type": type,
        }.items() if v is not None}
        return self._request("GET", "/api/v1/events", params=params)

    # ---- calls (optional feature; see docs/API.md for Android limits) ----

    def list_calls(self, limit=None, offset=None, peer=None, direction=None,
                   state=None, sim=None, since=None, before=None):
        params = {k: v for k, v in {
            "limit": limit, "offset": offset, "peer": peer, "direction": direction,
            "state": state, "sim": sim, "since": since, "before": before,
        }.items() if v is not None}
        return self._request("GET", "/api/v1/calls", params=params)

    def get_call(self, call_id):
        return self._request("GET", f"/api/v1/calls/{call_id}")

    def place_call(self, to, sim_slot=None):
        """Queue an outbound call. Emergency numbers and MMI codes are refused."""
        payload = {"to": to}
        if sim_slot is not None:
            payload["simSlot"] = sim_slot
        return self._request("POST", "/api/v1/calls", body=payload)

    def _call_action(self, call_id, action, payload=None):
        return self._request("POST", f"/api/v1/calls/{call_id}/{action}", body=payload or {})

    def answer_call(self, call_id):
        return self._call_action(call_id, "answer")

    def reject_call(self, call_id):
        return self._call_action(call_id, "reject")

    def hangup_call(self, call_id):
        return self._call_action(call_id, "hangup")

    def hold_call(self, call_id):
        """Default-dialer role only (otherwise 409 default_dialer_required)."""
        return self._call_action(call_id, "hold")

    def unhold_call(self, call_id):
        return self._call_action(call_id, "unhold")

    def mute_call(self, call_id):
        return self._call_action(call_id, "mute")

    def unmute_call(self, call_id):
        return self._call_action(call_id, "unmute")

    def route_call(self, call_id, route):
        """route: earpiece | speaker | bluetooth | wired"""
        return self._call_action(call_id, "route", {"route": route})

    def dtmf_call(self, call_id, digits):
        return self._call_action(call_id, "dtmf", {"digits": digits})

    def call_commands(self, limit=None, offset=None, call_id=None):
        params = {k: v for k, v in {
            "limit": limit, "offset": offset, "callId": call_id,
        }.items() if v is not None}
        return self._request("GET", "/api/v1/calls/commands", params=params)

    def stream_events(self, on_event, max_seconds=None):
        """Subscribe to the SSE stream; calls on_event(parsed_json) per event."""
        url = self.base_url + "/api/v1/messages/stream"
        headers = {"Accept": "text/event-stream"}
        if self.token:
            headers["Authorization"] = f"Bearer {self.token}"
        elif self.username is not None:
            creds = base64.b64encode(f"{self.username}:{self.password or ''}".encode()).decode()
            headers["Authorization"] = f"Basic {creds}"
        req = urllib.request.Request(url, headers=headers, method="GET")
        import time
        start = time.time()
        with urllib.request.urlopen(req, timeout=self.timeout, context=self._ssl_ctx) as resp:
            for raw_line in resp:
                if max_seconds and time.time() - start > max_seconds:
                    break
                line = raw_line.decode(errors="replace").strip()
                if line.startswith("data:"):
                    try:
                        on_event(json.loads(line[5:].strip()))
                    except json.JSONDecodeError:
                        pass


def discover_unicast(host, port=DISCOVERY_PORT, timeout=2.0):
    """Ask one gateway (by IP/hostname, e.g. a Tailscale/ZeroTier address)
    who it is. Returns the advertisement dict or None. Carries no secrets."""
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.settimeout(timeout)
            s.sendto(json.dumps({"magic": DISCOVERY_MAGIC, "query": True}).encode(), (host, port))
            data, addr = s.recvfrom(4096)
            adv = json.loads(data.decode())
            adv["_source"] = f"{addr[0]}:{addr[1]}"
            return adv
    except (OSError, ValueError):
        return None


def discover_broadcast(port=DISCOVERY_PORT, timeout=3.0):
    """Broadcast discovery on the local LAN. Returns list of advertisements.
    Does not work across most VPNs (no subnet broadcast) — use
    discover_unicast() with the device's Tailscale/ZeroTier IP there."""
    found = []
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.setsockopt(socket.SOL_SOCKET, socket.SO_BROADCAST, 1)
            s.settimeout(timeout)
            s.sendto(json.dumps({"magic": DISCOVERY_MAGIC, "query": True}).encode(),
                     ("255.255.255.255", port))
            while True:
                try:
                    data, addr = s.recvfrom(4096)
                    adv = json.loads(data.decode())
                    adv["_source"] = f"{addr[0]}:{addr[1]}"
                    found.append(adv)
                except socket.timeout:
                    break
    except OSError:
        pass
    return found


def _cli(argv):
    p = __import__("argparse").ArgumentParser(description="Fully-local SMS Gateway client")
    p.add_argument("--url", required=True, help="Base URL shown in the app, e.g. https://192.168.1.50:8080")
    p.add_argument("--user")
    p.add_argument("--pass", dest="password")
    p.add_argument("--token")
    sub = p.add_subparsers(dest="cmd", required=True)
    sub.add_parser("health")
    sub.add_parser("status")
    sub.add_parser("interfaces")
    sub.add_parser("config")
    sub.add_parser("diagnostics")
    sub.add_parser("sims")
    m = sub.add_parser("messages")
    m.add_argument("--limit", type=int, default=20)
    m.add_argument("--sender")
    m.add_argument("--direction", choices=["in", "out"])
    s = sub.add_parser("send")
    s.add_argument("to")
    s.add_argument("body")
    s.add_argument("--sim", type=int)
    c = sub.add_parser("calls")
    c.add_argument("--limit", type=int, default=20)
    c.add_argument("--direction", choices=["in", "out"])
    c.add_argument("--state")
    c.add_argument("--peer")
    pc = sub.add_parser("call")
    pc.add_argument("to")
    pc.add_argument("--sim", type=int)
    ca = sub.add_parser("call-action")
    ca.add_argument("call_id")
    ca.add_argument("action", choices=["answer", "reject", "hangup", "hold", "unhold", "mute", "unmute", "route", "dtmf"])
    ca.add_argument("--route", choices=["earpiece", "speaker", "bluetooth", "wired"])
    ca.add_argument("--digits")
    sub.add_parser("call-commands")
    sub.add_parser("stream")
    d = sub.add_parser("discover")
    d.add_argument("host", nargs="?", help="Unicast target IP (default: LAN broadcast)")
    a = p.parse_args(argv)

    if a.cmd == "discover":
        if a.host:
            print(json.dumps(discover_unicast(a.host), indent=2))
        else:
            print(json.dumps(discover_broadcast(), indent=2))
        return 0

    gw = SmsGatewayClient(a.url, username=a.user, password=a.password, token=a.token)
    if a.cmd == "health":
        print(json.dumps(gw.health(), indent=2))
    elif a.cmd == "status":
        print(json.dumps(gw.status(), indent=2))
    elif a.cmd == "interfaces":
        print(json.dumps(gw.interfaces(), indent=2))
    elif a.cmd == "config":
        print(json.dumps(gw.config(), indent=2))
    elif a.cmd == "diagnostics":
        print(json.dumps(gw.diagnostics(), indent=2))
    elif a.cmd == "sims":
        print(json.dumps(gw.sims(), indent=2))
    elif a.cmd == "messages":
        print(json.dumps(gw.list_messages(limit=a.limit, sender=a.sender, direction=a.direction), indent=2))
    elif a.cmd == "send":
        print(json.dumps(gw.send(a.to, a.body, sim_slot=a.sim), indent=2))
    elif a.cmd == "calls":
        print(json.dumps(gw.list_calls(limit=a.limit, direction=a.direction, state=a.state, peer=a.peer), indent=2))
    elif a.cmd == "call":
        print(json.dumps(gw.place_call(a.to, sim_slot=a.sim), indent=2))
    elif a.cmd == "call-action":
        if a.action == "route":
            res = gw.route_call(a.call_id, a.route or "speaker")
        elif a.action == "dtmf":
            res = gw.dtmf_call(a.call_id, a.digits or "")
        else:
            res = gw._call_action(a.call_id, a.action)
        print(json.dumps(res, indent=2))
    elif a.cmd == "call-commands":
        print(json.dumps(gw.call_commands(), indent=2))
    elif a.cmd == "stream":
        gw.stream_events(lambda ev: print(json.dumps(ev), flush=True))
    return 0


if __name__ == "__main__":
    sys.exit(_cli(sys.argv[1:]))
