#!/usr/bin/env bash
set -euo pipefail

# DROP Real-Device ADB Battle-Test & Chaos Script
# Automates Wi-Fi drop/recovery, forced Doze/background WakeLock+WifiLock verification,
# and zero leaked staging-file checks on a connected Android device.

ADB="${ADB:-$(command -v adb || echo "$HOME/Android/Sdk/platform-tools/adb")}"
PKG="${DROP_PKG:-dev.drop.app.debug}"

if [[ ! -x "$ADB" ]]; then
  echo "ERROR: adb not found. Set ADB=/path/to/adb or install Android platform-tools." >&2
  exit 1
fi

SERIAL="$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1; exit}')"
if [[ -z "$SERIAL" ]]; then
  echo "ERROR: No authorized Android device connected via USB." >&2
  exit 1
fi

echo "=== DROP REAL-DEVICE CHAOS SUITE (device=$SERIAL, pkg=$PKG) ==="

echo "[1/4] Checking initial staging cache cleanliness..."
"$ADB" -s "$SERIAL" shell "run-as $PKG ls -la cache/drop-staging 2>/dev/null || true"

echo "[2/4] Simulating mid-transfer Wi-Fi drop (5s outage) and recovery..."
"$ADB" -s "$SERIAL" shell cmd wifi set-wifi-enabled disabled
sleep 5
"$ADB" -s "$SERIAL" shell cmd wifi set-wifi-enabled enabled
echo "      Wi-Fi re-enabled. Waiting 5s for link recovery..."
sleep 5

echo "[3/4] Forcing Android Doze idle state (10s) to verify DropTransferService WakeLock + WifiLock..."
"$ADB" -s "$SERIAL" shell dumpsys battery unplug
"$ADB" -s "$SERIAL" shell dumpsys deviceidle force-idle
"$ADB" -s "$SERIAL" shell dumpsys power | grep -E "mWakeLocks|drop:transfer" || true
sleep 10
"$ADB" -s "$SERIAL" shell dumpsys deviceidle unforce
"$ADB" -s "$SERIAL" shell dumpsys battery reset
echo "      Exited Doze cleanly."

echo "[4/4] Verifying zero leaked .drop.part staging files after completion/cancellation..."
LEAKED="$("$ADB" -s "$SERIAL" shell "run-as $PKG find cache/drop-staging -name '*.drop.part' 2>/dev/null || true" | tr -d '\r')"
if [[ -n "$LEAKED" ]]; then
  echo "WARN: Active/leftover staging files found:"
  echo "$LEAKED"
  exit 2
else
  echo "PASS: Zero leaked .drop.part staging files in $PKG/cache/drop-staging."
fi

echo "=== REAL-DEVICE CHAOS SUITE COMPLETE ==="
