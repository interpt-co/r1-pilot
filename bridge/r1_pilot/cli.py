"""Command-line interface for R1 Pilot Agent Bridge (macOS & Linux)."""

from __future__ import annotations

import argparse
import asyncio
import json
import sys

import uvicorn

from . import __version__
from .adapters.registry import AgentRegistry
from .config import load_or_create_config, save_config
from .server import create_app
from .tunnel import (
    build_pairing_payload,
    detect_lan_ip,
    detect_tailscale_ip,
    render_terminal_qr,
    start_cloudflare_quick_tunnel,
)
from .vault import SUPPORTED_KEY_NAMES, SecretVault
from .voice import VoiceEngine


def cmd_start(args: argparse.Namespace) -> int:
    cfg, cfg_path = load_or_create_config()
    vault = SecretVault()
    if args.host:
        cfg.host = args.host
    if args.port:
        cfg.port = args.port
    if args.public_url:
        cfg.public_url = args.public_url

    tunnel = None
    active_tunnel_url = None
    if args.tunnel == "cloudflare":
        print("Starting Cloudflare Quick Tunnel for 4G LTE SIM remote access...")
        tunnel = asyncio.run(start_cloudflare_quick_tunnel(cfg.port))
        active_tunnel_url = tunnel.public_url
        print(f"Tunnel ready: {active_tunnel_url}")

    payload = build_pairing_payload(cfg, active_tunnel_url=active_tunnel_url)
    print(f"\nR1 Pilot Bridge v{__version__}")
    print(f"Config:    {cfg_path}")
    print(f"Listening: http://{cfg.host}:{cfg.port}")
    print(f"Primary:   {payload.url}")
    if payload.fallback_url:
        print(f"LAN:       {payload.fallback_url}")
    print(f"Setup UI:  http://127.0.0.1:{cfg.port}/setup  (API keys + 60s encrypted QR)")
    print(f"Simulator: http://127.0.0.1:{cfg.port}/simulator")

    app = create_app(cfg, active_tunnel_url=active_tunnel_url, vault=vault)
    try:
        uvicorn.run(app, host=cfg.host, port=cfg.port, log_level=args.log_level)
    finally:
        if tunnel is not None:
            asyncio.run(tunnel.stop())
    return 0


def cmd_pair(args: argparse.Namespace) -> int:
    cfg, _ = load_or_create_config()
    if args.public_url:
        cfg.public_url = args.public_url
        save_config(cfg)
    payload = build_pairing_payload(cfg)
    print(f"\nPairing URL: {payload.url}")
    if payload.fallback_url:
        print(f"LAN URL:     {payload.fallback_url}")
    print(f"Tip: For single-use 60s encrypted QR pairing, open http://127.0.0.1:{cfg.port}/setup\n")
    print(render_terminal_qr(payload))
    if args.json:
        print(payload.model_dump_json(indent=2))
    return 0


def cmd_doctor(_args: argparse.Namespace) -> int:
    cfg, cfg_path = load_or_create_config()
    vault = SecretVault()
    registry = AgentRegistry(cfg)
    voice = VoiceEngine(cfg.voice, vault=vault)
    adapters = asyncio.run(registry.adapter_status())
    agents = asyncio.run(registry.list_agents())

    print(f"R1 Pilot Doctor (v{__version__})")
    print(f"  Config file:  {cfg_path}")
    print(f"  Vault file:   {vault.vault_path}")
    print(f"  LAN IP:       {detect_lan_ip()}")
    print(f"  Tailscale IP: {detect_tailscale_ip() or 'not detected'}")
    print(f"  STT ready:    {', '.join(voice.available_stt()) or 'none (configure keys at http://127.0.0.1:8765/setup)'}")
    print(f"  TTS ready:    {', '.join(voice.available_tts()) or 'none'}")
    print("  Vault Keys:")
    for k, info in vault.masked_key_status().items():
        st = f"{info['masked']} ({info['source']})" if info["configured"] else "not set"
        print(f"    - {k}: {st}")
    print("  Adapters:")
    for name, ok in adapters.items():
        mark = "OK" if ok else "not detected"
        print(f"    - {name}: {mark}")
    print(f"  Discovered agents: {len(agents)}")
    for agent in agents[:8]:
        print(f"    • [{agent.provider.value}] {agent.name} ({agent.status.value})")
    return 0


def cmd_keys(args: argparse.Namespace) -> int:
    vault = SecretVault()
    if args.set:
        updates = {}
        for pair in args.set:
            if "=" not in pair:
                print(f"Invalid format '{pair}', expected key_name=value", file=sys.stderr)
                return 2
            k, v = pair.split("=", 1)
            if k not in SUPPORTED_KEY_NAMES:
                print(f"Unknown key '{k}'. Supported: {', '.join(SUPPORTED_KEY_NAMES)}", file=sys.stderr)
                return 2
            updates[k] = v
        vault.set_api_keys(updates)
        print("Saved to encrypted vault.")
    for k, info in vault.masked_key_status().items():
        st = f"{info['masked']} ({info['source']})" if info["configured"] else "not set"
        print(f"  {k:20} {st}")
    return 0


