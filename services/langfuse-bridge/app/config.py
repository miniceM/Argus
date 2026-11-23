from __future__ import annotations

import os
from dataclasses import dataclass
from urllib.parse import urlsplit


@dataclass(frozen=True)
class Settings:
    base_url: str | None
    public_key: str | None
    secret_key: str | None
    project_id: str | None
    timeout_seconds: float

    @property
    def configured(self) -> bool:
        return bool(self.base_url and self.public_key and self.secret_key)


def _clean(value: str | None) -> str | None:
    if value is None:
        return None
    cleaned = value.strip()
    return cleaned or None


def _valid_origin(value: str | None) -> str | None:
    """只接受 http(s) 纯 origin；带路径、凭据或查询串的配置直接视为无效。"""
    if not value:
        return None
    parts = urlsplit(value)
    if parts.scheme not in ("http", "https") or not parts.hostname:
        return None
    if parts.username or parts.password or parts.query or parts.fragment:
        return None
    if parts.path not in ("", "/"):
        return None
    return f"{parts.scheme}://{parts.netloc}"


def load_settings() -> Settings:
    raw_base = _clean(os.getenv("LANGFUSE_BASE_URL")) or _clean(os.getenv("LANGFUSE_HOST"))
    return Settings(
        base_url=_valid_origin(raw_base),
        public_key=_clean(os.getenv("LANGFUSE_PUBLIC_KEY")),
        secret_key=_clean(os.getenv("LANGFUSE_SECRET_KEY")),
        project_id=_clean(os.getenv("LANGFUSE_PROJECT_ID")),
        timeout_seconds=float(_clean(os.getenv("BRIDGE_UPSTREAM_TIMEOUT_SECONDS")) or 30),
    )
