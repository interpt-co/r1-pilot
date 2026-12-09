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

# 2x supersampled authentic Rabbit R1 (1:1 luminous orange square, flush black screen,
# black rotating camera eye + lens, iconic off-white ribbed scroll wheel, 4x4 speaker grille)
ss = 2
w = h = size * ss
raw = bytearray(w * h * 4)

def in_rrect(x, y, x1, y1, x2, y2, r):
    if x < x1 or x > x2 or y < y1 or y > y2:
        return False
    dx = max(x1 + r - x, 0.0, x - (x2 - r))
    dy = max(y1 + r - y, 0.0, y - (y2 - r))
    return (dx * dx + dy * dy) <= r * r

# Coordinates in normalized [0..1]
speaker_pts = [(0.69 + c * 0.044, 0.72 + r * 0.044) for r in range(4) for c in range(4)]

for py in range(h):
    ny = py / h
    for px in range(w):
        nx = px / w
        r = g = b = a = 0

        # Side PTT button on right edge
        if in_rrect(nx, ny, 0.90, 0.27, 0.96, 0.48, 0.02):
            r, g, b, a = 235, 76, 8, 255

        # Main 1:1 square luminous orange chassis
        if in_rrect(nx, ny, 0.05, 0.05, 0.92, 0.92, 0.14):
            grad = (nx + ny) * 0.5
            r = int(255 - grad * 20)
            g = int(96 - grad * 32)
            b = int(18 - grad * 18)
            a = 255

            # Flush left black portrait display bezel
            if in_rrect(nx, ny, 0.125, 0.125, 0.585, 0.845, 0.052):
                r, g, b = 10, 12, 16
                # Active orange-bordered card inside display
                if in_rrect(nx, ny, 0.175, 0.23, 0.535, 0.39, 0.022):
                    if not in_rrect(nx, ny, 0.184, 0.239, 0.526, 0.381, 0.016):
                        r, g, b = 254, 80, 0
                    else:
                        r, g, b = 24, 27, 36
                elif in_rrect(nx, ny, 0.35, 0.75, 0.535, 0.80, 0.024):
                    r, g, b = 254, 80, 0

            # Top-right recessed rotating camera eye
            elif in_rrect(nx, ny, 0.65, 0.135, 0.855, 0.34, 0.042):
                r, g, b = 18, 20, 26
                cdx, cdy = nx - 0.752, ny - 0.237
                dist = math.hypot(cdx, cdy)
                if dist < 0.062:
                    r, g, b = 9, 11, 16
                if dist < 0.044:
                    r, g, b = 24, 36, 56
                if math.hypot(nx - 0.736, ny - 0.221) < 0.012:
                    r, g, b = 125, 211, 252

            # Middle-right recessed well + ICONIC OFF-WHITE ribbed scroll wheel
            elif in_rrect(nx, ny, 0.67, 0.395, 0.835, 0.645, 0.082):
                r, g, b = 178, 50, 0
                if in_rrect(nx, ny, 0.686, 0.411, 0.819, 0.629, 0.066):
                    curve = 1.0 - abs((ny - 0.52) / 0.11) * 0.14
                    rib = -14 if int(ny * 46) % 2 == 0 else 0
                    r = max(0, min(255, int(244 * curve + rib)))
                    g = max(0, min(255, int(242 * curve + rib)))
                    b = max(0, min(255, int(236 * curve + rib)))

            # Bottom-right machined speaker dot grille (4x4)
            else:
                for sx, sy in speaker_pts:
                    if math.hypot(nx - sx, ny - sy) < 0.011:
                        r, g, b = 125, 36, 0
                        break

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
