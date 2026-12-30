# Build instructions

## Toolchain

| Component | Version | Purpose |
|---|---|---|
| Rust (rustup) | ≥ 1.75 | Core + host binary |
| Rust targets | `aarch64-linux-android`, `x86_64-linux-android` | Phone + emulator ABIs |
| JDK | 17 | Gradle/AGP + Kotlin |
| Android SDK | platform 34, build-tools 34.0.0 | APK build |
| Android NDK | 27.x (side-by-side fine) | clang/linker for `ring` (TLS) in the Rust `.so` |
| Gradle | 8.7 (wrapper included) | APK packaging |

## One-shot build

```bash
./scripts/build-android.sh
```

This builds the Rust `.so` for both ABIs (with the NDK clang), runs the Rust
test suite and the host-JVM JNI bridge test, then builds debug + release APKs
and runs the JVM tests (including a Robolectric `MainActivity` launch test)
into `dist/`. It auto-detects the SDK/NDK from `$ANDROID_HOME` /
`$ANDROID_SDK_ROOT` / `$ANDROID_NDK_HOME` or a local `./toolchain/sdk` +
`./toolchain/jdk` layout.

## Manual steps

```bash
# 1) Rust core for Android (NDK clang is required for ring)
export NDK=$ANDROID_HOME/ndk/27.2.12479018
TC=$NDK/toolchains/llvm/prebuilt/linux-x86_64
cd backend
CC_aarch64_linux_android=$TC/bin/aarch64-linux-android21-clang \
CXX_aarch64_linux_android=$TC/bin/aarch64-linux-android21-clang++ \
AR_aarch64_linux_android=$TC/bin/llvm-ar \
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$TC/bin/aarch64-linux-android21-clang \
cargo build --release --target aarch64-linux-android
# (repeat with x86_64-linux-android21-clang for the emulator ABI)
cp target/aarch64-linux-android/release/libsmsgateway_core.so \
   ../android/app/src/main/jniLibs/arm64-v8a/libsmsgateway.so

# 2) APKs
cd ../android
./gradlew assembleDebug assembleRelease
```

Notes:

- The `.so` filename shipped in the APK is `libsmsgateway.so` (loaded via
  `System.loadLibrary("smsgateway")`); cargo produces
  `libsmsgateway_core.so`, hence the copy/rename.
- `cargo zigbuild` does **not** work here: zig's bundled sysroot lacks the
  Android headers `ring` needs. Use the NDK clang as above (the script does).
- Host/desktop binary (same core, for testing without a phone):
  `cargo run -p smsgateway-core -- --simulate` from `backend/`.

## Tests

```bash
cd backend && cargo test                 # 3 JNI-table unit tests + 15 integration tests (raw TCP HTTP, incl. calls)
./scripts/test-jni.sh                    # runs all 19 real JNI exports on a host JVM
cd android && ./gradlew :app:testDebugUnitTest # Kotlin logic + Robolectric UI/importer tests (18 tests)
cd android && ./gradlew :app:lintDebug   # Android lint (must report 0 errors)
```

`scripts/test-jni.sh` loads the host build of the Rust library into a desktop
JVM (`scripts/jni-host/NativeBridge.java` mirrors the Kotlin `NativeBridge`),
starts a real gateway with the same `CoreConfig` JSON the app sends, and
exercises every JNI export. This is the regression guard for the v1.0.0
launch crash (hand-written JNIEnv table indices were off by one, so the first
`nativeVersion()` call invoked the wrong JVM function and segfaulted).

`MainActivityLaunchTest` (Robolectric, test classpath only) launches the
activity with no permissions, no native library and no AndroidKeyStore,
asserts the UI is shown and that first launch does **not** auto-prompt for
permissions, and checks the `CoreConfig` JSON keys match Rust's snake_case
serde fields. `CallUiTest` does the same for `DialerActivity` (dial pad,
incoming-call and active-call screens) and the new Calls settings/log
sections; `CallLogicTest` covers destination/emergency rules, call
correlation and the telephony state tracker; `CallLogImporterTest` and
`SmsInboxImporterTest` cover history backfill against fake content providers.

The host-JVM JNI test also drives the call lifecycle end to end: call events,
phone-state push, call-log dedup, `POST /api/v1/calls` (including emergency
and MMI rejection), the `place`/`hangup`/`reject` command queue with
at-most-once delivery, non-default-dialer `409` gating and state transitions.

## Release signing

Unsigned release APKs are fine for sideloading to your own phone (Android
accepts them; updates require the same signer, so pick a key and keep it).

