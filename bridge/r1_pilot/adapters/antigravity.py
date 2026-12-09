"""Antigravity adapter using the local ConversationService HTTP+JSON API and rich brain transcripts."""

from __future__ import annotations

import asyncio
import json
import logging
import os
import re
import uuid
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

import httpx

from ..media_store import (
    ALL_MEDIA_EXTS,
    clean_display_text_and_extract_media,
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
from ..sidecar import call_sidecar_relay
from .base import AgentAdapter

logger = logging.getLogger("r1_pilot.adapters.antigravity")

_HIDDEN_TOOLS = {"update_focus", "update_steps"}
_SYS_MSG_RE = re.compile(
    r"\[Message\][^\n]*?content=(.+?)(?:\n</SYSTEM_MESSAGE>|\Z)",
    re.DOTALL,
)
_TASK_SENDER_RE = re.compile(r"sender=[^\s/]+/(task-\d+)")
_TASK_EXIT_RE = re.compile(r"Command exited with code (-?\d+)")
_TASK_DUR_RE = re.compile(r"Duration:\s*([^\n]+)")
_TASK_OUT_RE = re.compile(r"Command output:\n(.*?)(?:\nLog: file://|\Z)", re.DOTALL)
_MAX_CMD_OUTPUT_CHARS = 12_000


def _unquote_arg(val: Any) -> str:
    if not isinstance(val, str):
        return str(val) if val is not None else ""
    s = val.strip()
    if len(s) >= 2 and s[0] == '"' and s[-1] == '"':
        try:
            parsed = json.loads(s)
            if isinstance(parsed, str):
                return parsed
        except json.JSONDecodeError:
            pass
    return s


class AntigravityAdapter(AgentAdapter):
    provider = AgentProvider.ANTIGRAVITY

    def __init__(
        self,
        ls_address: str | None = None,
        csrf_token: str | None = None,
        app_data_dir: Path | None = None,
    ):
        self._ls_address = ls_address
        self._csrf_token = csrf_token
        self._sidecar_project_id: str | None = None
        self.app_data_dir = app_data_dir or Path(
            os.environ.get("ANTIGRAVITY_APP_DATA_DIR", str(Path.home() / ".gemini/antigravity"))
        )
        self._last_created_ids: dict[str, str] = {}

    def last_routed_agent_id(self, agent_id: str) -> str:
        return self._last_created_ids.get(agent_id, agent_id)

    def _address(self) -> str | None:
        return self._ls_address or os.environ.get("ANTIGRAVITY_LS_ADDRESS")

    def _token(self) -> str | None:
        return self._csrf_token or os.environ.get("ANTIGRAVITY_CSRF_TOKEN")

    def _project_id(self) -> str | None:
        return os.environ.get("ANTIGRAVITY_PROJECT_ID") or self._sidecar_project_id

    def _has_live_api(self) -> bool:
        return bool(self._address() and self._token())

    async def _refresh_env_from_sidecar(self) -> None:
        if self._has_live_api():
            return
        resp = await call_sidecar_relay({"op": "env"}, timeout=2.0)
        if resp and resp.get("ok"):
            if resp.get("ls_address"):
                self._ls_address = str(resp["ls_address"])
            if resp.get("csrf_token"):
                self._csrf_token = str(resp["csrf_token"])
            if resp.get("project_id"):
                self._sidecar_project_id = str(resp["project_id"])

    async def is_available(self) -> bool:
        return self._has_live_api() or (self.app_data_dir / "brain").exists()

    async def _rpc(self, method: str, body: dict[str, Any]) -> dict[str, Any]:
        address = self._address()
        token = self._token()
        if not address or not token:
            raise RuntimeError(
                "Antigravity ConversationService credentials not set. "
                "Start r1-pilot from an Antigravity environment or set `antigravity_ls_address` "
                "and `antigravity_csrf_token` in config.yaml."
            )
        url = f"http://{address}/product.v1.ConversationService/{method}"
        headers = {
            "Content-Type": "application/json",
            "Connect-Protocol-Version": "1",
            "x-antigravity-csrf-token": token,
        }
        async with httpx.AsyncClient(timeout=15.0) as client:
            resp = await client.post(url, headers=headers, json=body)
            resp.raise_for_status()
            return resp.json()

    @staticmethod
    def _map_run_state(run_state: str | None) -> AgentStatus:
        if run_state in ("RUN_STATE_RUNNING", "RUN_STATE_CANCELLING"):
            return AgentStatus.RUNNING
        return AgentStatus.IDLE

    @staticmethod
    def _strip_prefix(agent_id: str) -> str:
        return agent_id.removeprefix("ag:")

    def _brain_transcript_path(self, conv_id: str) -> Path:
        return self.app_data_dir / "brain" / conv_id / ".system_generated" / "logs" / "transcript.jsonl"

    def _parse_transcript(self, conv_id: str) -> tuple[list[AgentMessage], list[ToolActivity], str | None]:
        """Parse Antigravity transcript.jsonl into clean chat messages, separate tool activity, and live focus."""
        path = self._brain_transcript_path(conv_id)
        if not path.exists():
            return [], [], None

        raw_entries: list[dict[str, Any]] = []
        try:
            with path.open("r", encoding="utf-8", errors="ignore") as f:
                for line in f:
                    line = line.strip()
                    if not line:
                        continue
                    try:
                        raw_entries.append(json.loads(line))
                    except json.JSONDecodeError:
                        continue
        except OSError as exc:
            logger.debug("Error reading Antigravity transcript %s: %s", path, exc)
            return [], [], None

        messages: list[AgentMessage] = []
        all_tools: list[ToolActivity] = []
        latest_focus: str | None = None
        last_idx = len(raw_entries) - 1
        # Track recent run_command titles by step_index so background task completions inherit clean names
        cmd_titles_by_step: dict[int, str] = {}
        last_run_cmd_tool: ToolActivity | None = None

        for idx, obj in enumerate(raw_entries):
            ev_type = str(obj.get("type") or "").upper()
            source = str(obj.get("source") or "").upper()
            status = str(obj.get("status") or "DONE").upper()
            ts = str(obj.get("created_at") or obj.get("timestamp") or "")
            raw_content = obj.get("content") if isinstance(obj.get("content"), str) else ""
            step_idx = obj.get("step_index")

            # 1. Explicit user messages (strip <USER_REQUEST> / <ADDITIONAL_METADATA> cleanly!)
            if ev_type == "USER_INPUT" and source == "USER_EXPLICIT":
                last_run_cmd_tool = None
                clean_text, media = clean_display_text_and_extract_media(raw_content, is_user=True)
                if clean_text or media:
                    messages.append(
                        AgentMessage(
                            id=f"{conv_id}-{step_idx or idx}",
                            role=MessageRole.USER,
                            text=clean_text or "[Photo attached]",
                            timestamp=ts,
                            has_image=any(m.kind == "image" for m in media),
                            media=media,
                        )
                    )
                continue

            # 1b. Background task completion notifications (`sender=<conv_id>/task-NNN`):
            #     NEVER dump raw terminal output as a chat bubble — fold into a single clickable line!
            if ev_type == "SYSTEM_MESSAGE":
                last_run_cmd_tool = None
                m_task = _TASK_SENDER_RE.search(raw_content)
                if m_task or 'Task id "' in raw_content:
                    task_tag = m_task.group(1) if m_task else "task"
                    # Match nearest preceding run_command step_index (typically task-NNN matches step NNN or NNN-1)
                    title = "Command output"
                    if m_task:
                        t_num = int(task_tag.split("-")[1])
                        for probe in (t_num, t_num - 1, t_num - 2, t_num + 1):
                            if probe in cmd_titles_by_step:
                                title = cmd_titles_by_step[probe]
                                break
                    m_exit = _TASK_EXIT_RE.search(raw_content)
                    m_dur = _TASK_DUR_RE.search(raw_content)
                    m_out = _TASK_OUT_RE.search(raw_content)
                    exit_code = m_exit.group(1) if m_exit else None
                    dur = m_dur.group(1).strip() if m_dur else ""
                    if "was canceled" in raw_content:
                        meta = "canceled"
                    else:
                        parts = []
                        if exit_code is not None:
                            parts.append("OK" if exit_code == "0" else f"exit {exit_code}")
                        if dur:
                            parts.append(dur)
                        meta = " · ".join(parts) or "done"

                    full_out = (m_out.group(1).strip() if m_out else raw_content.strip())
                    if len(full_out) > _MAX_CMD_OUTPUT_CHARS:
                        full_out = "…(truncated)\n" + full_out[-_MAX_CMD_OUTPUT_CHARS:]

                    # Skip noisy canceled background daemon logs from inline chat; keep real completed commands
                    if "was canceled" not in raw_content:
                        cmd_tool = ToolActivity(
                            name="run_command",
                            title=title,
                            detail=meta,
                            running=False,
                            output=full_out,
                        )
                        all_tools.append(cmd_tool)
                        messages.append(
                            AgentMessage(
                                id=f"{conv_id}-{step_idx or idx}-cmd",
                                role=MessageRole.TOOL,
                                text=f"{title} · {meta}",
                                timestamp=ts,
                                tools=[cmd_tool],
                            )
                        )
                    continue

                # True fallback: non-sidecar `agentapi send-message` self-messages (exact sender=<conv_id> + space)
                if f"sender={conv_id} " in raw_content:
                    m_sys = _SYS_MSG_RE.search(raw_content)
                    if m_sys:
                        clean_text, media = clean_display_text_and_extract_media(
                            m_sys.group(1).strip(), is_user=True
                        )
                        if clean_text or media:
                            messages.append(
                                AgentMessage(
                                    id=f"{conv_id}-{step_idx or idx}",
                                    role=MessageRole.USER,
                                    text=clean_text or "[Photo attached]",
                                    timestamp=ts,
                                    has_image=any(m.kind == "image" for m in media),
                                    media=media,
                                )
                            )
                continue

            # 2. Planner responses: keep chat feed clean (prose + media), put tool calls in top activity drawer
            if ev_type == "PLANNER_RESPONSE":
                last_run_cmd_tool = None
                clean_text, media = clean_display_text_and_extract_media(raw_content, is_user=False)
                seen_media_ids = {m.id for m in media}
                step_running = status != "DONE"

                for tc in obj.get("tool_calls") or []:
                    if not isinstance(tc, dict):
                        continue
                    tname = str(tc.get("name") or "")
                    args = tc.get("args") if isinstance(tc.get("args"), dict) else {}

                    if tname == "update_focus":
                        focus = _unquote_arg(args.get("focus"))
                        if focus:
                            latest_focus = focus
                        continue
                    if tname in _HIDDEN_TOOLS:
                        continue

                    title, detail = self._summarize_tool_call(tname, args)
                    path_arg = _unquote_arg(args.get("Path") or args.get("path") or "")
                    if path_arg and Path(path_arg).suffix.lower() in ALL_MEDIA_EXTS:
                        att = media_registry.register(path_arg)
                        if att and att.id not in seen_media_ids:
                            seen_media_ids.add(att.id)
                            media.append(att)

                    is_tool_running = step_running or (idx == last_idx and tname == "run_command" and status != "DONE")
                    t_act = ToolActivity(
                        name=tname,
                        title=title,
                        detail=detail,
                        running=is_tool_running,
                    )
                    all_tools.append(t_act)
                    if tname == "run_command":
                        last_run_cmd_tool = t_act
                        if isinstance(step_idx, int):
                            cmd_titles_by_step[step_idx] = title
                            cmd_titles_by_step[step_idx + 1] = title
                    if is_tool_running:
                        latest_focus = title

                if clean_text or media:
                    messages.append(
                        AgentMessage(
                            id=f"{conv_id}-{step_idx or idx}",
                            role=MessageRole.ASSISTANT,
                            text=clean_text,
                            timestamp=ts,
                            has_image=any(m.kind == "image" for m in media),
                            media=media,
                            is_running=step_running,
                        )
                    )
                continue

            # 3. Capture GENERIC command output into the preceding run_command tool (never dump raw logs in chat!)
            if ev_type == "GENERIC":
                if last_run_cmd_tool is not None and raw_content.strip():
                    out_txt = raw_content.strip()
                    if len(out_txt) > _MAX_CMD_OUTPUT_CHARS:
                        out_txt = "…(truncated)\n" + out_txt[-_MAX_CMD_OUTPUT_CHARS:]
                    last_run_cmd_tool.output = out_txt
                    last_run_cmd_tool = None
                if status not in ("DONE", "COMPLETED", "ERROR"):
                    snippet = raw_content.strip().splitlines()[-1][:80] if raw_content.strip() else "Running command..."
                    latest_focus = snippet
                    all_tools.append(ToolActivity(name="running", title="Running", detail=snippet, running=True))

        return messages, all_tools[-20:], latest_focus

    @staticmethod
    def _summarize_tool_call(name: str, args: dict[str, Any]) -> tuple[str, str]:
        if name == "run_command":
            summary = _unquote_arg(args.get("toolSummary")) or "Run command"
            cmd = _unquote_arg(args.get("CommandLine")).splitlines()[0][:90]
            return summary, cmd
        if name in ("read_file", "write_file", "edit_file"):
            p = _unquote_arg(args.get("Path"))
            fname = Path(p).name if p else name
            verb = {"read_file": "Read", "write_file": "Write", "edit_file": "Edit"}[name]
            return f"{verb} {fname}", ""
        if name == "search_web":
            q = _unquote_arg(args.get("query"))[:80]
            return "Web search", q
        if name == "invoke_subagent":
            role = _unquote_arg(args.get("Role")) or _unquote_arg(args.get("TypeName"))
            return f"Subagent: {role}", ""
        return name.replace("_", " "), ""

    async def list_agents(self) -> list[AgentSummary]:
        await self._refresh_env_from_sidecar()
        if self._has_live_api():
            try:
                data = await self._rpc("ListConversations", {"pageSize": 20, "includeArchived": False})
                agents: list[AgentSummary] = []
                for conv in data.get("conversations", []):
                    cid = conv.get("id", "")
                    annotations = conv.get("annotations") or {}
                    state = conv.get("state") or {}
                    title = annotations.get("title") or state.get("summary") or f"Antigravity {cid[:8]}"
                    status = self._map_run_state(state.get("runState"))
                    msgs, recent_tools, latest_focus = self._parse_transcript(cid)
                    last_prose = next((m.text for m in reversed(msgs) if m.text), "")
                    last_msg = last_prose[:140] if last_prose else (state.get("summary") or "Connected via ConversationService")
                    active_cmd = latest_focus if status == AgentStatus.RUNNING else None
                    agents.append(
                        AgentSummary(
                            id=f"ag:{cid}",
                            provider=AgentProvider.ANTIGRAVITY,
                            name=title[:48],
                            subtitle="Antigravity · Live",
                            status=status,
                            last_message=last_msg,
                            active_command=active_cmd,
                            recent_tools=recent_tools,
                            updated_at=state.get("updateTime") or datetime.now(timezone.utc).isoformat(),
                            supports_cancel=False,
                            metadata={"conversation_id": cid, "live_api": True},
                        )
                    )
                if agents:
                    return agents
            except Exception as exc:
                logger.warning("Antigravity live API unavailable, falling back to local brain dir: %s", exc)

        brain_dir = self.app_data_dir / "brain"
        if not brain_dir.exists():
            return []
        entries = [p for p in brain_dir.iterdir() if p.is_dir()]
        entries.sort(key=lambda p: p.stat().st_mtime, reverse=True)
        agents = []
        for folder in entries[:15]:
            cid = folder.name
            msgs, recent_tools, _ = self._parse_transcript(cid)
            last_prose = next((m.text for m in reversed(msgs) if m.text), "")
            last_msg = last_prose[:140] if last_prose else "Local Antigravity conversation"
            agents.append(
                AgentSummary(
                    id=f"ag:{cid}",
                    provider=AgentProvider.ANTIGRAVITY,
                    name=f"Antigravity {cid[:8]}",
                    subtitle="Antigravity · Local",
                    status=AgentStatus.IDLE,
                    last_message=last_msg,
                    recent_tools=recent_tools,
                    updated_at=datetime.fromtimestamp(folder.stat().st_mtime, tz=timezone.utc).isoformat(),
                    supports_cancel=False,
                    metadata={"conversation_id": cid, "live_api": False},
                )
            )
        return agents

    async def get_messages(self, agent_id: str, limit: int = 25) -> list[AgentMessage]:
        conv_id = self._strip_prefix(agent_id)
        msgs, _, _ = self._parse_transcript(conv_id)
        if msgs:
            return msgs[-limit:]
        if self._has_live_api():
            try:
                conv = await self._rpc("GetConversation", {"conversationId": conv_id})
                state = conv.get("state") or {}
                summary = state.get("summary")
                if summary:
                    return [
                        AgentMessage(
                            id=f"{conv_id}-summary",
                            role=MessageRole.ASSISTANT,
                            text=summary,
                            timestamp=state.get("updateTime") or "",
                        )
                    ]
            except Exception:
                pass
        return []

    async def create_agent(self, req: CreateAgentRequest) -> AgentSummary:
        body: dict[str, Any] = {
            "model": req.model or "flash",
            "tags": ["r1-pilot"],
        }
        if req.name:
            body["title"] = req.name
        if self._project_id():
            body["projectId"] = self._project_id()
        if req.prompt:
            body["prompt"] = [{"text": req.prompt}]

        resp = await self._rpc("CreateConversation", body)
        conv = resp.get("conversation") or resp
        cid = conv.get("id", str(uuid.uuid4()))
        annotations = conv.get("annotations") or {}
        state = conv.get("state") or {}
        return AgentSummary(
            id=f"ag:{cid}",
            provider=AgentProvider.ANTIGRAVITY,
            name=annotations.get("title") or req.name or f"Antigravity {cid[:8]}",
            subtitle="Antigravity · Live",
            status=self._map_run_state(state.get("runState")),
            last_message=req.prompt or "Conversation started",
            updated_at=state.get("updateTime") or datetime.now(timezone.utc).isoformat(),
            metadata={"conversation_id": cid, "live_api": True},
        )

    def _agentapi_binary(self) -> str | None:
        import shutil

        found = shutil.which("agentapi")
        if found:
            return found
        candidate = self.app_data_dir / "bin" / "agentapi"
        if candidate.exists() and os.access(candidate, os.X_OK):
            return str(candidate)
        return None

    async def send_prompt(
        self,
        agent_id: str,
        text: str,
        image_path: Path | None = None,
    ) -> str:
        prompt_text = text.strip()
        if image_path is not None:
            media_registry.register(image_path)
            prompt_text = (
                f"{prompt_text}\n\n[Photo: {image_path}]"
                if prompt_text
                else f"Inspect this photo: {image_path}"
            )
        conv_id = self._strip_prefix(agent_id)
        agentapi = self._agentapi_binary()
        await self._refresh_env_from_sidecar()

        # 1. Preferred: send directly into the SAME existing Antigravity conversation as a genuine
        #    USER message via our official Antigravity sidecar relay (`agentapi send-message --as-user`),
        #    so it appears in BOTH the Antigravity app UI and the R1 conversation view!
        if conv_id and conv_id != "new":
            prev_msgs, _, _ = self._parse_transcript(conv_id)
            prev_assistant_count = sum(1 for m in prev_msgs if m.role == MessageRole.ASSISTANT and m.text)

            delivered = False
            relay_resp = await call_sidecar_relay(
                {"op": "send_as_user", "conversation_id": conv_id, "text": prompt_text},
                timeout=20.0,
            )
            if relay_resp and relay_resp.get("ok"):
                delivered = True
                logger.info("Delivered R1 prompt as user via Antigravity sidecar to %s", conv_id)
            elif relay_resp:
                logger.warning("Sidecar send_as_user returned error: %s", relay_resp.get("error"))

            if not delivered and agentapi:
                proc = await asyncio.create_subprocess_exec(
                    agentapi,
                    "send-message",
                    "--as-user",
                    conv_id,
                    prompt_text,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                )
                stdout, stderr = await proc.communicate()
                if proc.returncode == 0:
                    delivered = True
                else:
                    proc2 = await asyncio.create_subprocess_exec(
                        agentapi,
                        "send-message",
                        "--title",
                        "Voice Prompt",
                        conv_id,
                        prompt_text,
                        stdout=asyncio.subprocess.PIPE,
                        stderr=asyncio.subprocess.PIPE,
                    )
                    stdout2, stderr2 = await proc2.communicate()
                    if proc2.returncode != 0:
                        err = (stderr2 or stdout2 or stderr or stdout).decode(errors="ignore").strip()
                        raise RuntimeError(f"agentapi send-message failed: {err}")
                    delivered = True

            if delivered:
                self._last_created_ids[agent_id] = agent_id

                # Wait briefly for Antigravity to finish a quick turn and return the assistant reply for TTS
                for _ in range(18):
                    await asyncio.sleep(1.2)
                    try:
                        msgs, _, _ = self._parse_transcript(conv_id)
                        assistant_msgs = [m for m in msgs if m.role == MessageRole.ASSISTANT and m.text]
                        if self._has_live_api():
                            status_obj = await self._rpc("GetConversation", {"conversationId": conv_id})
                            state = status_obj.get("state") or {}
                            if state.get("runState") == "RUN_STATE_IDLE" and len(assistant_msgs) > prev_assistant_count:
                                return assistant_msgs[-1].text
                        elif len(assistant_msgs) > prev_assistant_count:
                            return assistant_msgs[-1].text
                    except Exception as exc:
                        logger.debug("Polling Antigravity conversation %s failed: %s", conv_id, exc)
                        break

                return "Sent to Antigravity."

        # 2. Fallback / new conversation: create via ConversationService
        body: dict[str, Any] = {
            "title": (text.strip()[:44] or "Voice Command"),
            "model": "flash",
            "tags": ["r1-pilot"],
            "prompt": [{"text": prompt_text}],
        }
        if self._project_id():
            body["projectId"] = self._project_id()

        created = await self._rpc("CreateConversation", body)
        conv = created.get("conversation") or created
        new_id = conv.get("id")
        if not new_id:
            return "Dispatched to Antigravity."
        self._last_created_ids[agent_id] = f"ag:{new_id}"

        for _ in range(30):
            await asyncio.sleep(1.5)
            try:
                status_obj = await self._rpc("GetConversation", {"conversationId": new_id})
                state = status_obj.get("state") or {}
                run_state = state.get("runState")
                if run_state == "RUN_STATE_IDLE":
                    msgs, _, _ = self._parse_transcript(new_id)
                    for msg in reversed(msgs):
                        if msg.role == MessageRole.ASSISTANT and msg.text:
                            return msg.text
                    return state.get("summary") or "Antigravity finished the task."
            except Exception as exc:
                logger.debug("Polling Antigravity conversation %s failed: %s", new_id, exc)
                break

        return "Antigravity is working on it."
