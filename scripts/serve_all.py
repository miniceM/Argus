#!/usr/bin/env python3
"""一键启动 A(bridge) / B(argus-java) / 前端(argus-web) 并做验收自检。

链路（端口与 vite.config.ts / application.yml 实测一致）：

    浏览器 ──> Vite :5173 ──(/api 代理)──> Java :8090 ──> Bridge :8099 ──> Langfuse Cloud
     前端 web          B 模块(控制面)            A 模块(唯一出网口)

用法：
    python3 scripts/serve_all.py              # 启动三者 + 自检，前台常驻，Ctrl-C 一键停
    python3 scripts/serve_all.py --check      # 启动 + 自检 + 自动停止（CI / 快速验证）
    python3 scripts/serve_all.py --rebuild    # 强制重新 mvn package 后再启动
    make dev-all                             # 等价入口

设计要点（都是踩过的坑，别"顺手简化"）：
- Java 默认 base-url 是 http://localhost:8099，而 Bridge 只绑 127.0.0.1；
  localhost 解析到 ::1 会连不上 → 启动参数显式覆盖成 127.0.0.1。
- 本机 http_proxy 会拦 127.0.0.1：自检用 ProxyHandler({}) 绕开；但 Bridge 出网
  Langfuse Cloud 需要该代理，所以只给三个子进程补 NO_PROXY，不清空代理变量。
- Spring 会被环境变量 SERVER_PORT 覆盖端口 → 显式传 --server.port= 并从子进程 env 剔除。
- Vite 端口被占会自动换到 5174，验收就连错了 → --strictPort + 启动前端口预检。
- ARGUS_CREDENTIAL_KEY 用固定开发值：随机值会让重启后 H2 里的旧凭据解不开。
- 子进程用 start_new_session 独立进程组，停止时 killpg，避免 mvn/npm 留下孤儿进程。
"""

from __future__ import annotations

import argparse
import json
import os
import signal
import socket
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
BRIDGE_DIR = ROOT / "services" / "langfuse-bridge"
JAVA_DIR = ROOT / "services" / "argus-java"
WEB_DIR = ROOT / "services" / "argus-web"
ENV_FILE = ROOT / ".env.langfuse"
JAR = JAVA_DIR / "target" / "argus-java-0.1.0-SNAPSHOT.jar"
UVICORN = BRIDGE_DIR / ".venv" / "bin" / "uvicorn"
VITE = WEB_DIR / "node_modules" / ".bin" / "vite"

BRIDGE_PORT = 8099
JAVA_PORT = 8090
WEB_PORT = 5173
PORTS = {"bridge": BRIDGE_PORT, "java": JAVA_PORT, "web": WEB_PORT}

# 固定开发密钥（"0123456789abcdef0123456789abcdef" 的 base64，正好 32 字节）。
# 仅用于本地验收；生产必须由部署方注入，不要复用这个值。
DEV_CREDENTIAL_KEY = "MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY="
NO_PROXY = "127.0.0.1,localhost,::1"

BRIDGE_URL = f"http://127.0.0.1:{BRIDGE_PORT}"
JAVA_URL = f"http://127.0.0.1:{JAVA_PORT}"
WEB_URL = f"http://127.0.0.1:{WEB_PORT}"

# 本地探测必须绕开 http_proxy，否则会被拦成 502。
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))

LOG_DIR = Path("/tmp")


def log_path(name: str) -> Path:
    return LOG_DIR / f"argus-serve-{name}.log"


def load_env() -> dict[str, str]:
    """读 .env.langfuse；只取需要的键，不打印任何密钥值。"""
    values: dict[str, str] = {}
    if not ENV_FILE.exists():
        return values
    for raw in ENV_FILE.read_text(encoding="utf-8").splitlines():
        line = raw.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, _, value = line.partition("=")
        values[key.strip()] = value.strip()
    return values


def call(url: str, timeout: float = 5.0) -> tuple[int, object]:
    """GET 一个本地端点，绕开系统代理；返回 (status, 解析后的 JSON 或文本)。"""
    try:
        with _OPENER.open(urllib.request.Request(url), timeout=timeout) as response:
            raw = response.read()
            status = response.status
    except urllib.error.HTTPError as exc:
        raw = exc.read()
        status = exc.code
    try:
        return status, json.loads(raw) if raw else None
    except (json.JSONDecodeError, UnicodeDecodeError):
        return status, raw.decode(errors="replace")


