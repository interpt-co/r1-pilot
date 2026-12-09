"""FastAPI + WebSocket server for R1 Pilot Agent Bridge."""

from __future__ import annotations

import asyncio
import io
import json
import logging
import secrets
import uuid
from collections import OrderedDict
from pathlib import Path
from typing import Any

import qrcode
import qrcode.image.svg
from fastapi import (
    Depends,
    FastAPI,
    File,
    Form,
    Header,
    HTTPException,
    Query,
    Request,
    UploadFile,
    WebSocket,
    WebSocketDisconnect,
)
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import FileResponse, HTMLResponse, Response
from pydantic import BaseModel

from . import __version__
from .adapters.registry import AgentRegistry
from .config import BridgeConfig, PeerBridgeConfig, save_config
from .media_store import media_registry
from .protocol import (
    AgentMessage,
    AgentStatus,
    AgentSummary,
    ApprovalDecision,
    BridgeEvent,
    CreateAgentRequest,
    PromptRequest,
    PromptResponse,
)
from .tunnel import (
    CloudflareTunnel,
    build_pairing_payload,
    resolve_pairing_urls,
    start_cloudflare_quick_tunnel,
)
from .vault import SecretVault
from .voice import VoiceEngine
from .webcam import WebcamHub

logger = logging.getLogger("r1_pilot.server")

STATIC_DIR = Path(__file__).parent / "static"


class AudioCache:
    """Small in-memory LRU cache for TTS reply audio blobs."""

    def __init__(self, max_items: int = 32):
        self._max = max_items
        self._store: OrderedDict[str, tuple[bytes, str]] = OrderedDict()

    def put(self, data: bytes, mime: str) -> str:
        audio_id = uuid.uuid4().hex[:12]
        self._store[audio_id] = (data, mime)
        self._store.move_to_end(audio_id)
        while len(self._store) > self._max:
            self._store.popitem(last=False)
        return audio_id

    def get(self, audio_id: str) -> tuple[bytes, str] | None:
        item = self._store.get(audio_id)
        if item:
            self._store.move_to_end(audio_id)
        return item


class CreateApprovalBody(BaseModel):
    agent_id: str
    title: str
    detail: str
    timeout: float = 120.0


class UpdateKeysBody(BaseModel):
    grok_api_key: str | None = None
    groq_api_key: str | None = None
    openai_api_key: str | None = None
    anthropic_api_key: str | None = None
    gemini_api_key: str | None = None


class CreatePairingBody(BaseModel):
    include_provider_keys: bool = False
    device_label: str = "Rabbit R1"
    ttl_seconds: int = 60


class ClaimPairingBody(BaseModel):
    pair_id: str
    device_name: str = "Rabbit R1"
    proof: str


class AddPeerBridgeBody(BaseModel):
    name: str
    url: str
    token: str


class WebcamModeBody(BaseModel):
    active: bool
    agent_id: str | None = None
    notify_agent: bool = True


def _render_qr_svg(data_str: str) -> str:
    qr = qrcode.QRCode(
        version=None,
        error_correction=qrcode.constants.ERROR_CORRECT_L,
        box_size=10,
        border=4,
    )
    qr.add_data(data_str)
    qr.make(fit=True)
    img = qr.make_image(image_factory=qrcode.image.svg.SvgPathImage)
    buf = io.BytesIO()
    img.save(buf)
    return buf.getvalue().decode("utf-8")


