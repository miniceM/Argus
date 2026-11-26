#!/usr/bin/env python3
"""双进程租约接管故障注入验证。

验证的是什么：`ExecutionWorker` 的租约队列在**真双进程**下"不丢任务、不串尝试"。
之前只用"租约过期 + 另一 worker 领取"模拟过，这里补上真正的进程级故障注入。

做法（不需要 PG，H2 AUTO_SERVER 让两个 JVM 共用一个文件库）：
  1. 起一个"慢 Agent"桩（每次请求睡 SLOW_SECONDS）；
  2. 起 JVM-A，创建/执行一轮评测，确认条目被 A 领走（记下 worker_id）；
  3. 起 JVM-B（同库、同租约配置）；
  4. kill -9 A；
  5. 等租约过期，确认 B 接管、条目最终 succeeded，且 worker_id 变了。

前置：Bridge 在 127.0.0.1:8099 运行且已配置 Langfuse（读 `.env.langfuse` 的
`LANGFUSE_DATASET`）；本机有 java 与 mvn。

退出码：0 = 接管成立；1 = 断言失败；2 = 环境/前置缺失。
"""

from __future__ import annotations

import argparse
import base64
import glob
import json
import os
import shutil
import signal
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SLOW_SECONDS = 20
LEASE_SECONDS = 30
BRIDGE = "http://127.0.0.1:8099"
CRED_KEY = base64.b64encode(b"0" * 32).decode()
# 慢桩要睡 20s，默认 30s 超时太贴边；显式放宽，避免把"租约接管"测成"调用超时"。
AGENT_TIMEOUT_SECONDS = 60

opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))


def read_env(path: Path) -> dict[str, str]:
    values: dict[str, str] = {}
    if not path.exists():
        return values
    for line in path.read_text().splitlines():
        line = line.strip()
        if line and not line.startswith("#") and "=" in line:
            key, _, value = line.partition("=")
            values[key.strip()] = value.strip()
    return values


def http(method: str, url: str, body: object | None = None, timeout: float = 30):
    data = None if body is None else json.dumps(body).encode()
    headers = {"Content-Type": "application/json"} if data is not None else {}
    request = urllib.request.Request(url, data=data, headers=headers, method=method)
    with opener.open(request, timeout=timeout) as response:
        raw = response.read()
        return None if not raw else json.loads(raw)


def wait_ready(port: int, seconds: float = 90) -> bool:
    deadline = time.time() + seconds
    while time.time() < deadline:
        try:
            http("GET", f"http://127.0.0.1:{port}/api/v1/experiment-launches", timeout=3)
            return True
        except Exception:
            time.sleep(0.5)
    return False


class SlowAgent(BaseHTTPRequestHandler):
    """故意慢：让任务在"执行中"被杀死，而不是已经跑完。"""

    def do_POST(self):  # noqa: N802 - http.server 约定
        length = int(self.headers.get("Content-Length") or 0)
        if length:
            self.rfile.read(length)
        time.sleep(SLOW_SECONDS)
        payload = json.dumps(
            {
                "intent": "balance",
                "tool_calls": [{"name": "query_balance"}],
                "disclosed_fields": [],
                "escalated": False,
            }
        ).encode()
        try:
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        except (BrokenPipeError, ConnectionResetError):
            pass

    def log_message(self, *args):  # noqa: D102, ANN002 - 静默
        pass


def find_jar() -> Path | None:
    candidates = [
        Path(p)
        for p in glob.glob(str(ROOT / "services/argus-java/target/*.jar"))
        if not p.endswith("-sources.jar") and not p.endswith("-javadoc.jar")
    ]
    return candidates[0] if candidates else None


