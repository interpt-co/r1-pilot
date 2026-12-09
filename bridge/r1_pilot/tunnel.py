"""Remote SIM connectivity helpers (Tailscale, Cloudflare Tunnel, LAN IP, QR pairing)."""

from __future__ import annotations

import asyncio
import json
import logging
import re
import shutil
import socket
import subprocess
from dataclasses import dataclass

from .config import BridgeConfig
from .protocol import PairingPayload

logger = logging.getLogger("r1_pilot.tunnel")


def detect_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("1.1.1.1", 80))
            return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"


def detect_tailscale_ip() -> str | None:
    if not shutil.which("tailscale"):
        return None
    try:
        out = subprocess.check_output(
            ["tailscale", "ip", "-4"], stderr=subprocess.DEVNULL, text=True, timeout=2
        ).strip()
        return out.splitlines()[0] if out else None
    except Exception:
        return None


def resolve_pairing_urls(cfg: BridgeConfig, active_tunnel_url: str | None = None) -> tuple[str, str | None]:
    """Return `(primary_url, fallback_url)` suitable for SIM/LTE + LAN reachability."""
    lan_url = f"http://{detect_lan_ip()}:{cfg.port}"
    if active_tunnel_url:
        return active_tunnel_url.rstrip("/"), lan_url
    if cfg.public_url:
        return cfg.public_url.rstrip("/"), lan_url
    ts_ip = detect_tailscale_ip()
    if ts_ip:
        return f"http://{ts_ip}:{cfg.port}", lan_url
    return lan_url, None


def build_pairing_payload(cfg: BridgeConfig, active_tunnel_url: str | None = None) -> PairingPayload:
    primary, fallback = resolve_pairing_urls(cfg, active_tunnel_url=active_tunnel_url)
    return PairingPayload(
        url=primary,
        token=cfg.auth_token,
        name=cfg.device_name,
        fallback_url=fallback,
    )


def render_terminal_qr(payload: PairingPayload) -> str:
    import io
    import qrcode

    qr = qrcode.QRCode(border=1)
    qr.add_data(payload.model_dump_json())
    qr.make(fit=True)
    buf = io.StringIO()
    qr.print_ascii(out=buf, invert=True)
    return buf.getvalue()


@dataclass
class CloudflareTunnel:
    process: asyncio.subprocess.Process
    public_url: str

    async def stop(self) -> None:
        if self.process.returncode is None:
            self.process.terminate()
            try:
                await asyncio.wait_for(self.process.wait(), timeout=3.0)
            except asyncio.TimeoutError:
                self.process.kill()


async def start_cloudflare_quick_tunnel(port: int, timeout: float = 20.0) -> CloudflareTunnel:
    """Start an ephemeral HTTPS Cloudflare Tunnel for zero-config 4G LTE SIM access."""
    import os
    from pathlib import Path

    binary = shutil.which("cloudflared")
    if not binary:
        local_cf = Path.home() / ".local" / "bin" / "cloudflared"
        if local_cf.exists() and os.access(local_cf, os.X_OK):
            binary = str(local_cf)
    if not binary:
        raise RuntimeError(
            "cloudflared not installed. Run `./install.sh` (auto-installs on Linux) or "
            "`brew install cloudflared` (macOS)."
        )

    proc = await asyncio.create_subprocess_exec(
        binary,
        "tunnel",
        "--url",
        f"http://127.0.0.1:{port}",
        "--no-autoupdate",
        stdout=asyncio.subprocess.PIPE,
        stderr=asyncio.subprocess.PIPE,
    )
    pattern = re.compile(r"https://[a-z0-9-]+\.trycloudflare\.com")
    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    assert proc.stderr is not None

    while loop.time() < deadline:
        remaining = max(0.1, deadline - loop.time())
        try:
            line_bytes = await asyncio.wait_for(proc.stderr.readline(), timeout=remaining)
        except asyncio.TimeoutError:
            break
        if not line_bytes:
            break
        line = line_bytes.decode(errors="ignore")
        match = pattern.search(line)
        if match:
            public_url = match.group(0)
            # Wait briefly for Cloudflare quick-tunnel DNS & edge routing to become reachable
            # so scanning the QR immediately over 4G LTE / Wi-Fi doesn't hit NXDOMAIN/502.
            await _wait_for_tunnel_ready(public_url, port=port, timeout=10.0)
            return CloudflareTunnel(process=proc, public_url=public_url)

    proc.terminate()
    raise RuntimeError("Timed out waiting for Cloudflare quick tunnel URL")


async def _wait_for_tunnel_ready(public_url: str, port: int, timeout: float = 10.0) -> None:
    import httpx

    loop = asyncio.get_running_loop()
    deadline = loop.time() + timeout
    while loop.time() < deadline:
        try:
            async with httpx.AsyncClient(timeout=2.5) as client:
                resp = await client.get(f"{public_url}/api/health")
                if resp.status_code == 200:
                    return
        except Exception:
            pass
        await asyncio.sleep(0.5)
