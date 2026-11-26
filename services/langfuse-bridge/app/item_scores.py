"""把 Argus 的条目级评分写成 Langfuse Score。

为什么必须写：Langfuse 的实验对比页是按 **score 名称**成列的。不写分数时页面只会显示
`No scores selected`，两轮实验并排也没有任何指标可比——这正是"跳过去看不到对比"的真正原因，
不是链接拼错了。

与 Python 版口径保持一致：
- 只有**数值**（含布尔 0/1）能写成分数；文本/分类不硬造数字，直接跳过。
- score id 用确定性拼法（run + 条目 + 指标名），重复同步是 upsert 而不是新增一条。
- 挂在条目的**根 observation** 上（`observation_id`），这样对比页能把分数、trace、输出对齐。
"""

from __future__ import annotations

import logging
from typing import Any

logger = logging.getLogger(__name__)


def _score_id(run_name: str, dataset_item_id: str, name: str) -> str:
    """确定性 id：同一轮重复同步覆盖同一条分数，不会越积越多。"""
    return f"score:{run_name}:{dataset_item_id}:{name}"


def write_item_scores(
    client: Any,
    *,
    run_name: str,
    environment: str | None,
    items: list[Any],
    span_ids: dict[str, str],
) -> tuple[int, int]:
    """返回 (写入数, 跳过数)。

    单条失败不阻断其余条目：分数是"分析投影"，不能因为它失败就让整次同步报错。
    """
    written = 0
    skipped = 0
    for item in items:
        scores = getattr(item, "scores", None) or []
        if not scores:
            continue
        observation_id = span_ids.get(item.dataset_item_id)
        for score in scores:
            value = getattr(score, "value", None)
            if not isinstance(value, (int, float)) or isinstance(value, bool):
                skipped += 1
                continue
            # 注意：SDK 会把显式 None 原样发出去，Langfuse 对 data_type=null 直接 400。
            # 所以可选参数只在有值时才传（这是踩过的坑，不是洁癖）。
            kwargs: dict[str, Any] = {
                "id": _score_id(run_name, item.dataset_item_id, score.name),
                "name": score.name,
                "value": float(value),
                "trace_id": item.trace_id,
                "request_options": {"max_retries": 0},
            }
            if observation_id:
                kwargs["observation_id"] = observation_id
            if getattr(score, "data_type", None):
                kwargs["data_type"] = score.data_type
            if getattr(score, "comment", None):
                kwargs["comment"] = score.comment
            if getattr(score, "metadata", None):
                kwargs["metadata"] = score.metadata
            if environment:
                kwargs["environment"] = environment
            try:
                client.api.scores.create(**kwargs)
                written += 1
            except Exception as exc:  # noqa: BLE001
                # 409/400：同 id 已存在但内容不同（重算过）——算跳过，不当失败刷屏
                status = getattr(exc, "status_code", None)
                if status in (400, 409):
                    skipped += 1
                else:
                    skipped += 1
                    logger.warning(
                        "写入 score 失败 run=%s item=%s name=%s status=%s",
                        run_name,
                        item.dataset_item_id,
                        score.name,
                        status,
                    )
    return written, skipped