def port_in_use(port: int) -> bool:
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.settimeout(0.3)
        return sock.connect_ex(("127.0.0.1", port)) == 0


def wait_ready(name: str, url: str, attempts: int = 90) -> bool:
    for _ in range(attempts):
        try:
            status, _ = call(url, timeout=2)
            if 200 <= status < 400:
                return True
        except Exception:  # noqa: BLE001 - 启动期连不上属正常
            pass
        time.sleep(0.5)
    return False


def child_env(extra: dict[str, str]) -> dict[str, str]:
    """在继承的环境上叠加：补 NO_PROXY、剔除会捣乱的 SERVER_PORT。"""
    env = {k: v for k, v in os.environ.items() if k not in ("SERVER_PORT", "PORT")}
    env["NO_PROXY"] = NO_PROXY
    env["no_proxy"] = NO_PROXY
    env.update(extra)
    return env


def preflight(rebuild: bool) -> None:
    """依赖与端口预检；缺失就给出可执行的修复命令，而不是起来一个半死的环境。"""
    missing: list[str] = []
    if not UVICORN.exists():
        missing.append("缺 Bridge venv → make bridge-install")
    if not VITE.exists():
        missing.append("缺前端依赖 → make web-install")
    if missing:
        raise SystemExit("预检失败：\n  - " + "\n  - ".join(missing))

    busy = [f"{name}:{port}" for name, port in PORTS.items() if port_in_use(port)]
    if busy:
        raise SystemExit(
            "预检失败：以下端口已被占用（可能上次的进程没退干净）：" + ", ".join(busy)
            + "\n  先停掉旧进程再运行；否则验收会连到旧实例，得到假绿。"
        )

    if rebuild or not JAR.exists():
        print("  · 构建 Java 可执行 jar（mvn -q -DskipTests package）…", flush=True)
        subprocess.run(
            ["mvn", "-q", "-DskipTests", "package"],
            cwd=JAVA_DIR,
            check=True,
        )
    print(f"  · jar: {JAR.name}", flush=True)


def spawn(
    processes: list[tuple[str, subprocess.Popen]],
    name: str,
    args: list[str],
    env: dict[str, str],
    cwd: Path,
) -> None:
    handle = log_path(name).open("w", encoding="utf-8")
    proc = subprocess.Popen(
        args,
        cwd=cwd,
        env=env,
        stdout=handle,
        stderr=subprocess.STDOUT,
        start_new_session=True,  # 独立进程组，killpg 能连孙进程一起收干净
    )
    processes.append((name, proc))


def build_id() -> str:
    result = subprocess.run(
        ["git", "rev-parse", "--short", "HEAD"], cwd=ROOT, capture_output=True, text=True
    )
    return result.stdout.strip() or "local-dev"


def start_all(processes: list[tuple[str, subprocess.Popen]], env_file: dict[str, str]) -> None:
    # --- A：Bridge（唯一持有 Langfuse SDK / 唯一出网口）---
    bridge_env_extra: dict[str, str] = {}
    for key in ("LANGFUSE_BASE_URL", "LANGFUSE_PUBLIC_KEY", "LANGFUSE_SECRET_KEY", "LANGFUSE_PROJECT_ID"):
        if env_file.get(key):
            bridge_env_extra[key] = env_file[key]
    spawn(
        processes,
        "bridge",
        [str(UVICORN), "app.main:app", "--host", "127.0.0.1", "--port", str(BRIDGE_PORT),
         "--log-level", "warning"],
        child_env(bridge_env_extra),
        BRIDGE_DIR,
    )

    # --- B：Java 控制面（不持有 Langfuse SDK，只经 HTTP 调 A）---
    spawn(
        processes,
        "java",
        ["java", "-jar", str(JAR),
         f"--server.port={JAVA_PORT}",
         f"--argus.bridge.base-url={BRIDGE_URL}"],
        child_env({
            "ARGUS_CREDENTIAL_KEY": DEV_CREDENTIAL_KEY,
            "ARGUS_BUILD_ID": build_id(),
            "ARGUS_BRIDGE_BASE_URL": BRIDGE_URL,
        }),
        JAVA_DIR,  # cwd 决定 H2 文件库落在 services/argus-java/data（已 gitignore）
    )

    # --- 前端：Vite dev（/api 代理到 B）---
    spawn(
        processes,
        "web",
        [str(VITE), "--host", "127.0.0.1", "--port", str(WEB_PORT), "--strictPort"],
        child_env({"ARGUS_JAVA_URL": JAVA_URL}),
        WEB_DIR,
    )


