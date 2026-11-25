#!/usr/bin/env python3
"""Demo 闭环验证：对话 → trace 上报 → 经 Bridge 回读观测。

只依赖两个已在运行的进程：
  - argus-demo-java  :8081
  - langfuse-bridge  :8099（必须 configured=true）

判定标准（不靠"看起来成功"）：
  1. POST /demo/chat 返回 200 且带 trace_id；
  2. 用该 trace_id 查到 **两个** observation：`chat`（SPAN）与 `llm.completion`（GENERATION）。

用法：
    python3 scripts/demo_java_check.py
    python3 scripts/demo_java_check.py --message "自定义输入" --timeout 60
"""

from __future__ import annotations

import argparse
import json
import sys
import time
import urllib.error
import urllib.request

# 本机 http_proxy 会把 127.0.0.1 也拦走，统一绕过
OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def get_json(url: str, timeout: float = 20) -> dict:
    with OPENER.open(url, timeout=timeout) as response:
        return json.loads(response.read())


def post_json(url: str, body: dict, timeout: float = 60) -> dict:
    request = urllib.request.Request(
        url,
        data=json.dumps(body, ensure_ascii=False).encode(),
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    with OPENER.open(request, timeout=timeout) as response:
        return json.loads(response.read())


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--demo", default="http://127.0.0.1:8081", help="demo 服务地址")
    parser.add_argument("--bridge", default="http://127.0.0.1:8099", help="Bridge 地址")
    parser.add_argument("--message", default="用一句话解释什么是 trace")
    parser.add_argument("--timeout", type=float, default=40, help="等待 trace 入库的最长秒数")
    args = parser.parse_args()

    problems: list[str] = []

    print("== 1. 前置检查 ==")
    try:
        health = get_json(f"{args.bridge}/healthz", timeout=5)
    except Exception as exc:  # noqa: BLE001
        print(f"  Bridge 不可用：{exc}")
        print("  先启动：make dev-all（或单独起 bridge）")
        return 2
    print(f"  Bridge: {health}")
    if not health.get("configured"):
        problems.append("Bridge 的 Langfuse 凭据未配置（configured=false）")

    try:
        demo_health = get_json(f"{args.demo}/demo/health", timeout=5)
    except Exception as exc:  # noqa: BLE001
        print(f"  Demo 不可用：{exc}")
        print("  先启动：make demo-java-run")
        return 2
    print(f"  Demo:   {demo_health}")

    print("\n== 2. 发起一次对话 ==")
    try:
        chat = post_json(f"{args.demo}/demo/chat", {"message": args.message, "session_id": "demo-check"})
    except urllib.error.HTTPError as exc:
        problems.append(f"/demo/chat 返回 HTTP {exc.code}: {exc.read().decode()[:200]}")
        chat = {}
    if chat:
        print(f"  trace_id={chat.get('trace_id')} latency={chat.get('latency_ms')}ms fake={chat.get('fake_llm')}")
        print(f"  reply={str(chat.get('reply'))[:80]}")
        if not chat.get("trace_id"):
            problems.append("响应缺 trace_id")

    print("\n== 3. 回读观测（经 Bridge）==")
    trace_id = chat.get("trace_id")
    observations: list[dict] = []
    if trace_id:
        deadline = time.monotonic() + args.timeout
        while time.monotonic() < deadline:
            try:
                body = get_json(f"{args.bridge}/api/v1/observations?trace_id={trace_id}")
                observations = body.get("observations") or []
                if observations:
                    break
            except urllib.error.HTTPError as exc:
                print(f"  查询失败 HTTP {exc.code}: {exc.read().decode()[:120]}")
                break
            time.sleep(2)

        for row in observations:
            print(f"  - {row.get('name')} | {row.get('type')} | {row.get('environment')}")

        names = {row.get("name") for row in observations}
        if "chat" not in names:
            problems.append("未找到 chat（SPAN）观测")
        if "llm.completion" not in names:
            problems.append("未找到 llm.completion（GENERATION）观测")

    print("")
    if problems:
        print(f"发现 {len(problems)} 项问题：")
        for problem in problems:
            print(f"  - {problem}")
        if trace_id:
            print(f"\n排查建议：trace_id={trace_id}")
            print("  · journal/日志里看 OTel 是否 503：多为 Bridge 上游不可达，重启 Bridge 再试")
        return 2

    print(f"结论：闭环通过。trace_id={trace_id} 在 Langfuse 可见（{len(observations)} 个观测）。")
    return 0


if __name__ == "__main__":
    sys.exit(main())
