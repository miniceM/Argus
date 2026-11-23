#!/usr/bin/env python3
"""真实 Langfuse 端到端冒烟：Bridge → Java → 本地被测 Agent。

它验证的是**跨组件契约**，不是单元逻辑：
1. Java 经 Bridge 读到真实 Langfuse 数据集，`snapshot_digest` 与 Bridge 单独读到的一致；
2. 冻结出的 Manifest 里，dataset 条目数与远端一致（不是本地 seed）；
3. 执行 → 评分 → 质量结论，走的是同一份冻结内容。

刻意不做的事：
- 不创建/修改远端 Langfuse 资源（数据集由 `bootstrap_langfuse_dataset.py` 单独负责）；
- 不隐藏失败：任一步失败即非零退出，并打印该步的响应体。

用法：
    python3 scripts/e2e_langfuse.py                # 全链路
    python3 scripts/e2e_langfuse.py --skip-run     # 只验证冻结，不执行
"""

from __future__ import annotations

import argparse
import json
import os
import signal
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
ENV_FILE = ROOT / ".env.langfuse"
BRIDGE_DIR = ROOT / "services" / "langfuse-bridge"
JAVA_JAR = ROOT / "services" / "argus-java" / "target" / "argus-java-0.1.0-SNAPSHOT.jar"
BRIDGE_PORT = 8099
JAVA_PORT = 18090
AGENT_PORT = 18080

# 本地请求必须绕过 http_proxy，否则会被代理拦成 502。
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def load_env() -> dict[str, str]:
    values: dict[str, str] = {}
    for raw in ENV_FILE.read_text().splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, value = line.partition("=")
        values[key.strip()] = value.strip()
    return values


def call(method: str, url: str, body: object | None = None, timeout: float = 30.0) -> tuple[int, object]:
    data = None if body is None else json.dumps(body).encode()
    request = urllib.request.Request(url, data=data, method=method)
    if data is not None:
        request.add_header("Content-Type", "application/json")
    try:
        with _OPENER.open(request, timeout=timeout) as response:
            raw = response.read()
            return response.status, json.loads(raw) if raw else None
    except urllib.error.HTTPError as exc:
        raw = exc.read()
        try:
            return exc.code, json.loads(raw) if raw else None
        except json.JSONDecodeError:
            return exc.code, raw.decode(errors="replace")


def wait_health(url: str, attempts: int = 60) -> bool:
    for _ in range(attempts):
        try:
            status, _ = call("GET", url, timeout=2)
            if status == 200:
                return True
        except Exception:  # noqa: BLE001 - 启动期连不上属正常
            pass
        time.sleep(0.5)
    return False


