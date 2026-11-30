"""把 Argus 的一次评测同步成 Langfuse 的"实验运行"。

两种 Langfuse 版本的路径不同，必须分流（同一份代码要同时服务内网与 Cloud）：

- **v4（含内网 4.68）**：实验由 trace 上的 `langfuse.experiment.*` 属性在摄入时合成，
  UI 链接是 `/project/{pid}/experiments/results?c=<experiment id>`。
  v3 的 dataset run 接口在 v4 已废弃（Cloud 直接 410），因此**不再调用**。
- **v3**：走 `dataset_run_items` + `datasets/{name}/runs` 反查 run_id，
  链接是 `/project/{pid}/datasets/{ds}/runs/{run}`。

实验 id 的取法：用 run_name 的 sha256 前 16 位（与 Langfuse 自身 16 位 hex 风格一致）。
**确定性**很重要——同一次 Launch 重复同步会落回同一个实验，条目是覆盖而不是新增，
所以"同步失败后重试"不会在 Langfuse 里堆出一串重复实验。
"""

from __future__ import annotations

import hashlib
import logging
import threading
import time
from datetime import UTC
from typing import Any

from .gateway import BridgeError
from .item_scores import write_item_scores
from .models import DatasetRunRequest, DatasetRunResponse
from .run_traces import emit_run_traces

logger = logging.getLogger(__name__)

# 服务端主版本号：进程内缓存，避免每次同步都打一次 /health。
_VERSION_CACHE: dict[str, int] = {}


def _experiment_id(run_name: str) -> str:
    return hashlib.sha256(run_name.encode("utf-8")).hexdigest()[:16]


def _project_id(client: Any, credentials: Any) -> str:
    if credentials.project_id:
        return credentials.project_id
    projects = client.api.projects.get(request_options={"max_retries": 0})
    data = getattr(projects, "data", None) or []
    if not data:
        raise BridgeError("LANGFUSE_PROJECT_UNRESOLVED", "无法解析 Langfuse 项目", 502)
    return data[0].id


def _server_major(client: Any, credentials: Any) -> int:
    """探测 Langfuse 主版本；失败时按 v4 处理（当前 Cloud 与内网都是 v4）。"""
    key = (credentials.base_url or "").rstrip("/")
    if key in _VERSION_CACHE:
        return _VERSION_CACHE[key]
    major = 4
    try:
        health = client.api.health.health(request_options={"max_retries": 0})
        major = int(str(getattr(health, "version", "4")).split(".")[0])
    except Exception as exc:  # noqa: BLE001
        logger.info("无法探测 Langfuse 版本，按 v4 处理: %s", exc)
    _VERSION_CACHE[key] = major
    return major


def _dataset_id(client: Any, dataset_name: str) -> str | None:
    """取数据集 id；不存在时返回 None（不阻断同步，只是少了与数据集条目的强关联）。"""
    try:
        dataset = client.api.datasets.get(
            dataset_name=dataset_name, request_options={"max_retries": 0}
        )
        return getattr(dataset, "id", None)
    except Exception as exc:  # noqa: BLE001
        if getattr(exc, "status_code", None) == 404:
            logger.info("数据集 %s 在 Langfuse 不存在，实验将以本地 id 关联", dataset_name)
            return None
        raise


def write_dataset_run(
    credentials: Any, client: Any, request: DatasetRunRequest, timeout_seconds: float = 30.0
) -> DatasetRunResponse:
    if not request.items:
        raise BridgeError("EMPTY_DATASET_RUN", "数据集运行不包含任何条目", 400)

    major = _server_major(client, credentials)
    if major >= 4:
        return _write_experiment(credentials, client, request, timeout_seconds)
    return _write_legacy_run(credentials, client, request, timeout_seconds)