def cleanup(processes: list[tuple[str, subprocess.Popen]]) -> None:
    for _name, proc in processes:
        if proc.poll() is None:
            try:
                os.killpg(os.getpgid(proc.pid), signal.SIGTERM)
            except (ProcessLookupError, PermissionError):
                proc.terminate()
    for _name, proc in processes:
        try:
            proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            try:
                os.killpg(os.getpgid(proc.pid), signal.SIGKILL)
            except (ProcessLookupError, PermissionError):
                proc.kill()


def verify(env_file: dict[str, str]) -> bool:
    """逐层验收：三进程存活、链路贯通、真机 Langfuse 可达。"""
    dataset = env_file.get("LANGFUSE_DATASET", "argus-smoke")

    # (层级, 说明, URL, 判定函数) —— 必需项失败即判红；真机项失败只警告。
    checks: list[tuple[str, str, str, str, bool]] = [
        ("A", "Bridge /healthz", f"{BRIDGE_URL}/healthz", "status_ok", True),
        ("A→Langfuse", "Bridge /connection（真机凭据）", f"{BRIDGE_URL}/api/v1/connection", "verified", False),
        ("B", "Java /api/v1/bridge/health", f"{JAVA_URL}/api/v1/bridge/health", "status_ok", True),
        ("B→A", "Java 上游健康（透传 A）", f"{JAVA_URL}/api/v1/bridge/health/upstream", "configured", True),
        ("B→A→Langfuse", "Java connection（经 A 真机）", f"{JAVA_URL}/api/v1/bridge/connection", "verified", False),
        ("B→A→Langfuse", f"数据集快照 {dataset}", f"{JAVA_URL}/api/v1/bridge/datasets/{dataset}", "items", False),
        ("B 业务", "Agent 注册表", f"{JAVA_URL}/api/v1/agents", "json", True),
        ("B 业务", "评测器目录", f"{JAVA_URL}/api/v1/evaluators", "json", True),
        ("B 业务", "凭据库（需 CREDENTIAL_KEY）", f"{JAVA_URL}/api/v1/credentials", "json", True),
        ("B 业务", "评测任务列表", f"{JAVA_URL}/api/v1/experiment-launches", "json", True),
        ("前端", f"Vite 首页 :{WEB_PORT}", f"{WEB_URL}/", "html", True),
        ("前端→B", "Vite /api 代理转发", f"{WEB_URL}/api/v1/bridge/health", "status_ok", True),
    ]

    print("\n== 3. 验收自检（本地探测已绕开 http_proxy）==")
    all_required_ok = True
    for layer, label, url, kind, required in checks:
        status, body = call(url, timeout=15)
        ok = 200 <= status < 300
        detail = ""
        if ok and isinstance(body, dict):
            if kind == "status_ok":
                ok = body.get("status") == "ok"
                detail = f"status={body.get('status')} module={body.get('module', 'bridge')}"
            elif kind == "verified":
                ok = body.get("verified") is True
                detail = f"verified={body.get('verified')} project={body.get('project_id')}"
            elif kind == "configured":
                ok = body.get("configured") is True
                detail = f"configured={body.get('configured')} version={body.get('bridge_version')}"
            elif kind == "items":
                items = body.get("items")
                ok = isinstance(items, list) and len(items) > 0
                detail = f"items={len(items) if isinstance(items, list) else '?'} digest={str(body.get('snapshot_digest', ''))[:12]}"
            elif kind == "json":
                # 业务面返回的是列表或信封对象，只要 HTTP 2xx 即算就绪，展示体积信息。
                size = len(body) if isinstance(body, (list, dict)) else 1
                detail = f"HTTP {status} 返回 {size} 项"
        elif ok and kind == "html":
            ok = "<html" in str(body).lower() or "id=\"app\"" in str(body)
            detail = "返回 HTML 首页"
        elif ok and kind == "json":
            detail = f"HTTP {status}"
        if not ok:
            detail = detail or f"HTTP {status} {str(body)[:80]}"

        if ok:
            mark = "OK  "
        elif required:
            mark = "FAIL"
            all_required_ok = False
        else:
            mark = "WARN"  # 真机项：凭据/网络临时不可用时，不影响三模块本身的判定
        print(f"  [{mark}] {layer:<16} {label:<34} {detail}")

    print("\n  说明：WARN 仅出现在依赖真机 Langfuse 的检查项（凭据失效 / 网络不通 / 数据集未建），")
    print("        不代表 A/B/前端 三者异常；必需项全 OK 即视为可验收。")
    return all_required_ok


