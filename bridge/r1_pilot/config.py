"""Cross-platform configuration management for R1 Pilot Bridge (macOS & Linux)."""

from __future__ import annotations

import os
import secrets
import socket
from pathlib import Path
from typing import Any

import yaml
from pydantic import BaseModel, Field


def default_config_dir() -> Path:
    xdg = os.environ.get("XDG_CONFIG_HOME")
    if xdg:
        return Path(xdg) / "r1-pilot"
    return Path.home() / ".config" / "r1-pilot"


def default_data_dir() -> Path:
    xdg = os.environ.get("XDG_DATA_HOME")
    if xdg:
        return Path(xdg) / "r1-pilot"
    return Path.home() / ".local" / "share" / "r1-pilot"


class VoiceConfig(BaseModel):
    stt_provider: str = "auto"  # auto | openai | groq | gemini | faster_whisper | whisper_cli
    tts_provider: str = "auto"  # auto | openai | macos_say | espeak | none
    openai_api_key: str | None = None
    groq_api_key: str | None = None
    gemini_api_key: str | None = None
    stt_model: str = "gpt-4o-mini-transcribe"
    groq_stt_model: str = "whisper-large-v3-turbo"
    tts_voice: str = "alloy"
    macos_voice: str = "Samantha"
    tts_max_chars: int = 420


class CustomCliAgentConfig(BaseModel):
    id: str
    name: str
    command: list[str]  # e.g. ["codex", "exec", "{prompt}"] or ["gemini", "-p", "{prompt}"]
    cwd: str | None = None
    subtitle: str = "Custom CLI Agent"


class WebhookAgentConfig(BaseModel):
    id: str
    name: str
    url: str
    headers: dict[str, str] = Field(default_factory=dict)
    subtitle: str = "HTTP Webhook Agent"


class PeerBridgeConfig(BaseModel):
    id: str
    name: str  # e.g. "Linux" or "Workstation"
    url: str   # e.g. "http://100.x.y.z:8765" (Tailscale / LAN / Tunnel)
    token: str


class BridgeConfig(BaseModel):
    host: str = "0.0.0.0"
    port: int = 8765
    device_name: str = Field(default_factory=socket.gethostname)
    auth_token: str = Field(default_factory=lambda: secrets.token_urlsafe(24))
    public_url: str | None = None
    default_cwd: str = Field(default_factory=lambda: str(Path.home()))
    enable_claude_code: bool = True
    claude_binary: str = "claude"
    enable_antigravity: bool = True
    antigravity_ls_address: str | None = None
    antigravity_csrf_token: str | None = None
    voice: VoiceConfig = Field(default_factory=VoiceConfig)
    cli_agents: list[CustomCliAgentConfig] = Field(default_factory=list)
    webhook_agents: list[WebhookAgentConfig] = Field(default_factory=list)
    peer_bridges: list[PeerBridgeConfig] = Field(default_factory=list)


def config_path() -> Path:
    custom = os.environ.get("R1_PILOT_CONFIG")
    if custom:
        return Path(custom).expanduser()
    return default_config_dir() / "config.yaml"


def load_or_create_config(path: Path | None = None) -> tuple[BridgeConfig, Path]:
    cfg_path = path or config_path()
    cfg_path.parent.mkdir(parents=True, exist_ok=True)
    if cfg_path.exists():
        raw: dict[str, Any] = yaml.safe_load(cfg_path.read_text(encoding="utf-8")) or {}
        cfg = BridgeConfig.model_validate(raw)
    else:
        cfg = BridgeConfig()
        save_config(cfg, cfg_path)
    return cfg, cfg_path


def save_config(cfg: BridgeConfig, path: Path | None = None) -> Path:
    cfg_path = path or config_path()
    cfg_path.parent.mkdir(parents=True, exist_ok=True)
    data = cfg.model_dump(mode="json")
    cfg_path.write_text(yaml.safe_dump(data, sort_keys=False), encoding="utf-8")
    try:
        os.chmod(cfg_path, 0o600)
    except OSError:
        pass
    return cfg_path
