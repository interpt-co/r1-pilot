#!/usr/bin/env python3
"""Enter Fastboot mode on Rabbit R1 via standard MediaTek Preloader serial boot command.

Because the Rabbit R1 has no physical volume buttons, this listens for the MediaTek
Preloader USB CDC serial port (VID 0x0e8d, PID 0x2000) when the powered-off R1 is
plugged in, waits for `READY`, and sends `FASTBOOT` so `fastboot` can query or unlock it.
"""

from __future__ import annotations

import subprocess
import sys
import time

import serial
import serial.tools.list_ports

MTK_VID = 0x0E8D
PRELOADER_PIDS = {0x2000, 0x0003}


def find_preloader_port() -> str | None:
    for port in serial.tools.list_ports.comports():
        dev = port.device or ""
        desc = (port.description or "").lower()
        if port.vid == MTK_VID and (port.pid in PRELOADER_PIDS or "preloader" in desc or "mediatek" in desc):
            return dev
        if "usbmodem" in dev or "ttyACM" in dev:
            if port.vid in (MTK_VID, None) or "mediatek" in desc or "mt65" in desc or "preloader" in desc:
                return dev
    return None


def main() -> int:
    timeout_s = float(sys.argv[1]) if len(sys.argv) > 1 else 120.0
    deadline = time.time() + timeout_s
    print("Waiting for Rabbit R1 MediaTek Preloader over USB...", flush=True)
    print("-> Power off the R1, unplug USB-C, wait 2 seconds, then plug USB-C back in.", flush=True)

    sent = False
    while time.time() < deadline:
        dev = find_preloader_port()
        if not dev:
            time.sleep(0.05)
            continue
        try:
            print(f"Detected preloader on {dev} — sending FASTBOOT handshake...", flush=True)
            with serial.Serial(port=dev, baudrate=115200, timeout=1.5) as ser:
                buf = b""
                t0 = time.time()
                while time.time() - t0 < 2.0:
                    chunk = ser.read(1)
                    if not chunk:
                        break
                    buf += chunk
                    if b"READY" in buf:
                        ser.write(b"FASTBOOT")
                        ser.flush()
                        print("Sent FASTBOOT command after READY!", flush=True)
                        sent = True
                        break
                if not sent:
                    # Fallback if READY arrived right before open
                    ser.write(b"FASTBOOT")
                    ser.flush()
                    print("Sent FASTBOOT command (direct).", flush=True)
                    sent = True
            break
        except Exception as exc:
            print(f"Port open retry ({exc})", flush=True)
            time.sleep(0.05)

    if not sent:
        print("Timed out waiting for Rabbit R1 preloader.", file=sys.stderr)
        return 1

    print("Waiting 4 seconds for Fastboot USB enumeration...", flush=True)
    for _ in range(16):
        time.sleep(0.5)
        out = subprocess.run(["fastboot", "devices", "-l"], capture_output=True, text=True)
        if out.stdout.strip():
            print(f"Fastboot device detected:\n{out.stdout.strip()}", flush=True)
            unlocked = subprocess.run(["fastboot", "getvar", "unlocked"], capture_output=True, text=True)
            print((unlocked.stdout + unlocked.stderr).strip(), flush=True)
            ability = subprocess.run(["fastboot", "flashing", "get_unlock_ability"], capture_output=True, text=True)
            print((ability.stdout + ability.stderr).strip(), flush=True)
            return 0

    print("FASTBOOT sent, but `fastboot devices` did not enumerate yet.", file=sys.stderr)
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
