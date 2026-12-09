"""Live Rabbit R1 Webcam Hub — lets AI agents pull real-time frames on demand.

When the user switches their Rabbit R1 into Webcam Mode, the R1 streams compact upright
JPEG frames (640x480, ~30-45 KB) over Wi-Fi or 4G LTE to `POST /api/webcam/frame`, and
also listens for instant `webcam_capture` WebSocket triggers from the bridge.

Every frame is atomically saved to `~/.config/r1-pilot/webcam/latest.jpg` so Antigravity,
Claude Code, or any CLI agent can inspect the real world visually using `r1-pilot webcam snap`
followed by `read_file`.
"""

from __future__ import annotations

import asyncio
import os
import time
from pathlib import Path
from typing import Any


class WebcamHub:
    def __init__(self, save_dir: Path | None = None):
        self.save_dir = save_dir or (Path.home() / ".config" / "r1-pilot" / "webcam")
        self.save_dir.mkdir(parents=True, exist_ok=True)
        self.latest_path = self.save_dir / "latest.jpg"

        self._latest_bytes: bytes | None = None
        self._updated_mono: float = 0.0
        self._updated_epoch: float = 0.0
        self._angle: int = 180
        self._frame_count: int = 0
        self._width: int = 0
        self._height: int = 0
        self._explicit_active: bool = False
        self._active_agent_id: str | None = None
        self._waiters: list[asyncio.Event] = []

    def set_stream_active(self, active: bool, agent_id: str | None = None) -> dict[str, Any]:
        self._explicit_active = active
        self._active_agent_id = agent_id if active else None
        return self.status()

    def push_frame(
        self,
        jpeg_bytes: bytes,
        angle: int = 180,
        width: int = 0,
        height: int = 0,
    ) -> dict[str, Any]:
        self._latest_bytes = jpeg_bytes
        self._updated_mono = time.monotonic()
        self._updated_epoch = time.time()
        self._angle = angle
        self._width = width
        self._height = height
        self._frame_count += 1

        # Atomic write so agents reading latest.jpg never see a half-written JPEG
        tmp = self.save_dir / ".latest.jpg.tmp"
        tmp.write_bytes(jpeg_bytes)
        os.chmod(tmp, 0o600)
        tmp.replace(self.latest_path)

        for ev in list(self._waiters):
            ev.set()

        return self.status()

    def latest_frame(self) -> tuple[bytes | None, dict[str, Any]]:
        return self._latest_bytes, self.status()

    def is_active(self, stale_seconds: float = 12.0) -> bool:
        if self._explicit_active:
            return True
        if self._latest_bytes is None or self._updated_mono <= 0:
            return False
        return (time.monotonic() - self._updated_mono) <= stale_seconds

    def status(self) -> dict[str, Any]:
        age_ms = (
            int((time.monotonic() - self._updated_mono) * 1000)
            if self._updated_mono > 0
            else None
        )
        return {
            "active": self.is_active(),
            "streaming_flag": self._explicit_active,
            "agent_id": self._active_agent_id,
            "has_frame": self._latest_bytes is not None,
            "frame_count": self._frame_count,
            "age_ms": age_ms,
            "angle": self._angle,
            "width": self._width,
            "height": self._height,
            "bytes": len(self._latest_bytes) if self._latest_bytes else 0,
            "path": str(self.latest_path),
            "updated_epoch": self._updated_epoch or None,
        }

    async def wait_for_fresh_frame(self, timeout: float = 3.5) -> bool:
        ev = asyncio.Event()
        self._waiters.append(ev)
        try:
            await asyncio.wait_for(ev.wait(), timeout=timeout)
            return True
        except asyncio.TimeoutError:
            return False
        finally:
            try:
                self._waiters.remove(ev)
            except ValueError:
                pass