def start_jvm(name: str, port: int, db_url: str, jar: Path, log_dir: Path):
    env = os.environ.copy()
    env.update(
        {
            "ARGUS_DB_URL": db_url,
            "ARGUS_DB_USER": "sa",
            "ARGUS_DB_PASSWORD": "",
            "ARGUS_CREDENTIAL_KEY": CRED_KEY,
            "ARGUS_BUILD_ID": "verify-two-jvm",
            "ARGUS_LANGFUSE_SYNC_ENABLED": "false",
            "ARGUS_WORKER_LEASE_SECONDS": str(LEASE_SECONDS),
            "ARGUS_WORKER_POLL_MS": "1000",
            "ARGUS_BRIDGE_BASE_URL": BRIDGE,
            "NO_PROXY": "127.0.0.1,localhost",
            "no_proxy": "127.0.0.1,localhost",
        }
    )
    log = open(log_dir / f"{name}.log", "w")
    proc = subprocess.Popen(
        ["java", "-jar", str(jar), f"--server.port={port}"],
        env=env,
        stdout=log,
        stderr=subprocess.STDOUT,
        start_new_session=True,
    )
    return proc, log


def kill_tree(proc: subprocess.Popen | None) -> None:
    if proc is None or proc.poll() is not None:
        return
    try:
        os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
    except Exception:  # noqa: BLE001
        proc.kill()


