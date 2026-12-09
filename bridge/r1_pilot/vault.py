"""Encrypted desktop key vault, revocable device tokens, and single-use AES-256-GCM QR pairing.

Security model:
- Provider API keys (Grok/xAI, Groq, OpenAI, Anthropic, Gemini) are stored in an
  AES-256-GCM encrypted vault (~/.config/r1-pilot/vault.enc, chmod 0600).
- On macOS, the 256-bit vault master key is stored in the macOS Login Keychain; on Linux
  it uses a 0600 local keyfile inside the user's config directory (or R1_PILOT_MASTER_KEY).
- Pairing QR codes NEVER contain raw API keys or permanent auth tokens. They contain only
  an ephemeral 256-bit pairing key + single-use pair_id valid for 60 seconds.
- The R1 proves possession of the QR via HMAC-SHA256, burns the pair_id, and receives its
  revocable device token (and optional opted-in keys) wrapped in AES-256-GCM.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import json
import os
import platform
import secrets
import shutil
import subprocess
import time
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from cryptography.hazmat.primitives.ciphers.aead import AESGCM

from .config import default_config_dir

KEYCHAIN_SERVICE = "dev.r1pilot.vault"
KEYCHAIN_ACCOUNT = "master-key"

SUPPORTED_KEY_NAMES = (
    "grok_api_key",       # xAI Grok
    "groq_api_key",       # Groq (ultra-fast Whisper STT & LLM)
    "openai_api_key",     # OpenAI (Whisper STT, TTS, GPT)
    "anthropic_api_key",  # Anthropic (Claude)
    "gemini_api_key",     # Google Gemini
)


def _b64u_encode(data: bytes) -> str:
    return base64.urlsafe_b64encode(data).rstrip(b"=").decode("ascii")


def _b64u_decode(text: str) -> bytes:
    pad = "=" * (-len(text) % 4)
    return base64.urlsafe_b64decode(text + pad)


def mask_secret(value: str | None) -> str:
    if not value:
        return ""
    if len(value) <= 8:
        return "••••"
    return f"{value[:4]}••••{value[-4:]}"


def hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


@dataclass
class PendingPairing:
    pair_id: str
    secret_bytes: bytes
    expires_at: float
    include_provider_keys: bool
    device_label: str


class SecretVault:
    """Encrypted-at-rest secret vault + revocable R1 device registry + ephemeral QR pairing."""

    def __init__(self, config_dir: Path | None = None, master_key: bytes | None = None):
        self.config_dir = config_dir or default_config_dir()
        self.config_dir.mkdir(parents=True, exist_ok=True)
        self.vault_path = self.config_dir / "vault.enc"
        self.keyfile_path = self.config_dir / ".vault.key"
        self._master_key = master_key or self._load_or_create_master_key()
        self._pending: dict[str, PendingPairing] = {}
        self._data: dict[str, Any] = self._load_vault()

    def _load_or_create_master_key(self) -> bytes:
        env_key = os.environ.get("R1_PILOT_MASTER_KEY")
        if env_key:
            return hashlib.sha256(env_key.encode("utf-8")).digest()

        # On macOS, prefer native Keychain for the 256-bit vault master key.
        if platform.system() == "Darwin" and shutil.which("security"):
            try:
                found = subprocess.run(
                    [
                        "security",
                        "find-generic-password",
                        "-s",
                        KEYCHAIN_SERVICE,
                        "-a",
                        KEYCHAIN_ACCOUNT,
                        "-w",
                    ],
                    capture_output=True,
                    text=True,
                    timeout=3,
                )
                if found.returncode == 0 and found.stdout.strip():
                    raw = _b64u_decode(found.stdout.strip())
                    if len(raw) == 32:
                        return raw
            except Exception:
                pass

        if self.keyfile_path.exists():
            raw = _b64u_decode(self.keyfile_path.read_text(encoding="utf-8").strip())
            if len(raw) == 32:
                return raw

        new_key = secrets.token_bytes(32)
        encoded = _b64u_encode(new_key)

        stored_in_keychain = False
        if platform.system() == "Darwin" and shutil.which("security"):
            try:
                res = subprocess.run(
                    [
                        "security",
                        "add-generic-password",
                        "-U",
                        "-s",
                        KEYCHAIN_SERVICE,
                        "-a",
                        KEYCHAIN_ACCOUNT,
                        "-w",
                        encoded,
                    ],
                    capture_output=True,
                    text=True,
                    timeout=3,
                )
                stored_in_keychain = res.returncode == 0
            except Exception:
                stored_in_keychain = False

        if not stored_in_keychain:
            self.keyfile_path.write_text(encoded, encoding="utf-8")
            try:
                os.chmod(self.keyfile_path, 0o600)
            except OSError:
                pass

        return new_key

    def _load_vault(self) -> dict[str, Any]:
        if not self.vault_path.exists():
            return {"api_keys": {}, "devices": {}}
        try:
            blob = json.loads(self.vault_path.read_text(encoding="utf-8"))
            nonce = _b64u_decode(blob["nonce"])
            ct = _b64u_decode(blob["ciphertext"])
            plain = AESGCM(self._master_key).decrypt(nonce, ct, b"r1-pilot-vault-v1")
            parsed = json.loads(plain.decode("utf-8"))
            parsed.setdefault("api_keys", {})
            parsed.setdefault("devices", {})
            return parsed
        except Exception:
            return {"api_keys": {}, "devices": {}}

    def _save_vault(self) -> None:
        nonce = secrets.token_bytes(12)
        plain = json.dumps(self._data).encode("utf-8")
        ct = AESGCM(self._master_key).encrypt(nonce, plain, b"r1-pilot-vault-v1")
        blob = {"v": 1, "nonce": _b64u_encode(nonce), "ciphertext": _b64u_encode(ct)}
        self.vault_path.write_text(json.dumps(blob), encoding="utf-8")
        try:
            os.chmod(self.vault_path, 0o600)
        except OSError:
            pass

    # --- Provider API Keys ---

    def set_api_keys(self, updates: dict[str, str | None]) -> None:
        api_keys: dict[str, str] = self._data.setdefault("api_keys", {})
        for name, val in updates.items():
            if name not in SUPPORTED_KEY_NAMES:
                continue
            if val is None:
                continue
            cleaned = val.strip()
            if cleaned == "":
                api_keys.pop(name, None)
            else:
                api_keys[name] = cleaned
        self._save_vault()

    def get_api_key(self, name: str) -> str | None:
        val = self._data.get("api_keys", {}).get(name)
        if val:
            return str(val)
        env_map = {
            "grok_api_key": ("XAI_API_KEY", "GROK_API_KEY"),
            "groq_api_key": ("GROQ_API_KEY",),
            "openai_api_key": ("OPENAI_API_KEY",),
            "anthropic_api_key": ("ANTHROPIC_API_KEY",),
            "gemini_api_key": ("GEMINI_API_KEY", "GOOGLE_API_KEY"),
        }
        for env_name in env_map.get(name, ()):
            env_val = os.environ.get(env_name)
            if env_val:
                return env_val.strip()
        return None

    def get_all_api_keys_raw(self) -> dict[str, str]:
        out: dict[str, str] = {}
        for name in SUPPORTED_KEY_NAMES:
            val = self.get_api_key(name)
            if val:
                out[name] = val
        return out

    def masked_key_status(self) -> dict[str, dict[str, Any]]:
        status: dict[str, dict[str, Any]] = {}
        stored = self._data.get("api_keys", {})
        for name in SUPPORTED_KEY_NAMES:
            val = self.get_api_key(name)
            source = "vault" if stored.get(name) else ("env" if val else "none")
            status[name] = {
                "configured": bool(val),
                "masked": mask_secret(val),
                "source": source,
            }
        return status

    # --- Revocable Device Tokens ---

    def verify_device_token(self, token: str) -> str | None:
        """Return device_id if token matches a non-revoked paired device."""
        if not token:
            return None
        digest = hash_token(token)
        for dev_id, info in self._data.get("devices", {}).items():
            if info.get("revoked"):
                continue
            if secrets.compare_digest(info.get("token_hash", ""), digest):
                return dev_id
        return None

    def list_devices(self) -> list[dict[str, Any]]:
        devices = []
        for dev_id, info in self._data.get("devices", {}).items():
            devices.append(
                {
                    "id": dev_id,
                    "name": info.get("name", "Rabbit R1"),
                    "paired_at": info.get("paired_at", ""),
                    "revoked": bool(info.get("revoked", False)),
                    "shared_keys": bool(info.get("shared_keys", False)),
                }
            )
        return devices

    def revoke_device(self, device_id: str) -> bool:
        dev = self._data.get("devices", {}).get(device_id)
        if not dev:
            return False
        dev["revoked"] = True
        self._save_vault()
        return True

    # --- Single-Use 60s Encrypted QR Pairing (Protocol v2) ---

    def _prune_expired(self) -> None:
        now = time.time()
        expired = [pid for pid, p in self._pending.items() if p.expires_at <= now]
        for pid in expired:
            self._pending.pop(pid, None)

    def create_pairing_session(
        self,
        primary_url: str,
        fallback_url: str | None,
        bridge_name: str,
        include_provider_keys: bool = False,
        ttl_seconds: int = 60,
        device_label: str = "Rabbit R1",
    ) -> dict[str, Any]:
        """Generate a short-lived, single-use QR payload containing ZERO permanent secrets."""
        self._prune_expired()
        pair_id = secrets.token_urlsafe(12)
        secret_bytes = secrets.token_bytes(32)
        expires_at = time.time() + ttl_seconds
        self._pending[pair_id] = PendingPairing(
            pair_id=pair_id,
            secret_bytes=secret_bytes,
            expires_at=expires_at,
            include_provider_keys=include_provider_keys,
            device_label=device_label,
        )
        qr_payload: dict[str, Any] = {
            "v": 2,
            "url": primary_url,
            "pair_id": pair_id,
            "secret": _b64u_encode(secret_bytes),
            "name": bridge_name,
        }
        if fallback_url:
            qr_payload["fallback_url"] = fallback_url
        return {
            "pair_id": pair_id,
            "expires_in": ttl_seconds,
            "include_provider_keys": include_provider_keys,
            "qr_payload": qr_payload,
        }

    def claim_pairing_session(
        self,
        pair_id: str,
        device_name: str,
        proof_b64u: str,
        bridge_name: str,
    ) -> dict[str, Any]:
        """Verify HMAC proof, burn pair_id, mint a revocable device token, and return AES-256-GCM envelope."""
        self._prune_expired()
        session = self._pending.pop(pair_id, None)  # Burn immediately (single-use even on failure!)
        if session is None:
            raise ValueError("Pairing QR expired or already used")

        expected_mac = hmac.new(
            session.secret_bytes,
            f"{pair_id}:{device_name}".encode("utf-8"),
            hashlib.sha256,
        ).digest()
        try:
            provided_mac = _b64u_decode(proof_b64u)
        except Exception as exc:
            raise ValueError("Invalid pairing proof encoding") from exc

        if not hmac.compare_digest(expected_mac, provided_mac):
            raise ValueError("Invalid pairing cryptographic proof")

        device_id = f"r1-{secrets.token_hex(6)}"
        device_token = f"r1p_{secrets.token_urlsafe(32)}"

        self._data.setdefault("devices", {})[device_id] = {
            "name": device_name or session.device_label,
            "token_hash": hash_token(device_token),
            "paired_at": datetime.now(timezone.utc).isoformat(),
            "revoked": False,
            "shared_keys": session.include_provider_keys,
        }
        self._save_vault()

        inner_payload: dict[str, Any] = {
            "device_id": device_id,
            "token": device_token,
            "bridge_name": bridge_name,
            "zero_key_mode": not session.include_provider_keys,
        }
        if session.include_provider_keys:
            inner_payload["api_keys"] = self.get_all_api_keys_raw()

        aes_key = hashlib.sha256(session.secret_bytes + b"r1-pilot-pair-v2").digest()
        nonce = secrets.token_bytes(12)
        aad = pair_id.encode("utf-8")
        plaintext = json.dumps(inner_payload).encode("utf-8")
        ciphertext = AESGCM(aes_key).encrypt(nonce, plaintext, aad)

        return {
            "v": 2,
            "pair_id": pair_id,
            "nonce": _b64u_encode(nonce),
            "ciphertext": _b64u_encode(ciphertext),
        }
