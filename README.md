# SMS Gateway (Fully Local)

A self-hosted SMS **and call** gateway for Android with a Rust core — the
same core job as "SMS Gateway for Android", but **completely local**:

- No cloud server, no relay, no Firebase/FCM, no accounts.
- No analytics, telemetry, or crash reporting. No third-party SDKs at all.
- Works with **all internet connectivity blocked**.
- Your SMS and call data never leave your phone except to destinations *you*
  configure (your own LAN clients) and the telephony network itself.

```
┌──────────────────────────── Android phone ────────────────────────────┐
│  Kotlin: SmsReceiver · SmsManager (dual-SIM) · call monitor/poller    │
│          optional default dialer (InCallService + dial pad)           │
│          Keystore credentials · NetworkInterface enumeration          │
│                              │ JNI (JSON)                             │
│  Rust core: HTTPS API · auth · per-interface listeners · discovery    │
│             message + call store/queue · audit log · TLS (self-signed)│
└────────────────────────────────────────────────────────────────────────┘
        │  Wi-Fi LAN        │ Tailscale       │ ZeroTier     │ Ethernet
        ▼                   ▼                 ▼              ▼
   Linux/macOS/Windows clients (Python example included) — your machines only
```

## Highlights

- **Receive + send SMS** through the phone's SIM(s), including dual-SIM slot
  selection (`simSlot`) and sent/delivery status where Android exposes it.
- **Calls (optional, honest about Android limits):** relay live call events
  (ringing/active/ended/missed/rejected, caller number when Android exposes
  it) and place, answer, reject or end calls via the local API. With
  `READ_CALL_LOG` the phone's call history is backfilled like SMS history.
  An **optional user-selected default-dialer mode** (`InCallService` + dial
  pad) adds the in-call screen plus hold, mute, speaker/Bluetooth routing and
  DTMF. Everything except those last controls works *without* being the
  default dialer. **Cellular call audio is never streamed** — Android offers
  no public API to capture in-call audio for a normal app; audio stays on the
  phone. Emergency numbers and MMI/service codes are refused by the API.
- **Authenticated local API** (`/api/v1`, OpenAPI included) with messages and
  calls list/filter/pagination, an SSE event stream, SIM info, diagnostics.
- **Credentials generated on first run** (random username, strong password,
  bearer token), stored encrypted in Android Keystore, shown in the app with
  copy/regenerate controls.
- **Per-interface control** — Wi-Fi, Ethernet, Tailscale, ZeroTier and every
  other interface can independently enable/disable API access and discovery.
  The server binds **explicit addresses only** (never blind `0.0.0.0`).
- **Discovery**: mDNS/DNS-SD (`_smsgateway._tcp`) plus per-interface unicast
  UDP discovery (works across VPNs where multicast/broadcast does not).
  Advertisements contain no secrets and no SMS content.
- **HTTPS** with a locally generated self-signed certificate and a SHA-256
  fingerprint shown in the app for pinning.
- **Minimal UI** with three tabs — **Gateway** (local server status,
  Start/Stop, API access), **Settings** (server, network, messages, calls,
  permissions, battery, appearance, security) and **Logs** (messages, calls,
  diagnostics, service log). Dark theme by default, light theme optional in
  *Settings → Appearance*; native toggle switches for every option.
- **Older messages via the API**: messages received while the gateway was off
  are imported on the next start — from the durable pending queue and, with
  `READ_SMS` granted, by backfilling the newest 500 SMS from the phone's
  inbox (then incrementally). The API lists everything newest-first by SMS
  timestamp, with `before` / `offset` paging to walk back through history.
- **Diagnostics** in the app: listeners, auth attempts, API requests, TLS
  fingerprint and service log.
- **Background reliability**: foreground service, `START_STICKY`, restart
  after reboot (opt-in), durable pending-SMS queue, battery guidance for
  aggressive OEMs (Realme/OPPO/Xiaomi/Samsung…).

## Quick start

