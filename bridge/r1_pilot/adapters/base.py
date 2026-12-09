"""Abstract base class for pluggable coding agent adapters."""

from __future__ import annotations

from abc import ABC, abstractmethod
from pathlib import Path

from ..protocol import AgentMessage, AgentProvider, AgentSummary, CreateAgentRequest


class AgentAdapter(ABC):
    provider: AgentProvider

    @abstractmethod
    async def is_available(self) -> bool:
        """Return True if this agent runtime is available on the host."""

    @abstractmethod
    async def list_agents(self) -> list[AgentSummary]:
        """List active or resumable agent sessions."""

    @abstractmethod
    async def get_messages(self, agent_id: str, limit: int = 25) -> list[AgentMessage]:
        """Return recent messages for the given agent session."""

    @abstractmethod
    async def send_prompt(
        self,
        agent_id: str,
        text: str,
        image_path: Path | None = None,
    ) -> str:
        """Send a prompt (and optional image attachment) and return the assistant reply."""

    async def create_agent(self, req: CreateAgentRequest) -> AgentSummary:
        raise NotImplementedError(f"{self.provider.value} does not support creating new sessions")

    async def cancel(self, agent_id: str) -> bool:
        return False
