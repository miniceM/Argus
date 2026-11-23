"""Langfuse Bridge —— 唯一持有 Langfuse SDK 的进程。

设计边界（见 docs/refactor/roadmap.md）：
- 本服务**只**做 Langfuse 交互与结果规范化，不含评测业务逻辑、不落库、不做判定。
- 所有响应都是可被 Java 侧直接映射的纯 JSON，不含 Python 特有类型。
- 凭据只从进程环境读取，永不回显、不写日志。
"""

from .config import Settings, load_settings
from .gateway import LangfuseGateway

__all__ = ["Settings", "load_settings", "LangfuseGateway"]
