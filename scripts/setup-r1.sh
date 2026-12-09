#!/usr/bin/env bash
set -euo pipefail

# R1 Pilot — Automated Rabbit R1 ADB Provisioning Script
# Configures display density, installs the native R1 Pilot launcher APK,
# grants hardware permissions, and applies the extreme low-battery profile.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
APK_PATH="${1:-$REPO_ROOT/android/app/build/outputs/apk/debug/app-debug.apk}"
PKG="dev.r1pilot.app"
ACTIVITY="$PKG/.MainActivity"

if [ ! -f "$APK_PATH" ]; then
  RELEASE_APK="$REPO_ROOT/android/app/build/outputs/apk/release/app-release-unsigned.apk"
  if [ -f "$RELEASE_APK" ]; then
    APK_PATH="$RELEASE_APK"
  else
    echo "Error: APK not found at $APK_PATH" >&2
    echo "Build it first with: cd android && gradle assembleDebug" >&2
    exit 1
  fi
fi

echo "==> Checking for connected Rabbit R1 over ADB..."
if ! adb get-state >/dev/null 2>&1; then
  echo "No ADB device detected."
  echo "Make sure your Rabbit R1 has Developer Mode unlocked, minimal Android flashed, and USB Debugging enabled."
  echo "See: scripts/unlock-and-flash-guide.md"
  exit 1
fi

echo "==> Connected device: $(adb shell getprop ro.product.model | tr -d '\r')"

echo "==> Skipping stock setup wizard & tuning display density for 2.88\" 480x640 R1 panel..."
adb shell settings put global device_provisioned 1 || true
adb shell settings put secure user_setup_complete 1 || true
adb shell pm disable-user --user 0 org.lineageos.setupwizard 2>/dev/null || true
adb shell locksettings set-disabled true 2>/dev/null || true
adb shell wm density 240 || true

echo "==> Installing R1 Pilot APK: $APK_PATH"
adb install -r -g "$APK_PATH"

echo "==> Granting microphone, camera, and battery-exemption permissions..."
adb shell pm grant "$PKG" android.permission.RECORD_AUDIO || true
adb shell pm grant "$PKG" android.permission.CAMERA || true
adb shell dumpsys deviceidle whitelist +"$PKG" || true

echo "==> Setting R1 Pilot as the default Home Launcher..."
adb shell cmd package set-home-activity "$ACTIVITY" || true

echo "==> Remapping Rabbit R1 side button (KEY_POWER -> F1 WAKE) for native PTT without power menu..."
adb shell "su -c '
mkdir -p /data/system/devices/keylayout
printf \"key 116   F1                WAKE\n\" > /data/system/devices/keylayout/mtk-pmic-keys.kl
printf \"key 114   F1                WAKE\nkey 116   F1                WAKE\n\" > /data/system/devices/keylayout/mtk-kpd.kl
chmod 755 /data/system/devices /data/system/devices/keylayout
chmod 644 /data/system/devices/keylayout/*.kl
restorecon -R /data/system/devices 2>/dev/null || true
'"

echo "==> Checking MS35774 rotating camera stepper motor sysfs..."
adb shell "if [ -e /sys/devices/platform/step_motor_ms35774/orientation ]; then su -c 'chmod 666 /sys/devices/platform/step_motor_ms35774/orientation' 2>/dev/null || true; fi"

echo "==> Applying extreme low-battery optimization profile..."
"$SCRIPT_DIR/optimize-battery.sh"

echo "==> Setting comfortable default R1 speaker volume (80%)..."
adb shell cmd media_session volume --stream 3 --set 20 2>/dev/null || true

echo "==> Launching R1 Pilot..."
adb shell am start -n "$ACTIVITY"

echo ""
echo "Done! Your Rabbit R1 is provisioned."
echo "Next: run 'r1-pilot start --tunnel cloudflare' on your Mac/Linux host and tap SCAN QR on your R1."
