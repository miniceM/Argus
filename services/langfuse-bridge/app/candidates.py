"""托管 Score 候选发现：纯函数，输入是 SDK 模型的 dict 化结果。

语义必须与 eval-runner 的 `managed_score_candidates.py` 保持一致：
- 只接受 enabled、sampling > 0、filter 同时匹配 observation 名与 environment 的 Rule；
- 只接受 active 且未暂停的 Evaluator；
- Score 名称只有在"真实产生过 EVAL Score"时才算 verified，否则留空由人填。

本模块不访问网络、不缓存、不判定质量，便于逐条对拍。
"""

from __future__ import annotations

import math
from typing import Any

ALLOWED_SCORE_TYPES = frozenset({"boolean", "numeric", "categorical", "text"})
TARGET_OBSERVATION_NAME = "remote-agent-http"


def column_filter_matches(filters: Any, column: str, expected: str) -> bool:
    if isinstance(filters, dict):
        value = filters.get(column)
        if isinstance(value, str):
            return value == expected
        if isinstance(value, list):
            return expected in [str(item) for item in value if isinstance(item, str)]
        return False
    if not isinstance(filters, list):
        return False
    matched = [item for item in filters if isinstance(item, dict) and item.get("column") == column]
    if not matched:
        return False
    for condition in matched:
        operator = str(condition.get("operator") or "any of").strip().lower()
        raw = condition.get("value")
        if isinstance(raw, list):
            values = [str(item) for item in raw if isinstance(item, str)]
        elif isinstance(raw, str):
            values = [raw]
        else:
            values = []
        if operator not in ("any of", "in", "=", "==", "equals", "is") or expected not in values:
            return False
    return True


def normalize_data_type(raw: Any) -> str | None:
    if not isinstance(raw, str):
        return None
    normalized = raw.strip().lower()
    return normalized if normalized in ALLOWED_SCORE_TYPES else None


def latest_verified_score(
    scores: list[dict[str, Any]],
    *,
    rule_id: str,
    evaluator_id: str,
    environment: str,
) -> tuple[str | None, str | None, bool]:
    candidates: list[dict[str, Any]] = []
    for row in scores:
        if not isinstance(row, dict):
            continue
        if row.get("source") != "EVAL" or row.get("environment") != environment:
            continue
        metadata = row.get("metadata")
        if not isinstance(metadata, dict):
            continue
        if metadata.get("evaluation_rule_id") != rule_id:
            continue
        meta_evaluator = metadata.get("evaluator_id")
        if meta_evaluator is not None and meta_evaluator != evaluator_id:
            continue
        name = row.get("name")
        data_type = normalize_data_type(row.get("data_type"))
        if isinstance(name, str) and name.strip() and name == name.strip() and data_type is not None:
            candidates.append(row)
    if not candidates:
        return None, None, False
    candidates.sort(key=lambda row: str(row.get("timestamp") or row.get("created_at") or ""), reverse=True)
    chosen = candidates[0]
    return str(chosen["name"]).strip(), normalize_data_type(chosen.get("data_type")), True


def build_candidates(
    *,
    rules: list[dict[str, Any]],
    evaluators: list[dict[str, Any]],
    scores: list[dict[str, Any]],
    environment: str,
) -> list[dict[str, Any]]:
    evaluators_by_id = {
        str(item["id"]): item
        for item in evaluators
        if isinstance(item, dict) and isinstance(item.get("id"), str) and item["id"].strip()
    }

    results: list[dict[str, Any]] = []
    for rule in rules:
        if not isinstance(rule, dict):
            continue
        rule_id = rule.get("id")
        if not isinstance(rule_id, str) or not rule_id.strip():
            continue
        if rule.get("enabled") is not True:
            continue
        sampling = rule.get("sampling")
        if isinstance(sampling, bool) or not isinstance(sampling, (int, float)) or not math.isfinite(sampling):
            continue
        if sampling <= 0:
            continue
        filters = rule.get("filter")
        if not column_filter_matches(filters, "name", TARGET_OBSERVATION_NAME):
            continue
        if not column_filter_matches(filters, "environment", environment):
            continue

        assignments = rule.get("evaluator_assignments")
        if not isinstance(assignments, list) or not assignments:
            continue

        for assignment in assignments:
            if not isinstance(assignment, dict):
                continue
            evaluator_id = assignment.get("evaluator_id")
            if not isinstance(evaluator_id, str) or not evaluator_id.strip():
                continue
            evaluator = evaluators_by_id.get(evaluator_id)
            if evaluator is not None:
                if evaluator.get("status") not in (None, "active") or evaluator.get("paused_at") is not None:
                    continue
                evaluator_name = str(evaluator.get("name") or evaluator_id)
                evaluator_type = str(evaluator.get("type") or "unknown")
                output_definition = evaluator.get("output_definition")
                declared_type = (
                    normalize_data_type(output_definition.get("data_type"))
                    if isinstance(output_definition, dict)
                    else None
                )
            else:
                evaluator_name = evaluator_id
                evaluator_type = "unknown"
                declared_type = None

            score_name, verified_type, verified = latest_verified_score(
                scores,
                rule_id=rule_id,
                evaluator_id=evaluator_id,
                environment=environment,
            )
            results.append(
                {
                    "rule_id": rule_id,
                    "evaluator_id": evaluator_id,
                    "evaluator_name": evaluator_name,
                    "evaluator_type": evaluator_type,
                    "data_type": verified_type if verified else declared_type,
                    "score_name": score_name if verified else None,
                    "verified": verified,
                    "enabled": True,
                    "sampling": float(sampling),
                }
            )
    return results
