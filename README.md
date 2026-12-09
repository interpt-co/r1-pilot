<p align="center">
  <img src="docs/r1-pilot-icon.svg" width="128" height="128" alt="R1 Pilot Rabbit R1 Icon" />
</p>

<h1 align="center">R1 Pilot</h1>

Turn your **Rabbit R1** into a pocket-sized, all-day-battery remote control for **Claude Code**, **Google Antigravity**, and any other AI coding agent — over Wi-Fi or your R1's **4G LTE Nano-SIM** from anywhere.

Open source (MIT). Runs natively on minimal vanilla Android (zero Google Play Services) via Rabbit's official Developer Mode unlock, paired with a lightweight native desktop app for **macOS and Linux**.

---

## Screenshots

### Desktop Control Center (macOS & Linux)

<p align="center">
  <img src="docs/screenshots/desktop-app.png" width="840" alt="R1 Pilot Desktop Control Center showing live Antigravity and Claude Code sessions, 4G LTE tunnel status, and remote Linux peer federation" />
</p>

### Rabbit R1 Hardware Simulator & Native R1 Device UI

<table>
  <tr>
    <td align="center" width="66%">
      <img src="docs/screenshots/r1-simulator.png" alt="Rabbit R1 1:1 Hardware Simulator with live demo sessions" /><br/>
      <sub><b>1:1 Rabbit R1 Hardware Simulator</b> (built into the Desktop App)</sub>
    </td>
    <td align="center" width="34%">
      <img src="docs/screenshots/r1-device-ui.png" alt="Native 480x640 Rabbit R1 conversation UI with Markdown, collapsible Activity bar, and 4G sync" /><br/>
      <sub><b>Native 480×640 R1 Device UI</b> (Markdown, collapsible Activity bar &amp; PTT)</sub>
    </td>
  </tr>
</table>

---

## Highlights

- **Full Rabbit R1 Hardware Support**
  - **Side PTT Button** (remapped cleanly at the OS keylayout level — no Android power menu!):
    - **Hold (>220 ms):** Push-to-Talk voice dictation with live animated 18-bar orange waveform & `● REC` timer.
    - **Single tap:** Sleep / wake screen instantly.
    - **Double tap:** Swivel open the rotating **Camera Eye (`180°`)**.
  - **Analog Scroll Wheel (`och1970_holl_key`):** Crisp 1-card focus on the agent list + accelerated rapid-spin scrolling in chats and settings.
  - **Rotating Camera (`MS35774`):** Swivels automatically to `180°` (rear) for QR pairing and photo capture, flips upright to `0°` (front selfie with automatic 180° transform), and stows privately to `90°` when closed.
  - **Speaker & Mic:** Compact 48 kHz AAC spoken replies over the R1 speaker (keeps playing even when the screen dims to save battery) + in-app **VOL − / +** controls.
  - **4G LTE Nano-SIM + Wi-Fi:** Built-in Cloudflare Quick Tunnel toggle (or Tailscale / custom HTTPS) with automatic Primary → LAN failover.
- **Bespoke 2.88" (`480×640`) Industrial UI**
  - True edge-to-edge immersive Home Launcher (no wasted Android status/nav bars, no swipe lockscreen).
  - Color-coded provider badges (**`ANTIGRAVITY`**, **`CLAUDE`**, **`CLI`**, **`HOOK`**).
  - Pure Markdown chat bubbles (inline code chips, recessed code blocks, headings, bold/italic, hanging-indent lists, narrow-screen tables).
  - **Collapsible Top Activity Bar** (`▶ Running ... ▾`) to inspect ongoing & past tool commands without polluting the conversation.
  - **Inline Media & Photo Attachments:** Renders agent screenshots/images inline with tap-to-zoom full-screen lightbox, plays audio/video media, and lets you snap & attach photos directly to prompts.
  - **Interactive Approve / Deny Cards:** Forward Claude Code tool-permission prompts straight to your R1 screen.
