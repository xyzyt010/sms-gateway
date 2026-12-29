#!/usr/bin/env bash
# Install SMS Gateway (Local) on a phone over ADB.
#
# Why this script exists:
#   Google Play Protect hard-blocks APKs that are downloaded through phone
#   browsers / messaging apps / file managers ("internet-sideloading sources")
#   when they declare SMS permissions (RECEIVE_SMS / READ_SMS) — the dialog
#   "App blocked to protect your device / This app can request access to
#   sensitive data" has no "Install anyway" button. That is a Play Protect
#   policy block, not an app bug, and the gateway cannot drop those
#   permissions. Installing over ADB is not an internet-sideload, so it
#   bypasses that specific block.
#
# Usage:
#   scripts/install-adb.sh [APK] [--serial SERIAL] [--disable-verifier]
#   scripts/install-adb.sh --list
#
#   APK                 defaults to dist/smsgateway-release.apk
#   --serial SERIAL     adb device serial (needed when several are connected)
#   --disable-verifier  if ADB install is rejected by verification, temporarily
#                       set verifier_verify_adb_installs=0, install, then restore
#   --list              list connected ADB devices and exit
#
# Wireless debugging (Android 11+, no USB cable):
#   1. Phone: Settings -> Developer options -> Wireless debugging -> on
#   2. Tap "Pair device with pairing code" and run:
#        adb pair <ip>:<pairing-port> <code>
#   3. Then:
#        adb connect <ip>:<debug-port>
#        scripts/install-adb.sh
#
# After installing, open the app -> Settings -> Permissions -> Grant
# permissions. On Android 13+ if SMS/call permissions are greyed out:
# Settings -> Apps -> SMS Gateway -> menu -> Allow restricted settings.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"

APK="$ROOT/dist/smsgateway-release.apk"
SERIAL=""
DISABLE_VERIFIER=0
LIST_ONLY=0

usage() {
  sed -n '2,38p' "$0" | sed 's/^# \{0,1\}//'
}

while [ $# -gt 0 ]; do
  case "$1" in
    -h|--help) usage; exit 0 ;;
    --list) LIST_ONLY=1 ;;
    --disable-verifier) DISABLE_VERIFIER=1 ;;
    -s|--serial)
      [ $# -ge 2 ] || { echo "error: $1 needs a value" >&2; exit 2; }
      SERIAL="$2"; shift ;;
    --serial=*) SERIAL="${1#*=}" ;;
    --apk)
      [ $# -ge 2 ] || { echo "error: $1 needs a value" >&2; exit 2; }
      APK="$2"; shift ;;
    --apk=*) APK="${1#*=}" ;;
    -*) echo "error: unknown option $1 (see --help)" >&2; exit 2 ;;
    *) APK="$1" ;;
  esac
  shift
done

# ---- locate adb -------------------------------------------------------------
ADB_BIN="${ADB:-}"
if [ -z "$ADB_BIN" ]; then
  if command -v adb >/dev/null 2>&1; then
    ADB_BIN="$(command -v adb)"
  elif [ -n "${ANDROID_HOME:-}" ] && [ -x "$ANDROID_HOME/platform-tools/adb" ]; then
    ADB_BIN="$ANDROID_HOME/platform-tools/adb"
  elif [ -n "${ANDROID_SDK_ROOT:-}" ] && [ -x "$ANDROID_SDK_ROOT/platform-tools/adb" ]; then
    ADB_BIN="$ANDROID_SDK_ROOT/platform-tools/adb"
  elif [ -x "$ROOT/toolchain/sdk/platform-tools/adb" ]; then
    ADB_BIN="$ROOT/toolchain/sdk/platform-tools/adb"
  else
    echo "error: adb not found. Install Android platform-tools (or set ADB=/path/to/adb)." >&2
    exit 1
  fi
fi

ADB=("$ADB_BIN")
if [ -n "$SERIAL" ]; then
  ADB+=(-s "$SERIAL")
fi

if [ "$LIST_ONLY" = "1" ]; then
  "$ADB_BIN" devices -l
  exit 0
fi

# ---- pick a device ----------------------------------------------------------
mapfile -t ONLINE < <("${ADB[@]}" devices | awk 'NR>1 && $2=="device" {print $1}')
if [ "${#ONLINE[@]}" -eq 0 ]; then
  cat >&2 <<'EOF'
