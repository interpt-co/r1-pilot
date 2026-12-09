"""Unified AgentRegistry aggregating all adapters, approvals, and live event broadcasting."""

from __future__ import annotations

import asyncio
import base64
import logging
import tempfile
import uuid
from pathlib import Path
from typing import Any

from ..config import BridgeConfig
from ..protocol import (
    AgentMessage,
    AgentProvider,
    AgentStatus,
    AgentSummary,
    BridgeEvent,
    CreateAgentRequest,
    PendingApproval,
)
from .antigravity import AntigravityAdapter
from .base import AgentAdapter
from .claude_code import ClaudeCodeAdapter
from .generic_cli import GenericCliAdapter
from .peer_bridge import PeerBridgeAdapter
from .webhook import WebhookAdapter

logger = logging.getLogger("r1_pilot.registry")


class AgentRegistry:
    def __init__(self, config: BridgeConfig):
        self.config = config
        self.adapters: dict[AgentProvider, AgentAdapter] = {}
        if config.enable_claude_code:
            self.adapters[AgentProvider.CLAUDE_CODE] = ClaudeCodeAdapter(
                binary=config.claude_binary,
                default_cwd=config.default_cwd,
            )
        if config.enable_antigravity:
            self.adapters[AgentProvider.ANTIGRAVITY] = AntigravityAdapter(
                ls_address=config.antigravity_ls_address,
                csrf_token=config.antigravity_csrf_token,
            )
        cli_adapter = GenericCliAdapter(config.cli_agents, default_cwd=config.default_cwd)
        self.adapters[AgentProvider.GENERIC_CLI] = cli_adapter
        if config.webhook_agents:
            self.adapters[AgentProvider.WEBHOOK] = WebhookAdapter(config.webhook_agents)
        self.peer_adapter = PeerBridgeAdapter(config.peer_bridges)

        self._subscribers: set[asyncio.Queue[BridgeEvent]] = set()
        self._approvals: dict[str, PendingApproval] = {}
        self._approval_futures: dict[str, asyncio.Future[tuple[bool, str | None]]] = {}
        self._upload_dir = Path(tempfile.gettempdir()) / "r1-pilot-uploads"
        self._upload_dir.mkdir(parents=True, exist_ok=True)
        self._watcher_task: asyncio.Task[None] | None = None
        self._seen_fingerprints: dict[str, tuple[int, int]] = {}

    def start_transcript_watcher(self) -> None:
        if self._watcher_task is None or self._watcher_task.done():
            self._watcher_task = asyncio.create_task(self._watch_transcripts_loop())

    def stop_transcript_watcher(self) -> None:
        if self._watcher_task and not self._watcher_task.done():
            self._watcher_task.cancel()

    async def _watch_transcripts_loop(self) -> None:
        """Push instant WebSocket updates whenever Antigravity or Claude Code appends any byte."""
        while True:
            try:
                await asyncio.sleep(0.8)
                if not self._subscribers:
                    continue
                changed_ids: list[str] = []

                ag = self.adapters.get(AgentProvider.ANTIGRAVITY)
                if isinstance(ag, AntigravityAdapter):
                    brain_dir = ag.app_data_dir / "brain"
                    if brain_dir.exists():
                        for folder in brain_dir.iterdir():
                            if not folder.is_dir():
                                continue
                            tpath = folder / ".system_generated" / "logs" / "transcript.jsonl"
                            if not tpath.exists():
                                continue
                            try:
                                st = tpath.stat()
                                fp = (st.st_mtime_ns, st.st_size)
                            except OSError:
                                continue
                            aid = f"ag:{folder.name}"
                            prev = self._seen_fingerprints.get(aid)
                            if prev is None:
                                self._seen_fingerprints[aid] = fp
                            elif fp != prev:
                                self._seen_fingerprints[aid] = fp
                                changed_ids.append(aid)

                cc = self.adapters.get(AgentProvider.CLAUDE_CODE)
                if isinstance(cc, ClaudeCodeAdapter):
                    for spath in cc._discover_session_files(max_sessions=12):
                        try:
                            st = spath.stat()
                            fp = (st.st_mtime_ns, st.st_size)
                        except OSError:
                            continue
                        aid = f"claude:{spath.stem}"
                        prev = self._seen_fingerprints.get(aid)
                        if prev is None:
                            self._seen_fingerprints[aid] = fp
                        elif fp != prev:
                            self._seen_fingerprints[aid] = fp
                            changed_ids.append(aid)

                for aid in changed_ids:
                    await self.broadcast(
                        BridgeEvent(type="messages_updated", agent_id=aid, payload={"agent_id": aid})
                    )
            except asyncio.CancelledError:
                break
            except Exception as exc:
                logger.debug("Transcript watcher tick error: %s", exc)

    def subscribe(self) -> asyncio.Queue[BridgeEvent]:
        q: asyncio.Queue[BridgeEvent] = asyncio.Queue(maxsize=64)
        self._subscribers.add(q)
        return q

    def unsubscribe(self, q: asyncio.Queue[BridgeEvent]) -> None:
        self._subscribers.discard(q)

    async def broadcast(self, event: BridgeEvent) -> None:
        dead: list[asyncio.Queue[BridgeEvent]] = []
        for q in self._subscribers:
            try:
                q.put_nowait(event)
            except asyncio.QueueFull:
                dead.append(q)
        for q in dead:
            self._subscribers.discard(q)

    def _adapter_for_agent_id(self, agent_id: str) -> AgentAdapter:
        if agent_id.startswith("peer:"):
            return self.peer_adapter
        if agent_id.startswith("claude:"):
            return self.adapters[AgentProvider.CLAUDE_CODE]
        if agent_id.startswith("ag:"):
            return self.adapters[AgentProvider.ANTIGRAVITY]
        if agent_id.startswith("cli:"):
            return self.adapters[AgentProvider.GENERIC_CLI]
        if agent_id.startswith("hook:"):
            return self.adapters[AgentProvider.WEBHOOK]
        raise KeyError(f"No adapter matched agent_id '{agent_id}'")

    async def adapter_status(self) -> dict[str, bool]:
        result: dict[str, bool] = {}
        for provider, adapter in self.adapters.items():
            try:
                result[provider.value] = await adapter.is_available()
            except Exception:
                result[provider.value] = False
        result["peer_bridges"] = await self.peer_adapter.is_available()
        return result

    async def list_agents(self) -> list[AgentSummary]:
        coros = [adapter.list_agents() for adapter in self.adapters.values()]
        coros.append(self.peer_adapter.list_agents())
        results = await asyncio.gather(*coros, return_exceptions=True)
        agents: list[AgentSummary] = []
        approvals_by_agent = {a.agent_id: a for a in self._approvals.values()}
        for res in results:
            if isinstance(res, Exception):
                logger.warning("Adapter list_agents error: %s", res)
                continue
            for item in res:
                if "machine_name" not in item.metadata:
                    item.metadata["machine_id"] = "local"
                    item.metadata["machine_name"] = self.config.device_name
                if item.id in approvals_by_agent:
                    item.status = AgentStatus.NEEDS_APPROVAL
                    item.pending_approval = approvals_by_agent[item.id]
                agents.append(item)
        agents.sort(
            key=lambda a: (
                0 if a.status == AgentStatus.NEEDS_APPROVAL else (1 if a.status == AgentStatus.RUNNING else 2),
                a.updated_at,
            ),
            reverse=False,
        )
        # Keep priority buckets first, newest first inside each bucket.
        priority = {AgentStatus.NEEDS_APPROVAL: 0, AgentStatus.RUNNING: 1}
        agents.sort(key=lambda a: a.updated_at, reverse=True)
        agents.sort(key=lambda a: priority.get(a.status, 2))
        return agents

    async def get_messages(self, agent_id: str, limit: int = 25) -> list[AgentMessage]:
        adapter = self._adapter_for_agent_id(agent_id)
        return await adapter.get_messages(agent_id, limit=limit)

    def save_image_base64(self, image_base64: str, mime: str = "image/jpeg") -> Path:
        raw = base64.b64decode(image_base64)
        ext = ".png" if "png" in mime else ".jpg"
        path = self._upload_dir / f"r1-cam-{uuid.uuid4().hex[:10]}{ext}"
        path.write_bytes(raw)
        return path

    def resolved_agent_id(self, agent_id: str) -> str:
        adapter = self._adapter_for_agent_id(agent_id)
        fn = getattr(adapter, "last_routed_agent_id", None)
        return fn(agent_id) if callable(fn) else agent_id

    async def send_prompt(
        self,
        agent_id: str,
        text: str,
        image_path: Path | None = None,
    ) -> str:
        adapter = self._adapter_for_agent_id(agent_id)
        await self.broadcast(
            BridgeEvent(
                type="agent_status",
                agent_id=agent_id,
                payload={"status": AgentStatus.RUNNING.value, "user_text": text},
            )
        )
        try:
            reply = await adapter.send_prompt(agent_id, text, image_path=image_path)
            await self.broadcast(
                BridgeEvent(
                    type="agent_reply",
                    agent_id=agent_id,
                    payload={"status": AgentStatus.IDLE.value, "reply": reply},
                )
            )
            return reply
        except Exception as exc:
            await self.broadcast(
                BridgeEvent(
                    type="agent_error",
                    agent_id=agent_id,
                    payload={"status": AgentStatus.ERROR.value, "error": str(exc)},
                )
            )
            raise

    async def create_agent(self, req: CreateAgentRequest) -> AgentSummary:
        adapter = self.adapters.get(req.provider)
        if not adapter:
            raise KeyError(f"Adapter not enabled: {req.provider.value}")
        summary = await adapter.create_agent(req)
        await self.broadcast(
            BridgeEvent(type="agent_created", agent_id=summary.id, payload=summary.model_dump())
        )
        return summary

    async def cancel(self, agent_id: str) -> bool:
        adapter = self._adapter_for_agent_id(agent_id)
        ok = await adapter.cancel(agent_id)
        if ok:
            await self.broadcast(
                BridgeEvent(
                    type="agent_status",
                    agent_id=agent_id,
                    payload={"status": AgentStatus.IDLE.value},
                )
            )
        return ok

    async def request_approval(
        self,
        agent_id: str,
        title: str,
        detail: str,
        timeout: float = 120.0,
    ) -> tuple[bool, str | None]:
        """Push an interactive Approve/Deny card to the Rabbit R1 and await decision."""
        approval = PendingApproval(
            id=f"apr-{uuid.uuid4().hex[:8]}",
            agent_id=agent_id,
            title=title,
            detail=detail,
        )
        loop = asyncio.get_running_loop()
        fut: asyncio.Future[tuple[bool, str | None]] = loop.create_future()
        self._approvals[approval.id] = approval
        self._approval_futures[approval.id] = fut
        await self.broadcast(
            BridgeEvent(
                type="approval_request",
                agent_id=agent_id,
                payload=approval.model_dump(),
            )
        )
        try:
            return await asyncio.wait_for(fut, timeout=timeout)
        finally:
            self._approvals.pop(approval.id, None)
            self._approval_futures.pop(approval.id, None)

    async def resolve_approval(self, approval_id: str, approved: bool, note: str | None = None) -> bool:
        fut = self._approval_futures.get(approval_id)
        approval = self._approvals.get(approval_id)
        if not fut or fut.done():
            return False
        fut.set_result((approved, note))
        await self.broadcast(
            BridgeEvent(
                type="approval_resolved",
                agent_id=approval.agent_id if approval else None,
                payload={"id": approval_id, "approved": approved, "note": note},
            )
        )
        return True

    def list_approvals(self) -> list[PendingApproval]:
        return list(self._approvals.values())
