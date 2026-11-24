#!/usr/bin/env python3
"""执行层对拍：Java AgentInvoker 与 Python RemoteAgentExecutor 的真实出站请求。

上一轮只对拍了"给定 output 之后"的评分与判定；这里补齐**请求是怎么发出去的**：
请求体映射、`traceparent`、Content-Type、方法/路径，以及失败时的重试次数。
本轮新增场景 D：**认证头构造**——bearer / basic / api_key 与静态/凭据引用 Header，
验证两侧"凭据 → 出站头"的拼接语义一致。

做法：
1. 起一个录制型 Agent，把收到的每个请求记下来；
2. 让 Java 探针（`ExecutionParityProbeTest`）真跑一遍；
3. 清空记录，用 Python 的真实 executor 跑同一份输入；
4. 逐请求比较。

比较范围**刻意收窄**：只看 Argus 主动设置的头（Content-Type / traceparent / Authorization /
自定义业务头），不比 `User-Agent`、`Accept-Encoding` 这类底层客户端默认头 —— 它们由 httpx
与 JDK 各自决定，不一致不代表语义差异。`traceparent` 只校验格式，不比较具体值（值是随机的）。

认证场景不比凭据解析本身（存储/解密/启停两侧形态不同）：Java 存 username/password 自行
base64，Python 的 token 对 basic 就是 base64 串。两侧都按各自的真实落库形状喂桩凭据，
只对拍最终拼出的 Header。

用法：
    python3 scripts/parity_execution.py
    python3 scripts/parity_execution.py --skip-retry    # 只比请求形状与认证头
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import json
import re
import subprocess
import sys
import threading
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.append(str(ROOT / "services/eval-runner"))

CASES = ROOT / "scripts" / "parity-execution-cases.json"
JAVA_DIR = ROOT / "services/argus-java"
TRACEPARENT = re.compile(r"^00-[0-9a-f]{32}-[0-9a-f]{16}-01$")

# 只比较 Argus 主动设置的头；其余是客户端默认值，不属于契约。
COMPARED_HEADERS = ("content-type", "traceparent", "authorization")

# 认证场景比较"全部非客户端默认头"，以覆盖任意自定义业务头（X-Api-Key 等）。
# upgrade / http2-settings 是 JDK HttpClient 的明文 HTTP/2 协商头，同样属于客户端行为。
CLIENT_DEFAULT_HEADERS = frozenset(
    {"host", "content-length", "connection", "accept", "accept-encoding", "user-agent",
     "upgrade", "http2-settings"}
)


class RecordingAgent:
    """录制型 Agent：记录请求，并按固定状态码回应。"""

    def __init__(self, status: int = 200):
        self.status = status
        self.requests: list[dict[str, object]] = []
        agent = self

        class Handler(BaseHTTPRequestHandler):
            def do_POST(self) -> None:  # noqa: N802
                length = int(self.headers.get("Content-Length") or 0)
                raw = self.rfile.read(length) if length else b""
                try:
                    body = json.loads(raw or b"{}")
                except json.JSONDecodeError:
                    body = {"_raw": raw.decode(errors="replace")}
                agent.requests.append(
                    {
                        "method": "POST",
                        "path": self.path,
                        "headers": {key.lower(): value for key, value in self.headers.items()},
                        "body": body,
                    }
                )
                payload = json.dumps({"ok": True}).encode()
                self.send_response(agent.status)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)

            def log_message(self, *args: object) -> None:
                return

        self._server = ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.port = self._server.server_address[1]
        self._thread = threading.Thread(target=self._server.serve_forever, daemon=True)

    def __enter__(self) -> RecordingAgent:
        self._thread.start()
        return self

    def __exit__(self, *exc: object) -> None:
        self._server.shutdown()
        self._server.server_close()

    def reset(self) -> None:
        self.requests.clear()

    @property
    def url(self) -> str:
        return f"http://127.0.0.1:{self.port}/invoke"


def run_java_probe(agent_url: str, output: Path) -> list[dict[str, object]]:
    """跑 Java 探针。mvn 的退出码不可靠（探针会被 assume 跳过），改看输出文件。"""
    if output.exists():
        output.unlink()
    subprocess.run(
        [
            "mvn", "-q", "test",
            "-Dtest=ExecutionParityProbeTest",
            "-DfailIfNoTests=false",
            f"-Dparity.agent.url={agent_url}",
            f"-Dparity.cases={CASES}",
            f"-Dparity.output={output}",
        ],
        cwd=JAVA_DIR,
        check=True,
        capture_output=True,
        text=True,
    )
    if not output.exists():
        raise RuntimeError("Java 探针没有产出结果文件（是否被 assume 跳过？）")
    return json.loads(output.read_text())["results"]


def run_java_auth_probe(agent_url: str, auth_output: Path) -> list[dict[str, object]]:
    """只跑认证路径探针（不设 parity.output，普通探针会被 assume 跳过）。"""
    if auth_output.exists():
        auth_output.unlink()
    subprocess.run(
        [
            "mvn", "-q", "test",
            "-Dtest=ExecutionParityProbeTest",
            "-DfailIfNoTests=false",
            f"-Dparity.agent.url={agent_url}",
            f"-Dparity.cases={CASES}",
            f"-Dparity.auth-output={auth_output}",
        ],
        cwd=JAVA_DIR,
        check=True,
        capture_output=True,
        text=True,
    )
    if not auth_output.exists():
        raise RuntimeError("Java 认证探针没有产出结果文件（是否被 assume 跳过？）")
    return json.loads(auth_output.read_text())["results"]


async def run_python_probe(agent_url: str, cases: dict[str, object]) -> list[dict[str, object]]:
    try:
        from app.executor import RemoteAgentExecutor
        from app.registry import AgentVersionSpec, map_request
    except ModuleNotFoundError as exc:
        raise SystemExit(
            f"缺少依赖 {exc.name}：对拍需要 eval-runner 的运行环境，"
            "请用该模块的虚拟环境执行（pip install -r services/eval-runner/requirements-dev.txt）"
        ) from None

    mapping = cases["request_mapping"]
    spec = AgentVersionSpec(
        agent_id="parity",
        version="v1",
        endpoint=agent_url,
        method="POST",
        timeout_seconds=float(cases["timeout_seconds"]),
        max_retries=int(cases["max_retries"]),
        rate_limit_per_minute=600,
        request_mapping=mapping,
    )
    executor = RemoteAgentExecutor(spec)
    await executor.prepare_credential()

    results: list[dict[str, object]] = []
    for case in cases["cases"]:
        payload = map_request(case["input"], mapping)
        # 与 worker / execution 的正式生成方式一致：32 hex trace-id + 16 hex span-id。
        traceparent = f"00-{uuid.uuid4().hex}-{uuid.uuid4().hex[:16]}-01"
        # 用回调计尝试次数：失败时 invoke 会抛异常，拿不到 result.attempts，
        # 但"尝试了几次"恰恰是失败场景下最该比较的量。
        counter = {"attempts": 0}

        def on_attempt_end(*_args: object, _counter: dict[str, int] = counter) -> None:
            _counter["attempts"] += 1

        try:
            result = await executor.invoke(
                payload, {"traceparent": traceparent}, on_attempt_end=on_attempt_end
            )
            results.append(
                {
                    "name": case["name"],
                    "success": 200 <= result.status_code < 300,
                    "error_code": None,
                    "http_status": result.status_code,
                    "attempts": counter["attempts"],
                }
            )
        except Exception as exc:  # noqa: BLE001 - 失败也是需要比较的结果
            results.append(
                {
                    "name": case["name"],
                    "success": False,
                    "error_code": type(exc).__name__,
                    "http_status": None,
                    "attempts": counter["attempts"],
                }
            )
    return results


async def run_python_auth_probe(agent_url: str, cases: dict[str, object]) -> list[dict[str, object]]:
    """认证路径的 Python 探针。

    与 Java 探针对称：凭据解析（存储/解密/启停）不在对拍范围，用桩返回与真实
    `CredentialService.resolve` 相同形状的 `ResolvedCredential`；桩返回的 token 按
    Python 侧存储约定构造（basic 的 token 就是 `base64(user:pass)` 串）。
    """
    try:
        from app import executor as executor_mod
        from app.credentials import ResolvedCredential
        from app.executor import RemoteAgentExecutor
        from app.registry import AgentVersionSpec, map_request
    except ModuleNotFoundError as exc:
        raise SystemExit(
            f"缺少依赖 {exc.name}：对拍需要 eval-runner 的运行环境，"
            "请用该模块的虚拟环境执行（pip install -r services/eval-runner/requirements-dev.txt）"
        ) from None

    mapping = cases["request_mapping"]
    base_input = cases["cases"][0]["input"]
    auth_cases = cases.get("auth_cases", [])
    credentials = {
        case["credential"]["id"]: case["credential"] for case in auth_cases if case.get("credential")
    }

    def token_of(secret: dict[str, object]) -> str:
        kind = secret["kind"]
        if kind == "basic_auth":
            raw = f"{secret['username']}:{secret['password']}".encode()
            return base64.b64encode(raw).decode()
        if kind == "api_key":
            return str(secret["key"])
        return str(secret["token"])

    class StubCredentialService:
        """形状对齐 app.credentials.CredentialService.resolve 的最小桩。"""

        def __init__(self, _manager: object) -> None:
            pass

        def resolve(self, credential_id, kind=None, endpoint=None, environment=None):  # noqa: ARG002
            secret = credentials[credential_id]
            return ResolvedCredential(
                token_of(secret), credential_id, 1, "managed", str(secret["kind"])
            )

    original_service = executor_mod.CredentialService
    executor_mod.CredentialService = StubCredentialService  # type: ignore[assignment]
    try:
        results: list[dict[str, object]] = []
        for case in auth_cases:
            scheme = (case.get("http_auth") or {}).get("scheme", "none")
            spec = AgentVersionSpec(
                agent_id="parity",
                version="v1",
                endpoint=agent_url,
                method="POST",
                timeout_seconds=float(cases["timeout_seconds"]),
                max_retries=0,
                rate_limit_per_minute=600,
                request_mapping=mapping,
                credential_id=None if scheme == "none" else case["credential"]["id"],
                http_auth=case.get("http_auth"),
                http_headers=case.get("http_headers", []),
            )
            executor = RemoteAgentExecutor(spec, credential_db_manager=object())
            payload = map_request(base_input, mapping)
            traceparent = f"00-{uuid.uuid4().hex}-{uuid.uuid4().hex[:16]}-01"
            counter = {"attempts": 0}

            def on_attempt_end(*_args: object, _counter: dict[str, int] = counter) -> None:
                _counter["attempts"] += 1

            try:
                result = await executor.invoke(
                    payload, {"traceparent": traceparent}, on_attempt_end=on_attempt_end
                )
                results.append(
                    {
                        "name": case["name"],
                        "success": 200 <= result.status_code < 300,
                        "error_code": None,
                        "http_status": result.status_code,
                        "attempts": counter["attempts"],
                    }
                )
            except Exception as exc:  # noqa: BLE001 - 失败也是需要比较的结果
                results.append(
                    {
                        "name": case["name"],
                        "success": False,
                        "error_code": type(exc).__name__,
                        "http_status": None,
                        "attempts": counter["attempts"],
                    }
                )
        return results
    finally:
        executor_mod.CredentialService = original_service  # type: ignore[assignment]


def compare_requests(java: list[dict[str, object]], python: list[dict[str, object]]) -> list[str]:
    problems: list[str] = []
    if len(java) != len(python):
        problems.append(f"请求数不一致 java={len(java)} python={len(python)}")
        return problems

    for index, (left, right) in enumerate(zip(java, python, strict=False), start=1):
        tag = f"#{index}"
        if left["method"] != right["method"]:
            problems.append(f"{tag} method 不一致 java={left['method']} python={right['method']}")
        if left["path"] != right["path"]:
            problems.append(f"{tag} path 不一致 java={left['path']} python={right['path']}")
        if left["body"] != right["body"]:
            problems.append(
                f"{tag} 请求体不一致\n    java  ={json.dumps(left['body'], ensure_ascii=False, sort_keys=True)}\n"
                f"    python={json.dumps(right['body'], ensure_ascii=False, sort_keys=True)}"
            )
        for header in COMPARED_HEADERS:
            left_value = (left["headers"] or {}).get(header)  # type: ignore[union-attr]
            right_value = (right["headers"] or {}).get(header)  # type: ignore[union-attr]
            if header == "traceparent":
                for side, value in (("java", left_value), ("python", right_value)):
                    if not value or not TRACEPARENT.match(str(value)):
                        problems.append(f"{tag} {side} traceparent 格式非法: {value!r}")
                continue
            if header == "content-type":
                # 允许 charset 参数差异，语义都是 JSON。
                left_norm = str(left_value or "").split(";")[0].strip()
                right_norm = str(right_value or "").split(";")[0].strip()
                if left_norm != right_norm:
                    problems.append(f"{tag} content-type 不一致 java={left_value} python={right_value}")
                continue
            if left_value != right_value:
                problems.append(f"{tag} {header} 不一致 java={left_value!r} python={right_value!r}")
    return problems


def compare_attempts(java: list[dict[str, object]], python: list[dict[str, object]]) -> list[str]:
    problems: list[str] = []
    java_by_name = {row["name"]: row for row in java}
    python_by_name = {row["name"]: row for row in python}
    for name, left in java_by_name.items():
        right = python_by_name.get(name)
        if right is None:
            problems.append(f"{name} Python 侧缺少结果")
            continue
        if left["attempts"] != right["attempts"]:
            problems.append(
                f"{name} 尝试次数不一致 java={left['attempts']} python={right['attempts']}"
            )
    return problems


def compare_auth_scenario(
    cases: list[dict[str, object]],
    java_requests: list[dict[str, object]],
    python_requests: list[dict[str, object]],
    java_results: list[dict[str, object]],
    python_results: list[dict[str, object]],
) -> list[str]:
    """场景 D：逐认证用例比较出站头（覆盖全部非客户端默认头）。"""
    problems: list[str] = []
    if len(java_requests) != len(python_requests) or len(java_requests) != len(cases):
        problems.append(
            f"认证场景请求数不一致 java={len(java_requests)} python={len(python_requests)} "
            f"应为 {len(cases)}"
        )
        return problems

    java_by_name = {row["name"]: row for row in java_results}
    python_by_name = {row["name"]: row for row in python_results}
    for case, left, right in zip(cases, java_requests, python_requests, strict=True):
        name = case["name"]
        # 两侧都必须真实成功：凭据构造失败（409/桩缺失）不算"头一致"。
        for side, rows in (("java", java_by_name), ("python", python_by_name)):
            row = rows.get(name)
            if row is None or not row.get("success"):
                code = row.get("error_code") if row else "缺少结果"
                problems.append(f"{name} {side} 侧未成功: {code}")

        left_headers = {k: v for k, v in (left["headers"] or {}).items() if k not in CLIENT_DEFAULT_HEADERS}
        right_headers = {k: v for k, v in (right["headers"] or {}).items() if k not in CLIENT_DEFAULT_HEADERS}
        for header in sorted(set(left_headers) | set(right_headers)):
            left_value = left_headers.get(header)
            right_value = right_headers.get(header)
            if header == "traceparent":
                for side, value in (("java", left_value), ("python", right_value)):
                    if not value or not TRACEPARENT.match(str(value)):
                        problems.append(f"{name} {side} traceparent 格式非法: {value!r}")
                continue
            if header == "content-type":
                left_norm = str(left_value or "").split(";")[0].strip()
                right_norm = str(right_value or "").split(";")[0].strip()
                if left_norm != right_norm:
                    problems.append(f"{name} content-type 不一致 java={left_value} python={right_value}")
                continue
            if left_value != right_value:
                problems.append(f"{name} {header} 不一致 java={left_value!r} python={right_value!r}")
    return problems


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--skip-retry", action="store_true", help="只比请求形状，不比失败重试")
    args = parser.parse_args()

    cases = json.loads(CASES.read_text())
    problems: list[str] = []

    print("== 场景 A：正常响应（比较请求形状）==")
    with RecordingAgent(status=200) as agent:
        run_java_probe(agent.url, Path("/tmp/argus-parity-java-ok.json"))
        java_requests = list(agent.requests)
        agent.reset()
        asyncio.run(run_python_probe(agent.url, cases))
        python_requests = list(agent.requests)

    print(f"  Java 发出 {len(java_requests)} 个请求，Python 发出 {len(python_requests)} 个")
    for index, request in enumerate(java_requests, start=1):
        print(f"    #{index} {request['method']} {request['path']} body={json.dumps(request['body'], ensure_ascii=False)}")
    problems += compare_requests(java_requests, python_requests)

    print("\n== 场景 B：服务端持续 500（比较重试次数）==")
    if args.skip_retry:
        print("  跳过（--skip-retry）")
    else:
        with RecordingAgent(status=500) as agent:
            java_retry = run_java_probe(agent.url, Path("/tmp/argus-parity-java-500.json"))
            java_calls = len(agent.requests)
            agent.reset()
            python_retry = asyncio.run(run_python_probe(agent.url, cases))
            python_calls = len(agent.requests)
        print(f"  Java 调用 {java_calls} 次，Python 调用 {python_calls} 次（每条用例 max_retries+1 = 3）")
        problems += compare_attempts(java_retry, python_retry)
        if java_calls != python_calls:
            problems.append(f"总调用次数不一致 java={java_calls} python={python_calls}")

    print("\n== 场景 C：服务端返回 202（异步语义，必须拒绝且不重试）==")
    with RecordingAgent(status=202) as agent:
        java_async = run_java_probe(agent.url, Path("/tmp/argus-parity-java-202.json"))
        java_async_calls = len(agent.requests)
        agent.reset()
        python_async = asyncio.run(run_python_probe(agent.url, cases))
        python_async_calls = len(agent.requests)
    print(f"  Java 调用 {java_async_calls} 次，Python 调用 {python_async_calls} 次（均应为 3：每条只打一次）")
    # 202/204 是"稍后才有结果"，重试不会自愈，两边都必须只调用一次。
    if java_async_calls != len(cases["cases"]):
        problems.append(f"Java 对 202 重试了：调用 {java_async_calls} 次，应为 {len(cases['cases'])}")
    if python_async_calls != len(cases["cases"]):
        problems.append(f"Python 对 202 重试了：调用 {python_async_calls} 次，应为 {len(cases['cases'])}")
    problems += compare_attempts(java_async, python_async)
    for row in java_async:
        print(f"    {row['name']}: java success={row['success']} code={row['error_code']}")

    print("\n== 场景 D：认证头构造（bearer / basic / api_key / 自定义头）==")
    if not cases.get("auth_cases"):
        print("  跳过（共享用例未定义 auth_cases）")
    else:
        with RecordingAgent(status=200) as agent:
            auth_output = Path("/tmp/argus-parity-java-auth.json")
            java_auth_results = run_java_auth_probe(agent.url, auth_output)
            java_auth_requests = list(agent.requests)
            agent.reset()
            python_auth_results = asyncio.run(run_python_auth_probe(agent.url, cases))
            python_auth_requests = list(agent.requests)
        print(f"  Java 发出 {len(java_auth_requests)} 个请求，Python 发出 {len(python_auth_requests)} 个")
        for case, request in zip(cases["auth_cases"], java_auth_requests, strict=False):
            headers = {k: v for k, v in request["headers"].items() if k not in CLIENT_DEFAULT_HEADERS}
            shown = {k: (v if k == "content-type" else v) for k, v in headers.items()}
            print(f"    {case['name']}: {json.dumps(shown, ensure_ascii=False)}")
        problems += compare_auth_scenario(
            cases["auth_cases"],
            java_auth_requests,
            python_auth_requests,
            java_auth_results,
            python_auth_results,
        )

    print("")
    if problems:
        print(f"发现 {len(problems)} 项差异：")
        for problem in problems:
            print(f"  - {problem}")
        return 2
    print("结论：请求形状、重试行为与认证头构造一致。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
