"""为一次评测运行生成 Langfuse trace（同时携带 experiment 身份）。

为什么由 Bridge 生成而不是 Java：Langfuse 的写入路径（含 OTLP 凭据与出网）只允许在 A 模块。
Java 只把"这次执行有哪些条目、各自的 trace_id 与输出"送过来，不碰 Langfuse SDK。

关键点：**trace_id 用 Argus 执行时已生成的那一个**。这样数据集条目、执行明细里的
`trace_url`、Langfuse 里的 trace 三者对得上；否则又会造出一批"看起来有链接但点开是别的 trace"。

第二个关键点：Langfuse v4 用 **experiment 属性**（`langfuse.experiment.*`）在摄入时合成实验，
而不是靠 v3 的 dataset run。属性写全了，UI 的
`/project/{pid}/experiments/results?c=<experiment id>` 才能打开并显示对比。
详见 https://langfuse.com/integrations/native/opentelemetry/experiments
"""

from __future__ import annotations

import json
import secrets
from dataclasses import dataclass, field
from typing import Any

from opentelemetry import trace
from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor
from opentelemetry.trace import NonRecordingSpan, SpanContext, TraceFlags

from .config import Settings

OTEL_TRACES_PATH = "/api/public/otel/v1/traces"
INGESTION_VERSION = "4"


def _json(value: Any) -> str:
    return json.dumps(value, ensure_ascii=False, allow_nan=False, default=str)


def _trace_context(trace_id: str):
    """按给定 trace_id 构造远端上下文；父 span 不落地，只用来钉 trace 身份。"""
    return trace.set_span_in_context(
        NonRecordingSpan(
            SpanContext(
                trace_id=int(trace_id, 16),
                span_id=int.from_bytes(secrets.token_bytes(8), "big") or 1,
                is_remote=True,
                trace_flags=TraceFlags(TraceFlags.SAMPLED),
            )
        )
    )


@dataclass(frozen=True)
class Emitted:
    """写 trace 的结果：条数 + 每个条目的根 span id（评分要挂到 observation 上）。"""

    written: int
    span_ids: dict[str, str] = field(default_factory=dict)


def emit_run_traces(
    settings: Settings,
    *,
    run_name: str,
    environment: str | None,
    items: list[Any],
    experiment_id: str | None = None,
    dataset_id: str | None = None,
    description: str | None = None,
) -> Emitted:
    """把每个条目写成一条 trace（带 input/output/结论，以及 experiment 身份）。

    experiment 属性写在条目根 span 上：
    - `langfuse.experiment.id/name/dataset.id`：整轮共享，Langfuse 据此把各 trace 合成一个实验；
    - `langfuse.experiment.item.id`：数据集条目 id（与 Langfuse 侧 dataset item 对齐）；
    - `langfuse.experiment.item.root_observation_id`：**必须是根 span 自己的 spanId**，
      否则 Langfuse 找不到该实验条目的"任务根"，条目会在结果页里缺数据。

    返回值是实际写出的 span 数。调用方负责保证 settings 已配置。
    """
    import base64

    auth = base64.b64encode(f"{settings.public_key}:{settings.secret_key}".encode()).decode("ascii")
    exporter = OTLPSpanExporter(
        endpoint=(settings.base_url or "").rstrip("/") + OTEL_TRACES_PATH,
        headers={
            "authorization": f"Basic {auth}",
            "x-langfuse-ingestion-version": INGESTION_VERSION,
        },
        timeout=int(settings.timeout_seconds),
    )
    provider = TracerProvider(resource=Resource.create({"service.name": "argus-java-runner"}))
    provider.add_span_processor(BatchSpanProcessor(exporter))
    tracer = provider.get_tracer("argus.dataset_run")

    written = 0
    span_ids: dict[str, str] = {}
    try:
        for item in items:
            attributes: dict[str, Any] = {
                "langfuse.trace.name": run_name,
                "langfuse.observation.type": "span",
                "langfuse.observation.input": _json(item.input) if item.input is not None else None,
                "langfuse.observation.output": _json(item.output) if item.output is not None else None,
            }
            if environment:
                attributes["langfuse.environment"] = environment
            for key, value in (item.metadata or {}).items():
                # Langfuse 的 metadata 约定是扁平键；值统一转字符串，避免嵌套类型被丢弃
                attributes[f"langfuse.observation.metadata.{key}"] = (
                    value if isinstance(value, str) else _json(value)
                )

            if experiment_id:
                attributes["langfuse.experiment.id"] = experiment_id
                attributes["langfuse.experiment.name"] = run_name
                if dataset_id:
                    attributes["langfuse.experiment.dataset.id"] = dataset_id
                if description:
                    attributes["langfuse.experiment.description"] = description
                attributes["langfuse.experiment.item.id"] = item.dataset_item_id
                expected = getattr(item, "expected_output", None)
                if expected is not None:
                    attributes["langfuse.experiment.item.expected_output"] = _json(expected)

            span = tracer.start_span(
                item.name,
                context=_trace_context(item.trace_id),
                attributes={key: value for key, value in attributes.items() if value is not None},
            )
            # 根 span 的 spanId 只能在创建后拿到，所以单独补一次（Langfuse 要求二者相等）。
            if experiment_id:
                span.set_attribute(
                    "langfuse.experiment.item.root_observation_id",
                    format(span.get_span_context().span_id, "016x"),
                )
            span_id = format(span.get_span_context().span_id, "016x")
            span_ids[item.dataset_item_id] = span_id
            span.end()
            written += 1
    finally:
        # 必须同步刷出：紧接着就要返回链接，异步批次会让"刚同步完却查不到"
        provider.force_flush()
        provider.shutdown()
    return Emitted(written=written, span_ids=span_ids)
