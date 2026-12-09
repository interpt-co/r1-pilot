#!/usr/bin/env bash
set -euo pipefail

# Builds & installs the native desktop app launcher + authentic Rabbit R1 hardware icon:
# - macOS: /Applications/R1 Pilot.app (with crisp .icns rendered from docs/r1-pilot-icon.svg)
# - Linux: ~/.local/share/applications/r1-pilot.desktop + 512px PNG icon

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REPO_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
SVG_ICON="$REPO_ROOT/docs/r1-pilot-icon.svg"
BIN="$HOME/.local/bin/r1-pilot"
OS="$(uname -s)"

render_png_icon() {
  local size="$1"
  local out="$2"
  # Use macOS qlmanage/sips or rsvg-convert when available for razor-sharp SVG rasterization,
  # falling back to an authentic supersampled pure-Python Rabbit R1 renderer.
  if command -v rsvg-convert >/dev/null 2>&1 && [ -f "$SVG_ICON" ]; then
    rsvg-convert -w "$size" -h "$size" "$SVG_ICON" -o "$out"
    return
  fi
  python3 - "$size" "$out" <<'PY'
import math, struct, sys, zlib
from pathlib import Path

size = int(sys.argv[1])
out_path = Path(sys.argv[2])

# 2x supersampled photo-accurate Rabbit R1 (1:1 luminous orange square, huge flush left black screen,
# embossed orange rotating camera housing with orange barrel, chrome-rimmed orange cylindrical scroll wheel,
# slim metallic silver side PTT button, smooth clean orange bottom-right)
ss = 2
w = h = size * ss
raw = bytearray(w * h * 4)

def in_rrect(x, y, x1, y1, x2, y2, r):
    if x < x1 or x > x2 or y < y1 or y > y2:
        return False
    dx = max(x1 + r - x, 0.0, x - (x2 - r))
    dy = max(y1 + r - y, 0.0, y - (y2 - r))
    return (dx * dx + dy * dy) <= r * r

def lerp(a, b, t):
    t = max(0.0, min(1.0, t))
    return int(a + (b - a) * t)

def sample_stops(t, stops):
    t = max(0.0, min(1.0, t))
    for i in range(len(stops) - 1):
        t0, c0 = stops[i]
        t1, c1 = stops[i + 1]
        if t <= t1:
            u = (t - t0) / max(1e-6, t1 - t0)
            return lerp(c0[0], c1[0], u), lerp(c0[1], c1[1], u), lerp(c0[2], c1[2], u)
    return stops[-1][1]

body_stops = [(0.0, (255, 106, 32)), (0.06, (246, 79, 0)), (0.93, (238, 71, 0)), (1.0, (206, 54, 0))]
wheel_stops = [
    (0.0, (158, 34, 0)), (0.14, (240, 72, 0)), (0.27, (255, 182, 140)),
    (0.38, (255, 130, 68)), (0.58, (244, 73, 0)), (0.85, (216, 52, 0)), (1.0, (136, 28, 0))
]
cam_stops = [
    (0.0, (66, 15, 0)), (0.20, (238, 74, 0)), (0.40, (255, 160, 108)),
    (0.62, (234, 67, 0)), (0.88, (176, 36, 0)), (1.0, (86, 18, 0))
]
silver_stops = [(0.0, (230, 232, 236)), (0.38, (158, 165, 176)), (0.78, (82, 88, 100)), (1.0, (46, 50, 58))]

for py in range(h):
    ny = py / h
    for px in range(w):
        nx = px / w
        r = g = b = a = 0

        # Slim metallic silver side PTT button on right edge (aligned with scroll wheel)
        if in_rrect(nx, ny, 0.935, 0.375, 0.980, 0.452, 0.012):
            r, g, b = sample_stops((ny - 0.375) / 0.077, silver_stops)
            a = 255

        # Main 1:1 square luminous orange chassis
        if in_rrect(nx, ny, 0.025, 0.035, 0.955, 0.965, 0.102):
            r, g, b = sample_stops((ny - 0.035) / 0.930, body_stops)
            a = 255

            # Huge flush left black portrait screen (~70% width, ~93% height)
            if in_rrect(nx, ny, 0.056, 0.066, 0.706, 0.934, 0.068):
                r, g, b = 6, 7, 9
                # Clean minimal R1 Pilot UI accents on screen
                if in_rrect(nx, ny, 0.10, 0.20, 0.66, 0.40, 0.030):
                    if not in_rrect(nx, ny, 0.11, 0.21, 0.65, 0.39, 0.022):
                        r, g, b = 246, 79, 0
                    else:
                        r, g, b = 19, 22, 30
                        if in_rrect(nx, ny, 0.145, 0.245, 0.31, 0.28, 0.012):
                            r, g, b = 24, 60, 82
                        elif in_rrect(nx, ny, 0.335, 0.252, 0.61, 0.274, 0.010):
                            r, g, b = 229, 231, 235
                        elif in_rrect(nx, ny, 0.145, 0.315, 0.54, 0.335, 0.009):
                            r, g, b = 100, 116, 139
                elif in_rrect(nx, ny, 0.10, 0.44, 0.66, 0.60, 0.030):
                    if not in_rrect(nx, ny, 0.106, 0.446, 0.654, 0.594, 0.024):
                        r, g, b = 36, 42, 56
                    else:
                        r, g, b = 15, 18, 25
                elif in_rrect(nx, ny, 0.34, 0.83, 0.66, 0.89, 0.028):
                    r, g, b = 246, 79, 0

            # TOP-RIGHT: Embossed orange rotating camera housing ("Rabbit Eye")
            elif in_rrect(nx, ny, 0.738, 0.066, 0.924, 0.252, 0.052):
                if not in_rrect(nx, ny, 0.744, 0.072, 0.918, 0.246, 0.046):
                    r, g, b = 166, 43, 0
                else:
                    r, g, b = 243, 76, 0
                # Inner recessed camera aperture + stowed glossy orange barrel
                if in_rrect(nx, ny, 0.774, 0.102, 0.888, 0.216, 0.028):
                    r, g, b = 11, 11, 14
                    if in_rrect(nx, ny, 0.778, 0.120, 0.884, 0.198, 0.012):
                        r, g, b = sample_stops((ny - 0.120) / 0.078, cam_stops)
                    elif in_rrect(nx, ny, 0.788, 0.200, 0.874, 0.210, 0.005):
                        r, g, b = 232, 236, 242

            # MIDDLE-RIGHT: Bright chrome-rimmed cutout + glossy ORANGE cylindrical scroll wheel
            elif in_rrect(nx, ny, 0.734, 0.312, 0.928, 0.516, 0.038):
                # Bright silver/chrome bevel rim
                r, g, b = 242, 245, 250
                if in_rrect(nx, ny, 0.744, 0.322, 0.918, 0.506, 0.029):
                    r, g, b = 10, 10, 13
                    # Axle pins
                    if 0.402 <= ny <= 0.426 and (nx < 0.755 or nx > 0.907):
                        r, g, b = 138, 36, 0
                    # Glossy orange scroll wheel drum
                    if in_rrect(nx, ny, 0.753, 0.334, 0.909, 0.494, 0.020):
                        r, g, b = sample_stops((ny - 0.334) / 0.160, wheel_stops)

        idx = (py * w + px) * 4
        raw[idx] = r; raw[idx + 1] = g; raw[idx + 2] = b; raw[idx + 3] = a

# Downsample 2x2 box filter for crisp anti-aliased edges
out_rows = bytearray()
for y in range(size):
    out_rows.append(0)
    for x in range(size):
        acc = [0, 0, 0, 0]
        for dy in range(ss):
            for dx in range(ss):
                i = ((y * ss + dy) * w + (x * ss + dx)) * 4
                for c in range(4):
                    acc[c] += raw[i + c]
        out_rows.extend(v // (ss * ss) for v in acc)

def chunk(tag: bytes, data: bytes) -> bytes:
    return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

ihdr = struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0)
png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(out_rows), 6)) + chunk(b"IEND", b"")
out_path.write_bytes(png)
PY
}

