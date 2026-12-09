"""Pluggable Speech-to-Text (STT) and Text-to-Speech (TTS) running on the host machine.

Offloading STT & TTS from the Rabbit R1's MediaTek Helio P35 to the host desktop/server
saves massive CPU and battery on the R1's 1,000 mAh cell.
"""

from __future__ import annotations

import asyncio
import base64
import logging
import os
import platform
import shutil
import tempfile
from pathlib import Path

import httpx

from .config import VoiceConfig
from .vault import SecretVault

logger = logging.getLogger("r1_pilot.voice")


class VoiceEngine:
    def __init__(self, config: VoiceConfig, vault: SecretVault | None = None):
        self.config = config
        self.vault = vault
        self._http: httpx.AsyncClient | None = None
        self._cached_gemini_model: str | None = None

    def _client(self) -> httpx.AsyncClient:
        if self._http is None or self._http.is_closed:
            self._http = httpx.AsyncClient(
                timeout=httpx.Timeout(30.0, connect=6.0),
                limits=httpx.Limits(max_keepalive_connections=6, max_connections=12),
            )
        return self._http

    def _openai_key(self) -> str | None:
        return (
            (self.vault.get_api_key("openai_api_key") if self.vault else None)
            or self.config.openai_api_key
            or os.environ.get("OPENAI_API_KEY")
        )

    def _groq_key(self) -> str | None:
        return (
            (self.vault.get_api_key("groq_api_key") if self.vault else None)
            or self.config.groq_api_key
            or os.environ.get("GROQ_API_KEY")
        )

    def _gemini_key(self) -> str | None:
        return (
            (self.vault.get_api_key("gemini_api_key") if self.vault else None)
            or self.config.gemini_api_key
            or os.environ.get("GEMINI_API_KEY")
            or os.environ.get("GOOGLE_API_KEY")
        )

    def available_stt(self) -> list[str]:
        providers: list[str] = []
        if self._groq_key():
            providers.append("groq")
        if self._openai_key():
            providers.append("openai")
        if self._gemini_key():
            providers.append("gemini")
        if shutil.which("whisper-cli") or shutil.which("whisper"):
            providers.append("whisper_cli")
        return providers

    def available_tts(self) -> list[str]:
        providers: list[str] = []
        if self._openai_key():
            providers.append("openai")
        if platform.system() == "Darwin" and shutil.which("say"):
            providers.append("macos_say")
        if shutil.which("espeak-ng") or shutil.which("espeak"):
            providers.append("espeak")
        return providers

    async def transcribe(self, audio_bytes: bytes, filename: str = "ptt.wav") -> str:
        provider = self.config.stt_provider
        if provider == "auto":
            if self._groq_key():
                provider = "groq"
            elif self._openai_key():
                provider = "openai"
            elif self._gemini_key():
                provider = "gemini"
            elif shutil.which("whisper-cli") or shutil.which("whisper"):
                provider = "whisper_cli"
            else:
                raise RuntimeError(
                    "No STT provider configured. Set GROQ_API_KEY, OPENAI_API_KEY, "
                    "GEMINI_API_KEY, or install whisper-cli locally."
                )

        if provider == "groq":
            return await self._transcribe_openai_compatible(
                audio_bytes=audio_bytes,
                filename=filename,
                url="https://api.groq.com/openai/v1/audio/transcriptions",
                api_key=self._groq_key() or "",
                model=self.config.groq_stt_model,
            )
        if provider == "openai":
            return await self._transcribe_openai_compatible(
                audio_bytes=audio_bytes,
                filename=filename,
                url="https://api.openai.com/v1/audio/transcriptions",
                api_key=self._openai_key() or "",
                model=self.config.stt_model,
            )
        if provider == "gemini":
            return await self._transcribe_gemini(audio_bytes, filename)
        if provider == "whisper_cli":
            return await self._transcribe_whisper_cli(audio_bytes, filename)

        raise RuntimeError(f"Unsupported STT provider: {provider}")

    async def _transcribe_openai_compatible(
        self,
        audio_bytes: bytes,
        filename: str,
        url: str,
        api_key: str,
        model: str,
    ) -> str:
        if not api_key:
            raise RuntimeError(f"Missing API key for STT endpoint {url}")
        client = self._client()
        resp = await client.post(
            url,
            headers={"Authorization": f"Bearer {api_key}"},
            data={"model": model, "response_format": "json"},
            files={"file": (filename, audio_bytes, "audio/wav")},
        )
        if resp.status_code == 404 and model == "gpt-4o-mini-transcribe":
            resp = await client.post(
                url,
                headers={"Authorization": f"Bearer {api_key}"},
                data={"model": "whisper-1", "response_format": "json"},
                files={"file": (filename, audio_bytes, "audio/wav")},
            )
        resp.raise_for_status()
        data = resp.json()
        return str(data.get("text", "")).strip()

    async def _transcribe_gemini(self, audio_bytes: bytes, filename: str) -> str:
        api_key = self._gemini_key()
        if not api_key:
            raise RuntimeError("Missing GEMINI_API_KEY for Gemini STT")
        mime = "audio/wav" if filename.endswith(".wav") else "audio/mp4"
        encoded = base64.b64encode(audio_bytes).decode("ascii")
        body = {
            "contents": [
                {
                    "parts": [
                        {
                            "text": (
                                "Transcribe speech verbatim. Return only the spoken text, "
                                "or empty string if silence."
                            )
                        },
                        {"inline_data": {"mime_type": mime, "data": encoded}},
                    ]
                }
            ],
            "generationConfig": {
                "temperature": 0.0,
                "maxOutputTokens": 256,
                "thinkingConfig": {"thinkingBudget": 0},
            },
        }
        base_models = ["gemini-3.5-flash-lite", "gemini-2.5-flash-lite", "gemini-2.0-flash"]
        if self._cached_gemini_model and self._cached_gemini_model in base_models:
            models = [self._cached_gemini_model] + [m for m in base_models if m != self._cached_gemini_model]
        else:
            models = base_models

        last_err: Exception | None = None
        client = self._client()
        for model in models:
            url = (
                f"https://generativelanguage.googleapis.com/v1beta/models/"
                f"{model}:generateContent?key={api_key}"
            )
            resp = await client.post(url, json=body)
            if resp.status_code == 400 and "thinkingConfig" in resp.text:
                # Older Gemini 2.0 fallback doesn't accept thinkingConfig
                body_no_think = {k: v for k, v in body.items()}
                body_no_think["generationConfig"] = {"temperature": 0.0, "maxOutputTokens": 256}
                resp = await client.post(url, json=body_no_think)
            if resp.status_code == 404:
                last_err = httpx.HTTPStatusError(
                    f"Model {model} not found", request=resp.request, response=resp
                )
                continue
            resp.raise_for_status()
            self._cached_gemini_model = model
            payload = resp.json()
            candidates = payload.get("candidates", [])
            if not candidates:
                return ""
            parts = candidates[0].get("content", {}).get("parts", [])
            return " ".join(p.get("text", "") for p in parts).strip()
        raise last_err or RuntimeError("No Gemini STT model available")

    async def _transcribe_whisper_cli(self, audio_bytes: bytes, filename: str) -> str:
        binary = shutil.which("whisper-cli") or shutil.which("whisper")
        if not binary:
            raise RuntimeError("whisper-cli not found in PATH")
        with tempfile.TemporaryDirectory(prefix="r1pilot-stt-") as tmp:
            in_path = Path(tmp) / filename
            in_path.write_bytes(audio_bytes)
            proc = await asyncio.create_subprocess_exec(
                binary,
                str(in_path),
                "--output-txt",
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
                cwd=tmp,
            )
            stdout, stderr = await proc.communicate()
            txt_path = in_path.with_suffix(".txt")
            if txt_path.exists():
                return txt_path.read_text(encoding="utf-8").strip()
            if proc.returncode != 0:
                raise RuntimeError(f"whisper failed: {stderr.decode(errors='ignore')}")
            return stdout.decode(errors="ignore").strip()

    async def synthesize(self, text: str) -> tuple[bytes, str] | None:
        """Synthesize concise spoken feedback for the R1 speaker.

        Returns `(audio_bytes, mime_type)` or None if TTS is disabled/unavailable.
        """
        cleaned = self._prepare_for_speech(text)
        if not cleaned:
            return None

        provider = self.config.tts_provider
        if provider == "none":
            return None
        if provider == "auto":
            if self._openai_key():
                provider = "openai"
            elif platform.system() == "Darwin" and shutil.which("say"):
                provider = "macos_say"
            elif shutil.which("espeak-ng") or shutil.which("espeak"):
                provider = "espeak"
            else:
                return None

        try:
            if provider == "openai":
                return await self._tts_openai(cleaned)
            if provider == "macos_say":
                return await self._tts_macos_say(cleaned)
            if provider == "espeak":
                return await self._tts_espeak(cleaned)
        except Exception as exc:
            logger.warning("TTS synthesis failed (%s): %s", provider, exc)
        return None

    def _prepare_for_speech(self, text: str) -> str:
        # Strip code blocks so the R1 speaker reads concise spoken summaries.
        lines: list[str] = []
        in_code = False
        for line in text.splitlines():
            stripped = line.strip()
            if stripped.startswith("```"):
                in_code = not in_code
                continue
            if not in_code and stripped:
                lines.append(stripped.replace("`", "").replace("*", ""))
        joined = " ".join(lines).strip()
        if len(joined) > self.config.tts_max_chars:
            joined = joined[: self.config.tts_max_chars].rsplit(" ", 1)[0] + "."
        return joined

    async def _tts_openai(self, text: str) -> tuple[bytes, str]:
        api_key = self._openai_key()
        if not api_key:
            raise RuntimeError("Missing OPENAI_API_KEY")
        async with httpx.AsyncClient(timeout=30.0) as client:
            resp = await client.post(
                "https://api.openai.com/v1/audio/speech",
                headers={"Authorization": f"Bearer {api_key}"},
                json={
                    "model": "gpt-4o-mini-tts",
                    "voice": self.config.tts_voice,
                    "input": text,
                    "response_format": "mp3",
                },
            )
            resp.raise_for_status()
            return resp.content, "audio/mpeg"

    async def _tts_macos_say(self, text: str) -> tuple[bytes, str]:
        with tempfile.TemporaryDirectory(prefix="r1pilot-tts-") as tmp:
            aiff_path = Path(tmp) / "reply.aiff"
            m4a_path = Path(tmp) / "reply.m4a"
            proc = await asyncio.create_subprocess_exec(
                "say",
                "-v",
                self.config.macos_voice,
                "-o",
                str(aiff_path),
                text,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
            await proc.communicate()
            if proc.returncode != 0 or not aiff_path.exists():
                raise RuntimeError("macOS say command failed")

            if shutil.which("afconvert"):
                conv = await asyncio.create_subprocess_exec(
                    "afconvert",
                    "-f",
                    "m4af",
                    "-d",
                    "aac@48000",
                    "-c",
                    "1",
                    "-b",
                    "64000",
                    str(aiff_path),
                    str(m4a_path),
                    stdout=asyncio.subprocess.PIPE,
                    stderr=asyncio.subprocess.PIPE,
                )
                await conv.communicate()
                if conv.returncode == 0 and m4a_path.exists():
                    return m4a_path.read_bytes(), "audio/mp4"
            return aiff_path.read_bytes(), "audio/aiff"

    async def _tts_espeak(self, text: str) -> tuple[bytes, str]:
        binary = shutil.which("espeak-ng") or shutil.which("espeak")
        if not binary:
            raise RuntimeError("espeak not found")
        with tempfile.TemporaryDirectory(prefix="r1pilot-tts-") as tmp:
            wav_path = Path(tmp) / "reply.wav"
            proc = await asyncio.create_subprocess_exec(
                binary,
                "-w",
                str(wav_path),
                text,
                stdout=asyncio.subprocess.PIPE,
                stderr=asyncio.subprocess.PIPE,
            )
            await proc.communicate()
            if proc.returncode != 0 or not wav_path.exists():
                raise RuntimeError("espeak failed")
            return wav_path.read_bytes(), "audio/wav"
