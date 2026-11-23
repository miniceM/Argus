#!/usr/bin/env python3
"""Langfuse 真机冒烟：用 `.env.langfuse` 起 A 模块，验证凭据、数据集与 Score 候选。

    cp .env.langfuse.example .env.langfuse   # 填好后
    python3 scripts/smoke_langfuse.py

设计约束：
- 只读：不创建、不修改任何 Langfuse 资源；
- 不打印密钥：输出一律掩码；
- 失败要给出可行动的结论（哪个环节、错误码是什么），而不是堆栈。
"""

from __future__ import annotations

import json
import os
import signal
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
ENV_FILE = ROOT / ".env.langfuse"
BRIDGE_DIR = ROOT / "services/langfuse-bridge"
UVICORN = BRIDGE_DIR / ".venv/bin/uvicorn"


def load_env(path: Path) -> dict[str, str]:
    if not path.exists():
        sys.exit(
            f"未找到 {path.name}。\n"
            f"  1) cp .env.langfuse.example .env.langfuse\n"
            f"  2) 填入 LANGFUSE_BASE_URL / PUBLIC_KEY / SECRET_KEY\n"
        )
    values: dict[str, str] = {}
    for line in path.read_text(encoding="utf-8").splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#") or "=" not in stripped:
            continue
        key, value = stripped.split("=", 1)
        value = value.strip().strip('"').strip("'")
        if value:
            values[key.strip()] = value
    return values


def mask(value: str | None) -> str:
    if not value:
        return "（空）"
    return value[:8] + "…" if len(value) > 10 else value[:3] + "…"


def free_port() -> int:
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def get(url: str) -> tuple[int, dict]:
    request = urllib.request.Request(url, headers={"Accept": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return response.status, json.loads(response.read().decode("utf-8"))
    except urllib.error.HTTPError as error:
        body = error.read().decode("utf-8", errors="replace")
        try:
            return error.code, json.loads(body)
        except json.JSONDecodeError:
            return error.code, {"raw": body[:200]}
    except urllib.error.URLError as error:
        return 0, {"error": {"code": "UNREACHABLE", "message": str(error.reason)}}


def wait_health(port: int, timeout: float = 20.0) -> None:
    deadline = time.time() + timeout
    while time.time() < deadline:
        status, body = get(f"http://127.0.0.1:{port}/healthz")
        if status == 200:
            return
        time.sleep(0.3)
    raise SystemExit(f"bridge 未在 {timeout:.0f}s 内就绪，最后状态: {body}")


def main() -> int:
    env = load_env(ENV_FILE)
    missing = [key for key in ("LANGFUSE_BASE_URL", "LANGFUSE_PUBLIC_KEY", "LANGFUSE_SECRET_KEY") if not env.get(key)]
    if missing:
        sys.exit("缺少必填项: " + ", ".join(missing) + "（写在 .env.langfuse 里）")
    if not UVICORN.exists():
        sys.exit(f"未找到 {UVICORN}，先执行：make bridge-install")

    port = free_port()
    child_env = {
        **os.environ,
        "LANGFUSE_BASE_URL": env["LANGFUSE_BASE_URL"],
        "LANGFUSE_PUBLIC_KEY": env["LANGFUSE_PUBLIC_KEY"],
        "LANGFUSE_SECRET_KEY": env["LANGFUSE_SECRET_KEY"],
    }
    for optional in ("LANGFUSE_PROJECT_ID", "BRIDGE_UPSTREAM_TIMEOUT_SECONDS"):
        if env.get(optional):
            child_env[optional] = env[optional]

    print("== 配置（已掩码）==")
    print(f"  base_url   {env['LANGFUSE_BASE_URL']}")
    print(f"  public_key {mask(env['LANGFUSE_PUBLIC_KEY'])}")
    print(f"  secret_key {mask(env['LANGFUSE_SECRET_KEY'])}")
    print(f"  project_id {env.get('LANGFUSE_PROJECT_ID') or '（未配置，要求密钥仅可见一个项目）'}")

    log_path = ROOT / ".workbuddy/langfuse-smoke.log"
    log_path.parent.mkdir(parents=True, exist_ok=True)
    log_file = log_path.open("w", encoding="utf-8")
    process = subprocess.Popen(
        [str(UVICORN), "app.main:app", "--host", "127.0.0.1", "--port", str(port), "--log-level", "warning"],
        cwd=BRIDGE_DIR,
        env=child_env,
        stdout=log_file,
        stderr=subprocess.STDOUT,
    )

    failures = 0
    try:
        wait_health(port)
        base = f"http://127.0.0.1:{port}"

        print("\n== 1. 凭据与目标项目 ==")
        status, body = get(f"{base}/api/v1/connection")
        if status == 200 and body.get("verified"):
            print(f"  OK  project_id={body.get('project_id')} base_url={body.get('base_url')}")
        else:
            failures += 1
            print(f"  FAIL [{status}] {body}")

        dataset = env.get("LANGFUSE_DATASET")
        if dataset:
            print(f"\n== 2. 数据集快照 · {dataset} ==")
            version = env.get("LANGFUSE_DATASET_VERSION")
            url = f"{base}/api/v1/datasets/{urllib.parse.quote(dataset)}"
            if version:
                url += "?version=" + urllib.parse.quote(version)
            status, body = get(url)
            if status == 200:
                print(f"  OK  items={body.get('items_count')} version={body.get('dataset_version')}")
                print(f"      snapshot_digest={str(body.get('snapshot_digest'))[:16]}…")
                items = body.get("items") or []
                if items:
                    print(f"      first_item={items[0].get('id')} 字段={sorted(items[0].keys())}")
            else:
                failures += 1
                print(f"  FAIL [{status}] {body}")
        else:
            print("\n== 2. 数据集 ==")
            print("  跳过（LANGFUSE_DATASET 未配置）")

        environment = env.get("LANGFUSE_ENVIRONMENT")
        if environment:
            print(f"\n== 3. 托管 Score 候选 · environment={environment} ==")
            status, body = get(
                f"{base}/api/v1/managed-score-candidates?environment={urllib.parse.quote(environment)}"
            )
            if status == 200:
                print(f"  OK  count={body.get('count')}")
                for candidate in (body.get("candidates") or [])[:10]:
                    print(
                        f"      rule={str(candidate.get('rule_id'))[:10]}… "
                        f"evaluator={candidate.get('evaluator_type')} "
                        f"score={candidate.get('score_name') or '（未产生过）'} "
                        f"verified={candidate.get('verified')}"
                    )
            else:
                failures += 1
                print(f"  FAIL [{status}] {body}")
        else:
            print("\n== 3. Score 候选 ==")
            print("  跳过（LANGFUSE_ENVIRONMENT 未配置）")

    finally:
        process.send_signal(signal.SIGTERM)
        try:
            process.wait(timeout=10)
        except subprocess.TimeoutExpired:
            process.kill()
        log_file.close()

    print()
    if failures:
        print(f"结果：{failures} 项失败；bridge 日志见 {log_path.relative_to(ROOT)}")
        return 1
    print("结果：全部通过。可以把这组配置用于后续 Launch 冻结与执行。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
