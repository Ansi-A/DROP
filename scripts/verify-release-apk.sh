#!/usr/bin/env bash
set -euo pipefail

# VAL-NEW-03: Verifies an Android release APK using Android SDK `apksigner` (supports APK Signature Scheme v2/v3/v4).
# Fails if the APK is missing, invalid, unsigned, tampered, or signed with the public Android Debug certificate.

if [[ $# -ne 1 ]]; then
  echo "Usage: $0 <path-to-release.apk>" >&2
  exit 2
fi

APK_FILE="$1"
if [[ ! -f "$APK_FILE" ]]; then
  echo "ERROR: APK file not found: $APK_FILE" >&2
  exit 1
fi

find_apksigner() {
  if command -v apksigner >/dev/null 2>&1; then
    command -v apksigner
    return 0
  fi
  local sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
  if [[ -d "$sdk_root/build-tools" ]]; then
    local latest
    latest=$(ls -1d "$sdk_root"/build-tools/*/apksigner 2>/dev/null | sort -V | tail -n 1 || true)
    if [[ -n "$latest" && -x "$latest" ]]; then
      echo "$latest"
      return 0
    fi
  fi
  return 1
}

APKSIGNER="$(find_apksigner || true)"
if [[ -z "$APKSIGNER" ]]; then
  echo "ERROR: Android SDK apksigner not found (checked PATH and ANDROID_HOME/build-tools)." >&2
  exit 1
fi

VERIFY_OUT=$("$APKSIGNER" verify --verbose --print-certs "$APK_FILE" 2>&1) || {
  echo "ERROR: apksigner verification FAILED for $APK_FILE:" >&2
  echo "$VERIFY_OUT" >&2
  exit 1
}

if echo "$VERIFY_OUT" | grep -qi "CN=Android Debug"; then
  echo "ERROR: Production release APK is signed with the Android Debug certificate!" >&2
  exit 1
fi

if ! echo "$VERIFY_OUT" | grep -qi "Verified using v2 scheme"; then
  echo "ERROR: APK does not include APK Signature Scheme v2 verification." >&2
  exit 1
fi

echo "PASS: Production APK signature verified via apksigner (non-debug, v2+ scheme)."
echo "$VERIFY_OUT" | grep -E "Signer #1 certificate DN:|Signer #1 certificate SHA-256 digest:" || true
