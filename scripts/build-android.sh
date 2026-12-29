#!/usr/bin/env bash
# Full Android build: Rust core (.so per ABI) -> Gradle APKs.
#
# Prerequisites (see docs/BUILD.md):
#   - Rust (rustup) with targets aarch64-linux-android + x86_64-linux-android
#   - JDK 17, Android SDK platform 34 + build-tools 34
#   - An NDK (any recent side-by-side NDK under $ANDROID_SDK_ROOT/ndk/*/),
#     ANDROID_NDK_HOME / ANDROID_HOME env vars, or the bundled
#     ./toolchain/ layout used during development.
#
# Outputs: dist/smsgateway-debug.apk, dist/smsgateway-release.apk (signed if
# android/keystore.properties exists, unsigned otherwise — see docs/BUILD.md).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
cd "$ROOT"

# ---- locate SDK / NDK / JDK -------------------------------------------------
export ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$ROOT/toolchain/sdk}}"
if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  for d in "$ANDROID_HOME"/ndk/*/; do
    [ -d "$d" ] && ANDROID_NDK_HOME="${d%/}"
  done
fi
: "${ANDROID_NDK_HOME:?NDK not found — install one (sdkmanager 'ndk;27.2.12479018') or set ANDROID_NDK_HOME}"
if [ -z "${JAVA_HOME:-}" ] && [ -d "$ROOT/toolchain/jdk" ]; then
  export JAVA_HOME="$ROOT/toolchain/jdk"
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}$PATH"

TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64"
[ -d "$TC" ] || TC="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/windows-x86_64"

echo "== Android SDK : $ANDROID_HOME"
echo "== NDK         : $ANDROID_NDK_HOME"
echo "== JAVA_HOME   : ${JAVA_HOME:-<system>}"

# ---- Rust core --------------------------------------------------------------
cd "$ROOT/backend"
export CC_aarch64_linux_android="$TC/bin/aarch64-linux-android21-clang"
export CXX_aarch64_linux_android="$TC/bin/aarch64-linux-android21-clang++"
export AR_aarch64_linux_android="$TC/bin/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$TC/bin/aarch64-linux-android21-clang"
export CC_x86_64_linux_android="$TC/bin/x86_64-linux-android21-clang"
export CXX_x86_64_linux_android="$TC/bin/x86_64-linux-android21-clang++"
export AR_x86_64_linux_android="$TC/bin/llvm-ar"
export CARGO_TARGET_X86_64_LINUX_ANDROID_LINKER="$TC/bin/x86_64-linux-android21-clang"

echo "== Building Rust core (aarch64-linux-android)"
cargo build --release --target aarch64-linux-android
echo "== Building Rust core (x86_64-linux-android)"
cargo build --release --target x86_64-linux-android

mkdir -p "$ROOT/android/app/src/main/jniLibs/arm64-v8a" "$ROOT/android/app/src/main/jniLibs/x86_64"
cp target/aarch64-linux-android/release/libsmsgateway_core.so \
   "$ROOT/android/app/src/main/jniLibs/arm64-v8a/libsmsgateway.so"
cp target/x86_64-linux-android/release/libsmsgateway_core.so \
   "$ROOT/android/app/src/main/jniLibs/x86_64/libsmsgateway.so"
echo "== JNI libraries:"
ls -lh "$ROOT"/android/app/src/main/jniLibs/*/libsmsgateway.so

# ---- host tests -------------------------------------------------------------
echo "== Running Rust tests (host)"
cargo test --quiet

echo "== Running host-JVM JNI bridge test"
"$ROOT/scripts/test-jni.sh"

# ---- APKs -------------------------------------------------------------------
cd "$ROOT/android"
echo "== Building APKs + running JVM tests (Gradle)"
./gradlew assembleDebug assembleRelease testDebugUnitTest --console=plain

mkdir -p "$ROOT/dist"
cp app/build/outputs/apk/debug/app-debug.apk "$ROOT/dist/smsgateway-debug.apk"
if [ -f app/build/outputs/apk/release/app-release.apk ]; then
  cp app/build/outputs/apk/release/app-release.apk "$ROOT/dist/smsgateway-release.apk"
else
  cp app/build/outputs/apk/release/app-release-unsigned.apk "$ROOT/dist/smsgateway-release-unsigned.apk"
  echo "NOTE: release APK is UNSIGNED (no android/keystore.properties). See docs/BUILD.md."
fi
echo "== Done:"
ls -lh "$ROOT/dist/"
