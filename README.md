# SMS Gateway (Fully Local)

A self-hosted SMS gateway for Android with a Rust core — the same core job as
"SMS Gateway for Android", but **completely local**:

- No cloud server, no relay, no Firebase/FCM, no accounts.
- No analytics, telemetry, or crash reporting. No third-party SDKs at all.
- Works with **all internet connectivity blocked**.
- Your SMS never leave your phone except to destinations *you* configure
  (your own LAN clients) and the SMS network itself.

```
┌──────────────────────────── Android phone ────────────────────────────┐
│  Kotlin: SmsReceiver · SmsManager (dual-SIM) · foreground service     │
│          Keystore credentials · NetworkInterface enumeration          │
│                              │ JNI (JSON)                             │
│  Rust core: HTTPS API · auth · per-interface listeners · discovery    │
│             message store/queue · audit log · TLS (self-signed)       │
└────────────────────────────────────────────────────────────────────────┘
        │  Wi-Fi LAN        │ Tailscale       │ ZeroTier     │ Ethernet
        ▼                   ▼                 ▼              ▼
   Linux/macOS/Windows clients (Python example included) — your machines only
```

## Highlights

- **Receive + send SMS** through the phone's SIM(s), including dual-SIM slot
  selection (`simSlot`) and sent/delivery status where Android exposes it.
- **Authenticated local API** (`/api/v1`, OpenAPI included) with messages
  list/filter/pagination, an SSE event stream, SIM info, diagnostics.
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
- **Transparency page** in the app: listeners, connections, auth attempts,
  API requests, logs — plus an explicit "works fully offline" check.
- **Background reliability**: foreground service, `START_STICKY`, restart
  after reboot (opt-in), durable pending-SMS queue (SMS received while the
  process is dead is imported on next start), battery guidance for
  aggressive OEMs (Realme/OPPO/Xiaomi/Samsung…).

## Quick start

1. Download the latest APKs from
   [Releases](https://github.com/xyzyt010/sms-gateway/releases/latest) (or
   build with [docs/BUILD.md](docs/BUILD.md) / use `dist/` after building).
   **Use v1.0.1 or newer** — the v1.0.0 APKs crashed on launch because of a
   JNI function-table bug; v1.0.1 fixes it. The app opens with no permissions
   granted and does not prompt on launch.
2. Install on the phone, press **Request permissions** (or **Start**, which
   asks for them), grant SMS + Phone permissions, then press **Start**.
   - **Android 13+ sideloaded install:** Android may grey out the **SMS**
     permission ("Restricted setting") for apps installed from an APK file —
     this gates **both** receiving (`RECEIVE_SMS`) and sending (`SEND_SMS`).
     Fix: *Settings → Apps → SMS Gateway → ⋮ (top-right) → Allow restricted
     settings* (authenticate), then *Permissions → SMS → Allow*. Installing
     via `adb install smsgateway-release.apk` usually avoids both this
     grey-out and Play Protect's sideload block.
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
| `scripts/test-jni.sh` | Host-JVM test of the real JNI exports (`scripts/jni-host/NativeBridge.java`) |
| `dist/` | Built APKs (after running the build script) |

## Docs

- [Build instructions](docs/BUILD.md) — toolchain, reproducible builds, signing
- [Security](docs/SECURITY.md) — threat model, auth, TLS, credential storage, audit
- [Networking](docs/NETWORKING.md) — interfaces, binding rules, Tailscale/ZeroTier notes
- [API](docs/API.md) — endpoints (full spec: `backend/openapi.json`, served at `/api/v1/openapi.json`)

## Status / honesty notes

- Tested core: Rust suite (3 JNI-table unit tests + 9 integration tests),
  host-binary end-to-end over HTTPS (discovery, auth, inject/send/delivery,
  SSE), the host-JVM JNI bridge test (all 14 JNI exports, real `nativeStart`
  with TLS + loopback listener, inbound store, outbound status, credential
  rotation, stop), and a Robolectric JVM launch test proving `MainActivity`
  reaches onResume and shows its UI with no permissions, no native library
  and no keystore. **On-device testing on your phone (real telephony,
  dual-SIM and aggressive-OEM battery behaviour) is still required before
  relying on it** — see the testing checklist in
  [docs/BUILD.md](docs/BUILD.md).
- Inbound SIM attribution is best-effort: Android does not reliably report
  which subscription an incoming SMS used (see `SmsReceiver`).
- iOS is planned later; clients today are Linux/macOS/Windows (any OS with
  HTTP(S) + our discovery works).

## License

MIT OR Apache-2.0 (Rust core); Android app MIT. See `backend/Cargo.toml`.