- **Extreme Low-Battery Architecture (All-Day on 1,000 mAh)**
  - Runs on vanilla **LineageOS 20.0 (Android 13, zero Google Play Services)**.
  - **LTE `RRC_IDLE` Sleep (`ULTRA` mode):** Cleanly drops the WebSocket 15 seconds after screen-off so the 4G LTE modem enters ~8 mA standby, reconnecting in <300 ms on wake.
  - **Zero-Idle-Draw UI** (no continuous GPU animations; waveform only draws during active PTT hold) + **host-offloaded STT/TTS** (zero on-device ML burn).
  - Includes `scripts/optimize-battery.sh` to disable animations, unused radios, and stock AOSP bloat.
- **Bank-Grade Local Security & Desktop App**
  - Native desktop window (**`/Applications/R1 Pilot.app`** on macOS, **`.desktop` launcher** on Linux) — zero Electron bloat.
  - Encrypted **AES-256-GCM** API key vault (macOS Keychain / Linux `0600`) for **xAI Grok**, **Groq**, **OpenAI**, **Anthropic**, and **Google Gemini**.
  - **60-Second Single-Use Encrypted QR Pairing:** QR contains **zero API keys and zero permanent tokens** — performs an HMAC-SHA256 + AES-256-GCM handshake to mint a per-device revocable token stored in hardware-backed **Android Keystore**.
  - **Multi-Host Federation:** Link your Linux workstation and Mac together in the desktop app to see and control sessions across all machines from one Rabbit R1.

---

## Architecture

```mermaid
flowchart LR
  subgraph R1["Rabbit R1 (Minimal Vanilla Android 13)"]
    UI["R1 Pilot Launcher (Kotlin, Zero-GMS)"]
    HW["PTT · Scroll Wheel · MS35774 Camera · Mic · Speaker"]
    KS["Android Keystore (Revocable Token)"]
    UI --- HW
    UI --- KS
  end

  subgraph HOST["Desktop App / Bridge (macOS & Linux)"]
    API["FastAPI + WebSocket + Media Proxy"]
    VAULT["AES-256-GCM Key Vault (Keychain / 0600)"]
    VOICE["Host STT (Gemini/Groq/OpenAI/Whisper) & TTS (AAC)"]
    ADAPTERS["Adapters: Claude Code · Antigravity · CLI · Webhooks · Peer Bridges"]
    API --- VAULT
    API --- VOICE
    API --- ADAPTERS
  end

  R1 <-->|"4G LTE SIM (Cloudflare / Tailscale HTTPS)\nor Local Wi-Fi (Auto-Failover)"| HOST
```

---

## Quick Start

### 1. Install the Desktop App & Bridge (macOS & Linux)

```bash
git clone https://github.com/interpt-co/r1-pilot.git
cd r1-pilot
./install.sh
```

This creates an isolated Python environment at `~/.local/share/r1-pilot/venv`, exposes `r1-pilot` on `~/.local/bin`, and installs:
- **macOS:** `/Applications/R1 Pilot.app` (launch from Spotlight, Applications, or `r1-pilot app`)
- **Linux:** `~/.local/share/applications/r1-pilot.desktop` (or run `r1-pilot app` / `r1-pilot start`)

Optional (recommended for 4G LTE SIM access without port forwarding):
```bash
# macOS
brew install cloudflared
# Linux: https://developers.cloudflare.com/cloudflare-one/connections/connect-networks/downloads/
```

Launch **R1 Pilot** (from Applications or `r1-pilot app`), open **API Key Vault**, paste at least one STT key (**Gemini**, **Groq**, or **OpenAI**), and click **Enable 4G LTE Tunnel** in the top bar if you want remote SIM access.

---

### 2. Unlock & Provision Your Rabbit R1

