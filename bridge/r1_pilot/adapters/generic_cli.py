"""Extensible CLI adapter for Codex CLI, Gemini CLI, Aider, OpenCode, or any custom command."""

from __future__ import annotations

import asyncio
import shutil
import uuid
from datetime import datetime, timezone
from pathlib import Path

from ..config import CustomCliAgentConfig
from ..protocol import (
    AgentMessage,
    AgentProvider,
    AgentStatus,
    AgentSummary,
    MessageRole,
)
from .base import AgentAdapter


class GenericCliAdapter(AgentAdapter):
    provider = AgentProvider.GENERIC_CLI

    def __init__(self, configs: list[CustomCliAgentConfig], default_cwd: str | None = None):
        self.default_cwd = default_cwd or str(Path.home())
        self._configs: dict[str, CustomCliAgentConfig] = {
            f"cli:{c.id}": c for c in configs
        }
        # Auto-discover well-known coding agent CLIs if installed on the host and not manually configured.
        auto_candidates = [
            ("codex", "Codex CLI", ["codex", "exec", "{prompt}"], "OpenAI Codex CLI"),
            ("gemini", "Gemini CLI", ["gemini", "-p", "{prompt}"], "Google Gemini CLI"),
            ("opencode", "OpenCode", ["opencode", "run", "{prompt}"], "OpenCode CLI"),
        ]
        for cid, name, cmd, subtitle in auto_candidates:
            full_id = f"cli:{cid}"
            if full_id not in self._configs and shutil.which(cmd[0]):
                self._configs[full_id] = CustomCliAgentConfig(
                    id=cid, name=name, command=cmd, cwd=self.default_cwd, subtitle=subtitle
                )

        self._messages: dict[str, list[AgentMessage]] = {}
        self._running: dict[str, asyncio.subprocess.Process] = {}

    async def is_available(self) -> bool:
        return bool(self._configs)

    async def list_agents(self) -> list[AgentSummary]:
        items: list[AgentSummary] = []
        for full_id, cfg in self._configs.items():
            msgs = self._messages.get(full_id, [])
            last = msgs[-1].text[:140] if msgs else "Ready for voice or text command"
            updated = msgs[-1].timestamp if msgs else datetime.now(timezone.utc).isoformat()
            items.append(
                AgentSummary(
                    id=full_id,
                    provider=AgentProvider.GENERIC_CLI,
                    name=cfg.name,
                    subtitle=cfg.subtitle,
                    cwd=cfg.cwd or self.default_cwd,
                    status=AgentStatus.RUNNING if full_id in self._running else AgentStatus.IDLE,
                    last_message=last,
                    updated_at=updated,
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
            raise KeyError(f"Unknown CLI agent: {agent_id}")

        prompt_text = text.strip()
        if image_path is not None:
            prompt_text = f"{prompt_text}\n[Attached photo: {image_path}]".strip()

        cmd = [part.replace("{prompt}", prompt_text) for part in cfg.command]
        self._messages.setdefault(agent_id, []).append(
            AgentMessage(
                id=str(uuid.uuid4()),
                role=MessageRole.USER,
                text=text or "[Camera snapshot]",
                has_image=image_path is not None,
            )
        )

        proc = await asyncio.create_subprocess_exec(
            *cmd,
            cwd=cfg.cwd or self.default_cwd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        self._running[agent_id] = proc
        try:
            stdout, stderr = await proc.communicate()
            if proc.returncode != 0:
                err = stderr.decode(errors="ignore").strip() or stdout.decode(errors="ignore").strip()
                raise RuntimeError(f"{cfg.name} exited with {proc.returncode}: {err}")
            reply = stdout.decode(errors="ignore").strip() or "Done."
        finally:
            self._running.pop(agent_id, None)

        self._messages.setdefault(agent_id, []).append(
            AgentMessage(id=str(uuid.uuid4()), role=MessageRole.ASSISTANT, text=reply)
        )
        return reply

    async def cancel(self, agent_id: str) -> bool:
        proc = self._running.get(agent_id)
        if proc and proc.returncode is None:
            proc.terminate()
            return True
        return False
