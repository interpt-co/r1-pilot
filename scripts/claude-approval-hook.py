#!/usr/bin/env python3
"""Optional Claude Code hook that forwards tool approval prompts to your Rabbit R1.

Add to ~/.claude/settings.json under hooks.PreToolUse (or PermissionRequest) to
approve/deny risky commands right from your Rabbit R1 screen over Wi-Fi or 4G LTE.
"""

from __future__ import annotations

import json
import os
import sys
import urllib.request
from pathlib import Path

import yaml


def load_bridge_config() -> tuple[str, str]:
    cfg_path = Path(os.environ.get("R1_PILOT_CONFIG", Path.home() / ".config/r1-pilot/config.yaml"))
    data = yaml.safe_load(cfg_path.read_text(encoding="utf-8"))
    port = data.get("port", 8765)
    token = data["auth_token"]
    return f"http://127.0.0.1:{port}", token


def main() -> int:
    raw = sys.stdin.read().strip()
    event = json.loads(raw) if raw else {}
    tool_name = event.get("tool_name", "Tool Call")
    tool_input = json.dumps(event.get("tool_input", {}))[:220]
    session_id = event.get("session_id", "new")

    base_url, token = load_bridge_config()
    body = json.dumps(
        {
            "agent_id": f"claude:{session_id}",
            "title": f"ALLOW {tool_name}?",
            "detail": tool_input,
            "timeout": 90.0,
        }
    ).encode("utf-8")

    req = urllib.request.Request(
        f"{base_url}/api/approvals",
        data=body,
        headers={
            "Content-Type": "application/json",
            "Authorization": f"Bearer {token}",
        },
        method="POST",
    )
    try:
        with urllib.request.urlopen(req, timeout=95) as resp:
            decision = json.loads(resp.read().decode("utf-8"))
            if decision.get("approved"):
                return 0
            print("Denied from Rabbit R1.", file=sys.stderr)
            return 2
    except Exception as exc:
        print(f"R1 Pilot bridge unreachable ({exc}); falling back.", file=sys.stderr)
        return 0


if __name__ == "__main__":
    raise SystemExit(main())