def _write_experiment(
    credentials: Any, client: Any, request: DatasetRunRequest, timeout_seconds: float
) -> DatasetRunResponse:
    """v4：只写 trace（带 experiment 属性），由 Langfuse 摄入时合成实验。"""
    dataset_id = _dataset_id(client, request.dataset_name)
    experiment_id = _experiment_id(request.run_name)

    emitted = emit_run_traces(
        credentials,
        timeout_seconds=timeout_seconds,
        run_name=request.run_name,
        environment=request.environment,
        items=request.items,
        experiment_id=experiment_id,
        dataset_id=dataset_id,
        description=request.description,
    )
    traces = emitted.written
    # 分数决定对比页有没有指标列：不写就会出现 "No scores selected"
    scores_written, scores_skipped = write_item_scores(
        client,
        run_name=request.run_name,
        environment=request.environment,
        items=request.items,
        span_ids=emitted.span_ids,
    )

    # 后台"再确认"：等实验可见（即 trace/observation 已落地）后，用同一批 score id
    # 再写一遍，把分数重新指到根 observation。首次写入通常已经绑上（实测如此），
    # 这一步是兜底：摄入慢或首次被丢掉 observation 时，这里能自愈。
    _schedule_score_refine(
        client,
        request=request,
        experiment_id=experiment_id,
        span_ids=emitted.span_ids,
        scores=scores_written,
    )

    project_id = _project_id(client, credentials)
    visible = _experiment_visible(client, experiment_id)
    logger.info(
        "已写入实验 %s（%s 条 trace，dataset=%s，可见=%s）",
        experiment_id,
        traces,
        request.dataset_name,
        visible,
    )
    return DatasetRunResponse(
        accepted=True,
        sync_mode="EXPERIMENT",
        run_name=request.run_name,
        run_id="",
        experiment_id=experiment_id,
        experiment_visible=visible,
        dataset_id=dataset_id or "",
        run_url_path=f"/project/{project_id}/experiments/results?c={experiment_id}",
        traces=traces,
        scores_written=scores_written,
        scores_skipped=scores_skipped,
        items_linked=len(request.items),
        items_skipped=0,
        items_failed=0,
    )


def _schedule_score_refine(
    client: Any,
    *,
    request: DatasetRunRequest,
    experiment_id: str,
    span_ids: dict[str, str],
    scores: int,
    total_seconds: float = 60.0,
    interval_seconds: float = 5.0,
) -> None:
    """起一个后台线程做分数再确认，不阻塞同步响应。

    为什么要等：OTLP 摄入是异步的，分数如果赶在 observation 落地前写入，
    极端情况下 Langfuse 只能把它挂在 trace 上。等实验可见后再写一遍，
    observation 一定已存在，绑定就稳定了。同 id 写入是 upsert，不会产生重复分数。

    client 生命周期边界：本线程会跨请求存活，因此只在「共享实例」路径下可靠——
    Java 的自动同步不带 X-Langfuse-* 头，get_gateway 复用 app.state.gateway，
    请求结束不会 close()。若将来带请求级凭据直调 /api/v1/dataset-runs，
    get_gateway 会在 finally 里 shutdown 该 client，再确认将失效（首次写入不受影响）。
    届时应改为让本线程自建独立 client，而不是复用即将被关闭的那个。
    """
    if scores <= 0 or not span_ids:
        return

    threading.Thread(
        target=_refine_scores,
        kwargs={
            "client": client,
            "request": request,
            "experiment_id": experiment_id,
            "span_ids": span_ids,
            "total_seconds": total_seconds,
            "interval_seconds": interval_seconds,
        },
        name=f"score-refine-{experiment_id}",
        daemon=True,
    ).start()


def _refine_scores(
    *,
    client: Any,
    request: DatasetRunRequest,
    experiment_id: str,
    span_ids: dict[str, str],
    total_seconds: float = 60.0,
    interval_seconds: float = 5.0,
) -> tuple[int, int] | None:
    """等实验可见后重写一遍分数；不可见或出错都返回 None（保留首次写入的结果）。

    这是 daemon 线程：任何未捕获异常都会被 threading 打到 stderr，既污染日志又无人重试，
    所以整段包在 try 里——再确认是"尽力而为"，绝不能反过来影响已经返回给 Java 的同步结果。
    """
    try:
        if not _wait_experiment(
            client, experiment_id, total_seconds=total_seconds, interval_seconds=interval_seconds
        ):
            logger.info("实验 %s 在 %.0fs 内仍不可见，跳过分数再确认", experiment_id, total_seconds)
            return None
        written, skipped = write_item_scores(
            client,
            run_name=request.run_name,
            environment=request.environment,
            items=request.items,
            span_ids=span_ids,
        )
    except Exception as exc:  # noqa: BLE001
        logger.warning("分数再确认失败（保留首次写入结果）%s: %s", experiment_id, exc)
        return None
    logger.info("分数再确认完成 %s（written=%s skipped=%s）", experiment_id, written, skipped)
    return written, skipped


def _wait_experiment(
    client: Any,
    experiment_id: str,
    *,
    total_seconds: float,
    interval_seconds: float,
) -> bool:
    """轮询实验是否已可见（最多 total_seconds 秒）。"""
    deadline = time.monotonic() + total_seconds
    while time.monotonic() < deadline:
        try:
            page = client.api.experiments.list(
                from_start_time=_since_yesterday(),
                id=experiment_id,
                limit=1,
                request_options={"max_retries": 0},
            )
            if getattr(page, "data", None):
                return True
        except Exception as exc:  # noqa: BLE001
            logger.debug("等待实验可见失败: %s", exc)
            return False
        time.sleep(interval_seconds)
    return False


