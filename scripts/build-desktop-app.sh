#!/usr/bin/env bash
set -euo pipefail

# Builds & installs the native desktop app launcher for R1 Pilot:
# - macOS: /Applications/R1 Pilot.app (with custom Rabbit Orange app icon)
# - Linux: ~/.local/share/applications/r1-pilot.desktop

BIN="$HOME/.local/bin/r1-pilot"
OS="$(uname -s)"

if [ "$OS" = "Darwin" ]; then
  APP_DIR="/Applications/R1 Pilot.app"
  echo "==> Building macOS app bundle at $APP_DIR"
  rm -rf "$APP_DIR"
  mkdir -p "$APP_DIR/Contents/MacOS" "$APP_DIR/Contents/Resources"

  # Generate crisp 512x512 Rabbit Orange industrial icon -> .icns
  ICONSET="/tmp/r1pilot.iconset"
  rm -rf "$ICONSET" && mkdir -p "$ICONSET"
  python3 - <<'PY'
import struct, zlib
from pathlib import Path

def make_png(size: int) -> bytes:
    # Draw crisp rounded orange square with dark R1 screen & wheel glyph
    w = h = size
    raw = bytearray()
    rad = int(size * 0.22)
    for y in range(h):
        raw.append(0)
        for x in range(w):
            # Rounded square mask
            dx = max(rad - x, 0, x - (w - 1 - rad))
            dy = max(rad - y, 0, y - (h - 1 - rad))
            inside = (dx * dx + dy * dy) <= rad * rad
            if not inside:
                raw.extend((0, 0, 0, 0))
                continue
            # Dark bezel screen on left half
            sx1, sx2 = int(w * 0.14), int(w * 0.62)
            sy1, sy2 = int(h * 0.18), int(h * 0.82)
            # Scroll wheel on right
            wx1, wx2 = int(w * 0.70), int(w * 0.86)
            wy1, wy2 = int(h * 0.44), int(h * 0.80)
            # Camera eye top-right
            cx, cy, cr = int(w * 0.78), int(h * 0.27), int(w * 0.085)
            if sx1 <= x <= sx2 and sy1 <= y <= sy2:
                raw.extend((11, 12, 15, 255))
            elif wx1 <= x <= wx2 and wy1 <= y <= wy2:
                stripe = 34 if (y // max(2, size // 64)) % 2 == 0 else 20
                raw.extend((stripe, stripe + 2, stripe + 6, 255))
            elif (x - cx) ** 2 + (y - cy) ** 2 <= cr * cr:
                raw.extend((18, 20, 26, 255))
            else:
                raw.extend((255, 77, 0, 255))
    def chunk(tag: bytes, data: bytes) -> bytes:
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)
    ihdr = struct.pack(">IIBBBBB", w, h, 8, 6, 0, 0, 0)
    return b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", ihdr) + chunk(b"IDAT", zlib.compress(bytes(raw), 6)) + chunk(b"IEND", b"")

iconset = Path("/tmp/r1pilot.iconset")
for s in (16, 32, 64, 128, 256, 512):
    data = make_png(s)
    (iconset / f"icon_{s}x{s}.png").write_bytes(data)
    if s <= 256:
        (iconset / f"icon_{s//2 if s>=32 else 16}x{s//2 if s>=32 else 16}@2x.png").write_bytes(data)
PY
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
  echo "Installed macOS app: $APP_DIR"
else
  DESKTOP_DIR="$HOME/.local/share/applications"
  mkdir -p "$DESKTOP_DIR"
  cat > "$DESKTOP_DIR/r1-pilot.desktop" <<EOF
[Desktop Entry]
Name=R1 Pilot
Comment=Rabbit R1 Remote Control Bridge for Claude Code & Antigravity
Exec=$BIN app
Terminal=false
Type=Application
Categories=Development;Utility;
EOF
  echo "Installed Linux desktop launcher: $DESKTOP_DIR/r1-pilot.desktop"
fi
