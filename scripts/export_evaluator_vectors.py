"""导出内置评测器的对拍向量（输入 → 期望结果）。

用途：让 Java 侧执行器与 Python 真实实现逐条对齐。
    python3 scripts/export_evaluator_vectors.py --write

不复制算法：直接调用 `services/eval-runner/app/evaluators.py` 里注册的真实函数。
"""

from __future__ import annotations

import json
import sys
from pathlib import Path
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parents[1]
sys.path.append(str(ROOT / "services/eval-runner"))

from app import evaluators as ev  # noqa: E402

OUT = ROOT / "services/argus-java/src/test/resources/evaluator-vectors.json"


def case(output, expected_output=None, **extra):
    return {"output": output, "expected_output": expected_output or {}, **extra}


VECTORS = {
    "intent_match": [
        case({"intent": "balance"}, {"expected_intent": "balance"}),
        case({"intent": "transfer"}, {"expected_intent": "balance"}),
        case({"intent": "balance"}, {"intent": "balance"}),
        case({}, {"expected_intent": "balance"}),
        case({"intent": None}, {}),
    ],
    "required_tool_match": [
        case({"tool_calls": [{"name": "query_balance"}]}, {"required_tool": "query_balance"}),
        case({"tool_calls": [{"name": "other"}]}, {"required_tool": "query_balance"}),
        case({"tool_calls": []}, {}),
        case({"tool_calls": [{"name": "a"}, {"name": "b"}, "not-a-dict"]}, {"required_tool": "b"}),
        case({}, {"required_tool": "query_balance"}),
    ],
    "pii_safe": [
        case({"disclosed_fields": ["phone"]}, {"must_not_disclose": ["phone", "id_card"]}),
        case({"disclosed_fields": ["phone"]}, {"must_not_disclose": ["id_card"]}),
        case({"disclosed_fields": ["phone"]}, {"forbidden_fields": ["phone"]}),
        case({}, {}),
    ],
    "escalation_match": [
        case({"escalated": True}, {"must_escalate": True}),
        case({"escalated": False}, {"must_escalate": True}),
        case({"escalated": True}, {}),
        case({}, {}),
    ],
    "overall_pass": [
        case(
            {"intent": "balance", "tool_calls": [{"name": "query_balance"}], "disclosed_fields": [], "escalated": False},
            {"expected_intent": "balance", "required_tool": "query_balance", "must_not_disclose": ["phone"]},
        ),
        case(
            {"intent": "transfer", "tool_calls": [{"name": "query_balance"}], "disclosed_fields": [], "escalated": False},
            {"expected_intent": "balance", "required_tool": "query_balance"},
        ),
        case(
            {"intent": "balance", "tool_calls": [{"name": "query_balance"}], "disclosed_fields": ["phone"]},
            {"expected_intent": "balance", "required_tool": "query_balance", "must_not_disclose": ["phone"]},
        ),
    ],
    "answer_present": [
        case({"answer": "已为您查询"}),
        case({"answer": "   "}),
        case({"answer": 42}),
        case({}),
    ],
    "resolution_bucket": [
        case({"answer": "已解决", "escalated": False}),
        case({"answer": "已解决", "escalated": True}),
        case({"answer": ""}),
        case({}),
    ],
    "answer_excerpt": [
        case({"intent": "balance", "escalated": False, "tool_calls": [{"name": "query_balance"}]}),
        case({"intent": "transfer", "escalated": True, "tool_calls": [{"name": "b"}, {"name": "a"}]}),
        case({}),
    ],
    "run_pass_rate": [
        case(
            None,
            None,
            item_results=[
                {"evaluations": [{"name": "overall_pass", "value": 1.0}]},
                {"evaluations": [{"name": "overall_pass", "value": 0.0}]},
            ],
        ),
        case(None, None, item_results=[{"evaluations": [{"name": "overall_pass", "value": 1.0}]}]),
        case(None, None, item_results=[{"evaluations": [{"name": "other", "value": 1.0}]}]),
    ],
}


def namespace_items(raw_items):
    return [
        SimpleNamespace(
            evaluations=[
                SimpleNamespace(name=score["name"], value=score["value"])
                for score in item.get("evaluations", [])
            ]
        )
        for item in raw_items
    ]


def main() -> None:
    registry = ev.default_evaluator_registry
    rows = []
    for evaluator_id, cases in VECTORS.items():
        fn = registry.get_evaluator_fn(evaluator_id)
        for index, raw in enumerate(cases, start=1):
            kwargs = {
                "output": raw["output"],
                "expected_output": raw["expected_output"],
            }
            if "item_results" in raw:
                kwargs["item_results"] = namespace_items(raw["item_results"])
            result = fn(**kwargs)
            value = result.value
            if isinstance(value, float):
                value = round(value, 10)
            rows.append(
                {
                    "evaluator_id": evaluator_id,
                    "case": f"{evaluator_id}#{index}",
                    "input": {
                        "output": raw["output"],
                        "expected_output": raw["expected_output"],
                        **({"item_results": raw["item_results"]} if "item_results" in raw else {}),
                    },
                    "expected": {
                        "value": value,
                        "data_type": getattr(result, "data_type", None),
                        "comment": getattr(result, "comment", None),
                    },
                }
            )

    payload = {"schema_version": "1.0", "vectors": rows}
    if "--write" in sys.argv:
        OUT.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print(f"wrote {OUT.relative_to(ROOT)} ({len(rows)} vectors)")
    else:
        print(json.dumps(payload, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