def _since_yesterday():
    from datetime import UTC, datetime, timedelta

    return datetime.now(UTC) - timedelta(days=1)


def _experiment_visible(
    client: Any, experiment_id: str, attempts: int = 3, delay_seconds: float = 2.0
) -> bool:
    """有界地等一会儿，看实验是否已经被摄入。

    Langfuse 的 OTLP 摄入是异步的（实测 Cloud 约 10 秒才可查）。刚同步完就点链接会看到空页，
    很容易被误判成"同步失败"。这里最多等 ~4 秒给出提示，**不阻塞**同步结果：
    返回 False 时链接仍然有效，只是需要等摄入完成。
    """
    import time
    from datetime import datetime, timedelta

    since = datetime.now(UTC) - timedelta(days=1)
    for attempt in range(attempts):
        try:
            page = client.api.experiments.list(
                from_start_time=since,
                id=experiment_id,
                limit=1,
                request_options={"max_retries": 0},
            )
            if getattr(page, "data", None):
                return True
        except Exception as exc:  # noqa: BLE001
            # 老版本 Langfuse 没有 experiments 接口：不影响同步，只是不报可见性
            logger.debug("实验可见性检查失败: %s", exc)
            return False
        if attempt + 1 < attempts:
            time.sleep(delay_seconds)
    return False


def _write_legacy_run(
    credentials: Any, client: Any, request: DatasetRunRequest, timeout_seconds: float
) -> DatasetRunResponse:
    """v3：写 trace + dataset run item，再反查 run_id 拼详情页链接。"""
    dataset_id = _dataset_id(client, request.dataset_name)
    if not dataset_id:
        raise BridgeError("DATASET_NOT_FOUND", "Langfuse 中找不到该数据集", 404)

    emitted = emit_run_traces(
        credentials,
        timeout_seconds=timeout_seconds,
        run_name=request.run_name,
        environment=request.environment,
        items=request.items,
        experiment_id=_experiment_id(request.run_name),
        dataset_id=dataset_id,
        description=request.description,
    )
    traces = emitted.written
    scores_written, scores_skipped = write_item_scores(
        client,
        run_name=request.run_name,
        environment=request.environment,
        items=request.items,
        span_ids=emitted.span_ids,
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
            # 400/409/422：条目已存在或不可再绑定；410：该版本已移除该接口。
            # 都不是"这条数据坏了"，重试同步时属正常路径。
            if status in (400, 409, 410, 422):
                skipped += 1
            else:
                failed += 1
                logger.warning("dataset run item 写入失败: status=%s", status)

    try:
        runs = client.api.datasets.get_runs(
            dataset_name=request.dataset_name, limit=100, request_options={"max_retries": 0}
        )
    except Exception as exc:  # noqa: BLE001
        # v4 上该接口已下线（410），理论上走不到这里；留作最后兜底。
        if getattr(exc, "status_code", None) == 410:
            return DatasetRunResponse(
                accepted=True,
                sync_mode="TRACES_ONLY",
                unsupported_reason="LANGFUSE_V3_API_REMOVED",
                run_name=request.run_name,
                run_id="",
                experiment_id=_experiment_id(request.run_name),
                dataset_id=dataset_id,
                run_url_path="",
                traces=traces,
                items_linked=linked,
                items_skipped=skipped,
                items_failed=failed,
            )
        raise

    run = next(
        (row for row in (getattr(runs, "data", None) or []) if row.name == request.run_name), None
    )
    if run is None:
        # 条目全被跳过且 run 从未建成功时会出现：这次同步没有产生任何可用证据
        if linked == 0 and skipped > 0:
            return DatasetRunResponse(
                accepted=False,
                sync_mode="TRACES_ONLY",
                unsupported_reason="RUN_NOT_CREATED",
                run_name=request.run_name,
                run_id="",
                experiment_id=_experiment_id(request.run_name),
                dataset_id=dataset_id,
                run_url_path="",
                traces=traces,
                items_linked=0,
                items_skipped=skipped,
                items_failed=failed,
            )
        raise BridgeError("DATASET_RUN_NOT_VISIBLE", "运行已写入但暂不可见，请稍后重试", 502)

    project_id = _project_id(client, credentials)
    return DatasetRunResponse(
        accepted=failed == 0,
        sync_mode="DATASET_RUN",
        run_name=request.run_name,
        run_id=run.id,
        experiment_id=_experiment_id(request.run_name),
        dataset_id=dataset_id,
        run_url_path=f"/project/{project_id}/datasets/{dataset_id}/runs/{run.id}",
        traces=traces,
        items_linked=linked,
        items_skipped=skipped,
        items_failed=failed,
    )
