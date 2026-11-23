"""导出 Java 侧需要对齐的测量语义（builtin evaluator 目录 + 质量策略摘要）。

用途：
1. 生成 `services/argus-java/src/main/resources/evaluator-catalog.json`；
2. 打印质量策略摘要的期望值，供 Java 对拍用例使用。

只在 Python 侧语义变更时手动运行：
    python3 scripts/export_measurement_fixtures.py --write
不带 `--write` 时只打印，不改文件。

注意：这里**不复制算法**——测量 payload 与 digest 都由真实模块计算，
Java 启动时会重算 digest 并与目录中的 `content_digest` 比对，任何漂移都会启动失败。
"""

from __future__ import annotations

import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.append(str(ROOT / "services/eval-runner"))

from app import evaluators as ev  # noqa: E402
from app.quality_policy import QualityRule, freeze_quality_policy  # noqa: E402

CATALOG = ROOT / "services/argus-java/src/main/resources/evaluator-catalog.json"


class _Binding:
    """最小 binding 形状，仅满足 freeze_quality_policy 的校验需要。"""

    def __init__(self, version):
        self.evaluator_id = version.evaluator_id
        self.result_type = version.result_type
        self.direction = version.direction
        self.threshold = version.threshold
        self.critical = version.critical


def build_catalog() -> dict:
    registry = ev.default_evaluator_registry
    versions = registry.list_versions()
    entries = []
    for row in versions:
        version = registry.version(row["id"], row["version"])
        definition = registry.definition(row["id"])
        entries.append(
            {
                "id": version.evaluator_id,
                "name": definition.name,
                "display_description": definition.display_description,
                "default_selected": definition.default_selected,
                "version": version.version,
                "result_type": version.result_type,
                "scope": version.scope,
                "threshold": float(version.threshold),
                "direction": version.direction,
                "critical": bool(version.critical),
                "implementation_ref": version.implementation_ref,
                "executor_type": version.executor_type,
                "input_contract": version.input_contract,
                "output_contract": version.output_contract,
                "param_schema": version.param_schema,
                "category_values": list(version.category_values) if version.category_values else None,
                "ordered_category_values": (
                    list(version.ordered_category_values) if version.ordered_category_values else None
                ),
                "measurement_payload": version.measurement_payload(),
                "content_digest": version.content_digest,
            }
        )
    return {"schema_version": "1.0", "source": "services/eval-runner/app/evaluators.py", "evaluators": entries}


def policy_fixtures() -> dict:
    registry = ev.default_evaluator_registry
    intent = _Binding(registry.version("intent_match", "1.0.0"))
    tools = _Binding(registry.version("required_tool_match", "1.0.0"))

    policy = freeze_quality_policy(
        policy_id="default-all-required",
        version="1.0",
        rules=[
            QualityRule(
                evaluator_id=intent.evaluator_id,
                operator=">=",
                threshold=float(intent.threshold),
                result_type="numeric",
                required=True,
            ),
            QualityRule(
                evaluator_id=tools.evaluator_id,
                operator=">=",
                threshold=float(tools.threshold),
                result_type="numeric",
                required=True,
            ),
        ],
        bindings={intent.evaluator_id: intent, tools.evaluator_id: tools},
        description="默认策略：全部诊断指标均为必要规则，按各自冻结方向判定。",
    )
    return {"payload": policy.payload(), "digest": policy.policy_digest}


def main() -> None:
    catalog = build_catalog()
    if "--write" in sys.argv:
        CATALOG.write_text(
            json.dumps(catalog, ensure_ascii=False, indent=2, sort_keys=True) + "\n", encoding="utf-8"
        )
        print(f"wrote {CATALOG.relative_to(ROOT)} ({len(catalog['evaluators'])} evaluators)")
    else:
        print(json.dumps(catalog, ensure_ascii=False, indent=2, sort_keys=True))

    print("--- policy fixture ---")
    print(json.dumps(policy_fixtures(), ensure_ascii=False, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
