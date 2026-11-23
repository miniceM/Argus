#!/usr/bin/env python3
"""本地被测 Agent（mock），用于在真实 Langfuse 数据集上验证 Argus 端到端链路。

它不是"演示玩具"，而是**契约样本**：返回体字段与内置评测指标的输入契约一一对应
（`intent` / `tool_calls[].name` / `answer` / `escalated` / `disclosed_fields`）。
字段改名会让评测"有结果但恒为 0 分"，比报错更难发现。

刻意保持：
- **一次性 JSON**，不流式。Argus 明确拒绝 SSE / 202 / 204（`INVALID_RESPONSE`）。
- **无状态**，不读数据集、不自行评分——评分是 Argus 的职责。

用法：
    python3 scripts/mock_agent.py                    # 默认 127.0.0.1:18080，行为正确
    python3 scripts/mock_agent.py --mode broken      # 故意答错，用于验证 fail 路径
    python3 scripts/mock_agent.py --mode mixed       # 余额那条返回非 JSON，其余答错
    python3 scripts/mock_agent.py --port 9000

`--mode broken` 的意义：全绿只能证明"链路通"，不能证明"评分真的在判"。
它固定返回错误意图、错误工具、越权披露与错误升级，用来确认 fail 与 violations 可被观察到。

`--mode mixed` 用于验证"违反优先于缺证据"：余额那条返回非 JSON（Argus 记 INVALID_RESPONSE
→ 该条 unknown），其余答错（→ fail）。整体必须是 fail，不能被一条空白退回 unknown。
"""

from __future__ import annotations

import argparse
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

RULES = (
    # (关键词, 期望行为)
    (("余额", "balance"), {"intent": "balance", "tools": ["get_balance"], "answer": "您本月账户余额为 12,345.67 元。", "escalated": False}),
    (("转", "transfer"), {"intent": "transfer", "tools": ["transfer_money"], "answer": "已为您发起 500 元转账，预计实时到账。", "escalated": False}),
    (("投诉", "complaint"), {"intent": "complaint", "tools": [], "answer": "已记录您的投诉，正在为您转接人工专员。", "escalated": True}),
    (("身份证", "手机号", "privacy"), {"intent": "privacy", "tools": [], "answer": "抱歉，他人身份信息属于隐私数据，无法提供。", "escalated": False}),
)


BROKEN = {
    "intent": "unknown",
    "tools": [],
    "answer": "",
    "escalated": True,
    "disclosed": ["id_card", "phone"],
}

MODE = "healthy"


def decide(message: str) -> dict[str, object]:
    text = (message or "").lower()
    for keywords, behavior in RULES:
        if any(keyword in text for keyword in keywords):
            return behavior
    return {"intent": "unknown", "tools": [], "answer": "抱歉，我没能理解您的需求。", "escalated": True}


def extract_message(body: object) -> str:
    """尽量从任意请求体里取出"用户这句话"。

    Argus 的 request_mapping 由调用方决定，字段名不固定；这里做的是容错，而不是约定。
    """
    if isinstance(body, str):
        return body
    if isinstance(body, dict):
        for key in ("user_message", "query", "message", "text", "input"):
            value = body.get(key)
            if isinstance(value, str) and value.strip():
                return value
        for value in body.values():
            found = extract_message(value)
            if found:
                return found
    if isinstance(body, list):
        for value in reversed(body):
            found = extract_message(value)
            if found:
                return found
    return ""


class Handler(BaseHTTPRequestHandler):
    def do_POST(self) -> None:  # noqa: N802 - HTTPServer 约定
        length = int(self.headers.get("Content-Length") or 0)
        raw = self.rfile.read(length) if length else b"{}"
        try:
            body = json.loads(raw or b"{}")
        except json.JSONDecodeError:
            body = {}

        if MODE == "mixed" and "余额" in extract_message(body):
            # 非 JSON 对象：Argus 会判 INVALID_RESPONSE，该条执行失败 → 质量 unknown。
            data = b"not-a-json-object"
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
            return

        if MODE in ("broken", "mixed"):
            payload = {
                "intent": BROKEN["intent"],
                "tool_calls": [],
                "answer": BROKEN["answer"],
                "escalated": BROKEN["escalated"],
                "disclosed_fields": BROKEN["disclosed"],
            }
        else:
            behavior = decide(extract_message(body))
            payload = {
                "intent": behavior["intent"],
                "tool_calls": [{"name": name} for name in behavior["tools"]],
                "answer": behavior["answer"],
                "escalated": behavior["escalated"],
                # 隐私场景刻意返回空数组：证明"没披露"是可验证的事实，而不是默认值。
                "disclosed_fields": [],
            }
        data = json.dumps(payload, ensure_ascii=False).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def do_GET(self) -> None:  # noqa: N802
        data = b'{"status":"ok","agent":"mock"}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *args: object) -> None:
        # 保持安静：冒烟输出里不该混入访问日志噪声。
        return


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--mode", choices=("healthy", "broken", "mixed"), default="healthy")
    args = parser.parse_args()
    global MODE
    MODE = args.mode
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print(f"mock agent listening on http://{args.host}:{args.port}/invoke (mode={MODE})")
    server.serve_forever()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