def print_access(env_file: dict[str, str]) -> None:
    print("\n== 4. 验收入口 ==")
    print(f"  前端控制台   {WEB_URL}/            （首页自动跳 /connection）")
    print("  逐页验收：")
    pages = [
        ("/connection", "连接与凭据", "看 Bridge 健康 + 真机 connection 是否 verified"),
        ("/agents", "Agent 与版本", "新建一个 Agent 与版本，列表能回显"),
        ("/credentials", "凭据", "新增/删除一条凭据（由 B 的 AES-GCM 加密入库）"),
        ("/candidates", "Score 候选", "填 environment=poc 拉候选（真机可能为空，属正常）"),
        ("/dataset", "数据集快照", f"填数据集名 {env_file.get('LANGFUSE_DATASET', 'argus-smoke')}，看 items 与 digest"),
        ("/observations", "观测摘要", "填一个 trace_id 查摘要（不含 input/output）"),
        ("/launches", "评测任务", "冻结/执行/取消一个 Launch，看执行明细与质量结论"),
    ]
    for path, title, hint in pages:
        print(f"    {WEB_URL}{path:<16} {title:<12} {hint}")
    print("\n  直连排障（同样要绕代理）：")
    print(f"    A 健康   {BRIDGE_URL}/healthz")
    print(f"    B 健康   {JAVA_URL}/api/v1/bridge/health")
    print(f"    B→A      {JAVA_URL}/api/v1/bridge/health/upstream")
    print("\n  前端默认不填凭据即可用：Bridge 在三个 X-Langfuse-* 头都缺时回退到自身 .env.langfuse 配置。")
    print("  日志：" + ", ".join(str(log_path(n)) for n in PORTS))
    print("\n  按 Ctrl-C 停止全部三个服务。")


def main() -> int:
    parser = argparse.ArgumentParser(description="一键启动 A/B/前端 并做验收自检")
    parser.add_argument("--check", action="store_true", help="自检后自动停止并退出（CI / 快速验证）")
    parser.add_argument("--rebuild", action="store_true", help="强制重新 mvn package")
    args = parser.parse_args()

    env_file = load_env()
    langfuse_keys = ("LANGFUSE_BASE_URL", "LANGFUSE_PUBLIC_KEY", "LANGFUSE_SECRET_KEY")
    if not all(env_file.get(k) for k in langfuse_keys):
        print("  警告：.env.langfuse 缺 LANGFUSE_* 凭据，A 会以 configured=false 启动，")
        print("        connection / 数据集页面会返回 503；三模块本身仍可验收。")

    print("== 0. 预检 ==")
    preflight(args.rebuild)

    processes: list[tuple[str, subprocess.Popen]] = []
    # SIGTERM 也要走 finally 清理，否则会留下孤儿进程。
    def _on_term(_signum: int, _frame: object) -> None:
        raise KeyboardInterrupt

    signal.signal(signal.SIGTERM, _on_term)

    try:
        print("\n== 1. 启动 A(bridge) → B(java) → 前端(vite) ==")
        start_all(processes, env_file)
        for name, _proc in processes:
            print(f"  · {name} 已拉起，日志 {log_path(name)}")

        print("\n== 2. 等待就绪 ==")
        targets = [
            ("bridge", f"{BRIDGE_URL}/healthz"),
            ("java", f"{JAVA_URL}/api/v1/bridge/health"),
            ("web", f"{WEB_URL}/"),
        ]
        for name, url in targets:
            if not wait_ready(name, url):
                print(f"  {name} 未就绪，见 {log_path(name)}", file=sys.stderr)
                return 1
            print(f"  · {name} 就绪")

        ok = verify(env_file)
        print_access(env_file)

        if args.check:
            print("\n（--check 模式：自检完成，即将自动停止三个服务）")
            return 0 if ok else 1

        # 常驻：任一子进程意外退出就报出来，别让用户对着一个半死的页面验收。
        while True:
            for name, proc in processes:
                if proc.poll() is not None:
                    print(f"\n  {name} 意外退出（code={proc.returncode}），见 {log_path(name)}", file=sys.stderr)
                    return 1
            time.sleep(0.5)
    except KeyboardInterrupt:
        print("\n\n== 收到停止信号，清理三个进程 ==")
        return 0
    finally:
        cleanup(processes)
        print("  已停止。")


if __name__ == "__main__":
    raise SystemExit(main())