def execution(port: int, launch_id: str) -> dict:
    return http("GET", f"http://127.0.0.1:{port}/api/v1/experiment-launches/{launch_id}/execution")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jar", help="argus-java jar 路径；省略则用 target/ 下最新的")
    parser.add_argument("--skip-build", action="store_true", help="jar 缺失时不要自动 mvn package")
    args = parser.parse_args()

    env = read_env(ROOT / ".env.langfuse")
    dataset = env.get("LANGFUSE_DATASET")
    if not dataset:
        print("缺少 LANGFUSE_DATASET（.env.langfuse），无法创建评测", file=sys.stderr)
        return 2
    try:
        http("GET", f"{BRIDGE}/healthz", timeout=5)
    except Exception as exc:  # noqa: BLE001
        print(f"Bridge 不可用（{BRIDGE}）：{exc}", file=sys.stderr)
        return 2

    jar = Path(args.jar) if args.jar else find_jar()
    if jar is None or not jar.exists():
        if args.skip_build:
            print("找不到 argus-java jar，请先 mvn package", file=sys.stderr)
            return 2
        print("未找到 jar，执行 mvn package -DskipTests …")
        result = subprocess.run(
            ["mvn", "-q", "package", "-DskipTests"],
            cwd=ROOT / "services/argus-java",
            capture_output=True,
            text=True,
        )
        if result.returncode != 0:
            print(result.stdout[-2000:] + result.stderr[-2000:], file=sys.stderr)
            return 2
        jar = find_jar()
        if jar is None:
            print("打包后仍找不到 jar", file=sys.stderr)
            return 2
    print(f"jar: {jar}")

    work = Path(tempfile.mkdtemp(prefix="argus-takeover-"))
    db_url = f"jdbc:h2:file:{work / 'argus'};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;AUTO_SERVER=TRUE"
    agent_server = ThreadingHTTPServer(("127.0.0.1", 0), SlowAgent)
    agent_port = agent_server.server_address[1]
    threading.Thread(target=agent_server.serve_forever, daemon=True).start()
    print(f"慢 Agent 桩: 127.0.0.1:{agent_port}（每次请求睡 {SLOW_SECONDS}s）")

    proc_a = proc_b = None
    log_a = log_b = None
    succeeded = False
    try:
        proc_a, log_a = start_jvm("jvm-a", 8091, db_url, jar, work)
        if not wait_ready(8091):
            print("JVM-A 启动超时", file=sys.stderr)
            return 1

        stamp = int(time.time())
        agent_id = f"takeover-{stamp}"
        http("POST", "http://127.0.0.1:8091/api/v1/agents", {"id": agent_id, "name": "Takeover Probe"})
        http(
            "POST",
            f"http://127.0.0.1:8091/api/v1/agents/{agent_id}/versions",
            {
                "version": "v1",
                "endpoint": f"http://127.0.0.1:{agent_port}/invoke",
                # argus-smoke 的 input 是 {session_id, customer_id, user_message}
                "request_mapping": {
                    "session_id": "input.session_id",
                    "user_message": "input.user_message",
                },
                "environment": "poc",
                "timeout_seconds": AGENT_TIMEOUT_SECONDS,
            },
        )
        launch = http(
            "POST",
            "http://127.0.0.1:8091/api/v1/experiment-launches",
            {
                "agent_id": agent_id,
                "agent_version": "v1",
                "dataset_name": dataset,
                "environment": "poc",
                "idempotency_key": f"takeover-{stamp}",
                "evaluator_ids": ["intent_match"],
            },
        )
        launch_id = launch["id"]
        print(f"launch: {launch_id}（数据集 {dataset}）")
        execute_result = http(
            "POST", f"http://127.0.0.1:8091/api/v1/experiment-launches/{launch_id}/execute"
        )
        print(f"execute: {execute_result}")

        worker_a = None
        deadline = time.time() + 60
        while time.time() < deadline:
            rows = execution(8091, launch_id)["items"]
            running = [row for row in rows if row["status"] == "running"]
            if running:
                worker_a = running[0]["worker_id"]
                break
            time.sleep(0.3)
        if not worker_a:
            print("A 始终没有领取到任务", file=sys.stderr)
            print("当前 execution: " + json.dumps(execution(8091, launch_id), ensure_ascii=False)[:2000], file=sys.stderr)
            print("---- jvm-a.log 末尾 ----", file=sys.stderr)
            print(Path(log_a.name).read_text()[-5000:], file=sys.stderr)
            return 1
        print(f"JVM-A 已领取，worker_id={worker_a}")

        proc_b, log_b = start_jvm("jvm-b", 8092, db_url, jar, work)
        if not wait_ready(8092):
            print("JVM-B 启动超时", file=sys.stderr)
            return 1
        print("JVM-B 已就绪，kill -9 JVM-A …")
        kill_tree(proc_a)

        # 租约 30s，留 10s 余量；B 接管后还要跑完慢任务。
        print(f"等待 {LEASE_SECONDS + 10}s 让租约过期并被 B 接管 …")
        time.sleep(LEASE_SECONDS + 10)

        taken_over = False
        final = None
        deadline = time.time() + 150
        while time.time() < deadline:
            final = execution(8092, launch_id)
            rows = final["items"]
            owners = {row.get("worker_id") for row in rows if row.get("worker_id")}
            if owners and worker_a not in owners and all(row["status"] == "succeeded" for row in rows):
                taken_over = True
                break
            if rows and all(row["status"] in ("succeeded", "failed", "timed_out", "cancelled") for row in rows):
                break
            time.sleep(2)

        if final is None:
            print("轮询超时，没有拿到最终状态", file=sys.stderr)
            return 1

        rows = final["items"]
        subjects = {row.get("worker_id") for row in rows if row.get("worker_id")}
        print(f"最终状态: {final['status']}，条目: " + ", ".join(
            f"{row['dataset_item_id']}={row['status']}(attempts={row['attempts']},worker={row.get('worker_id')})"
            for row in rows
        ))
        print(f"接管者 worker_id 集合: {subjects}（原持有者 {worker_a}）")

        if not taken_over:
            print("断言失败：没有观察到『不同 worker 接管并全部成功』", file=sys.stderr)
            print("---- jvm-a.log 末尾 ----", file=sys.stderr)
            print(Path(log_a.name).read_text()[-3000:], file=sys.stderr)
            print("---- jvm-b.log 末尾 ----", file=sys.stderr)
            print(Path(log_b.name).read_text()[-3000:], file=sys.stderr)
            return 1

        print("结论：租约接管成立——A 被杀后 B 接管并跑完，条目成功、worker_id 已更换")
        succeeded = True
        return 0
    finally:
        agent_server.shutdown()
        kill_tree(proc_a)
        kill_tree(proc_b)
        for handle in (log_a, log_b):
            try:
                if handle:
                    handle.close()
            except Exception:  # noqa: BLE001
                pass
        if succeeded:
            shutil.rmtree(work, ignore_errors=True)
        else:
            print(f"临时目录保留以便排查: {work}", file=sys.stderr)


if __name__ == "__main__":
    sys.exit(main())