if [ "$OS" = "Darwin" ]; then
  APP_DIR="/Applications/R1 Pilot.app"
  echo "==> Building macOS app bundle at $APP_DIR"
  rm -rf "$APP_DIR"
  mkdir -p "$APP_DIR/Contents/MacOS" "$APP_DIR/Contents/Resources"

  ICONSET="/tmp/r1pilot.iconset"
  rm -rf "$ICONSET" && mkdir -p "$ICONSET"
  render_png_icon 512 "$ICONSET/icon_512x512.png"
  render_png_icon 256 "$ICONSET/icon_256x256.png"
  render_png_icon 128 "$ICONSET/icon_128x128.png"
  render_png_icon 64  "$ICONSET/icon_32x32@2x.png"
  render_png_icon 32  "$ICONSET/icon_32x32.png"
  render_png_icon 16  "$ICONSET/icon_16x16.png"
  cp "$ICONSET/icon_512x512.png" "$ICONSET/icon_256x256@2x.png"
  cp "$ICONSET/icon_256x256.png" "$ICONSET/icon_128x128@2x.png"
  cp "$ICONSET/icon_32x32.png"   "$ICONSET/icon_16x16@2x.png"

  iconutil -c icns "$ICONSET" -o "$APP_DIR/Contents/Resources/AppIcon.icns" 2>/dev/null || true
  if [ -d "$REPO_ROOT/bridge/r1_pilot/static" ]; then
    cp "$ICONSET/icon_512x512.png" "$REPO_ROOT/bridge/r1_pilot/static/r1-icon.png"
  fi
  rm -rf "$ICONSET"

  cat > "$APP_DIR/Contents/Info.plist" <<'PLIST'
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>CFBundleName</key><string>R1 Pilot</string>
  <key>CFBundleDisplayName</key><string>R1 Pilot</string>
  <key>CFBundleIdentifier</key><string>dev.r1pilot.desktop</string>
  <key>CFBundleVersion</key><string>0.1.0</string>
  <key>CFBundleShortVersionString</key><string>0.1.0</string>
  <key>CFBundleExecutable</key><string>R1PilotLauncher</string>
  <key>CFBundleIconFile</key><string>AppIcon</string>
  <key>CFBundlePackageType</key><string>APPL</string>
  <key>NSHighResolutionCapable</key><true/>
