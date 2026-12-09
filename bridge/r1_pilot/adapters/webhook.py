"""Generic HTTP/Webhook adapter for any remote agent (n8n, OpenClaw, MCP gateway, custom bots)."""

from __future__ import annotations

import base64
import uuid
from datetime import datetime, timezone
from pathlib import Path

import httpx

from ..config import WebhookAgentConfig
from ..protocol import (
    AgentMessage,
    AgentProvider,
    AgentStatus,
    AgentSummary,
    MessageRole,
)
from .base import AgentAdapter


class WebhookAdapter(AgentAdapter):
    provider = AgentProvider.WEBHOOK

    def __init__(self, configs: list[WebhookAgentConfig]):
        self._configs: dict[str, WebhookAgentConfig] = {f"hook:{c.id}": c for c in configs}
        self._messages: dict[str, list[AgentMessage]] = {}
        self._busy: set[str] = set()

    async def is_available(self) -> bool:
        return bool(self._configs)

    async def list_agents(self) -> list[AgentSummary]:
        items: list[AgentSummary] = []
        for full_id, cfg in self._configs.items():
            msgs = self._messages.get(full_id, [])
            items.append(
                AgentSummary(
                    id=full_id,
                    provider=AgentProvider.WEBHOOK,
                    name=cfg.name,
                    subtitle=cfg.subtitle,
                    status=AgentStatus.RUNNING if full_id in self._busy else AgentStatus.IDLE,
                    last_message=msgs[-1].text[:140] if msgs else cfg.url,
                    updated_at=msgs[-1].timestamp if msgs else datetime.now(timezone.utc).isoformat(),
                    supports_cancel=False,
                )
            )
        return items

    async def get_messages(self, agent_id: str, limit: int = 25) -> list[AgentMessage]:
        return self._messages.get(agent_id, [])[-limit:]

    async def send_prompt(
        self,
        agent_id: str,
        text: str,
        image_path: Path | None = None,
    ) -> str:
        cfg = self._configs.get(agent_id)
        if not cfg:
            raise KeyError(f"Unknown webhook agent: {agent_id}")

        payload: dict[str, object] = {"agent_id": agent_id, "prompt": text}
        if image_path and image_path.exists():
            payload["image_base64"] = base64.b64encode(image_path.read_bytes()).decode("ascii")

        self._messages.setdefault(agent_id, []).append(
            AgentMessage(
                id=str(uuid.uuid4()),
                role=MessageRole.USER,
                text=text or "[Camera snapshot]",
                has_image=image_path is not None,
            )
        )
        self._busy.add(agent_id)
        try:
            async with httpx.AsyncClient(timeout=60.0) as client:
                resp = await client.post(cfg.url, headers=cfg.headers, json=payload)
                resp.raise_for_status()
                ctype = resp.headers.get("content-type", "")
                if "application/json" in ctype:
                    data = resp.json()
                    reply = str(data.get("reply") or data.get("text") or data.get("message") or data)
                else:
                    reply = resp.text.strip() or "OK"
        finally:
            self._busy.discard(agent_id)

        self._messages.setdefault(agent_id, []).append(
            AgentMessage(id=str(uuid.uuid4()), role=MessageRole.ASSISTANT, text=reply)
        )
        return reply
