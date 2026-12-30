#!/usr/bin/env bash
# Verify the signed Roclet release APK without printing any signing secrets.
set -euo pipefail

ROCLET_ROOT="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd -P)"
# shellcheck source=env.sh
. "$ROCLET_ROOT/.dev/scripts/env.sh"

APK="${1:-$ROCLET_ROOT/app/build/outputs/apk/release/app-release.apk}"
EXPECTED_PACKAGE="com.roclet.mic"
EXPECTED_VERSION_NAME="0.3.0"
EXPECTED_VERSION_CODE="4"
EXPECTED_CERT_SHA256="1f9f2a49f8ba020f92d281f333e54e97a87f8492f7e9caadcfb51e073d38b0de"

fail() { echo "FAIL: $*" >&2; exit 1; }

[ -f "$APK" ] || fail "APK not found: $APK"
echo "APK: $APK"
echo "SHA-256: $(sha256sum "$APK" | awk '{print $1}')"
echo "Size: $(stat -c%s "$APK") bytes"

echo "--- Signature ---"
apksigner verify --verbose --print-certs "$APK"

badging="$(aapt2 dump badging "$APK")"
echo "--- Badging ---"
echo "$badging" | grep -E "^(package:|minSdkVersion:|targetSdkVersion:|native-code:|launchable-activity:)" || true

echo "$badging" | grep -q "^package: name='$EXPECTED_PACKAGE' " || fail "unexpected package"
echo "$badging" | grep -q "versionCode='$EXPECTED_VERSION_CODE'" || fail "unexpected versionCode"
echo "$badging" | grep -q "versionName='$EXPECTED_VERSION_NAME'" || fail "unexpected versionName"
echo "$badging" | grep -q "^minSdkVersion:'29'" || fail "unexpected minSdk"
echo "$badging" | grep -q "^targetSdkVersion:'36'" || fail "unexpected targetSdk"
echo "$badging" | grep -q "^native-code: 'arm64-v8a'" || fail "unexpected native ABIs"

manifest="$(aapt2 dump xmltree "$APK" --file AndroidManifest.xml)"
if echo "$manifest" | grep -q "debuggable(0x0101000f)=(type 0x12)0xffffffff\|debuggable.*true"; then
    fail "release APK is debuggable"
fi

certs="$(apksigner verify --print-certs "$APK")"
echo "$certs" | grep -q "certificate SHA-256 digest: $EXPECTED_CERT_SHA256" || fail "unexpected signing certificate"
echo "$certs" | grep -q "certificate DN: CN=Roclet Release, OU=Android, O=Roclet" || fail "unexpected certificate DN"

entries="$(unzip -Z1 "$APK")"
echo "$entries" | grep -qx "lib/arm64-v8a/libroc.so" || fail "libroc.so missing from release APK"
echo "$entries" | grep -qx "lib/arm64-v8a/libroc_jni.so" || fail "libroc_jni.so missing from release APK"
echo "$entries" | grep -qx "lib/arm64-v8a/libc++_shared.so" || fail "libc++_shared.so missing from release APK"

echo "All release checks passed."
if command -v adb >/dev/null 2>&1; then
    devices="$(adb devices | awk 'NR>1 && $2=="device" {print $1}')"
    if [ -n "$devices" ]; then
        echo "Device(s) detected. Install with: adb install -r \"$APK\""
    else
        echo "No Android device/emulator detected; installation not performed."
    fi
fi
