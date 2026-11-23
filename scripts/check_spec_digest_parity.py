#!/usr/bin/env python3
"""重算 PythonJsonTest 里的 spec_digest 期望值。

不复制算法，而是从 `services/eval-runner/app/registry.py` 里抽取真实的
`compute_spec_digest` 函数源码执行 —— 复制一份实现只会得到"两份都错且一致"。

用法：
    python3 scripts/check_spec_digest_parity.py
"""

from __future__ import annotations

import ast
import hashlib
import json
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[1]
REGISTRY = ROOT / "services/eval-runner/app/registry.py"


def load_real_digest():
    source = REGISTRY.read_text(encoding="utf-8")
    tree = ast.parse(source)
    fn = next(
        node
        for node in tree.body
        if isinstance(node, ast.FunctionDef) and node.name == "compute_spec_digest"
    )
    namespace: dict[str, Any] = {"json": json, "hashlib": hashlib, "Any": Any}
    exec(compile(ast.Module(body=[fn], type_ignores=[]), "registry.py", "exec"), namespace)
    return namespace["compute_spec_digest"]


BASE = {
    "endpoint": "http://demo-agent-v1:8080/invoke",
    "protocol": "HTTP_JSON",
    "method": "POST",
    "request_mapping": {"messages": "input.messages", "customer_id": "input.customer_id"},
    "environment": "poc",
    "timeout_seconds": 30.0,
    "max_retries": 2,
    "max_concurrency": 4,
    "rate_limit_per_minute": 600,
    "is_idempotent": False,
    "trace_propagation": "W3C",
    "http_headers": [],
}


def main() -> None:
    digest = load_real_digest()
    cases = {
        "minimal": BASE,
        "withHeaders": {**BASE, "http_headers": [{"name": "X-Tenant", "value": "acme"}]},
        "withAuth": {**BASE, "credential_id": "cred_1", "http_auth": {"scheme": "bearer"}},
        "unicode": {
            **BASE,
            "request_mapping": {"query": "客户 咨询", "note": "a\"b\\c"},
        },
    }
    for name, payload in cases.items():
        print(f"{name:12s} {digest(payload)}")


if __name__ == "__main__":
    main()
