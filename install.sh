#!/usr/bin/env bash
set -euo pipefail

# R1 Pilot Installer for macOS & Linux
# Installs the desktop Agent Bridge daemon into an isolated Python venv
# and exposes `r1-pilot` on ~/.local/bin.

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
BRIDGE_DIR="$SCRIPT_DIR/bridge"
INSTALL_ROOT="${XDG_DATA_HOME:-$HOME/.local/share}/r1-pilot"
VENV_DIR="$INSTALL_ROOT/venv"
BIN_DIR="$HOME/.local/bin"

echo "==> Installing R1 Pilot Agent Bridge (macOS / Linux)"

if ! command -v python3 >/dev/null 2>&1; then
  echo "Error: python3 (>= 3.10) is required." >&2
  exit 1
fi

PY_VER="$(python3 -c 'import sys; print(f"{sys.version_info.major}.{sys.version_info.minor}")')"
echo "    Found Python $PY_VER"

mkdir -p "$INSTALL_ROOT" "$BIN_DIR"
if [ ! -d "$VENV_DIR" ]; then
  python3 -m venv "$VENV_DIR"
fi

"$VENV_DIR/bin/pip" install --quiet --upgrade pip
"$VENV_DIR/bin/pip" install --quiet -e "$BRIDGE_DIR[desktop]" || "$VENV_DIR/bin/pip" install --quiet -e "$BRIDGE_DIR"

ln -sf "$VENV_DIR/bin/r1-pilot" "$BIN_DIR/r1-pilot"

if [ -x "$SCRIPT_DIR/scripts/build-desktop-app.sh" ]; then
  "$SCRIPT_DIR/scripts/build-desktop-app.sh" || true
fi

if [ -d "$HOME/.gemini/config" ]; then
  "$BIN_DIR/r1-pilot" install-sidecar || true
fi

echo ""
echo "Installed r1-pilot to: $BIN_DIR/r1-pilot"
case ":$PATH:" in
  *":$BIN_DIR:"*) ;;
  *)
    echo ""
    echo "Add ~/.local/bin to your PATH if it isn't already:"
    echo "  export PATH=\"\$HOME/.local/bin:\$PATH\""
    ;;
esac

echo ""
echo "Quick start:"
echo "  r1-pilot doctor                # Check Claude Code, Antigravity, voice & network"
echo "  r1-pilot start                 # Start local bridge + print R1 pairing QR"
echo "  r1-pilot start --tunnel cloudflare  # Start with instant 4G LTE SIM remote access"
