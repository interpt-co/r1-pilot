"""Official Antigravity sidecar relay for R1 Pilot.

Antigravity restricts `agentapi send-message --as-user` to official sidecars managed under
`~/.gemini/config/sidecars/`. Running this tiny relay as a sidecar lets R1 Pilot deliver
Rabbit R1 voice prompts directly into an existing Antigravity conversation as genuine
user messages — visible in BOTH the Antigravity desktop app and the R1 conversation view.

Security: communicates exclusively over an owner-only (0600) Unix domain socket inside
`~/.config/r1-pilot/antigravity-sidecar.sock` — zero TCP ports opened.
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import shutil
import signal
import stat
from pathlib import Path
from typing import Any

logger = logging.getLogger("r1_pilot.sidecar")


def sidecar_socket_path() -> Path:
    base = Path.home() / ".config" / "r1-pilot"
    base.mkdir(parents=True, exist_ok=True)
    return base / "antigravity-sidecar.sock"


def _find_agentapi() -> str:
    found = shutil.which("agentapi")
    if found:
        return found
    candidate = Path.home() / ".gemini" / "antigravity" / "bin" / "agentapi"
    if candidate.exists() and os.access(candidate, os.X_OK):
        return str(candidate)
    raise FileNotFoundError("agentapi binary not found")


async def _handle_client(reader: asyncio.StreamReader, writer: asyncio.StreamWriter) -> None:
    try:
        raw = await asyncio.wait_for(reader.readline(), timeout=15.0)
        if not raw:
            return
        req = json.loads(raw.decode("utf-8"))
        op = str(req.get("op") or "")
        resp: dict[str, Any]

        if op == "ping":
            resp = {"ok": True, "pid": os.getpid()}
        elif op == "env":
            resp = {
                "ok": True,
                "ls_address": os.environ.get("ANTIGRAVITY_LS_ADDRESS", ""),
                "csrf_token": os.environ.get("ANTIGRAVITY_CSRF_TOKEN", ""),
                "project_id": os.environ.get("ANTIGRAVITY_PROJECT_ID", ""),
            }
        elif op == "send_as_user":
            conv_id = str(req.get("conversation_id") or "").strip()
            text = str(req.get("text") or "").strip()
            model = str(req.get("model") or "").strip()
            if not conv_id or not text:
                resp = {"ok": False, "error": "conversation_id and text are required"}
            else:
                agentapi = _find_agentapi()
                cmd = [agentapi, "send-message", "--as-user"]
                if model:
                    cmd.append(f"--model={model}")
                cmd.extend([conv_id, text])
                proc = await asyncio.create_subprocess_exec(
                    *cmd,
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                )
                out, err = await asyncio.wait_for(proc.communicate(), timeout=30.0)
                if proc.returncode == 0:
                    resp = {"ok": True, "stdout": out.decode(errors="ignore").strip()}
                else:
                    resp = {
                        "ok": False,
                        "returncode": proc.returncode,
                        "error": (err or out).decode(errors="ignore").strip(),
                    }
        else:
            resp = {"ok": False, "error": f"Unknown op: {op}"}

        writer.write((json.dumps(resp) + "\n").encode("utf-8"))
        await writer.drain()
    except Exception as exc:
        try:
            writer.write((json.dumps({"ok": False, "error": str(exc)}) + "\n").encode("utf-8"))
            await writer.drain()
        except Exception:
            pass
    finally:
        try:
            writer.close()
            await writer.wait_closed()
        except Exception:
            pass


async def run_sidecar_relay() -> int:
    sock_path = sidecar_socket_path()
    try:
        if sock_path.exists():
            sock_path.unlink()
    except OSError:
        pass

    server = await asyncio.start_unix_server(_handle_client, path=str(sock_path))
    os.chmod(sock_path, stat.S_IRUSR | stat.S_IWUSR)  # 0600 owner-only

    stop_event = asyncio.Event()
    loop = asyncio.get_running_loop()
    for sig in (signal.SIGINT, signal.SIGTERM):
        try:
            loop.add_signal_handler(sig, stop_event.set)
        except NotImplementedError:
            pass

    logger.info("R1 Pilot Antigravity sidecar relay listening on %s", sock_path)
    async with server:
        await stop_event.wait()

    try:
        if sock_path.exists():
            sock_path.unlink()
    except OSError:
        pass
    return 0


async def call_sidecar_relay(payload: dict[str, Any], timeout: float = 20.0) -> dict[str, Any] | None:
    """Send a JSON RPC to the running Antigravity sidecar relay, or return None if unavailable."""
    sock_path = sidecar_socket_path()
    if not sock_path.exists():
        return None
    try:
        reader, writer = await asyncio.wait_for(
            asyncio.open_unix_connection(str(sock_path)),
            timeout=2.0,
        )
        try:
            writer.write((json.dumps(payload) + "\n").encode("utf-8"))
            await writer.drain()
            raw = await asyncio.wait_for(reader.readline(), timeout=timeout)
            if not raw:
                return None
            return json.loads(raw.decode("utf-8"))
        finally:
            writer.close()
            await writer.wait_closed()
    except Exception as exc:
        logger.debug("Antigravity sidecar relay unavailable: %s", exc)
        return None


def install_antigravity_sidecar(binary_path: str | None = None) -> Path:
    """Install `~/.gemini/config/sidecars/r1-pilot/sidecar.json` and enable it in config.json."""
    cfg_root = Path.home() / ".gemini" / "config"
    sidecar_dir = cfg_root / "sidecars" / "r1-pilot"
    sidecar_dir.mkdir(parents=True, exist_ok=True)

    r1_bin = binary_path or shutil.which("r1-pilot") or str(Path.home() / ".local" / "bin" / "r1-pilot")
    sidecar_json = sidecar_dir / "sidecar.json"
    sidecar_json.write_text(
        json.dumps(
            {
                "display_name": "R1 Pilot Bridge Sidecar",
                "description": (
                    "Allows R1 Pilot to send Rabbit R1 voice prompts into existing Antigravity "
                    "conversations as genuine user messages."
                ),
                "command": r1_bin,
                "args": ["sidecar-relay"],
                "restart_policy": "always",
            },
            indent=2,
        )
        + "\n",
        encoding="utf-8",
    )

    global_cfg_path = cfg_root / "config.json"
    data: dict[str, Any] = {}
    if global_cfg_path.exists():
        try:
            data = json.loads(global_cfg_path.read_text(encoding="utf-8"))
        except Exception:
            data = {}
    sidecars = data.setdefault("sidecars", {})
    entry = sidecars.get("r1-pilot") if isinstance(sidecars.get("r1-pilot"), dict) else {}
    entry["enabled"] = True
    sidecars["r1-pilot"] = entry
    global_cfg_path.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
    os.chmod(global_cfg_path, 0o600)
    return sidecar_json