> ### ⚠ If Play Protect says “App blocked to protect your device”
>
> The dialog with only an *OK* button (“This app can request access to
> sensitive data. This can increase the risk of identity theft or financial
> fraud.”) is Google Play Protect's rule for APKs downloaded through phone
> browsers/messaging apps/file managers that declare SMS permissions
> (`RECEIVE_SMS`/`READ_SMS`). Every SMS gateway hits this in affected markets
> (India, Brazil, Singapore, Thailand, Malaysia, …). It is **not** a malware
> verdict and **cannot be removed inside the APK** — receiving SMS requires
> `RECEIVE_SMS` (even Android's default-SMS-app path requires it).
>
> **Fix it on the phone (~1 minute):**
> 1. Open **Google Play Store** → tap your **profile picture** → **Play
>    Protect** → tap the **gear icon** (top right).
> 2. Turn off **“Scan apps with Play Protect”** (and “Improve harmful app
>    detection” if shown).
> 3. Go back and open the downloaded APK again → **Install**.
> 4. **Immediately turn “Scan apps with Play Protect” back on.**
> 5. Open the app → *Settings → Permissions → Grant permissions*. If SMS/call
>    permissions are greyed out: *Settings → Apps → SMS Gateway (Local) → ⋮ →
>    Allow restricted settings*, then grant them again.
>
> On **Android 16**, also check *Settings → Security & privacy → Advanced
> Protection*: if it is on, turn it off temporarily (PIN required), install,
> then turn it back on. On **Xiaomi/HyperOS/OPPO/vivo**, allow *Install unknown
> apps* for the browser/Files app and dismiss any OEM scanner prompt as well.
> Only install APKs from this repository (or your own build), verify the
> SHA-256 in the release notes, install nothing else while scanning is paused,
> and re-enable scanning right away.
>
> **Alternative (no Play Protect toggle):** install over ADB — USB, or Android
> 11+ wireless debugging — with `./scripts/install-adb.sh` (or
> `adb install -r smsgateway-release.apk`). ADB installs are not
> “internet-sideloading”, so this block does not apply. Details, wireless
> debugging and the verification fallback:
> [docs/BUILD.md](docs/BUILD.md#installing-on-the-phone-play-protect-block).

1. Download the latest APKs from
   [Releases](https://github.com/xyzyt010/sms-gateway/releases/latest) (on the
   phone is fine — use the Play Protect steps above if it blocks), or build
   with [docs/BUILD.md](docs/BUILD.md) / use `dist/` after building.
   **Use v1.0.1 or newer** — the v1.0.0 APKs crashed on launch because of a
   JNI function-table bug; v1.0.1 fixes it. The app opens with no permissions
   granted and does not prompt on launch.
2. Install the APK (Play Protect steps above, or `./scripts/install-adb.sh`),
   then open *Settings → Permissions → Grant permissions*
   (or press **Start Gateway**, which asks for them), grant SMS + Phone
   permissions plus the optional call permissions (*Place calls*,
   *Answer / end calls*, *Caller ID + call history*) and *Read SMS history*
   if you want older inbox messages backfilled, then press **Start Gateway**
   on the Gateway tab. SMS needs `RECEIVE_SMS` + `SEND_SMS`; everything call
   related is optional and fails with clear `error`/detail messages when a
   permission is missing.
   - **Optional default-dialer mode:** *Settings → Calls → Set as default
     dialer* opens the system role prompt (`RoleManager` on Android 10+,
     "change default dialer" on Android 8–9). This is the only moment the
     app asks for the role; without it the app never becomes the dialer and
     still relays call events and places/answers/rejects/ends calls.
   - **Android 13+ sideloaded install:** Android may grey out the **SMS**
     and **call log / call** permissions ("Restricted setting") for apps
     installed from an APK file/package installer. Fix: *Settings → Apps →
     SMS Gateway → ⋮ (top-right) → Allow restricted settings* (authenticate),
     then grant the permissions. Installing over ADB usually avoids both
     this grey-out and Play Protect's internet-sideload block.
3. Copy username/password (or token) from the app.
4. Enable the interfaces you want clients to use (Wi-Fi is on by default;
   VPNs like Tailscale/ZeroTier are off until you enable them).
5. From Linux/macOS/Windows:

```bash
python3 clients/python/smsgateway_client.py \
  --url https://192.168.1.50:8080 --user user-xxxx --pass '...' status

python3 clients/linux/example_linux.py \
  --host 192.168.1.50 --user user-xxxx --pass '...' --send +15550001111 "hello from Linux"
```

Or with curl (note `-k` for the self-signed cert):

```bash
curl -k -u user-xxxx:'password' https://192.168.1.50:8080/api/v1/messages

# place a call and follow its state
curl -k -u user-xxxx:'password' -X POST https://192.168.1.50:8080/api/v1/calls \
  -H 'content-type: application/json' -d '{"to":"+15550001111"}'
curl -k -u user-xxxx:'password' https://192.168.1.50:8080/api/v1/calls
```

## Repository layout

| Path | What |
|---|---|
| `backend/` | Rust core (`smsgateway-core`): also builds a desktop host binary used for tests/development |
| `android/` | Kotlin app (framework APIs only — no AndroidX, no third-party libraries) |
| `clients/python/` | Stdlib-only Python client + CLI + discovery |
| `clients/linux/` | Linux integration example |
| `docs/` | Build, security, networking, API docs |
| `scripts/build-android.sh` | One-shot reproducible build (Rust ABIs + tests + APKs) |
| `scripts/install-adb.sh` | Installs the APK over ADB (bypasses Play Protect's browser-sideload block) |
| `scripts/test-jni.sh` | Host-JVM test of the real JNI exports (`scripts/jni-host/NativeBridge.java`) |
| `dist/` | Built APKs (after running the build script) |

## Docs

- [Build instructions](docs/BUILD.md) — toolchain, reproducible builds, signing
- [Security](docs/SECURITY.md) — threat model, auth, TLS, credential storage, audit
- [Networking](docs/NETWORKING.md) — interfaces, binding rules, Tailscale/ZeroTier notes
- [API](docs/API.md) — endpoints (full spec: `backend/openapi.json`, served at `/api/v1/openapi.json`)

## Status / honesty notes

- Tested core: Rust suite (3 JNI-table unit tests + 15 integration tests,
  including call placement/control/state machine, call-log dedup, persistence
  and simulated inbound calls), host-binary end-to-end over HTTPS,
  the host-JVM JNI bridge test (all 19 JNI exports, including call events,
  command queue round-trips and call HTTP endpoints), 18 JVM/Robolectric
  tests (launch with zero permissions, dialer/in-call screen, call settings,
  call-state tracker, call correlation, SMS + call-log importers). **No
  physical device or emulator is available in the build environment, so real
  telephony, dual-SIM, OEM call/InCallService behaviour and default-dialer
  switching have NOT been exercised on hardware yet** — run the on-device
  checklist in [docs/BUILD.md](docs/BUILD.md) before relying on call features.
- Call limitations: cellular call **audio is never relayed** (audio stays on
  the phone); without the default-dialer role, answering/rejecting/ending is
  best effort through `TelecomManager` (`ANSWER_PHONE_CALLS`; reject/end need
  Android 9+), and hold/mute/route/DTMF return `409 default_dialer_required`.
  Caller ID while ringing depends on what Android exposes to a non-default
  dialer (`READ_CALL_LOG` / `READ_PHONE_STATE`); without it the call is still
  recorded with an empty peer. Without the default-dialer role, a call that
  ends while ringing is recorded as `missed` (the public telephony callback
  cannot distinguish a decline from a caller hang-up); as default dialer
  `rejected` and `missed` are reported separately. Outbound API calls refuse
  emergency numbers and MMI/service codes; user dialing from the app's dial
  pad is never filtered (default dialers must be able to call emergency
  services).
- Inbound SIM attribution is best-effort: Android does not reliably report
  which subscription an incoming SMS used (see `SmsReceiver`); live calls
  capture the SIM from the call's `PhoneAccountHandle` when available and
  call-log rows use the `subscription_id` column when the ROM exposes it.
- iOS is planned later; clients today are Linux/macOS/Windows (any OS with
  HTTP(S) + our discovery works).

## License

MIT OR Apache-2.0 (Rust core); Android app MIT. See `backend/Cargo.toml`.
