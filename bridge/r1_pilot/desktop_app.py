"""Native lightweight desktop window wrapper for R1 Pilot Agent Bridge (macOS & Linux).

Uses native WKWebView on macOS and WebKitGTK/Qt on Linux via pywebview (~15 MB RAM,
no Electron overhead), embedding the bridge daemon or attaching to an already-running one.
"""

from __future__ import annotations

import asyncio
import os
import socket
import sys
import threading
import time
import webbrowser
from pathlib import Path

import uvicorn

from . import __version__
from .config import load_or_create_config
from .server import create_app
from .tunnel import start_cloudflare_quick_tunnel
from .vault import SecretVault


def _port_open(host: str, port: int) -> bool:
    try:
        with socket.create_connection((host, port), timeout=0.4):
            return True
    except OSError:
        return False


def _find_app_icon() -> Path | None:
    candidates = [
        Path("/Applications/R1 Pilot.app/Contents/Resources/AppIcon.icns"),
        Path.home() / "Applications/R1 Pilot.app/Contents/Resources/AppIcon.icns",
        Path(__file__).resolve().parent / "static" / "r1-icon.png",
    ]
    for p in candidates:
        if p.exists():
            return p
    return None


def _apply_macos_dock_icon() -> None:
    if sys.platform != "darwin":
        return
    icon_path = _find_app_icon()
    if icon_path is None:
        return
    try:
        from AppKit import NSApplication, NSImage  # type: ignore
        from PyObjCTools import AppHelper  # type: ignore

        def _set() -> None:
            img = NSImage.alloc().initWithContentsOfFile_(str(icon_path))
            if img is not None:
                NSApplication.sharedApplication().setApplicationIconImage_(img)

        AppHelper.callAfter(_set)
    except Exception:
        pass


def launch_desktop_app(
    port: int | None = None,
    enable_tunnel: bool = False,
) -> int:
    cfg, _ = load_or_create_config()
    if port:
        cfg.port = port

    url = f"http://127.0.0.1:{cfg.port}/setup"
    server_thread: threading.Thread | None = None
    uvicorn_server: uvicorn.Server | None = None
    tunnel_holder: dict[str, object] = {}

    if not _port_open("127.0.0.1", cfg.port):
        vault = SecretVault()
        active_tunnel_url: str | None = None
        if enable_tunnel:
            try:
                tunnel = asyncio.run(start_cloudflare_quick_tunnel(cfg.port))
                tunnel_holder["tunnel"] = tunnel
                active_tunnel_url = tunnel.public_url
            except Exception:
                active_tunnel_url = None

        app = create_app(cfg, active_tunnel_url=active_tunnel_url, vault=vault)
        uv_cfg = uvicorn.Config(app, host=cfg.host, port=cfg.port, log_level="warning")
        uvicorn_server = uvicorn.Server(uv_cfg)

        def run_server() -> None:
            assert uvicorn_server is not None
            uvicorn_server.run()

        server_thread = threading.Thread(target=run_server, daemon=True)
        server_thread.start()

        # Wait briefly until FastAPI is listening
        for _ in range(40):
            if _port_open("127.0.0.1", cfg.port):
                break
            time.sleep(0.1)

    try:
        import webview  # type: ignore

        webview.create_window(
            title=f"R1 Pilot · Agent Bridge v{__version__}",
            url=url,
            width=1060,
            height=740,
            min_size=(820, 580),
            background_color="#0B0C0F",
        )
        webview.start(func=_apply_macos_dock_icon)
    except ImportError:
        # Clean fallback if pywebview isn't installed on a headless/minimal Linux machine
        print(f"pywebview not installed; opening {url} in default browser...")
        webbrowser.open(url)
        if server_thread is not None:
            try:
                server_thread.join()
            except KeyboardInterrupt:
                pass
    finally:
        if uvicorn_server is not None:
            uvicorn_server.should_exit = True
        tunnel = tunnel_holder.get("tunnel")
        if tunnel is not None and hasattr(tunnel, "stop"):
            try:
                asyncio.run(tunnel.stop())  # type: ignore[attr-defined]
            except Exception:
                pass
    return 0