def cmd_agents(args: argparse.Namespace) -> int:
    cfg, _ = load_or_create_config()
    registry = AgentRegistry(cfg)
    agents = asyncio.run(registry.list_agents())
    if args.json:
        print(json.dumps([a.model_dump() for a in agents], indent=2))
        return 0
    for agent in agents:
        print(f"{agent.id:36}  {agent.status.value:14}  {agent.name}")
    return 0


def cmd_app(args: argparse.Namespace) -> int:
    from .desktop_app import launch_desktop_app

    return launch_desktop_app(port=args.port, enable_tunnel=args.tunnel == "cloudflare")


def cmd_sidecar_relay(_args: argparse.Namespace) -> int:
    from .sidecar import run_sidecar_relay

    return asyncio.run(run_sidecar_relay())


def cmd_install_sidecar(_args: argparse.Namespace) -> int:
    from .sidecar import install_antigravity_sidecar

    path = install_antigravity_sidecar()
    print(f"Installed & enabled Antigravity sidecar: {path}")
    return 0


def cmd_webcam(args: argparse.Namespace) -> int:
    import httpx

    cfg, _ = load_or_create_config()
    base = f"http://127.0.0.1:{cfg.port}"
    try:
        if args.action == "snap":
            resp = httpx.post(f"{base}/api/webcam/snap", timeout=8.0)
        else:
            resp = httpx.get(f"{base}/api/webcam/status", timeout=4.0)
        if resp.status_code >= 400:
            print(resp.text, file=sys.stderr)
            return 1
        data = resp.json()
        if args.json:
            print(json.dumps(data, indent=2))
        elif args.action == "snap":
            print(data.get("path", ""))
        else:
            state = "LIVE" if data.get("active") else "OFFLINE"
            print(f"R1 Webcam: {state} (frames={data.get('frame_count', 0)}, age_ms={data.get('age_ms')})")
            if data.get("has_frame"):
                print(f"Latest JPEG: {data.get('path')}")
        return 0
    except Exception as exc:
        print(f"Could not reach local R1 Pilot bridge at {base}: {exc}", file=sys.stderr)
        return 1


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="r1-pilot",
        description="Rabbit R1 remote control bridge for Claude Code, Antigravity, and custom agents.",
    )
    parser.add_argument("--version", action="version", version=f"%(prog)s {__version__}")
    sub = parser.add_subparsers(dest="command", required=True)

    p_start = sub.add_parser("start", help="Start the R1 Pilot agent bridge server")
    p_start.add_argument("--host", default=None, help="Bind host (default from config: 0.0.0.0)")
    p_start.add_argument("--port", type=int, default=None, help="Bind port (default: 8765)")
    p_start.add_argument("--public-url", default=None, help="Explicit HTTPS/Tailscale URL for SIM access")
    p_start.add_argument(
        "--tunnel",
        choices=["none", "cloudflare"],
        default="none",
        help="Auto-start a remote tunnel for 4G LTE SIM connectivity",
    )
    p_start.add_argument("--no-qr", action="store_true", help="Do not print pairing QR on startup")
    p_start.add_argument("--log-level", default="info")
    p_start.set_defaults(func=cmd_start)

    p_pair = sub.add_parser("pair", help="Print pairing QR code for Rabbit R1")
    p_pair.add_argument("--public-url", default=None, help="Save a permanent public URL to config")
    p_pair.add_argument("--json", action="store_true", help="Also print raw JSON pairing payload")
    p_pair.set_defaults(func=cmd_pair)

    p_doc = sub.add_parser("doctor", help="Check agent adapters, voice engines, and network status")
    p_doc.set_defaults(func=cmd_doctor)

    p_agents = sub.add_parser("agents", help="List all discovered coding agents")
    p_agents.add_argument("--json", action="store_true")
    p_agents.set_defaults(func=cmd_agents)

    p_keys = sub.add_parser("keys", help="View or set encrypted API keys (grok/groq/openai/anthropic/gemini)")
    p_keys.add_argument(
        "--set",
        nargs="+",
        metavar="KEY=VALUE",
        help="Set one or more keys (e.g. groq_api_key=gsk_... grok_api_key=xai-...)",
    )
    p_keys.set_defaults(func=cmd_keys)

    p_app = sub.add_parser("app", help="Launch the R1 Pilot desktop management window (macOS & Linux)")
    p_app.add_argument("--port", type=int, default=None, help="Bind port (default: 8765)")
    p_app.add_argument("--tunnel", choices=["none", "cloudflare"], default="none")
    p_app.set_defaults(func=cmd_app)

    p_relay = sub.add_parser("sidecar-relay", help="Run the Antigravity sidecar relay (managed by Antigravity)")
    p_relay.set_defaults(func=cmd_sidecar_relay)

    p_inst_sc = sub.add_parser("install-sidecar", help="Install & enable the official Antigravity sidecar")
    p_inst_sc.set_defaults(func=cmd_install_sidecar)

    p_cam = sub.add_parser("webcam", help="Check R1 live webcam status or pull a fresh JPEG frame for an agent")
    p_cam.add_argument("action", choices=["status", "snap"], nargs="?", default="snap")
    p_cam.add_argument("--json", action="store_true")
    p_cam.set_defaults(func=cmd_webcam)

    return parser


def main(argv: list[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return int(args.func(args))


if __name__ == "__main__":
    sys.exit(main())