```bash
keytool -genkeypair -v -keystore release.keystore -alias smsgateway \
  -keyalg RSA -keysize 4096 -validity 10000
cp android/keystore.properties.example android/keystore.properties
# edit passwords/paths in keystore.properties, then rebuild:
./scripts/build-android.sh
```

`keystore.properties` and the keystore are git-ignored — never commit them.

## Reproducibility

- All Rust dependencies are pinned by `backend/Cargo.lock`; all Gradle
  dependencies by the wrapper + versions in `build.gradle.kts` (AGP 8.5.2,
  Kotlin 1.9.24). The Android app itself has **zero** third-party library
  dependencies beyond Kotlin's stdlib (framework APIs only; see
  `./gradlew :app:dependencies --configuration releaseRuntimeClasspath`).
  Robolectric is a **test-only** dependency (not in the APK); it pulls
  `androidx.test:monitor` transitively, which is why `android.useAndroidX=true`
  is set in `gradle.properties` purely for the test classpath.
- Dependency audit: `cargo tree` (Rust) shows: serde/serde_json, rand, sha2,
  hex, socket2; TLS (default feature): rustls + ring + rcgen +
  rustls-pemfile. None of these perform networking beyond the sockets this
  app itself opens; there is no telemetry-capable dependency in the tree.
  Re-check with `cargodeny`/`cargo audit` if you like — nothing here phones home.

## Installing on the phone (Play Protect block)

This app declares SMS permissions (`RECEIVE_SMS`, `READ_SMS`) because that is
what an SMS gateway does. Google Play Protect automatically **hard-blocks**
APKs that come from *internet-sideloading sources* (phone browsers, messaging
apps, file managers) and declare any of `RECEIVE_SMS`, `READ_SMS`,
notification-listener or accessibility permissions. The dialog says:

> App blocked to protect your device
> This app can request access to sensitive data. This can increase the risk of
> identity theft or financial fraud.

It only offers *OK/Got it* — there is no *Install anyway*. Google's rule
triggers on the declared permission alone: receiving SMS requires
`RECEIVE_SMS` (AOSP even delivers the default-SMS-app `SMS_DELIVER` broadcast
only to receivers holding it), so **no APK-side change can remove the block
while keeping SMS functionality**. Every SMS gateway distributed outside Play
hits the same block in affected markets. There are two practical install
routes:

### Option A — on the phone: pause Play Protect scanning for the install

1. Open the **Google Play Store** app → tap your **profile picture** →
   **Play Protect** → tap the **gear icon** (top right).
2. Turn off **“Scan apps with Play Protect”** (and “Improve harmful app
   detection” if shown).
3. Go back and open the downloaded APK again → **Install**.
4. **Immediately re-enable “Scan apps with Play Protect”.**
5. Open the app → *Settings → Permissions → Grant permissions*. On Android 13+
   if SMS/call/call-log permissions are greyed out: *Settings → Apps → SMS
   Gateway (Local) → ⋮ → Allow restricted settings*, then grant them again.

Notes:
- Only install an APK you trust (this repo's release or your own build, check
  the SHA-256 in the release notes), install nothing else while scanning is
  off, and turn it back on right after.
- **Android 16:** if *Settings → Security & privacy → Advanced Protection* is
  on, it blocks installs from outside stores and keeps Play Protect on — turn
  it off temporarily (PIN required), install, then turn it back on.
- **Play Protect hard-enforced:** on a few devices/regions the toggle has no
  effect. Use Option B or C instead.
- **Xiaomi/HyperOS/OPPO/vivo:** also allow *Install unknown apps* for the
  browser/Files app and dismiss any OEM scanner prompt.

### Option B — install over ADB (no Play Protect toggle)

ADB installs are not “internet-sideloading”, so this block does not apply. Use
`./scripts/install-adb.sh` from the repo root, or manually:

```bash
adb install -r dist/smsgateway-release.apk
# debug build (package net.localgateway.debug):
adb install -r dist/smsgateway-debug.apk
```

- **USB:** enable *Developer options → USB debugging*, connect the phone,
  accept the *Allow USB debugging* prompt, then run the command.
- **Wireless debugging (Android 11+, no cable):** *Developer options →
  Wireless debugging → Pair device with pairing code*, then
  `adb pair <ip>:<pairing-port> <code>`, `adb connect <ip>:<debug-port>`, and
  run `./scripts/install-adb.sh`.
