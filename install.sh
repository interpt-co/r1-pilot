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

# Ensure cloudflared is available for zero-config 4G LTE SIM remote access (works through NAT & firewalls)
if ! command -v cloudflared >/dev/null 2>&1 && [ ! -x "$BIN_DIR/cloudflared" ]; then
  OS="$(uname -s)"
  ARCH="$(uname -m)"
  if [ "$OS" = "Linux" ]; then
    CF_ARCH=""
    case "$ARCH" in
      x86_64|amd64) CF_ARCH="amd64" ;;
      aarch64|arm64) CF_ARCH="arm64" ;;
    esac
    if [ -n "$CF_ARCH" ] && command -v curl >/dev/null 2>&1; then
      echo "==> Installing cloudflared ($CF_ARCH) to $BIN_DIR/cloudflared for 4G LTE tunnel support..."
      if curl -fsSL "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-${CF_ARCH}" -o "$BIN_DIR/cloudflared"; then
        chmod +x "$BIN_DIR/cloudflared"
        echo "    Installed cloudflared to $BIN_DIR/cloudflared"
      else
        rm -f "$BIN_DIR/cloudflared"
        echo "    Warning: could not auto-download cloudflared; install manually for 4G tunnel support."
      fi
    fi
  elif [ "$OS" = "Darwin" ]; then
    echo "    Tip: install cloudflared for 4G LTE tunnel support: brew install cloudflared"
  fi
fi

# Helpful Linux firewall hint for fast local LAN fallback (Cloudflare Tunnel works even without this)
if [ "$(uname -s)" = "Linux" ]; then
  if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -qi "Status: active"; then
    echo ""
    echo "Note: ufw firewall is active on this Linux host."
    echo "  - For 4G LTE + remote access (works through any firewall): r1-pilot start --tunnel cloudflare"
    echo "  - Optional local LAN fallback: sudo ufw allow 8765/tcp"
  elif command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
    echo ""
    echo "Note: firewalld is active on this Linux host."
    echo "  - For 4G LTE + remote access (works through any firewall): r1-pilot start --tunnel cloudflare"
    echo "  - Optional local LAN fallback: sudo firewall-cmd --add-port=8765/tcp --permanent && sudo firewall-cmd --reload"
  fi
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
echo "  r1-pilot doctor                      # Check Claude Code, Antigravity, voice & network"
echo "  r1-pilot start --tunnel cloudflare   # Recommended: starts bridge + 4G LTE HTTPS tunnel"
echo "  r1-pilot app --tunnel cloudflare     # Launches native desktop window + 4G LTE tunnel"
