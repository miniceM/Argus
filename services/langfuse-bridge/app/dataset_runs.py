"""把 Argus 的一次评测写成 Langfuse Dataset Run。

为什么要有这一层：Langfuse 的"对比详情页"是
`/project/{project_id}/datasets/{dataset_id}/runs/{run_id}`，其中 `run_id` 只能由
Langfuse 侧创建（dataset run item 落库后才有）。Java 控制面不直接碰 Langfuse，
所以由 Bridge 负责：
1. 为每个条目按给定 trace_id 写一条 trace（见 run_traces.py）；
2. 建 dataset run item，把 trace 挂到 run 上；
3. 反查 run_id / dataset_id，返回可拼接的路径。

幂等策略：重复创建同一条 run item 会被 Langfuse 拒绝，这里记为 `items_skipped`，
不当作失败——重试同步时这是正常路径。
"""

from __future__ import annotations

import logging
from typing import Any

from .config import Settings
from .gateway import BridgeError
from .models import DatasetRunRequest, DatasetRunResponse
from .run_traces import emit_run_traces

logger = logging.getLogger(__name__)


def _project_id(client: Any, settings: Settings) -> str:
    if settings.project_id:
        return settings.project_id
    projects = client.api.projects.get(request_options={"max_retries": 0})
    data = getattr(projects, "data", None) or []
    if not data:
        raise BridgeError("LANGFUSE_PROJECT_UNRESOLVED", "无法解析 Langfuse 项目", 502)
    return data[0].id


def write_dataset_run(settings: Settings, client: Any, request: DatasetRunRequest) -> DatasetRunResponse:
    if not settings.configured:
        raise BridgeError("BRIDGE_NOT_CONFIGURED", "未配置 Langfuse 连接信息", 503)
    if not request.items:
        raise BridgeError("EMPTY_DATASET_RUN", "数据集运行不包含任何条目", 400)

    traces = emit_run_traces(
        settings,
        run_name=request.run_name,
        environment=request.environment,
        items=request.items,
    )

    linked = 0
    skipped = 0
    failed = 0
    for item in request.items:
        try:
            # SDK 的 create() 直接用关键字参数，不包 request= 对象（写错只会 TypeError，
            # 被计成 failed，看起来像"上游拒绝"，实际是我们的调用方式错了）。
            client.api.dataset_run_items.create(
                run_name=request.run_name,
                run_description=request.description,
                dataset_item_id=item.dataset_item_id,
                trace_id=item.trace_id,
                metadata=item.metadata or None,
                request_options={"max_retries": 0},
            )
            linked += 1
        except Exception as exc:  # noqa: BLE001
            status = getattr(exc, "status_code", None)
            # 400/409/422：条目已存在或不可再绑定；
            # 410：该 Langfuse 已移除 run item 接口（v4）——同样不是"这条数据坏了"。
            if status in (400, 409, 410, 422):
                # 已存在（重试同步）或条目不可再绑定：跳过，不掩盖真实失败计数
                skipped += 1
            else:
                failed += 1
                logger.warning("dataset run item 写入失败: status=%s", status)

    dataset = client.api.datasets.get(dataset_name=request.dataset_name, request_options={"max_retries": 0})
    dataset_id = getattr(dataset, "id", None)
    if not dataset_id:
        raise BridgeError("DATASET_NOT_FOUND", "Langfuse 中找不到该数据集", 404)

    try:
        runs = client.api.datasets.get_runs(
            dataset_name=request.dataset_name, limit=100, request_options={"max_retries": 0}
        )
    except Exception as exc:  # noqa: BLE001
        # Langfuse Cloud v4 已移除 v3 的 dataset run 接口（410 LANGFUSE_V3_API_REMOVED）。
        # 自建 v3 仍然支持。此处不把整次同步判为失败：trace 已经写进去了，
        # 只是没有"对比详情页"可跳，调用方需要知道这个差异。
        status = getattr(exc, "status_code", None)
        if status == 410:
            return DatasetRunResponse(
                accepted=True,
                sync_mode="TRACES_ONLY",
                unsupported_reason="LANGFUSE_V3_API_REMOVED",
                run_name=request.run_name,
                run_id="",
                dataset_id=dataset_id,
                run_url_path="",
                traces=traces,
                items_linked=linked,
                items_skipped=skipped,
                items_failed=failed,
            )
        raise
    run = next((row for row in (getattr(runs, "data", None) or []) if row.name == request.run_name), None)
    if run is None:
        # 条目全被跳过且 run 从未建成功时会出现：说明这次同步没有产生任何可用证据
        if linked == 0 and skipped > 0:
            return DatasetRunResponse(
                sync_mode="TRACES_ONLY",
                unsupported_reason="RUN_NOT_CREATED",
                accepted=False,
                run_name=request.run_name,
                run_id="",
                dataset_id=dataset_id,
                run_url_path="",
                traces=traces,
                items_linked=0,
                items_skipped=skipped,
                items_failed=failed,
            )
        raise BridgeError("DATASET_RUN_NOT_VISIBLE", "运行已写入但暂不可见，请稍后重试", 502)

    project_id = _project_id(client, settings)
    return DatasetRunResponse(
        accepted=failed == 0,
        run_name=request.run_name,
        run_id=run.id,
        dataset_id=dataset_id,
        run_url_path=f"/project/{project_id}/datasets/{dataset_id}/runs/{run.id}",
        traces=traces,
        items_linked=linked,
        items_skipped=skipped,
        items_failed=failed,
    )
