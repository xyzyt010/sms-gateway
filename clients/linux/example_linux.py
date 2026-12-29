#!/usr/bin/env python3
"""Linux integration example for the fully-local SMS Gateway.

Usage:
  ./example_linux.py --host 192.168.1.50 --user user-xxxx --pass '...'
  ./example_linux.py --discover 192.168.1.50        # unicast discovery probe
  ./example_linux.py --host 100.x.x.x --token ... --listen   # Tailscale IP works too

Environment fallbacks: SMSGATEWAY_URL, SMSGATEWAY_USER, SMSGATEWAY_PASS, SMSGATEWAY_TOKEN.
"""

import argparse
import json
import os
import sys
import time

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "..", "python"))
from smsgateway_client import (  # noqa: E402
    SmsGatewayClient,
    SmsGatewayError,
    discover_unicast,
    discover_broadcast,
)


def main():
    ap = argparse.ArgumentParser(description="Local SMS Gateway — Linux example")
    ap.add_argument("--host", help="Gateway IP/hostname, e.g. 192.168.1.50 or a Tailscale 100.x address")
    ap.add_argument("--port", type=int, default=8080)
    ap.add_argument("--scheme", default="https", choices=["https", "http"])
    ap.add_argument("--user", default=os.environ.get("SMSGATEWAY_USER"))
    ap.add_argument("--pass", dest="password", default=os.environ.get("SMSGATEWAY_PASS"))
    ap.add_argument("--token", default=os.environ.get("SMSGATEWAY_TOKEN"))
    ap.add_argument("--discover", metavar="HOST", help="Unicast discovery probe against HOST, then exit")
    ap.add_argument("--broadcast", action="store_true", help="LAN broadcast discovery, then exit")
    ap.add_argument("--listen", action="store_true", help="Stream events (SSE) instead of one-shot queries")
    ap.add_argument("--send", nargs=2, metavar=("TO", "BODY"), help="Send an SMS then exit")
    ap.add_argument("--sim", type=int, help="SIM slot for --send")
    args = ap.parse_args()

    if args.discover:
        print(json.dumps(discover_unicast(args.discover), indent=2))
        return 0
    if args.broadcast:
        print(json.dumps(discover_broadcast(), indent=2))
        return 0
    if not args.host:
        ap.error("--host is required (or use --discover/--broadcast)")

    base = f"{args.scheme}://{args.host}:{args.port}"
    gw = SmsGatewayClient(base, username=args.user, password=args.password, token=args.token)
    try:
        print("health:", gw.health())
        st = gw.status()
        print("listeners:", st.get("listeners"))
        print("sims:", gw.sims().get("sims"))
        if args.send:
            to, body = args.send
            res = gw.send(to, body, sim_slot=args.sim)
            print("queued:", res)
            for _ in range(30):
                cur = gw.message_status(res["id"])
                print("status:", cur["status"])
                if cur["status"] in ("delivered", "failed"):
                    break
                time.sleep(0.5)
            return 0
        recent = gw.list_messages(limit=10)
        print(f"\nlatest {recent['total']} message(s):")
        for m in recent["messages"]:
            arrow = "IN " if m["direction"] == "in" else "OUT"
            print(f"  [{arrow}] {m['peer']:<16} {m['status']:<10} {m['body'][:70]}")
        if args.listen:
            print("\nstreaming events (Ctrl-C to stop)…")
            gw.stream_events(lambda ev: print(json.dumps(ev)[:300], flush=True))
    except SmsGatewayError as e:
        print(f"gateway error: {e}", file=sys.stderr)
        return 1
    except KeyboardInterrupt:
        pass
    return 0


if __name__ == "__main__":
    sys.exit(main())
