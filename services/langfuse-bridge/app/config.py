from __future__ import annotations

import os
from dataclasses import dataclass


@dataclass(frozen=True)
class Settings:
    """Bridge 自身设置。

    **不再包含任何 Langfuse 连接信息**：url/pk/sk 由 B（Java）随每次请求透传
    （`X-Langfuse-*` 头），Bridge 不落盘、不读环境变量、不跨请求复用。
    这里只保留与上游调用有关的通用参数。
    """

    timeout_seconds: float


def _clean(value: str | None) -> str | None:
    if value is None:
        return None
    cleaned = value.strip()
    return cleaned or None


def load_settings() -> Settings:
    return Settings(
        timeout_seconds=float(_clean(os.getenv("BRIDGE_UPSTREAM_TIMEOUT_SECONDS")) or 30),
    )
