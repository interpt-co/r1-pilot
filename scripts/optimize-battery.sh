#!/usr/bin/env bash
set -euo pipefail

# R1 Pilot — Extreme Battery Optimization Profile for Rabbit R1 (1,000 mAh Li-Po)
# Targets full-day+ standby on 4G LTE Nano-SIM by eliminating background wakeups,
# disabling unneeded AOSP packages/animations/radios, and tuning Android Doze.

if ! adb get-state >/dev/null 2>&1; then
  echo "Error: No ADB device connected." >&2
  exit 1
fi

echo "==> Disabling window/transition animations (saves GPU wakeups on PowerVR GE8320)..."
adb shell settings put global window_animation_scale 0
adb shell settings put global transition_animation_scale 0
adb shell settings put global animator_duration_scale 0

echo "==> Configuring TFT backlight & aggressive screen sleep (20s timeout, readable low brightness)..."
adb shell settings put system screen_off_timeout 20000
adb shell settings put system screen_brightness_mode 0
adb shell settings put system screen_brightness 85

echo "==> Disabling unused radios (Bluetooth, NFC, background Wi-Fi/BLE scanning, GPS)..."
adb shell settings put global bluetooth_on 0 || true
adb shell settings put global wifi_scan_always_enabled 0 || true
adb shell settings put global ble_scan_always_enabled 0 || true
adb shell settings put secure location_mode 0 || true
adb shell cmd bluetooth_manager disable 2>/dev/null || true

echo "==> Tuning Android Doze (device_idle) for rapid deep sleep on 4G LTE..."
adb shell settings put global device_idle_constants \
  "light_after_inactive_to=30000,light_pre_idle_to=30000,inactive_to=60000,sensing_to=0,locating_to=0,motion_inactive_to=0,idle_after_inactive_to=30000"

echo "==> Enabling Android Battery Saver & adaptive standby buckets..."
adb shell settings put global low_power 1 || true
adb shell settings put global app_standby_enabled 1 || true

echo "==> Disabling non-essential stock AOSP background packages for user 0..."
BLOAT_PKGS=(
  com.android.browser
  org.lineageos.jelly
  com.android.calendar
  com.android.deskclock
  com.android.gallery3d
  com.android.music
  com.android.email
  com.android.exchange
  com.android.printspooler
  com.android.bips
  com.android.wallpaper.livepicker
  com.android.dreams.basic
  com.android.dreams.phototable
  com.android.cellbroadcastreceiver
  com.android.messaging
)
for pkg in "${BLOAT_PKGS[@]}"; do
  adb shell pm disable-user --user 0 "$pkg" >/dev/null 2>&1 || true
done

echo "==> Limiting background process cap..."
adb shell settings put global background_process_limit 2 || true

echo "==> Silencing PHH Superuser grant toasts & locking edge-swipe system bars..."
adb shell appops set me.phh.superuser TOAST_WINDOW deny 2>/dev/null || true
adb shell settings put global heads_up_notifications_enabled 0 || true
adb shell settings put secure immersive_mode_confirmations confirmed || true
adb shell settings put global policy_control 'immersive.full=*' || true
adb shell cmd statusbar send-disable-flag statusbar-expansion notification-peek home recents search 2>/dev/null || true

echo "Battery optimization profile applied!"
