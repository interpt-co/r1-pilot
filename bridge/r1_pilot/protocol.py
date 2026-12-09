"""Shared protocol models between the desktop Agent Bridge and Rabbit R1 client."""

from __future__ import annotations

from datetime import datetime, timezone
from enum import Enum
from typing import Any

from pydantic import BaseModel, Field


def utc_now_iso() -> str:
    return datetime.now(timezone.utc).isoformat()


class AgentProvider(str, Enum):
    CLAUDE_CODE = "claude_code"
    ANTIGRAVITY = "antigravity"
    GENERIC_CLI = "generic_cli"
    WEBHOOK = "webhook"


class AgentStatus(str, Enum):
    IDLE = "idle"
    RUNNING = "running"
    NEEDS_APPROVAL = "needs_approval"
    ERROR = "error"
    OFFLINE = "offline"


class MessageRole(str, Enum):
    USER = "user"
    ASSISTANT = "assistant"
    SYSTEM = "system"
    TOOL = "tool"


class MediaAttachment(BaseModel):
    id: str
    kind: str  # image | audio | video | pdf | file
    name: str
    mime: str
    url: str
    thumb_url: str | None = None


class ToolActivity(BaseModel):
    name: str
    title: str
    detail: str = ""
    running: bool = False
    output: str = ""


class AgentMessage(BaseModel):
    id: str
    role: MessageRole
    text: str
    timestamp: str = Field(default_factory=utc_now_iso)
    has_image: bool = False
    audio_url: str | None = None
    media: list[MediaAttachment] = Field(default_factory=list)
    tools: list[ToolActivity] = Field(default_factory=list)
    is_running: bool = False


class PendingApproval(BaseModel):
    id: str
    agent_id: str
    title: str
    detail: str
    created_at: str = Field(default_factory=utc_now_iso)


class AgentSummary(BaseModel):
    id: str
    provider: AgentProvider
    name: str
    subtitle: str = ""
    cwd: str | None = None
    status: AgentStatus = AgentStatus.IDLE
    last_message: str = ""
    active_command: str | None = None
    recent_tools: list[ToolActivity] = Field(default_factory=list)
    updated_at: str = Field(default_factory=utc_now_iso)
    supports_images: bool = True
    supports_cancel: bool = True
    pending_approval: PendingApproval | None = None
    metadata: dict[str, Any] = Field(default_factory=dict)


class PromptRequest(BaseModel):
    text: str = ""
    image_base64: str | None = None
    image_mime: str = "image/jpeg"
    speak_reply: bool = True


class CreateAgentRequest(BaseModel):
    provider: AgentProvider
    name: str | None = None
    cwd: str | None = None
    prompt: str | None = None
    model: str | None = None


class ApprovalDecision(BaseModel):
    approved: bool
    note: str | None = None


class PromptResponse(BaseModel):
    agent_id: str
    user_text: str
    reply_text: str
    status: AgentStatus
    audio_url: str | None = None
    timestamp: str = Field(default_factory=utc_now_iso)


class PairingPayload(BaseModel):
    v: int = 1
    url: str
    token: str
    name: str
    fallback_url: str | None = None


class BridgeEvent(BaseModel):
    type: str
    agent_id: str | None = None
    payload: dict[str, Any] = Field(default_factory=dict)
    timestamp: str = Field(default_factory=utc_now_iso)