def create_app(
    config: BridgeConfig,
    active_tunnel_url: str | None = None,
    vault: SecretVault | None = None,
) -> FastAPI:
    app = FastAPI(title="R1 Pilot Agent Bridge", version=__version__)
    allowed_local_origins = [
        f"http://127.0.0.1:{config.port}",
        f"http://localhost:{config.port}",
    ]
    app.add_middleware(
        CORSMiddleware,
        allow_origins=allowed_local_origins,
        allow_methods=["GET", "POST", "DELETE", "OPTIONS"],
        allow_headers=["Authorization", "Content-Type"],
    )

    secret_vault = vault or SecretVault()
    registry = AgentRegistry(config)
    voice = VoiceEngine(config.voice, vault=secret_vault)
    audio_cache = AudioCache()
    webcam = WebcamHub()

    app.state.config = config
    app.state.vault = secret_vault
    app.state.registry = registry
    app.state.voice = voice
    app.state.webcam = webcam
    app.state.active_tunnel_url = active_tunnel_url
    app.state.managed_tunnel = None

    def _is_valid_token(provided: str | None) -> bool:
        if not provided:
            return False
        if secret_vault.verify_device_token(provided) is not None:
            return True
        return secrets.compare_digest(provided, config.auth_token)

    def verify_auth(
        authorization: str | None = Header(default=None),
        token: str | None = Query(default=None),
    ) -> None:
        provided = token
        if authorization and authorization.lower().startswith("bearer "):
            provided = authorization[7:].strip()
        if not _is_valid_token(provided):
            raise HTTPException(status_code=401, detail="Invalid or missing bearer token")

    def require_localhost(request: Request) -> None:
        """Strictly restrict key-management and QR-generation endpoints to loopback only.

        Defends against remote tunnel access, browser CSRF, and DNS rebinding.
        """
        if request.headers.get("cf-connecting-ip") or request.headers.get("x-forwarded-for"):
            raise HTTPException(status_code=403, detail="Setup UI is restricted to local desktop access only")
        client_host = request.client.host if request.client else ""
        if client_host not in ("127.0.0.1", "::1", "localhost", "testclient"):
            raise HTTPException(status_code=403, detail="Setup UI is restricted to localhost (127.0.0.1)")
        host_hdr = (request.headers.get("host") or "").split(":")[0].lower()
        if host_hdr and host_hdr not in ("127.0.0.1", "localhost", "[::1]", "testserver"):
            raise HTTPException(status_code=403, detail="Invalid Host header for local setup endpoint")
        origin = request.headers.get("origin")
        if origin and origin not in allowed_local_origins:
            raise HTTPException(status_code=403, detail="Cross-origin access to local setup endpoint blocked")

    @app.get("/api/health")
    async def health() -> dict[str, Any]:
        return {
            "ok": True,
            "version": __version__,
            "device_name": config.device_name,
            "adapters": await registry.adapter_status(),
            "stt": voice.available_stt(),
            "tts": voice.available_tts(),
            "pending_approvals": len(registry.list_approvals()),
        }

    # --- Localhost-Only Secure Setup & Key Vault Endpoints ---

    @app.get("/setup", response_class=HTMLResponse)
    async def setup_ui(_: None = Depends(require_localhost)) -> HTMLResponse:
        html_path = STATIC_DIR / "setup.html"
        if not html_path.exists():
            raise HTTPException(status_code=404, detail="Setup UI missing")
        return HTMLResponse(content=html_path.read_text(encoding="utf-8"))

    @app.get("/api/setup/state")
    async def setup_state(_: None = Depends(require_localhost)) -> dict[str, Any]:
        primary, fallback = resolve_pairing_urls(config, active_tunnel_url=app.state.active_tunnel_url)
        return {
            "device_name": config.device_name,
            "primary_url": primary,
            "fallback_url": fallback,
            "tunnel_active": bool(app.state.active_tunnel_url),
            "tunnel_url": app.state.active_tunnel_url,
            "keys": secret_vault.masked_key_status(),
            "devices": secret_vault.list_devices(),
            "peers": [
                {"id": p.id, "name": p.name, "url": p.url}
                for p in registry.peer_adapter.list_peers()
            ],
            "agents": [a.model_dump() for a in await registry.list_agents()],
            "stt": voice.available_stt(),
            "tts": voice.available_tts(),
            "adapters": await registry.adapter_status(),
            "webcam": webcam.status(),
        }

    @app.post("/api/setup/tunnel/start")
    async def setup_start_tunnel(_: None = Depends(require_localhost)) -> dict[str, Any]:
        if app.state.active_tunnel_url:
            return {"active": True, "url": app.state.active_tunnel_url}
        try:
            tunnel: CloudflareTunnel = await start_cloudflare_quick_tunnel(config.port)
            app.state.managed_tunnel = tunnel
            app.state.active_tunnel_url = tunnel.public_url
            return {"active": True, "url": tunnel.public_url}
        except Exception as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.post("/api/setup/tunnel/stop")
    async def setup_stop_tunnel(_: None = Depends(require_localhost)) -> dict[str, Any]:
        tunnel = getattr(app.state, "managed_tunnel", None)
        if tunnel is not None:
            await tunnel.stop()
            app.state.managed_tunnel = None
        app.state.active_tunnel_url = None
        return {"active": False, "url": None}

    @app.post("/api/setup/peers")
    async def setup_add_peer(
        body: AddPeerBridgeBody,
        _: None = Depends(require_localhost),
    ) -> dict[str, Any]:
        probe = await registry.peer_adapter.probe_peer(body.url, body.token)
        peer_id = f"peer-{uuid.uuid4().hex[:6]}"
        peer = PeerBridgeConfig(
            id=peer_id,
            name=body.name.strip() or "Linux",
            url=body.url.strip().rstrip("/"),
            token=body.token.strip(),
        )
        config.peer_bridges.append(peer)
        registry.peer_adapter.set_peers(config.peer_bridges)
        save_config(config)
        return {
            "ok": True,
            "probe": probe,
            "peers": [{"id": p.id, "name": p.name, "url": p.url} for p in config.peer_bridges],
        }

    @app.delete("/api/setup/peers/{peer_id}")
    async def setup_delete_peer(
        peer_id: str,
        _: None = Depends(require_localhost),
    ) -> dict[str, Any]:
        config.peer_bridges = [p for p in config.peer_bridges if p.id != peer_id]
        registry.peer_adapter.set_peers(config.peer_bridges)
        save_config(config)
        return {
            "ok": True,
            "peers": [{"id": p.id, "name": p.name, "url": p.url} for p in config.peer_bridges],
        }

    @app.post("/api/setup/keys")
    async def setup_save_keys(
        body: UpdateKeysBody,
        _: None = Depends(require_localhost),
    ) -> dict[str, Any]:
        secret_vault.set_api_keys(body.model_dump())
        return {
            "ok": True,
            "keys": secret_vault.masked_key_status(),
            "stt": voice.available_stt(),
            "tts": voice.available_tts(),
        }

    @app.post("/api/setup/pair")
    async def setup_create_pairing(
        body: CreatePairingBody,
        _: None = Depends(require_localhost),
    ) -> dict[str, Any]:
        primary, fallback = resolve_pairing_urls(config, active_tunnel_url=app.state.active_tunnel_url)
        ttl = max(20, min(180, body.ttl_seconds))
        session = secret_vault.create_pairing_session(
            primary_url=primary,
            fallback_url=fallback,
            bridge_name=config.device_name,
            include_provider_keys=body.include_provider_keys,
            ttl_seconds=ttl,
            device_label=body.device_label,
        )
        qr_json = json.dumps(session["qr_payload"], separators=(",", ":"))
        return {
            **session,
            "qr_svg": _render_qr_svg(qr_json),
        }

    @app.post("/api/setup/devices/{device_id}/revoke")
    async def setup_revoke_device(
        device_id: str,
        _: None = Depends(require_localhost),
    ) -> dict[str, Any]:
        if not secret_vault.revoke_device(device_id):
            raise HTTPException(status_code=404, detail="Device not found")
        return {"revoked": True, "devices": secret_vault.list_devices()}

    # --- Public Cryptographic Pairing Claim (Single-Use 60s Handshake) ---

    @app.post("/api/pair/claim")
    async def claim_pairing(body: ClaimPairingBody) -> dict[str, Any]:
        try:
            return secret_vault.claim_pairing_session(
                pair_id=body.pair_id,
                device_name=body.device_name,
                proof_b64u=body.proof,
                bridge_name=config.device_name,
            )
        except ValueError as exc:
            raise HTTPException(status_code=403, detail=str(exc)) from exc

    @app.get("/api/pairing")
    async def pairing_info(_: None = Depends(verify_auth)) -> dict[str, Any]:
        payload = build_pairing_payload(config, active_tunnel_url=app.state.active_tunnel_url)
        return payload.model_dump()

    @app.get("/api/agents", response_model=list[AgentSummary])
    async def list_agents(_: None = Depends(verify_auth)) -> list[AgentSummary]:
        return await registry.list_agents()

    @app.post("/api/agents", response_model=AgentSummary)
    async def create_agent(
        req: CreateAgentRequest,
        _: None = Depends(verify_auth),
    ) -> AgentSummary:
        try:
            return await registry.create_agent(req)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except Exception as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc

    @app.get("/api/agents/{agent_id:path}/messages", response_model=list[AgentMessage])
    async def get_messages(
        agent_id: str,
        limit: int = Query(default=25, ge=1, le=100),
        _: None = Depends(verify_auth),
    ) -> list[AgentMessage]:
        try:
            return await registry.get_messages(agent_id, limit=limit)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.post("/api/agents/{agent_id:path}/prompt", response_model=PromptResponse)
    async def send_prompt(
        agent_id: str,
        req: PromptRequest,
        _: None = Depends(verify_auth),
    ) -> PromptResponse:
        if not req.text.strip() and not req.image_base64:
            raise HTTPException(status_code=400, detail="Provide text or image_base64")
        image_path = None
        if req.image_base64:
            try:
                image_path = registry.save_image_base64(req.image_base64, req.image_mime)
            except Exception as exc:
                raise HTTPException(status_code=400, detail=f"Invalid image_base64: {exc}") from exc

        try:
            reply = await registry.send_prompt(agent_id, req.text, image_path=image_path)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except Exception as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc

        audio_url: str | None = None
        if req.speak_reply:
            tts = await voice.synthesize(reply)
            if tts:
                audio_id = audio_cache.put(*tts)
                audio_url = f"/api/audio/{audio_id}"

        return PromptResponse(
            agent_id=registry.resolved_agent_id(agent_id),
            user_text=req.text or "[Camera snapshot]",
            reply_text=reply,
            status=AgentStatus.IDLE,
            audio_url=audio_url,
        )

    @app.post("/api/agents/{agent_id:path}/voice", response_model=PromptResponse)
    async def send_voice(
        agent_id: str,
        audio: UploadFile = File(...),
        image: UploadFile | None = File(default=None),
        speak_reply: bool = Form(default=True),
        _: None = Depends(verify_auth),
    ) -> PromptResponse:
        audio_bytes = await audio.read()
        if not audio_bytes:
            raise HTTPException(status_code=400, detail="Empty audio upload")

        try:
            transcript = await voice.transcribe(audio_bytes, filename=audio.filename or "ptt.wav")
        except Exception as exc:
            logger.error("STT failed: %s", exc)
            raise HTTPException(status_code=503, detail=f"STT failed: {exc}") from exc

        if not transcript and image is None:
            raise HTTPException(status_code=400, detail="Could not transcribe any speech")

        image_path = None
        if image is not None:
            raw_img = await image.read()
            if raw_img:
                ext = ".png" if (image.content_type or "").endswith("png") else ".jpg"
                image_path = registry._upload_dir / f"r1-cam-{uuid.uuid4().hex[:10]}{ext}"
                image_path.write_bytes(raw_img)

        # Snapshot current assistant message count before sending so async TTS can detect the new reply
        prev_assistant_count = 0
        if speak_reply and agent_id.startswith("ag:"):
            try:
                prev_msgs = await registry.get_messages(agent_id, limit=50)
                prev_assistant_count = sum(1 for m in prev_msgs if m.role.value == "assistant" and m.text)
            except Exception:
                prev_assistant_count = 0

        try:
            reply = await registry.send_prompt(agent_id, transcript, image_path=image_path)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except Exception as exc:
            raise HTTPException(status_code=500, detail=str(exc)) from exc

        audio_url: str | None = None
        if speak_reply and reply:
            tts = await voice.synthesize(reply)
            if tts:
                audio_id = audio_cache.put(*tts)
                audio_url = f"/api/audio/{audio_id}"
        elif speak_reply and not reply and agent_id.startswith("ag:"):
            # Non-blocking instant return! Synthesize & push TTS over WebSocket when Antigravity finishes.
            async def _watch_and_speak() -> None:
                for _ in range(45):
                    await asyncio.sleep(1.5)
                    try:
                        msgs = await registry.get_messages(agent_id, limit=50)
                        asst = [m for m in msgs if m.role.value == "assistant" and m.text and not m.is_running]
                        if len(asst) > prev_assistant_count:
                            tts_res = await voice.synthesize(asst[-1].text)
                            if tts_res:
                                aid = audio_cache.put(*tts_res)
                                registry.broadcast(
                                    BridgeEvent(
                                        type="tts_ready",
                                        payload={
                                            "agent_id": agent_id,
                                            "audio_url": f"/api/audio/{aid}",
                                        },
                                    )
                                )
                            return
                    except Exception:
                        return

            asyncio.create_task(_watch_and_speak())

        return PromptResponse(
            agent_id=registry.resolved_agent_id(agent_id),
            user_text=transcript,
            reply_text=reply,
            status=AgentStatus.RUNNING if not reply else AgentStatus.IDLE,
            audio_url=audio_url,
        )

    @app.post("/api/agents/{agent_id:path}/cancel")
    async def cancel_agent(
        agent_id: str,
        _: None = Depends(verify_auth),
    ) -> dict[str, bool]:
        try:
            cancelled = await registry.cancel(agent_id)
            return {"cancelled": cancelled}
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc

    @app.post("/api/approvals")
    async def request_approval(
        body: CreateApprovalBody,
        _: None = Depends(verify_auth),
    ) -> dict[str, Any]:
        """Called by Claude Code hooks or external agents to ask the R1 user Approve/Deny."""
        try:
            approved, note = await registry.request_approval(
                agent_id=body.agent_id,
                title=body.title,
                detail=body.detail,
                timeout=body.timeout,
            )
            return {"approved": approved, "note": note}
        except asyncio.TimeoutError as exc:
            raise HTTPException(status_code=408, detail="Approval timed out on Rabbit R1") from exc

    @app.post("/api/approvals/{approval_id}")
    async def resolve_approval(
        approval_id: str,
        decision: ApprovalDecision,
        _: None = Depends(verify_auth),
    ) -> dict[str, bool]:
        resolved = await registry.resolve_approval(
            approval_id=approval_id,
            approved=decision.approved,
            note=decision.note,
        )
        if not resolved:
            raise HTTPException(status_code=404, detail="Approval not found or already resolved")
        return {"resolved": True}

    @app.get("/api/audio/{audio_id}")
    async def get_audio(
        audio_id: str,
        _: None = Depends(verify_auth),
    ) -> Response:
        item = audio_cache.get(audio_id)
        if not item:
            raise HTTPException(status_code=404, detail="Audio clip expired or not found")
        data, mime = item
        return Response(content=data, media_type=mime)

    @app.get("/api/media/{media_id}")
    async def get_media(
        media_id: str,
        thumb: bool = Query(default=False),
        _: None = Depends(verify_auth),
    ) -> Response:
        resolved = media_registry.resolve(media_id)
        if not resolved:
            raise HTTPException(status_code=404, detail="Media item not found")
        file_path, mime = resolved
        if thumb and mime.startswith("image/"):
            # Lightweight thumbnail via macOS sips (zero extra deps) to save LTE bandwidth & R1 RAM
            import shutil
            import tempfile

            if shutil.which("sips"):
                thumb_dir = Path(tempfile.gettempdir()) / "r1-pilot-thumbs"
                thumb_dir.mkdir(parents=True, exist_ok=True)
                thumb_path = thumb_dir / f"{media_id}.jpg"
                if not thumb_path.exists():
                    proc = await asyncio.create_subprocess_exec(
                        "sips",
                        "-Z",
                        "480",
                        "-s",
                        "format",
                        "jpeg",
                        "-s",
                        "formatOptions",
                        "72",
                        str(file_path),
                        "--out",
                        str(thumb_path),
                        stdout=asyncio.subprocess.DEVNULL,
                        stderr=asyncio.subprocess.DEVNULL,
                    )
                    await proc.wait()
                if thumb_path.exists():
                    return FileResponse(thumb_path, media_type="image/jpeg")
        return FileResponse(file_path, media_type=mime, filename=file_path.name)

    @app.get("/api/peer/{peer_id}/media/{media_id}")
    async def get_peer_media(
        peer_id: str,
        media_id: str,
        thumb: bool = Query(default=False),
        _: None = Depends(verify_auth),
    ) -> Response:
        try:
            data, mime = await registry.peer_adapter.proxy_media(peer_id, media_id, thumb=thumb)
            return Response(content=data, media_type=mime)
        except KeyError as exc:
            raise HTTPException(status_code=404, detail=str(exc)) from exc
        except Exception as exc:
            raise HTTPException(status_code=502, detail=f"Peer media error: {exc}") from exc

    # --- Rabbit R1 Live Webcam Mode (pull frames from R1 for real-time agent debugging) ---

    async def verify_localhost_or_auth(
        request: Request,
        authorization: str | None = Header(default=None),
        token: str | None = Query(default=None),
    ) -> None:
        host = request.client.host if request.client else ""
        forwarded = request.headers.get("cf-connecting-ip") or request.headers.get("x-forwarded-for")
        if host in ("127.0.0.1", "::1", "localhost") and not forwarded:
            return
        verify_auth(authorization=authorization, token=token)

    @app.post("/api/webcam/mode")
    async def set_webcam_mode(
        body: WebcamModeBody,
        _: None = Depends(verify_auth),
    ) -> dict[str, Any]:
        """Toggle R1 live webcam mode and optionally notify the active agent so it can pull frames on demand."""
        st = webcam.set_stream_active(body.active, agent_id=body.agent_id)
        notified = False
        if body.active and body.notify_agent and body.agent_id:
            notice = (
                "[R1 Webcam Mode ACTIVE] My Rabbit R1 camera is now streaming live. "
                "Whenever you want to inspect what I'm pointing at, run `r1-pilot webcam snap` "
                "and inspect `~/.config/r1-pilot/webcam/latest.jpg`."
            )
            try:
                await registry.send_prompt(body.agent_id, notice)
                notified = True
            except Exception as exc:
                logger.warning("Failed to notify agent %s about webcam mode: %s", body.agent_id, exc)
        st["notified_agent"] = notified
        return st

    @app.post("/api/webcam/frame")
    async def upload_webcam_frame(
        frame: UploadFile = File(...),
        angle: int = Form(default=180),
        width: int = Form(default=640),
        height: int = Form(default=480),
        _: None = Depends(verify_auth),
    ) -> dict[str, Any]:
        jpeg_bytes = await frame.read()
        if not jpeg_bytes:
            raise HTTPException(status_code=400, detail="Empty frame")
        return webcam.push_frame(jpeg_bytes, angle=angle, width=width, height=height)

    @app.get("/api/webcam/status")
    async def webcam_status(_: None = Depends(verify_localhost_or_auth)) -> dict[str, Any]:
        return webcam.status()

    @app.get("/api/webcam/latest.jpg")
    async def webcam_latest_jpg(_: None = Depends(verify_localhost_or_auth)) -> Response:
        data, st = webcam.latest_frame()
        if not data:
            raise HTTPException(
                status_code=404,
                detail="No R1 webcam frame yet. Open CAMERA -> LIVE WEBCAM on your Rabbit R1.",
            )
        return Response(
            content=data,
            media_type="image/jpeg",
            headers={
                "Cache-Control": "no-store",
                "X-R1-Frame-Age-Ms": str(st.get("age_ms") or 0),
                "X-R1-Camera-Angle": str(st.get("angle") or 180),
            },
        )

    @app.post("/api/webcam/snap")
    async def webcam_snap(
        timeout: float = Query(default=3.5, ge=0.5, le=10.0),
        _: None = Depends(verify_localhost_or_auth),
    ) -> dict[str, Any]:
        """Ask the connected Rabbit R1 over WebSocket to capture a fresh frame immediately."""
        registry.broadcast(BridgeEvent(type="webcam_capture", payload={"reason": "agent_snap"}))
        fresh = await webcam.wait_for_fresh_frame(timeout=timeout)
        st = webcam.status()
        st["fresh"] = fresh
        if not st["has_frame"]:
            raise HTTPException(
                status_code=503,
                detail="Rabbit R1 webcam is not streaming. Tap CAMERA -> LIVE WEBCAM on your R1.",
            )
        return st

    @app.websocket("/ws")
    async def websocket_events(ws: WebSocket, token: str | None = Query(default=None)) -> None:
        auth_header = ws.headers.get("authorization")
        provided = token
        if auth_header and auth_header.lower().startswith("bearer "):
            provided = auth_header[7:].strip()
        if not _is_valid_token(provided):
            await ws.close(code=4401)
            return

        await ws.accept()
        registry.start_transcript_watcher()
        queue = registry.subscribe()

        async def sender() -> None:
            while True:
                ev = await queue.get()
                await ws.send_text(ev.model_dump_json())

        send_task = asyncio.create_task(sender())
        try:
            await ws.send_text(
                BridgeEvent(
                    type="connected",
                    payload={"device_name": config.device_name, "version": __version__},
                ).model_dump_json()
            )
            while True:
                msg = await ws.receive_text()
                if msg == "ping":
                    await ws.send_text("pong")
        except WebSocketDisconnect:
            pass
        finally:
            send_task.cancel()
            registry.unsubscribe(queue)

    @app.get("/simulator", response_class=HTMLResponse)
    async def simulator(_: None = Depends(require_localhost)) -> HTMLResponse:
        html_path = STATIC_DIR / "simulator.html"
        if not html_path.exists():
            raise HTTPException(status_code=404, detail="Simulator UI missing")
        html = html_path.read_text(encoding="utf-8")
        payload = build_pairing_payload(config, active_tunnel_url=app.state.active_tunnel_url)
        html = html.replace("__BRIDGE_TOKEN__", config.auth_token)
        html = html.replace("__PAIRING_JSON__", payload.model_dump_json())
        return HTMLResponse(content=html)

    return app