def start(processes: list[subprocess.Popen], name: str, args: list[str], env: dict[str, str], cwd: Path) -> None:
    log = Path(f"/tmp/argus-e2e-{name}.log").open("w")
    processes.append(subprocess.Popen(args, cwd=cwd, env=env, stdout=log, stderr=subprocess.STDOUT))


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--skip-run", action="store_true", help="只验证冻结，不执行")
    parser.add_argument("--agent-mode", choices=("healthy", "broken", "mixed"), default="healthy",
                        help="被测 Agent 行为：healthy 正常答；broken 故意答错（验证 fail 路径）")
    parser.add_argument("--expect", choices=("pass", "fail"), default="pass",
                        help="期望的质量结论；与 --agent-mode 配合做正反例")
    parser.add_argument("--dump", default=None,
                        help="把 Manifest 与执行明细写到该路径，供跨实现对拍使用")
    parser.add_argument("--environment", default=None, help="覆盖环境名，默认取 .env.langfuse")
    args = parser.parse_args()

    env = load_env()
    required = ("LANGFUSE_BASE_URL", "LANGFUSE_PUBLIC_KEY", "LANGFUSE_SECRET_KEY", "LANGFUSE_DATASET")
    missing = [key for key in required if not env.get(key)]
    if missing:
        print("缺少配置：" + ", ".join(missing), file=sys.stderr)
        return 1
    if not JAVA_JAR.exists():
        print(f"缺少 {JAVA_JAR}，先执行 mvn -q -DskipTests package", file=sys.stderr)
        return 1

    dataset = env["LANGFUSE_DATASET"]
    environment = args.environment or env.get("LANGFUSE_ENVIRONMENT") or "poc"
    bridge = f"http://127.0.0.1:{BRIDGE_PORT}"
    java = f"http://127.0.0.1:{JAVA_PORT}"

    bridge_env = {
        **os.environ,
        "LANGFUSE_BASE_URL": env["LANGFUSE_BASE_URL"],
        "LANGFUSE_PUBLIC_KEY": env["LANGFUSE_PUBLIC_KEY"],
        "LANGFUSE_SECRET_KEY": env["LANGFUSE_SECRET_KEY"],
    }
    if env.get("LANGFUSE_PROJECT_ID"):
        bridge_env["LANGFUSE_PROJECT_ID"] = env["LANGFUSE_PROJECT_ID"]

    java_env = {
        **os.environ,
        "ARGUS_CREDENTIAL_KEY": "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
        "ARGUS_BUILD_ID": "e2e-" + subprocess.run(
            ["git", "rev-parse", "--short", "HEAD"], cwd=ROOT, capture_output=True, text=True
        ).stdout.strip(),
        "ARGUS_WORKER_POLL_MS": "300",
    }

    processes: list[subprocess.Popen] = []
    try:
        print("== 启动 Bridge / Mock Agent / Java ==")
        start(processes, "bridge",
              [str(BRIDGE_DIR / ".venv/bin/uvicorn"), "app.main:app", "--host", "127.0.0.1",
               "--port", str(BRIDGE_PORT), "--log-level", "warning"],
              bridge_env, BRIDGE_DIR)
        start(processes, "agent",
              [sys.executable, str(ROOT / "scripts/mock_agent.py"), "--port", str(AGENT_PORT),
               "--mode", args.agent_mode],
              os.environ.copy(), ROOT)
        start(processes, "java",
              ["java", "-jar", str(JAVA_JAR), f"--server.port={JAVA_PORT}",
               f"--argus.bridge.base-url={bridge}",
               "--spring.datasource.url=jdbc:h2:mem:e2e;MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"],
              java_env, ROOT)

        for name, url in (("bridge", f"{bridge}/healthz"), ("agent", f"http://127.0.0.1:{AGENT_PORT}/"),
                          ("java", f"{java}/api/v1/bridge/health")):
            if not wait_health(url):
                print(f"{name} 未就绪，见 /tmp/argus-e2e-{name}.log", file=sys.stderr)
                return 1
        print("  三个进程就绪")

        print("\n== 1. Bridge 读真实数据集 ==")
        status, snapshot = call("GET", f"{bridge}/api/v1/datasets/{dataset}")
        if status != 200:
            print(f"  失败 {status}: {snapshot}", file=sys.stderr)
            return 1
        digest = snapshot["snapshot_digest"]
        print(f"  条目 {snapshot['items_count']} · version {snapshot['dataset_version']}")
        print(f"  snapshot_digest {digest[:16]}…")

        print("\n== 2. 注册 Agent 与版本 ==")
        agent_id = "jarvis-e2e"
        status, body = call("POST", f"{java}/api/v1/agents", {"id": agent_id, "name": "Jarvis E2E"})
        print(f"  agent: {status}")
        version_body = {
            "version": "v1.0",
            "endpoint": f"http://127.0.0.1:{AGENT_PORT}/invoke",
            "protocol": "HTTP_JSON",
            "method": "POST",
            "request_mapping": {"user_message": "input.user_message", "session_id": "input.session_id"},
            "environment": environment,
            "timeout_seconds": 10,
            "max_retries": 1,
            "max_concurrency": 4,
            "rate_limit_per_minute": 600,
        }
        status, version = call("POST", f"{java}/api/v1/agents/{agent_id}/versions", version_body)
        print(f"  version: {status}")
        if status not in (200, 201):
            print(f"  失败: {version}", file=sys.stderr)
            return 1
        print(f"  spec_digest {version['spec_digest'][:16]}…")

        print("\n== 3. 冻结 Launch（读真实数据集）==")
        status, launch = call("POST", f"{java}/api/v1/experiment-launches", {
            "agent_id": agent_id,
            "agent_version": "v1.0",
            "dataset_name": dataset,
            "environment": environment,
            "idempotency_key": f"e2e-{int(time.time())}",
        })
        if status not in (200, 201):
            print(f"  失败 {status}: {launch}", file=sys.stderr)
            return 1
        manifest = launch["manifest"]
        frozen_digest = manifest["dataset"]["snapshot_digest"]
        print(f"  launch {launch['id'][:8]} · status {launch['status']}")
        print(f"  冻结 snapshot_digest {frozen_digest[:16]}…")
        same = frozen_digest == digest
        print(f"  与 Bridge 一致: {'是' if same else '否'}")
        print(f"  冻结条目数 {len(manifest['dataset']['items'])} · 指标 {[e['id'] for e in manifest['evaluators']]}")
        if not same:
            print("  冻结的摘要与远端不一致，后续结论不可信，中止。", file=sys.stderr)
            return 1

        if args.skip_run:
            print("\n跳过执行（--skip-run）。")
            return 0

        print("\n== 4. 执行 ==")
        status, body = call("POST", f"{java}/api/v1/experiment-launches/{launch['id']}/execute")
        print(f"  触发: {status} {body if status >= 400 else ''}")

        result = None
        for _ in range(120):
            status, result = call("GET", f"{java}/api/v1/experiment-launches/{launch['id']}/execution")
            if status == 200 and result.get("status") not in ("QUEUED", "RUNNING", "CANCELLING"):
                break
            time.sleep(0.5)
        if not result:
            print("  执行状态查询失败", file=sys.stderr)
            return 1

        print(f"  状态 {result['status']} · 成功 {result['succeeded']} / 失败 {result['failed']}")
        print(f"  评分 {result['evaluation_count']} 条 · 质量结论 {result['quality_conclusion']}")
        for item in result["items"]:
            scores = ", ".join(f"{row['evaluator_id']}={row['value']}" for row in item.get("evaluations") or [])
            print(f"    {item['dataset_item_id']:20s} {item['status']:10s} {scores}")
        decision = result.get("quality_decision") or {}
        if decision.get("unknown_reasons"):
            print(f"  证据不足: {decision['unknown_reasons']}")
        if decision.get("violations"):
            print(f"  违反项: {decision['violations']}")

        if args.dump:
            Path(args.dump).write_text(
                json.dumps(
                    {
                        "manifest": manifest,
                        "launch_id": launch["id"],
                        "quality_conclusion": result["quality_conclusion"],
                        "quality_decision": result.get("quality_decision"),
                        "items": result["items"],
                    },
                    ensure_ascii=False,
                    indent=2,
                )
            )
            print(f"  已写出对拍快照 {args.dump}")

        # 反例同样要求"执行成功"：质量 fail 是**正确结论**，不是链路故障。
        expected = args.expect
        # 执行状态与质量结论解耦：有用例执行失败（PARTIAL_FAILED）时，
        # 只要还有足够证据，质量结论依然可以是明确的 fail。
        ok = result["status"] in ("COMPLETED", "PARTIAL_FAILED") and result["quality_conclusion"] == expected
        print(f"\n期望结论 {expected}，实际 {result['quality_conclusion']} → {'符合预期' if ok else '不符合预期'}")
        return 0 if ok else 2
    finally:
        for process in processes:
            if process.poll() is None:
                process.send_signal(signal.SIGTERM)
        for process in processes:
            try:
                process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                process.kill()


if __name__ == "__main__":
    raise SystemExit(main())
