#!/usr/bin/env bash
# Host-JVM test of the JNI bridge (the exact Rust exports used on Android).
# Catches JNIEnv table-index/signature bugs before an APK reaches a phone.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
if [ -z "${JAVA_HOME:-}" ] && [ -d "$ROOT/toolchain/jdk" ]; then
  export JAVA_HOME="$ROOT/toolchain/jdk"
fi
export PATH="${JAVA_HOME:+$JAVA_HOME/bin:}$PATH"
command -v javac >/dev/null || { echo "test-jni.sh: javac not found (set JAVA_HOME)" >&2; exit 1; }
command -v java >/dev/null || { echo "test-jni.sh: java not found (set JAVA_HOME)" >&2; exit 1; }

cd "$ROOT/backend"
cargo build --quiet

OUT="$ROOT/backend/target/jni-host-test"
rm -rf "$OUT"
mkdir -p "$OUT/classes"
javac -d "$OUT/classes" "$ROOT/scripts/jni-host/NativeBridge.java"
java -Djava.library.path="$ROOT/backend/target/debug" \
  -cp "$OUT/classes" net.localgateway.bridge.NativeBridge
