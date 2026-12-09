# Security Model & Policy

R1 Pilot connects a pocket hardware device (over Wi-Fi or 4G LTE) to local coding agents running on your workstation. Security is treated as a first-class design requirement.

## Threat Model & Protections

### 1. Encrypted API Key Vault (Desktop)
- Provider API keys (**xAI Grok**, **Groq**, **OpenAI**, **Anthropic**, **Google Gemini**) are stored in `~/.config/r1-pilot/vault.enc` (`chmod 0600`) encrypted with **AES-256-GCM**.
- On **macOS**, the 256-bit vault master key is stored in the native **macOS Login Keychain** (`dev.r1pilot.vault`). On **Linux**, it is stored in a `0600` local keyfile (`~/.config/r1-pilot/.vault.key`) or derived from `R1_PILOT_MASTER_KEY`.
- Raw API keys are **never** written to `config.yaml` and **never** returned by any HTTP endpoint (the local UI receives masked previews only, e.g. `sk-••••1234`).

### 2. Zero-Key Mode (Default) & Revocable Device Tokens
- By default (**Zero-Key Mode**), your provider API keys **never leave your desktop host**.
- Each paired Rabbit R1 receives its own high-entropy revocable bearer token (`r1p_...`), stored on the host strictly as a **SHA-256 hash** and on the Rabbit R1 inside hardware-backed **Android Keystore (`AES/GCM/NoPadding`, 256-bit)**.
- If your Rabbit R1 is lost or stolen, click **Revoke** in the desktop app to immediately invalidate that device's token without rotating any of your LLM API keys.
- If you explicitly enable *"Also transfer encrypted API keys to R1 Keystore"* during QR generation, those keys are transmitted only inside the AES-256-GCM encrypted pairing response (never in the QR itself) and stored inside Android Keystore.

### 3. Single-Use 60-Second Encrypted QR Pairing (Protocol v2)
- Pairing QR codes contain **zero API keys and zero permanent tokens** — only an ephemeral 256-bit secret `K`, a one-time `pair_id`, and endpoint URLs.
- Each QR expires automatically after **60 seconds** and is **burned immediately on the first claim attempt** (even on an invalid proof), blocking replay and brute-force attempts.
- The R1 proves possession of `K` via `HMAC-SHA256(K, pair_id + ":" + device_name)` and decrypts the server's response with `AES-256-GCM` using `SHA-256(K || "r1-pilot-pair-v2")` and `AAD = pair_id`, then zeroes `K` from memory.

### 4. Localhost-Only Control Center (CSRF & DNS-Rebinding Guard)
- The desktop setup UI (`/setup`, `/simulator`, and all `/api/setup/*` routes) enforces strict loopback checks:
  - Rejects any non-loopback client IP (`403`).
  - Rejects any request carrying `CF-Connecting-IP` or `X-Forwarded-For` headers (so exposing the bridge via Cloudflare Tunnel or a reverse proxy **cannot** expose `/setup`).
  - Validates the `Host` header (`127.0.0.1` / `localhost`) to prevent DNS rebinding.
  - Validates the `Origin` header and restricts CORS strictly to `http://127.0.0.1:<port>` and `http://localhost:<port>` to prevent cross-site browser CSRF.

### 5. Safe Opaque Media Serving
- Agents can reference local screenshots, audio, video, or PDFs. Rather than allowing the R1 to request arbitrary host paths, `MediaRegistry` registers only files explicitly referenced by discovered transcripts under opaque SHA-256 IDs (`/api/media/m_<16hex>`), requiring valid bearer authentication on every request.

### 6. Transport Security Recommendations
- For **4G LTE SIM / remote access**, always use an **HTTPS** tunnel (Cloudflare Tunnel, Tailscale Serve/Funnel, or a TLS reverse proxy) — never expose plain HTTP directly on the public internet.
- Cleartext HTTP is permitted in `AndroidManifest.xml` solely for private home LAN fallback (`http://192.168.x.x:8765`) and USB `adb reverse` (`http://127.0.0.1:8765`).

## Reporting a Vulnerability

Please do not open a public issue for security vulnerabilities. Report them privately via GitHub Security Advisories on `interpt-co/r1-pilot`.
