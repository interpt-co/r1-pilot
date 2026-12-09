#!/usr/bin/env bash
set -euo pipefail

# Live hardware input detector for Rabbit R1 over ADB.
# Rotate the scroll wheel and press/hold the side PTT button to inspect exact kernel events.

if ! adb get-state >/dev/null 2>&1; then
  echo "Error: No ADB device connected." >&2
  exit 1
fi

echo "==> Input devices attached to Rabbit R1:"
adb shell getevent -S | grep -E "add device|name:" || true

echo ""
echo "==> Streaming live events (press Ctrl+C to stop). Turn the wheel & press the PTT button:"
adb shell getevent -lt
