"""Safe opaque media registry & transcript text/media extractor for R1 Pilot Bridge.

Maps local media files referenced in agent conversations (screenshots, generated images,
audio clips, videos, PDFs, R1 camera uploads) to opaque IDs so the R1 never requests
arbitrary host paths over the network.
"""

from __future__ import annotations

import hashlib
import mimetypes
import re
from pathlib import Path

from .protocol import MediaAttachment

IMAGE_EXTS = {".png", ".jpg", ".jpeg", ".webp", ".gif", ".bmp"}
AUDIO_EXTS = {".wav", ".mp3", ".m4a", ".ogg", ".opus", ".aac", ".flac"}
VIDEO_EXTS = {".mp4", ".mov", ".webm", ".mkv"}
PDF_EXTS = {".pdf"}

ALL_MEDIA_EXTS = IMAGE_EXTS | AUDIO_EXTS | VIDEO_EXTS | PDF_EXTS


def classify_media(path: Path) -> tuple[str, str]:
    ext = path.suffix.lower()
    mime, _ = mimetypes.guess_type(str(path))
    if ext in IMAGE_EXTS:
        return "image", mime or "image/png"
    if ext in AUDIO_EXTS:
        return "audio", mime or "audio/mpeg"
    if ext in VIDEO_EXTS:
        return "video", mime or "video/mp4"
    if ext in PDF_EXTS:
        return "pdf", "application/pdf"
    return "file", mime or "application/octet-stream"


class MediaRegistry:
    """In-memory allowlist mapping opaque IDs -> verified local file Paths."""

    def __init__(self) -> None:
        self._id_to_path: dict[str, Path] = {}

    def register(self, path_str: str | Path) -> MediaAttachment | None:
        try:
            p = Path(path_str).expanduser().resolve()
        except Exception:
            return None
        if not p.exists() or not p.is_file():
            return None
        kind, mime = classify_media(p)
        digest = hashlib.sha256(str(p).encode("utf-8")).hexdigest()[:16]
        media_id = f"m_{digest}"
        self._id_to_path[media_id] = p
        url = f"/api/media/{media_id}"
        return MediaAttachment(
            id=media_id,
            kind=kind,
            name=p.name,
            mime=mime,
            url=url,
            thumb_url=f"{url}?thumb=1" if kind == "image" else None,
        )

    def resolve(self, media_id: str) -> tuple[Path, str] | None:
        p = self._id_to_path.get(media_id)
        if not p or not p.exists() or not p.is_file():
            return None
        _, mime = classify_media(p)
        return p, mime


# Shared process-wide media registry used by adapters and /api/media/{id}.
media_registry = MediaRegistry()


_USER_REQ_RE = re.compile(r"<USER_REQUEST>\s*(.*?)\s*</USER_REQUEST>", re.S | re.I)
_XML_NOISE_RE = re.compile(
    r"<(ADDITIONAL_METADATA|USER_SETTINGS_CHANGE|SYSTEM_MESSAGE|system-reminder|ide_[^>\s]+|command-name)[^>]*>.*?</\1>",
    re.S | re.I,
)
_MD_IMAGE_RE = re.compile(r"!\[[^\]]*\]\(([^)\s]+)\)")
_MD_FILE_LINK_RE = re.compile(r"\[([^\]]+)\]\(file://([^)#\s]+)(?:#[^)\s]*)?\)")
_ATTACHED_PHOTO_RE = re.compile(r"\[(?:Attached )?[Pp]hoto[^:\]]*:\s*([^\]]+)\]")
_ABS_MEDIA_PATH_RE = re.compile(
    r"(?:file://)?(/(?:Users|home|tmp|var|private)[^\s)\"'`<>]+?\.(?:png|jpe?g|webp|gif|mp3|wav|m4a|mp4|mov|webm|pdf))",
    re.I,
)


def clean_user_text(raw: str) -> str:
    """Strip <USER_REQUEST>, <ADDITIONAL_METADATA>, <system-reminder>, etc."""
    if not raw:
        return ""
    m = _USER_REQ_RE.search(raw)
    text = m.group(1) if m else raw
    text = _XML_NOISE_RE.sub("", text)
    text = re.sub(r"</?USER_REQUEST>", "", text, flags=re.I)
    return text.strip()


def clean_display_text_and_extract_media(raw: str, is_user: bool = False) -> tuple[str, list[MediaAttachment]]:
    """Clean prompt/reply text for compact R1 display and extract referenced media files."""
    text = clean_user_text(raw) if is_user else _XML_NOISE_RE.sub("", raw or "").strip()
    seen_ids: set[str] = set()
    attachments: list[MediaAttachment] = []

    def add_path(path_str: str) -> None:
        cleaned = path_str.strip().removeprefix("file://")
        att = media_registry.register(cleaned)
        if att and att.id not in seen_ids:
            seen_ids.add(att.id)
            attachments.append(att)

    for m in _MD_IMAGE_RE.finditer(text):
        add_path(m.group(1))
    for m in _ATTACHED_PHOTO_RE.finditer(text):
        add_path(m.group(1))
    for m in _MD_FILE_LINK_RE.finditer(text):
        target = m.group(2)
        if Path(target).suffix.lower() in ALL_MEDIA_EXTS:
            add_path(target)
    for m in _ABS_MEDIA_PATH_RE.finditer(text):
        add_path(m.group(1))

    # Strip raw attached-photo footer lines (shown visually via media thumbnail instead)
    text = _ATTACHED_PHOTO_RE.sub("", text)
    # Remove markdown image tags if we resolved them as inline thumbnails
    text = _MD_IMAGE_RE.sub("", text)
    # Simplify [notes.md](file:///abs/path/notes.md) -> notes.md for crisp 2.88" readability
    text = _MD_FILE_LINK_RE.sub(lambda m: m.group(1), text)
    # Collapse excessive blank lines
    text = re.sub(r"\n{3,}", "\n\n", text).strip()
    return text, attachments
