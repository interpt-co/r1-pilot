"""Claude Code adapter: discovers local ~/.claude sessions and drives `claude -p --output-format stream-json`."""

from __future__ import annotations

import asyncio
import json
import logging
import os
import shutil
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from ..media_store import (
    ALL_MEDIA_EXTS,
    clean_display_text_and_extract_media,
    clean_user_text,
    media_registry,
)
from ..protocol import (
    AgentMessage,
    AgentProvider,
    AgentStatus,
    AgentSummary,
    CreateAgentRequest,
    MediaAttachment,
    MessageRole,
    ToolActivity,
)
from .base import AgentAdapter

logger = logging.getLogger("r1_pilot.adapters.claude_code")


class ClaudeCodeAdapter(AgentAdapter):
    provider = AgentProvider.CLAUDE_CODE

    def __init__(self, binary: str = "claude", default_cwd: str | None = None):
        self.binary = binary
        self.default_cwd = default_cwd or str(Path.home())
        self.claude_dir = Path.home() / ".claude"
        self._running_procs: dict[str, asyncio.subprocess.Process] = {}
        self._active_commands: dict[str, str] = {}
        self._local_sessions: dict[str, AgentSummary] = {}
        self._local_messages: dict[str, list[AgentMessage]] = {}

    def _resolve_binary(self) -> str | None:
        if os.path.isabs(self.binary) and os.access(self.binary, os.X_OK):
            return self.binary
        found = shutil.which(self.binary)
        if found:
            return found
        candidates: list[Path] = [
            Path.home() / ".local/bin/claude",
            Path.home() / ".claude/local/claude",
            Path.home() / ".npm-global/bin/claude",
            Path.home() / ".bun/bin/claude",
            Path("/opt/homebrew/bin/claude"),
            Path("/usr/local/bin/claude"),
            # Claude Desktop bundled macOS Claude Code binary
            Path.home() / "Library/Application Support/Claude/claude-code-fixed/a/claude.app/Contents/MacOS/claude",
        ]
        # Also scan versioned Claude Desktop bundles and nvm installs
        cc_dir = Path.home() / "Library/Application Support/Claude/claude-code"
        if cc_dir.exists():
            candidates.extend(sorted(cc_dir.glob("*/*/claude.app/Contents/MacOS/claude"), reverse=True))
        nvm_dir = Path.home() / ".nvm/versions/node"
        if nvm_dir.exists():
            candidates.extend(sorted(nvm_dir.glob("*/bin/claude"), reverse=True))

        for candidate in candidates:
            if candidate.exists() and candidate.is_file() and os.access(candidate, os.X_OK):
                return str(candidate)
        return None

    async def is_available(self) -> bool:
        return self._resolve_binary() is not None or (self.claude_dir / "projects").exists()

    def _strip_prefix(self, agent_id: str) -> str:
        return agent_id.removeprefix("claude:")

    def _discover_session_files(self, max_sessions: int = 20) -> list[Path]:
        projects_dir = self.claude_dir / "projects"
        if not projects_dir.exists():
            return []
        files = list(projects_dir.glob("*/*.jsonl"))
        files.sort(key=lambda p: p.stat().st_mtime, reverse=True)
        return files[:max_sessions]

    def _desktop_session_titles(self) -> dict[str, str]:
        """Read clean human-friendly session titles from Claude Desktop metadata if present."""
        titles: dict[str, str] = {}
        sessions_dir = Path.home() / "Library/Application Support/Claude/claude-code-sessions"
        if not sessions_dir.exists():
            return titles
        for f in sessions_dir.rglob("*.json"):
            try:
                obj = json.loads(f.read_text(encoding="utf-8", errors="ignore"))
                if isinstance(obj, dict):
                    cli_id = obj.get("cliSessionId")
                    title = obj.get("title")
                    if isinstance(cli_id, str) and isinstance(title, str) and title.strip():
                        titles[cli_id] = title.strip()
            except Exception:
                continue
        return titles

    def _parse_session_file(self, path: Path, desktop_titles: dict[str, str] | None = None) -> tuple[AgentSummary, list[AgentMessage]]:
        session_id = path.stem
        full_id = f"claude:{session_id}"
        messages: list[AgentMessage] = []
        all_tools: list[ToolActivity] = []
        cwd: str | None = None
        first_user_text = ""

        try:
            with path.open("r", encoding="utf-8", errors="ignore") as f:
                for line in f:
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        obj = json.loads(line)
                    except json.JSONDecodeError:
                        continue
                    if not cwd and isinstance(obj.get("cwd"), str):
                        cwd = obj["cwd"]
                    msg = obj.get("message")
                    msg_type = obj.get("type")
                    if not isinstance(msg, dict):
                        continue
                    role_raw = msg.get("role") or msg_type
                    content = msg.get("content")
                    raw_text, tools, extra_media = self._extract_blocks(content)
                    if not raw_text and not tools and not extra_media:
                        continue

                    ts = str(obj.get("timestamp") or self._mtime_iso(path))
                    if role_raw == "user":
                        clean_text, media = clean_display_text_and_extract_media(raw_text, is_user=True)
                        media = self._merge_media(media, extra_media)
                        if not clean_text and not media:
                            continue
                        if clean_text and not first_user_text:
                            first_user_text = clean_text.splitlines()[0]
                        messages.append(
                            AgentMessage(
                                id=str(obj.get("uuid") or uuid.uuid4()),
                                role=MessageRole.USER,
                                text=clean_text or "[Photo attached]",
                                timestamp=ts,
                                has_image=any(m.kind == "image" for m in media),
                                media=media,
                            )
                        )
                    elif role_raw == "assistant":
                        clean_text, media = clean_display_text_and_extract_media(raw_text, is_user=False)
                        media = self._merge_media(media, extra_media)
                        if tools:
                            all_tools.extend(tools)
                        if not clean_text and not media:
                            continue
                        messages.append(
                            AgentMessage(
                                id=str(obj.get("uuid") or uuid.uuid4()),
                                role=MessageRole.ASSISTANT,
                                text=clean_text,
                                timestamp=ts,
                                has_image=any(m.kind == "image" for m in media),
                                media=media,
                            )
                        )
        except OSError as exc:
            logger.debug("Failed reading Claude session %s: %s", path, exc)

        desktop_title = (desktop_titles or {}).get(session_id)
        if desktop_title:
            title = desktop_title[:48]
        else:
            title = (first_user_text[:44] + "…") if len(first_user_text) > 45 else (first_user_text or f"Claude {session_id[:8]}")
        subtitle = Path(cwd).name if cwd else path.parent.name
        last_prose = next((m.text for m in reversed(messages) if m.text), "")
        last_msg = last_prose[:140] if last_prose else "Ready for prompt"
        is_running = full_id in self._running_procs
        status = AgentStatus.RUNNING if is_running else AgentStatus.IDLE

        if is_running and full_id in self._active_commands:
            all_tools.append(
                ToolActivity(name="running", title="Running", detail=self._active_commands[full_id], running=True)
            )

        summary = AgentSummary(
            id=full_id,
            provider=AgentProvider.CLAUDE_CODE,
            name=title,
            subtitle=f"Claude Code · {subtitle}",
            cwd=cwd or self.default_cwd,
            status=status,
            last_message=last_msg,
            active_command=self._active_commands.get(full_id) if is_running else None,
            recent_tools=all_tools[-20:],
            updated_at=self._mtime_iso(path),
            metadata={"session_id": session_id, "binary_installed": self._resolve_binary() is not None},
        )
        return summary, messages

    @staticmethod
    def _merge_media(a: list[MediaAttachment], b: list[MediaAttachment]) -> list[MediaAttachment]:
        seen = {m.id for m in a}
        out = list(a)
        for item in b:
            if item.id not in seen:
                seen.add(item.id)
                out.append(item)
        return out

    @staticmethod
    def _mtime_iso(path: Path) -> str:
        return datetime.fromtimestamp(path.stat().st_mtime, tz=timezone.utc).isoformat()

    @staticmethod
    def _extract_blocks(content: Any) -> tuple[str, list[ToolActivity], list[MediaAttachment]]:
        if isinstance(content, str):
            return content.strip(), [], []
        if not isinstance(content, list):
            return "", [], []

        parts: list[str] = []
        tools: list[ToolActivity] = []
        media: list[MediaAttachment] = []
        for block in content:
            if isinstance(block, str):
                parts.append(block)
            elif isinstance(block, dict):
                btype = block.get("type")
                if btype == "text" and isinstance(block.get("text"), str):
                    parts.append(block["text"])
                elif btype == "tool_use":
                    tname = str(block.get("name") or "tool")
                    inp = block.get("input") if isinstance(block.get("input"), dict) else {}
                    detail = str(inp.get("command") or inp.get("file_path") or inp.get("path") or inp.get("query") or "")[:90]
                    tools.append(ToolActivity(name=tname, title=tname, detail=detail, running=False))
                    fpath = str(inp.get("file_path") or inp.get("path") or "")
                    if fpath and Path(fpath).suffix.lower() in ALL_MEDIA_EXTS:
                        att = media_registry.register(fpath)
                        if att:
                            media.append(att)
        return "\n".join(p.strip() for p in parts if p.strip()).strip(), tools, media

    async def list_agents(self) -> list[AgentSummary]:
        found: dict[str, AgentSummary] = {}
        desktop_titles = self._desktop_session_titles()
        for path in self._discover_session_files():
            summary, _ = self._parse_session_file(path, desktop_titles=desktop_titles)
            found[summary.id] = summary
        for aid, local in self._local_sessions.items():
            if aid not in found:
                local.status = AgentStatus.RUNNING if aid in self._running_procs else AgentStatus.IDLE
                local.active_command = self._active_commands.get(aid)
                found[aid] = local
        if not found:
            default_id = "claude:new"
            found[default_id] = AgentSummary(
                id=default_id,
                provider=AgentProvider.CLAUDE_CODE,
                name="Claude Code (New)",
                subtitle=f"Claude Code · {Path(self.default_cwd).name}",
                cwd=self.default_cwd,
                status=AgentStatus.RUNNING if default_id in self._running_procs else AgentStatus.IDLE,
                last_message="Hold PTT to start a Claude Code session",
                metadata={"is_virtual": True, "binary_installed": self._resolve_binary() is not None},
            )
        return sorted(found.values(), key=lambda a: a.updated_at, reverse=True)

    async def get_messages(self, agent_id: str, limit: int = 25) -> list[AgentMessage]:
        session_id = self._strip_prefix(agent_id)
        for path in self._discover_session_files(max_sessions=50):
            if path.stem == session_id:
                _, messages = self._parse_session_file(path)
                return messages[-limit:]
        return self._local_messages.get(agent_id, [])[-limit:]

    async def create_agent(self, req: CreateAgentRequest) -> AgentSummary:
        session_id = str(uuid.uuid4())
        full_id = f"claude:{session_id}"
        cwd = req.cwd or self.default_cwd
        summary = AgentSummary(
            id=full_id,
            provider=AgentProvider.CLAUDE_CODE,
            name=req.name or f"Claude · {Path(cwd).name}",
            subtitle=f"Claude Code · {Path(cwd).name}",
            cwd=cwd,
            status=AgentStatus.IDLE,
            last_message="New Claude Code session ready",
            metadata={"session_id": session_id},
        )
        self._local_sessions[full_id] = summary
        if req.prompt:
            reply = await self.send_prompt(full_id, req.prompt)
            summary.last_message = reply[:140]
        return summary

    async def send_prompt(
        self,
        agent_id: str,
        text: str,
        image_path: Path | None = None,
    ) -> str:
        binary = self._resolve_binary()
        if not binary:
            raise RuntimeError(
                "Claude Code CLI (`claude`) was not found in PATH. "
                "Install Claude Code or configure `claude_binary` in ~/.config/r1-pilot/config.yaml."
            )

        session_id = self._strip_prefix(agent_id)
        cwd = self.default_cwd
        existing = False
        for path in self._discover_session_files(max_sessions=50):
            if path.stem == session_id:
                existing = True
                summary, _ = self._parse_session_file(path)
                cwd = summary.cwd or self.default_cwd
                break
        if agent_id in self._local_sessions and self._local_sessions[agent_id].cwd:
            cwd = self._local_sessions[agent_id].cwd or cwd

        attached_media: list[MediaAttachment] = []
        prompt_text = clean_user_text(text)
        if image_path is not None:
            att = media_registry.register(image_path)
            if att:
                attached_media.append(att)
            prompt_text = (
                f"{prompt_text}\n\n[Attached photo captured from Rabbit R1 camera: {image_path}]"
                if prompt_text
                else f"Inspect this photo captured from my Rabbit R1 camera: {image_path}"
            )

        cmd = [binary, "-p", prompt_text, "--output-format", "stream-json", "--verbose"]
        if existing:
            cmd.extend(["--resume", session_id])
        elif session_id != "new":
            cmd.extend(["--session-id", session_id])

        self._local_messages.setdefault(agent_id, []).append(
            AgentMessage(
                id=str(uuid.uuid4()),
                role=MessageRole.USER,
                text=clean_user_text(text) or "[Camera snapshot]",
                has_image=image_path is not None,
                media=attached_media,
            )
        )

        proc = await asyncio.create_subprocess_exec(
            *cmd,
            cwd=cwd if Path(cwd).exists() else str(Path.home()),
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
        )
        self._running_procs[agent_id] = proc
        self._active_commands[agent_id] = "Thinking..."
        final_chunks: list[str] = []
        result_text: str | None = None
        try:
            assert proc.stdout is not None
            while True:
                raw_line = await proc.stdout.readline()
                if not raw_line:
                    break
                line = raw_line.decode(errors="ignore").strip()
                if not line:
                    continue
                try:
                    ev = json.loads(line)
                except json.JSONDecodeError:
                    final_chunks.append(line)
                    continue
                ev_type = ev.get("type")
                if ev_type == "result" and isinstance(ev.get("result"), str):
                    result_text = ev["result"]
                elif ev_type == "assistant":
                    extracted, tools, _ = self._extract_blocks(ev.get("message", {}).get("content"))
                    if tools:
                        t = tools[-1]
                        self._active_commands[agent_id] = f"{t.title}: {t.detail}".strip(": ")
                    if extracted:
                        final_chunks.append(extracted)
            stderr_bytes = await proc.stderr.read() if proc.stderr else b""
            await proc.wait()
            if proc.returncode != 0 and not result_text and not final_chunks:
                err = stderr_bytes.decode(errors="ignore").strip()
                raise RuntimeError(f"Claude Code exited ({proc.returncode}): {err}")
        finally:
            self._running_procs.pop(agent_id, None)
            self._active_commands.pop(agent_id, None)

        reply = (result_text or "\n".join(final_chunks)).strip() or "Done."
        clean_reply, reply_media = clean_display_text_and_extract_media(reply, is_user=False)
        self._local_messages.setdefault(agent_id, []).append(
            AgentMessage(
                id=str(uuid.uuid4()),
                role=MessageRole.ASSISTANT,
                text=clean_reply,
                has_image=any(m.kind == "image" for m in reply_media),
                media=reply_media,
            )
        )
        if agent_id in self._local_sessions:
            self._local_sessions[agent_id].last_message = clean_reply[:140]
        return clean_reply

    async def cancel(self, agent_id: str) -> bool:
        proc = self._running_procs.get(agent_id)
        if proc and proc.returncode is None:
            proc.terminate()
            return True
        return False