1. **Unlock via Official Rabbit Developer Mode & Flash Vanilla Android 13 GSI:**
   Follow the exact step-by-step walkthrough in [scripts/unlock-and-flash-guide.md](scripts/unlock-and-flash-guide.md) (uses Rabbit's official portal at `https://os3.rabbit.tech` / `https://hole.rabbit.tech` + [scripts/enter-fastboot.py](scripts/enter-fastboot.py) for the MediaTek preloader `FASTBOOT` handshake).
2. **Provision R1 Pilot & Apply Extreme Battery Profile (1 command):**
   Download `r1-pilot-app.apk` from [GitHub Releases](https://github.com/interpt-co/r1-pilot/releases) (or build from source below), connect your R1 over USB with USB Debugging enabled, and run:
   ```bash
   ./scripts/setup-r1.sh path/to/r1-pilot-app.apk
   ```
   This automatically:
   - Skips the stock setup wizard & disables swipe lockscreen
   - Sets display density to `240` for crisp rendering on `480×640`
   - Installs `R1 Pilot`, grants Mic/Camera permissions, and sets it as the default Home Launcher
   - Remaps the physical side button (`KEY_POWER` → `F1 WAKE`) via `/data/system/devices/keylayout/` so holding it triggers PTT instead of Android's power menu
   - Grants writable permissions on the `MS35774` camera stepper motor sysfs node
   - Applies [scripts/optimize-battery.sh](scripts/optimize-battery.sh) and sets speaker volume to 80%

---

### 3. Pair in 10 Seconds

1. On your R1, tap **WI-FI** to connect to Wi-Fi (or insert your 4G LTE Nano-SIM).
2. In the **R1 Pilot** desktop app → **Pair Rabbit R1** → click **Generate 60-Second Pairing QR**.
3. Tap **SCAN QR** on your R1 and point the rotating camera at the screen.

You're live! Turn the scroll wheel to browse your agents, tap a card to open the chat, and hold the side PTT button to speak.

---

## Multi-Machine Setup (Control Mac + Linux Together)

Want to see and control Claude Code & Antigravity sessions running on a second machine (e.g., your Linux workstation) from the same Rabbit R1?

1. Install and start R1 Pilot on your Linux machine:
   ```bash
   ./install.sh
   r1-pilot start --tunnel cloudflare   # or expose over Tailscale / LAN
   ```
2. On your primary Mac/desktop **R1 Pilot** window → **Remote Machines**, add your Linux machine's label (e.g. `Linux`), URL, and auth token (from `~/.config/r1-pilot/config.yaml` on Linux).
3. All your Linux sessions immediately appear on your R1 tagged `[LINUX]` alongside your local sessions — including live transcripts, PTT prompts, and proxied images.

---

## Adding Other Agents & Approval Hooks

- **Auto-discovered CLI agents:** If `codex`, `gemini`, or `opencode` is on your `PATH`, R1 Pilot discovers it automatically.
- **Custom CLI / HTTP Webhooks:** Add entries under `cli_agents:` or `webhook_agents:` in `~/.config/r1-pilot/config.yaml`.
- **Claude Code Tool Approvals on R1:** Wire [scripts/claude-approval-hook.py](scripts/claude-approval-hook.py) into `~/.claude/settings.json` under `hooks.PreToolUse` (or `PermissionRequest`) to get one-tap **APPROVE / DENY** cards on your R1 screen.

---

## Building the Android APK from Source

Requires JDK 17 and Android SDK 34:

```bash
cd android
./gradlew assembleDebug
# Output: android/app/build/outputs/apk/debug/app-debug.apk
```

---

## Security

R1 Pilot is designed with defense-in-depth for personal developer credentials and remote LTE operation. See [SECURITY.md](SECURITY.md) for the complete cryptographic pairing protocol, Zero-Key Mode details, localhost CSRF/DNS-rebinding protections, and vulnerability reporting.

## Contributing & License

Pull requests, new agent adapters, and hardware improvements are welcome! See [CONTRIBUTING.md](CONTRIBUTING.md).

Licensed under the [MIT License](LICENSE).
