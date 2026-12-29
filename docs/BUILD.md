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
cd backend && cargo test                 # 3 JNI-table unit tests + 9 integration tests (raw TCP HTTP)
./scripts/test-jni.sh                    # runs all 14 real JNI exports on a host JVM
cd android && ./gradlew testDebugUnitTest # Kotlin logic + Robolectric MainActivity launch test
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
serde fields.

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

## On-device test checklist (please run through this)

0. Fresh install: tapping the app icon opens the UI immediately with **no**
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
