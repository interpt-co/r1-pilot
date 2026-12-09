"""Tests for R1 Pilot Agent Bridge protocol, adapters, auth, approvals, and API."""

from __future__ import annotations

import asyncio
import json
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from r1_pilot.adapters.base import AgentAdapter
from r1_pilot.config import BridgeConfig, CustomCliAgentConfig
from r1_pilot.protocol import AgentMessage, AgentProvider, AgentStatus, AgentSummary, MessageRole
from r1_pilot.server import create_app


class FakeAdapter(AgentAdapter):
    provider = AgentProvider.CLAUDE_CODE

    def __init__(self) -> None:
        self.messages: list[AgentMessage] = []

    async def is_available(self) -> bool:
        return True

    async def list_agents(self) -> list[AgentSummary]:
        return [
            AgentSummary(
                id="claude:demo",
                provider=AgentProvider.CLAUDE_CODE,
                name="Demo Claude Agent",
                subtitle="Claude Code · demo",
                status=AgentStatus.IDLE,
                last_message=self.messages[-1].text if self.messages else "Ready",
            )
        ]

    async def get_messages(self, agent_id: str, limit: int = 25) -> list[AgentMessage]:
        return self.messages[-limit:]

    async def send_prompt(self, agent_id: str, text: str, image_path: Path | None = None) -> str:
        self.messages.append(AgentMessage(id="u1", role=MessageRole.USER, text=text, has_image=image_path is not None))
        suffix = " (saw image)" if image_path else ""
        reply = f"Echo: {text}{suffix}"
        self.messages.append(AgentMessage(id="a1", role=MessageRole.ASSISTANT, text=reply))
        return reply


def _make_client() -> tuple[TestClient, str]:
    cfg = BridgeConfig(
        auth_token="test-secret-token",
        enable_claude_code=True,
        enable_antigravity=False,
        cli_agents=[
            CustomCliAgentConfig(id="echo", name="Echo CLI", command=["/bin/echo", "{prompt}"])
        ],
    )
    cfg.voice.tts_provider = "none"
    app = create_app(cfg)
    app.state.registry.adapters[AgentProvider.CLAUDE_CODE] = FakeAdapter()
    return TestClient(app), cfg.auth_token


def test_health_and_auth() -> None:
    client, token = _make_client()
    r = client.get("/api/health")
    assert r.status_code == 200
    assert r.json()["ok"] is True

    # Unauthorized without token
    assert client.get("/api/agents").status_code == 401

    # Authorized with bearer token
    r2 = client.get("/api/agents", headers={"Authorization": f"Bearer {token}"})
    assert r2.status_code == 200
    ids = [a["id"] for a in r2.json()]
    assert "claude:demo" in ids
    assert "cli:echo" in ids


def test_prompt_and_cli_adapter() -> None:
    client, token = _make_client()
    headers = {"Authorization": f"Bearer {token}"}

    # Send prompt with tiny valid base64 image payload
    r = client.post(
        "/api/agents/claude:demo/prompt",
        headers=headers,
        json={"text": "Check build status", "image_base64": "aGVsbG8=", "speak_reply": False},
    )
    assert r.status_code == 200
    body = r.json()
    assert body["reply_text"] == "Echo: Check build status (saw image)"

    # Verify generic CLI adapter executes command cleanly
    r_cli = client.post(
        "/api/agents/cli:echo/prompt",
        headers=headers,
        json={"text": "hello from r1", "speak_reply": False},
    )
    assert r_cli.status_code == 200
    assert r_cli.json()["reply_text"] == "hello from r1"


def test_websocket_and_simulator() -> None:
    client, token = _make_client()
    sim = client.get("/simulator")
    assert sim.status_code == 200
    assert "Hardware Simulator" in sim.text

    with client.websocket_connect(f"/ws?token={token}") as ws:
        hello = json.loads(ws.receive_text())
        assert hello["type"] == "connected"
        ws.send_text("ping")
        assert ws.receive_text() == "pong"


