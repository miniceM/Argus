#!/usr/bin/env python3
"""跨实现结论对拍：Java 冻结/执行的结果 vs Python 真实判定模块。

对拍三件事，粒度从小到大：

1. **条目指标值**：Java 落库的每个 `evaluator_id` 值，与 Python 真实评测函数对
   同一份 `output` / `expected_output` 的结果逐项比较；
2. **条目结论**：Java 的 `quality_conclusion`，与 Python `evaluate_quality_policy` 的结果比较；
3. **整体结论**：Java 的 Launch 结论，与 Python `aggregate_quality_conclusion` 的比较。

为什么不能只比"最终 pass/fail"：两组实现可能用不同的规则得出同一个结论，
一旦数据变化就会分叉。逐层比较才能定位到底哪一层不一致。

用法：
    python3 scripts/e2e_langfuse.py --dump /tmp/parity.json
    python3 scripts/parity_python_java.py /tmp/parity.json
"""

from __future__ import annotations

import json
import sys
from pathlib import Path
from types import SimpleNamespace

ROOT = Path(__file__).resolve().parents[1]
sys.path.append(str(ROOT / "services/eval-runner"))

from app import evaluators as ev  # noqa: E402
from app.quality_policy import QualityPolicy, evaluate_quality_policy  # noqa: E402
from app.state_machine import aggregate_quality_conclusion  # noqa: E402

# 数值比较容差：两侧都做过程序化浮点运算，按 1e-9 视为相等（不是"差不多就行"）。
EPSILON = 1e-9


def normalize(value: object) -> object:
    """把值归一成可比较形式：浮点统一取 10 位，避免 0.30000000000000004 这类噪声。"""
    if isinstance(value, bool):
        return value
    if isinstance(value, float):
        return round(value, 10)
    return value


def compare_values(expected: object, actual: object) -> bool:
    left, right = normalize(expected), normalize(actual)
    if isinstance(left, float) and isinstance(right, float):
        return abs(left - right) <= EPSILON
    return left == right


def main() -> int:
    if len(sys.argv) < 2:
        print("用法: parity_python_java.py <dump.json>", file=sys.stderr)
        return 1

    dump = json.loads(Path(sys.argv[1]).read_text())
    manifest = dump["manifest"]
    items = dump["items"]

    policy_payload = manifest.get("quality_policy") or {}
    policy = QualityPolicy.from_payload(policy_payload)
    expected_by_id = {
        str(item["id"]): (item.get("expected_output") or {})
        for item in (manifest.get("dataset") or {}).get("items") or []
    }
    registry = ev.default_evaluator_registry

    problems: list[str] = []
    checks = 0

    print("== 1. 条目指标值 ==")
    python_item_conclusions: dict[str, str] = {}
    for item in items:
        dataset_item_id = item["dataset_item_id"]
        status = item.get("status")
        expected_output = expected_by_id.get(dataset_item_id, {})
        java_scores = {row["evaluator_id"]: row for row in item.get("evaluations") or []}

        if status != "succeeded" or item.get("output") is None:
            # 未成功的条目两侧都应是 unknown；这里只记录，不参与指标比较。
            python_item_conclusions[dataset_item_id] = "unknown"
            print(f"  {dataset_item_id}: 跳过（{status}）")
            continue

        typed_results: dict[str, SimpleNamespace] = {}
        for rule in policy.rules:
            evaluator_id = rule.evaluator_id
            if evaluator_id not in java_scores:
                # Java 没落这个指标：可能是 run 级指标，跳过指标比较但交给结论层暴露。
                continue
            fn = registry.get_evaluator_fn(evaluator_id)
            result = fn(output=item["output"], expected_output=expected_output)
            py_value = getattr(result, "value", None)
            py_type = getattr(result, "data_type", None)
            java_row = java_scores[evaluator_id]

            checks += 1
            if not compare_values(py_value, java_row.get("value")):
                problems.append(
                    f"{dataset_item_id}/{evaluator_id}: 值不一致 python={py_value!r} java={java_row.get('value')!r}"
                )
            if py_type and java_row.get("value_type") and str(py_type).upper() != str(java_row["value_type"]).upper():
                problems.append(
                    f"{dataset_item_id}/{evaluator_id}: 类型不一致 python={py_type} java={java_row['value_type']}"
                )
            typed_results[evaluator_id] = SimpleNamespace(
                evaluator_id=evaluator_id,
                status="succeeded",
                value=py_value,
                error_code=None,
                error_message=None,
            )

        decision = evaluate_quality_policy(typed_results, policy)
        python_item_conclusions[dataset_item_id] = decision.conclusion
        java_conclusion = item.get("quality_conclusion")
        checks += 1
        if java_conclusion != decision.conclusion:
            problems.append(
                f"{dataset_item_id}: 条目结论不一致 python={decision.conclusion} java={java_conclusion}"
            )
        print(f"  {dataset_item_id}: {len(typed_results)} 个指标 · python={decision.conclusion} java={java_conclusion}")

    print("\n== 2. 整体结论 ==")
    counts: dict[str, int] = {}
    for conclusion in python_item_conclusions.values():
        counts[conclusion] = counts.get(conclusion, 0) + 1
    python_launch = aggregate_quality_conclusion(counts, len(python_item_conclusions))
    java_launch = dump.get("quality_conclusion")
    checks += 1
    if python_launch != java_launch:
        problems.append(f"整体结论不一致 python={python_launch} java={java_launch}")
    print(f"  条目分布 {counts} → python={python_launch} java={java_launch}")

    print(f"\n共比较 {checks} 项，差异 {len(problems)} 项")
    for problem in problems:
        print(f"  - {problem}")
    if problems:
        return 2
    print("结论：两侧一致。")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
