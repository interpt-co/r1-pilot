"""Multi-host Peer Bridge adapter for federating remote Linux/Mac R1 Pilot bridges.

Allows one Rabbit R1 to see and control Claude Code, Antigravity, and CLI sessions
running across multiple machines (e.g., Mac + Linux workstation + cloud VM) seamlessly.
"""

from __future__ import annotations

import asyncio
import base64
import logging
from pathlib import Path
from urllib.parse import quote

import httpx

from ..config import PeerBridgeConfig
from ..protocol import AgentMessage, AgentProvider, AgentSummary
from .base import AgentAdapter

logger = logging.getLogger("r1_pilot.adapters.peer_bridge")


class PeerBridgeAdapter(AgentAdapter):
    provider = AgentProvider.WEBHOOK  # Virtual container; preserves each remote agent's real provider

    def __init__(self, peers: list[PeerBridgeConfig]):
        self._peers: dict[str, PeerBridgeConfig] = {p.id: p for p in peers}

    def set_peers(self, peers: list[PeerBridgeConfig]) -> None:
        self._peers = {p.id: p for p in peers}

    def get_peer(self, peer_id: str) -> PeerBridgeConfig | None:
        return self._peers.get(peer_id)

    def list_peers(self) -> list[PeerBridgeConfig]:
        return list(self._peers.values())

    async def is_available(self) -> bool:
        return bool(self._peers)

    @staticmethod
    def _split_agent_id(agent_id: str) -> tuple[str, str]:
        # Format: peer:<peer_id>:<remote_agent_id>
        rest = agent_id.removeprefix("peer:")
        peer_id, _, remote_id = rest.partition(":")
        if not peer_id or not remote_id:
            raise KeyError(f"Malformed peer agent_id: {agent_id}")
        return peer_id, remote_id

    async def _fetch_peer_agents(self, peer: PeerBridgeConfig) -> list[AgentSummary]:
        url = f"{peer.url.rstrip('/')}/api/agents"
        headers = {"Authorization": f"Bearer {peer.token}"}
        try:
            async with httpx.AsyncClient(timeout=6.0) as client:
                resp = await client.get(url, headers=headers)
                resp.raise_for_status()
                raw_list = resp.json()
        except Exception as exc:
            logger.debug("Peer bridge %s unreachable: %s", peer.name, exc)
            return []

        out: list[AgentSummary] = []
        for item in raw_list:
            remote_id = str(item.get("id", ""))
            # Avoid federation loops if two machines point to each other
            if remote_id.startswith("peer:"):
                continue
            summary = AgentSummary.model_validate(item)
            summary.id = f"peer:{peer.id}:{remote_id}"
            summary.subtitle = f"[{peer.name.upper()}] {summary.subtitle}".strip()
            summary.metadata["peer_id"] = peer.id
            summary.metadata["peer_name"] = peer.name
            summary.metadata["machine_id"] = peer.id
            summary.metadata["machine_name"] = peer.name
            out.append(summary)
        return out

    @staticmethod
    async def probe_peer(url: str, token: str) -> dict[str, object]:
        base = url.strip().rstrip("/")
        if not base.startswith(("http://", "https://")):
            return {"reachable": False, "error": "URL must start with http:// or https://"}
        headers = {"Authorization": f"Bearer {token.strip()}"}
        try:
            async with httpx.AsyncClient(timeout=6.0) as client:
                resp = await client.get(f"{base}/api/agents", headers=headers)
                if resp.status_code == 401:
                    return {"reachable": False, "error": "HTTP 401: Token rejected by remote bridge"}
                resp.raise_for_status()
                agents = resp.json()
                return {
                    "reachable": True,
                    "agent_count": len(agents) if isinstance(agents, list) else 0,
                    "error": None,
                }
        except httpx.ConnectTimeout:
            return {
                "reachable": False,
                "error": "Connection timed out — enable 4G LTE Tunnel on the remote machine or allow TCP 8765 in its firewall (ufw/firewalld).",
            }
        except httpx.ConnectError as exc:
            return {
                "reachable": False,
                "error": f"Connection refused/unreachable ({exc}) — check that r1-pilot is running and TCP 8765 is open (or use 4G LTE Tunnel HTTPS URL).",
            }
        except Exception as exc:
            return {"reachable": False, "error": str(exc)}

    async def list_agents(self) -> list[AgentSummary]:
        if not self._peers:
            return []
        batches = await asyncio.gather(
            *(self._fetch_peer_agents(p) for p in self._peers.values()),
            return_exceptions=True,
        )
        agents: list[AgentSummary] = []
        for batch in batches:
            if isinstance(batch, list):
                agents.extend(batch)
        return agents

    async def get_messages(self, agent_id: str, limit: int = 25) -> list[AgentMessage]:
        peer_id, remote_id = self._split_agent_id(agent_id)
        peer = self._peers.get(peer_id)
        if not peer:
            raise KeyError(f"Unknown peer bridge: {peer_id}")

        enc = quote(remote_id, safe="")
        url = f"{peer.url.rstrip('/')}/api/agents/{enc}/messages?limit={limit}"
        headers = {"Authorization": f"Bearer {peer.token}"}
        async with httpx.AsyncClient(timeout=10.0) as client:
            resp = await client.get(url, headers=headers)
            resp.raise_for_status()
            raw_msgs = resp.json()

        msgs: list[AgentMessage] = []
        for item in raw_msgs:
            msg = AgentMessage.model_validate(item)
            # Rewrite media URLs to route transparently through our local authenticated proxy
            for m in msg.media:
                m.url = f"/api/peer/{peer_id}/media/{m.id}"
                if m.thumb_url:
                    m.thumb_url = f"/api/peer/{peer_id}/media/{m.id}?thumb=1"
            msgs.append(msg)
        return msgs

    async def send_prompt(
        self,
        agent_id: str,
        text: str,
        image_path: Path | None = None,
    ) -> str:
        peer_id, remote_id = self._split_agent_id(agent_id)
        peer = self._peers.get(peer_id)
        if not peer:
            raise KeyError(f"Unknown peer bridge: {peer_id}")

        body: dict[str, object] = {"text": text, "speak_reply": False}
        if image_path and image_path.exists():
            body["image_base64"] = base64.b64encode(image_path.read_bytes()).decode("ascii")
            body["image_mime"] = "image/png" if image_path.suffix.lower() == ".png" else "image/jpeg"

        enc = quote(remote_id, safe="")
        url = f"{peer.url.rstrip('/')}/api/agents/{enc}/prompt"
        headers = {"Authorization": f"Bearer {peer.token}"}
        async with httpx.AsyncClient(timeout=90.0) as client:
            resp = await client.post(url, headers=headers, json=body)
            resp.raise_for_status()
            data = resp.json()
            return str(data.get("reply_text") or "Done.")

    async def cancel(self, agent_id: str) -> bool:
        peer_id, remote_id = self._split_agent_id(agent_id)
        peer = self._peers.get(peer_id)
        if not peer:
            return False
        enc = quote(remote_id, safe="")
        url = f"{peer.url.rstrip('/')}/api/agents/{enc}/cancel"
        headers = {"Authorization": f"Bearer {peer.token}"}
        try:
            async with httpx.AsyncClient(timeout=6.0) as client:
                resp = await client.post(url, headers=headers, json={})
                return resp.status_code == 200 and bool(resp.json().get("cancelled"))
        except Exception:
            return False

    async def proxy_media(self, peer_id: str, media_id: str, thumb: bool = False) -> tuple[bytes, str]:
        peer = self._peers.get(peer_id)
        if not peer:
            raise KeyError(f"Unknown peer bridge: {peer_id}")
        q = "?thumb=1" if thumb else ""
        url = f"{peer.url.rstrip('/')}/api/media/{media_id}{q}"
        headers = {"Authorization": f"Bearer {peer.token}"}
        async with httpx.AsyncClient(timeout=20.0) as client:
            resp = await client.get(url, headers=headers)
            resp.raise_for_status()
            return resp.content, resp.headers.get("content-type", "application/octet-stream")