error: no ADB device is connected/authorized.

  USB:      enable Developer options -> USB debugging, plug in the phone,
            accept the "Allow USB debugging" prompt on the phone.
  Wireless: Android 11+ -> Developer options -> Wireless debugging ->
            "Pair device with pairing code", then:
              adb pair <ip>:<pair-port> <code>
              adb connect <ip>:<debug-port>
            (re-run this script afterwards)

Check with: scripts/install-adb.sh --list
EOF
  exit 1
fi
if [ -z "$SERIAL" ] && [ "${#ONLINE[@]}" -gt 1 ]; then
  echo "error: multiple devices connected; pass --serial <serial>:" >&2
  printf '  %s\n' "${ONLINE[@]}" >&2
  exit 1
fi

# ---- check APK --------------------------------------------------------------
if [ ! -f "$APK" ]; then
  echo "error: APK not found: $APK" >&2
  echo "Build it with ./scripts/build-android.sh, or download smsgateway-release.apk" >&2
  echo "from GitHub Releases into dist/ and pass its path as the first argument." >&2
  exit 1
fi
echo "Installing $(basename "$APK") on ${SERIAL:-${ONLINE[0]}} ..."

# Install without -g: sensitive runtime permissions (SMS, call log, ...) must
# be granted explicitly in the app UI, never silently by the installer.
set +e
OUT="$("${ADB[@]}" install -r "$APK" 2>&1)"
RC=$?
set -e
echo "$OUT"

if [ $RC -ne 0 ] && printf '%s' "$OUT" | grep -qiE 'VERIFICATION|verifier|Play Protect|INSTALL_FAILED_VERIFICATION'; then
  if [ "$DISABLE_VERIFIER" != "1" ]; then
    cat >&2 <<'EOF'

ADB install was rejected by on-device verification (Play Protect / adb verifier).
Re-run with --disable-verifier to temporarily set
  verifier_verify_adb_installs=0
for the duration of this install (the previous value is restored afterwards):

  scripts/install-adb.sh --disable-verifier
EOF
    exit 1
  fi
  OLD="$("${ADB[@]}" shell settings get global verifier_verify_adb_installs 2>/dev/null | tr -d '\r' || true)"
  if [ -z "$OLD" ] || [ "$OLD" = "null" ]; then OLD="1"; fi
  echo "Temporarily setting verifier_verify_adb_installs=0 (previous: $OLD) ..."
  if ! "${ADB[@]}" shell settings put global verifier_verify_adb_installs 0 >/dev/null 2>&1; then
    echo "error: could not change verifier_verify_adb_installs on this device." >&2
    echo "       Disable 'Scan apps with Play Protect' in the Play Store temporarily," >&2
    echo "       install, then re-enable it." >&2
    exit 1
  fi
  set +e
  OUT="$("${ADB[@]}" install -r "$APK" 2>&1)"
  RC=$?
  set -e
  echo "$OUT"
  "${ADB[@]}" shell settings put global verifier_verify_adb_installs "$OLD" >/dev/null 2>&1 || \
    echo "warning: could not restore verifier_verify_adb_installs=$OLD (you can set it back manually)." >&2
fi

if [ $RC -ne 0 ]; then
  echo "error: install failed (adb exit $RC)." >&2
  echo "If the phone shows a Play Protect dialog even over ADB, disable" >&2
  echo "'Scan apps with Play Protect' in the Play Store temporarily, retry, then re-enable it." >&2
  exit $RC
fi

cat <<'EOF'

Installed. Next steps on the phone:
  1. Open "SMS Gateway (Local)".
  2. Settings -> Permissions -> Grant permissions (SMS + Phone required;
     call permissions optional). The app opens without prompting at launch.
  3. Android 13+ only, if SMS / call permissions are greyed out:
     Settings -> Apps -> SMS Gateway (Local) -> menu -> Allow restricted settings.
  4. Gateway tab -> Start Gateway.
  5. Optional: Settings -> Calls -> Set as default dialer (user-initiated role prompt).

Launch from here:
  adb shell am start -n net.localgateway/.MainActivity
  (debug build package: net.localgateway.debug)
EOF
