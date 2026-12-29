# Security model

## Principles

1. **Local only.** There is no server-side component to compromise, no
   account system, and no code path that sends SMS content, call data or
   credentials anywhere except (a) the telephony network via Android and
   (b) your own authenticated clients on interfaces you enabled.
2. **Visible exposure.** Every listening socket is listed in the app and in
   `GET /api/v1/status`. Disabled interface = no listener, no discovery.
3. **Authenticated by default.** Every endpoint except the minimal public
   health check requires HTTP Basic (username+password) or a Bearer token.
4. **No plaintext secrets at rest on the phone.** Credentials are AES-256-GCM
   encrypted (`AndroidKeyStore`, alias `smsgateway_master_v1`) in the app's
   private prefs; `android:allowBackup="false"`. The Rust core holds them in
   memory only and logs never contain credential values. On the desktop host
   binary only salted SHA-256 hashes are persisted (`creds.json`, mode 0600).

## Credentials

Generated on first run with a CSPRNG (`SecureRandom` / Rust `rand` OsRng):
random username (`user-…`), 24-char password, 256-bit hex token. Regenerating
in the app replaces them instantly (in-memory in Rust + encrypted at rest).
Legacy/old values stop working immediately.

Authentication checks are constant-time and failures are audit-logged with
source IP (never the presented secret). The per-IP token-bucket rate limiter
(default 300/min) applies before auth.

## TLS

HTTPS with a **locally generated self-signed certificate** (rcgen, stored in
the app-private `tls/` dir, key mode 0600). SANs are the bound addresses +
`localhost` + `<device>.local`. The SHA-256 fingerprint is shown in the app
and returned by `GET /api/v1/status`:

- Bootstrap: `GET /api/v1/tls-cert` (authenticated) returns the PEM.
- Pin the fingerprint in serious setups; the Python client defaults to an
  unverified context for convenience on trusted LANs — pass your own CA/cert
  for anything else. Threat model note: without pinning, an active LAN
  attacker could MITM your first connection. On untrusted Wi-Fi, pin.

If you disable TLS in the app, the API is plain HTTP — only do that on
interfaces/networks you fully trust (loopback/adb forwarding is fine).

## What is logged

- Every authentication failure, API request (method + path + peer IP + actor,
  **no body**), send request (destination, SIM slot, length — no body),
  call request/control (call id, action — no audio, ever), call lifecycle
  events (call id, direction, remote number, state), interface change,
  credential rotation, network/bind errors.
- Structured JSON log (`gateway.log`, in-memory tail in the app) plus the
  events store (`events.jsonl`). SMS bodies are **not** included unless you
  explicitly enable "Log SMS bodies" in the app (default off); even then,
  audit entries cap previews at 160 chars.
- Messages and call records themselves are stored (that is the point of the
  gateway) in the app-private `messages.json` (capped at 10 000 entries) and
  `calls.json` (capped at 5 000 entries; oldest terminal calls dropped first),
  with `call_commands.json` holding the last 500 control commands. All stay
  in the app's private data directory (`allowBackup=false`).

## Exposure defaults

| Interface kind | API default | Discovery default |
|---|---|---|
| Loopback | on | off |
| Wi-Fi/Ethernet + private IP | on | on |
| Wi-Fi/Ethernet + only public IP | **off** (+ UI warning) | off |
| VPN (Tailscale/ZeroTier/…) | off (opt-in) | off (opt-in) |
| Cellular | off (opt-in) | off |

## Discovery safety

mDNS and UDP discovery advertisements contain only: device name, service
type (`_smsgateway._tcp`), port, scheme, API version, interface addresses.
Never credentials, tokens, phone numbers, or SMS content.

## Known limitations (honest list)

- Self-signed TLS needs pinning for MITM resistance (see above).
- HTTP/1.1 `Connection: close` per request — fine for clients, no keep-alive
  pipelining. SSE is supported for live events.
- The API has no per-client scoping: the single credential set is the whole
  trust boundary. Anyone with the password/token can read and send SMS.
  Rotate credentials if a client is lost.
- Inbound multi-part (concatenated) SMS is reassembled by grouping the parts
  of one broadcast by sender + timestamp (Android's public API does not expose
  the reassembly reference count). Outbound concatenation is handled by
  `SmsManager`; delivery reports reflect the last part.
- **SMS history import (`READ_SMS`, default on):** to return messages received
  while the gateway was off or the phone was off, the service reads Android's
  local `Telephony.Sms.Inbox` provider (newest 500 on first sync, then new
  rows incrementally into the app-private message store) and sends them only
  to the in-process Rust core. Already-captured SMS are deduplicated by
  sender + body + timestamp. Disable *Settings → Messages → Import SMS
  history* to stop importing; without `READ_SMS` the gateway still receives
  and sends live SMS.
- **Call features & permissions (all optional):**
  - `CALL_PHONE` places calls via `TelecomManager.placeCall`; `ANSWER_PHONE_CALLS`
    allows best-effort answer/reject/end without the default-dialer role;
    `READ_PHONE_STATE` receives call-state callbacks; `READ_CALL_LOG` gives
    caller ID while ringing and enables call history import (same local-only
    pattern as SMS: newest 300 rows first, then incremental, deduplicated by
    provider id and merged with live-captured calls, stored in `calls.json`;
    disable *Settings → Calls → Import call history* to stop it). Without any
    of these the SMS gateway keeps working; call requests fail with explicit
    reasons.
  - **Default-dialer role is user-initiated and optional.** Only when the user
    taps *Settings → Calls → Set as default dialer* and confirms the system
    prompt does Android bind the app's `InCallService` (`CallService`) and
    route dial-pad intents to `DialerActivity`. The app never asks for the
    role on launch, never starts `CallService` itself, and the gateway works
    without the role. Removing the role unbinds the service.
  - **No call audio is captured, recorded or streamed.** The app does not
    request `CAPTURE_AUDIO_OUTPUT` (system/privileged only) or any audio
    permission; cellular call audio stays on the phone's normal telephony
    audio path. `mute`/`route` only call the Telecom `InCallService` APIs that
    control the phone's own call audio path.
  - **Abuse limits:** API-originated calls reject MMI/service codes (`*`, `#`),
    validate the destination and SIM slot like SMS, and reject common
    emergency numbers in the core plus `TelephonyManager.isEmergencyNumber`
    on-device. User dialing from the app's dial pad is not filtered because a
    default dialer must always be able to place emergency calls.
