"""按请求传入的 Langfuse 连接凭据。

决策（2026-11-23）：由 Java 侧解密后随请求传给 Bridge，Bridge 不持久化任何凭据。
因此这里只做"解析 + 校验 + 指纹"，不写库、不落盘、不写日志。
"""

from __future__ import annotations

import hashlib
from dataclasses import dataclass
from urllib.parse import urlsplit

HEADER_BASE_URL = "x-langfuse-base-url"
HEADER_PUBLIC_KEY = "x-langfuse-public-key"
HEADER_SECRET_KEY = "x-langfuse-secret-key"
HEADER_PROJECT_ID = "x-langfuse-project-id"

_HEADERS = (HEADER_BASE_URL, HEADER_PUBLIC_KEY, HEADER_SECRET_KEY)


class CredentialHeaderError(ValueError):
    """请求头里的连接信息不完整或非法。"""


@dataclass(frozen=True)
class RequestCredentials:
    base_url: str
    public_key: str
    secret_key: str
    project_id: str | None = None

    def fingerprint(self) -> str:
        """用于缓存键：只摘要 base_url + public_key，不含 secret。"""
        raw = f"{self.base_url}|{self.public_key}".encode()
        return hashlib.sha256(raw).hexdigest()[:16]


def _origin(value: str) -> str:
    parts = urlsplit(value.strip())
    if parts.scheme not in ("http", "https") or not parts.hostname:
        raise CredentialHeaderError("X-Langfuse-Base-Url 必须是 http(s) 纯 origin")
    if parts.username or parts.password or parts.query or parts.fragment or parts.path not in ("", "/"):
        raise CredentialHeaderError("X-Langfuse-Base-Url 不能包含路径、凭据或查询串")
    return f"{parts.scheme}://{parts.netloc}"


def from_headers(getter) -> RequestCredentials | None:
    """从请求头解析凭据；三个头都缺视为"沿用服务端环境配置"。

    只提供部分头部时明确报错，不猜测、不回退——避免把 A 项目的请求发到 B 项目。
    """
    values = {name: (getter(name) or "").strip() for name in _HEADERS}
    present = [name for name, value in values.items() if value]
    if not present:
        return None
    if len(present) != len(_HEADERS):
        raise CredentialHeaderError("X-Langfuse-Base-Url / Public-Key / Secret-Key 必须同时提供")
    project_id = (getter(HEADER_PROJECT_ID) or "").strip() or None
    return RequestCredentials(
        base_url=_origin(values[HEADER_BASE_URL]),
        public_key=values[HEADER_PUBLIC_KEY],
        secret_key=values[HEADER_SECRET_KEY],
        project_id=project_id,
    )