- **If ADB install is rejected by on-device verification**, rerun with
  `./scripts/install-adb.sh --disable-verifier` (temporarily sets
  `verifier_verify_adb_installs=0` and restores the previous value afterwards).

### Option C — no computer, no Play Protect toggle

Install **Shizuku** from the Play Store, start it via wireless debugging, and
install the APK through a shell-based installer such as **InstallerX**
(`pm install` runs as the ADB shell user, which is not an internet-sideloading
source).

### Long term

Google Play does not allow SMS-gateway apps (SMS permissions are reserved for
the default SMS app), and the Play Protect block is a permission rule rather
than a malware verdict, so appeals rarely change it. Browser-download installs
therefore keep needing Option A until a store/allowlisted distribution exists.

### After install (all options)

Open the app → *Settings → Permissions → Grant permissions*. On Android 13+ if
SMS/call/call-log permissions are greyed out under *Restricted settings*:
*Settings → Apps → SMS Gateway (Local) → ⋮ → Allow restricted settings*, then
grant them. Installing over ADB usually avoids this grey-out.

## On-device test checklist (please run through this)

0. Fresh install (paused Play Protect scanning or `./scripts/install-adb.sh`;
   see above): tapping the app icon opens the UI immediately with **no**
   permission prompts and no crash (dark theme by default). Switch tabs
   Gateway / Settings / Logs and toggle *Settings → Appearance → Dark theme*
   off/on to confirm the light theme. Pressing **Grant permissions** shows
   the system dialog. If it ever closes, capture `adb logcat -b crash` and
   open an issue.
1. Single-SIM: receive SMS with screen off/locked; send via API; delivery
   report arrives.
2. Dual-SIM: send with `simSlot` 0 and 1; check the right SIMs are used.
3. Wi-Fi only; then Wi-Fi + Tailscale (enable the tun interface; connect via
   its 100.x address); Wi-Fi + ZeroTier similarly.
4. Internet blocked (airplane mode + Wi-Fi on, or router WAN off): API,
   discovery and SMS still work.
5. Kill the app process; send an SMS; service restarts and the message
   appears (pending-queue path).
6. Reboot with auto-start on.
7. Older messages: force-stop the app, send yourself an SMS (or have one
   arrive while the phone is off), then open the app, grant *Read SMS
   history* if asked and press Start Gateway. `GET /api/v1/messages` must
   include that SMS with its original timestamp, ordered newest-first; page
   back with `?before=<timestamp_ms>` and `?offset=`. Toggle *Settings →
   Messages → Import SMS history* off to confirm no inbox rows are imported
   on the next start.
8. Client disconnect/reconnect mid-SSE-stream.
9. Realme/OPPO/Xiaomi/Samsung: follow the in-app battery guidance and
   retest screen-off delivery over 30+ minutes.
10. **Calls without default-dialer role** (fresh install, only SMS + Phone +
    call permissions granted, *Default dialer* off): place a call via
    `POST /api/v1/calls` → state goes `queued → dialing → active → ended`
    (or `failed` with a reason if permission is missing); caller sees
    `409 default_dialer_required` for `hold`/`mute`/`route`/`dtmf`; receive a
    call → `GET /api/v1/calls` shows `ringing` with the caller number when
    Android exposes it, then `ended`/`missed`; `answer`/`reject`/`hangup`
    work best effort with `ANSWER_PHONE_CALLS` (reject/end need Android 9+).
    Emergency numbers (`911`, `112`) and `*#06#` are refused by the API.
11. **Call history backfill:** with `READ_CALL_LOG` granted, make an incoming,
    missed and outgoing call while the gateway is off, start it, and confirm
    `GET /api/v1/calls` returns them with original timestamps, newest-first;
    toggle *Settings → Calls → Import call history* off to confirm no further
    rows are imported.
12. **Optional default-dialer mode:** *Settings → Calls → Set as default
    dialer* → system prompt → the app's status shows `Active`. Incoming calls
    must show the full-screen in-call screen (Answer / Decline) and ring;
    ongoing calls must show the notification and the in-call screen with
    Mute, Hold, Speaker and Keypad (DTMF); API `hold`/`unhold`/`mute`/
    `unmute`/`route`/`dtmf` must return `202` and take effect. `ACTION_DIAL`
    / a `tel:` link opens the app's dial pad and can place calls (including
    an emergency test call if local rules allow). Remove the role in system
    settings → the app must return to the non-default path (events + basic
    control) without crashing.
13. **Honesty check:** verify no call audio is ever sent to API clients —
    only call records/events and control commands exist; the app holds no
    audio-related permissions.