def test_encrypted_vault_v2_qr_pairing_and_revocation(tmp_path: Path) -> None:
    import base64
    import hashlib
    import hmac
    from cryptography.hazmat.primitives.ciphers.aead import AESGCM
    from r1_pilot.vault import SecretVault

    vault = SecretVault(config_dir=tmp_path, master_key=b"\x42" * 32)
    cfg = BridgeConfig(auth_token="fallback-admin", enable_claude_code=False, enable_antigravity=False)
    app = create_app(cfg, vault=vault)
    client = TestClient(app)

    # 1. Proxied / tunnelled, cross-origin CSRF, and DNS-rebinding access to /setup must be blocked (403)
    blocked = client.get("/api/setup/state", headers={"CF-Connecting-IP": "203.0.113.5"})
    assert blocked.status_code == 403
    csrf = client.post(
        "/api/setup/keys",
        headers={"Origin": "https://evil.example"},
        json={"openai_api_key": "sk-evil"},
    )
    assert csrf.status_code == 403
    rebind = client.get("/api/setup/state", headers={"Host": "evil.example:8765"})
    assert rebind.status_code == 403

    # 2. Save keys via local setup API; verify raw keys are never leaked back
    save_r = client.post(
        "/api/setup/keys",
        json={
            "grok_api_key": "xai-super-secret-grok-key",
            "openai_api_key": "sk-super-secret-openai-key",
            "anthropic_api_key": "sk-ant-super-secret-claude-key",
            "gemini_api_key": "AIza-super-secret-gemini-key",
        },
    )
    assert save_r.status_code == 200
    assert "super-secret" not in save_r.text
    assert save_r.json()["keys"]["grok_api_key"]["configured"] is True

    # 3. Generate 60s single-use QR (Zero-Key Mode = False to verify encrypted key delivery too)
    pair_r = client.post("/api/setup/pair", json={"include_provider_keys": True, "ttl_seconds": 60})
    assert pair_r.status_code == 200
    qr = pair_r.json()["qr_payload"]
    qr_text = json.dumps(qr)
    # QR code itself MUST NOT contain any raw API key or device token
    assert "super-secret" not in qr_text
    assert "token" not in qr
    assert qr["v"] == 2

    # 4. Simulate Rabbit R1 claiming the QR with HMAC-SHA256 proof
    secret_b64 = qr["secret"]
    secret_bytes = base64.urlsafe_b64decode(secret_b64 + "=" * (-len(secret_b64) % 4))
    dev_name = "Rabbit R1 (test)"
    proof = hmac.new(secret_bytes, f"{qr['pair_id']}:{dev_name}".encode(), hashlib.sha256).digest()
    proof_b64 = base64.urlsafe_b64encode(proof).rstrip(b"=").decode()

    claim_r = client.post(
        "/api/pair/claim",
        json={"pair_id": qr["pair_id"], "device_name": dev_name, "proof": proof_b64},
    )
    assert claim_r.status_code == 200
    env = claim_r.json()

    # 5. Replay attack on same QR must immediately fail (single-use burned!)
    replay_r = client.post(
        "/api/pair/claim",
        json={"pair_id": qr["pair_id"], "device_name": dev_name, "proof": proof_b64},
    )
    assert replay_r.status_code == 403

    # 6. Decrypt AES-256-GCM envelope on R1 side
    aes_key = hashlib.sha256(secret_bytes + b"r1-pilot-pair-v2").digest()
    nonce = base64.urlsafe_b64decode(env["nonce"] + "=" * (-len(env["nonce"]) % 4))
    ct = base64.urlsafe_b64decode(env["ciphertext"] + "=" * (-len(env["ciphertext"]) % 4))
    inner = json.loads(AESGCM(aes_key).decrypt(nonce, ct, qr["pair_id"].encode()).decode())

    device_token = inner["token"]
    device_id = inner["device_id"]
    assert device_token.startswith("r1p_")
    assert inner["api_keys"]["grok_api_key"] == "xai-super-secret-grok-key"

    # 7. Minted device token authenticates normally
    assert client.get("/api/agents", headers={"Authorization": f"Bearer {device_token}"}).status_code == 200

    # 8. One-click device revocation immediately locks out the device token
    rev = client.post(f"/api/setup/devices/{device_id}/revoke")
    assert rev.status_code == 200
    assert client.get("/api/agents", headers={"Authorization": f"Bearer {device_token}"}).status_code == 401


def test_webcam_mode_frame_upload_and_pull() -> None:
    client, token = _make_client()
    headers = {"Authorization": f"Bearer {token}"}
    fake_jpeg = b"\xff\xd8\xff\xe0\x00\x10JFIFtest-r1-webcam-frame\xff\xd9"

    up = client.post(
        "/api/webcam/frame",
        headers=headers,
        files={"frame": ("frame.jpg", fake_jpeg, "image/jpeg")},
        data={"angle": "180", "width": "640", "height": "480"},
    )
    assert up.status_code == 200
    body = up.json()
    assert body["active"] is True
    assert body["frame_count"] >= 1
    assert body["angle"] == 180

    st = client.get("/api/webcam/status", headers=headers)
    assert st.status_code == 200
    assert st.json()["has_frame"] is True

    jpg = client.get("/api/webcam/latest.jpg", headers=headers)
    assert jpg.status_code == 200
    assert jpg.content == fake_jpeg