</dict>
</plist>
PLIST

  cat > "$APP_DIR/Contents/MacOS/R1PilotLauncher" <<EOF
#!/usr/bin/env bash
export PATH="\$HOME/.local/bin:/opt/homebrew/bin:/usr/local/bin:\$PATH"
exec "$BIN" app
EOF
  chmod +x "$APP_DIR/Contents/MacOS/R1PilotLauncher"
  touch "$APP_DIR"
  LSREG="/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister"
  if [ -x "$LSREG" ]; then
    "$LSREG" -f "$APP_DIR" >/dev/null 2>&1 || true
  fi
  echo "Installed macOS app: $APP_DIR"
else
  DESKTOP_DIR="$HOME/.local/share/applications"
  ICON_DIR="$HOME/.local/share/icons/hicolor/512x512/apps"
  mkdir -p "$DESKTOP_DIR" "$ICON_DIR"
  render_png_icon 512 "$ICON_DIR/r1-pilot.png"
  cat > "$DESKTOP_DIR/r1-pilot.desktop" <<EOF
[Desktop Entry]
Name=R1 Pilot
Comment=Rabbit R1 Remote Control Bridge for Claude Code & Antigravity
Exec=$BIN app
Icon=r1-pilot
Terminal=false
Type=Application
Categories=Development;Utility;
EOF
  echo "Installed Linux desktop launcher: $DESKTOP_DIR/r1-pilot.desktop"
fi
