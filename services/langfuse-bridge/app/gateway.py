from __future__ import annotations

import base64
import copy
import hashlib
import json
import time
from datetime import UTC, datetime
from typing import Any

import httpx

from .candidates import build_candidates
from .config import Settings
from .models import (
    CandidateList,
    ConnectionResponse,
    DatasetItem,
    DatasetSnapshot,
    ObservationList,
    ObservationRow,
    ScoreCandidate,
    ScoreList,
    ScoreRow,
)

BRIDGE_VERSION = "0.1.0"


OTEL_ENDPOINT_PATH = "/api/public/otel/v1/traces"
OTEL_INGESTION_VERSION = "4"
MAX_OTLP_PAYLOAD_BYTES = 8 * 1024 * 1024
CANDIDATES_CACHE_TTL_SECONDS = 30.0
_MAX_PAGES = 100
_CANDIDATES_CACHE: dict[tuple[Any, ...], tuple[float, list[dict[str, Any]]]] = {}


def clear_candidates_cache() -> None:
    _CANDIDATES_CACHE.clear()


class BridgeError(Exception):
    """对外统一错误：code 稳定、message 可读，绝不包含凭据或上游响应原文。"""

    def __init__(self, code: str, message: str, status_code: int = 502):
        super().__init__(message)
        self.code = code
        self.message = message
        self.status_code = status_code


def _canonical_digest(items: list[dict[str, Any]]) -> str:
    canonical = json.dumps(items, sort_keys=True, separators=(",", ":"))
    return hashlib.sha256(canonical.encode("utf-8")).hexdigest()


def _parse_version(raw: str | None) -> datetime | None:
    if not raw:
        return None
    text = raw.strip()
    if not text:
        return None
    iso = text.replace("Z", "+00:00") if text.endswith("Z") else text
    try:
        parsed = datetime.fromisoformat(iso)
    except ValueError as exc:
        raise BridgeError(
            "INVALID_DATASET_VERSION",
            "dataset_version 必须为 ISO-8601 UTC 时间戳，例如 2026-11-01T00:00:00Z",
            400,
        ) from exc
    if parsed.tzinfo is None or parsed.utcoffset() != UTC.utcoffset(None):
        raise BridgeError("INVALID_DATASET_VERSION", "dataset_version 必须是带时区的 UTC 时间", 400)
    return parsed


class LangfuseGateway:
    """Langfuse SDK 的唯一使用点。

    tracing_enabled=False：本进程只读取数据，不注册全局 TracerProvider，
    避免在桥接层引入第二个 OTLP exporter。
    """

    def __init__(self, settings: Settings, *, otlp_transport: Any | None = None):
        self._settings = settings
        self._client: Any | None = None
        # 仅测试注入；生产为 None，使用 httpx 默认传输。
        self._otlp_transport = otlp_transport

    @property
    def configured(self) -> bool:
        return self._settings.configured

    # ---- 生命周期 ----

    def _lf(self) -> Any:
        if not self._settings.configured:
            raise BridgeError(
                "BRIDGE_NOT_CONFIGURED",
                "未配置 LANGFUSE_BASE_URL / LANGFUSE_PUBLIC_KEY / LANGFUSE_SECRET_KEY",
                503,
            )
        if self._client is None:
            from langfuse import Langfuse

            self._client = Langfuse(
                public_key=self._settings.public_key,
                secret_key=self._settings.secret_key,
                host=self._settings.base_url,
                timeout=int(self._settings.timeout_seconds),
                tracing_enabled=False,
            )
        return self._client

    def close(self) -> None:
        if self._client is not None:
            try:
                self._client.shutdown()
            except Exception:  # noqa: BLE001 - 关闭失败不影响进程退出
                pass
            self._client = None

    def write_dataset_run(self, request: Any):
        """把一次评测写成 Langfuse Dataset Run（含按给定 trace_id 生成 trace）。"""
        from .dataset_runs import write_dataset_run

        return write_dataset_run(self._settings, self._lf(), request)

    # ---- 读取能力 ----

    def verify(self) -> ConnectionResponse:
        client = self._lf()
        try:
            projects = client.api.projects.get(request_options={"max_retries": 0})
        except Exception as exc:  # noqa: BLE001
            raise self._translate(exc, "LANGFUSE_UNAVAILABLE") from None
        ids = [str(project.id) for project in (projects.data or [])]
        configured = self._settings.project_id
        if configured:
            if configured not in ids:
                raise BridgeError(
                    "LANGFUSE_PROJECT_MISMATCH",
                    "配置的 LANGFUSE_PROJECT_ID 与当前凭据可访问的项目不一致",
                    409,
                )
            project_id = configured
        else:
            if len(ids) != 1:
                raise BridgeError(
                    "LANGFUSE_PROJECT_AMBIGUOUS",
                    "凭据可访问多个项目且未配置 LANGFUSE_PROJECT_ID，无法确定目标项目",
                    409,
                )
            project_id = ids[0]
        return ConnectionResponse(
            verified=True,
            project_id=project_id,
            base_url=self._settings.base_url,
            checked_at=datetime.now(UTC).isoformat(),
        )

    def get_dataset(self, name: str, version: str | None) -> DatasetSnapshot:
        client = self._lf()
        version_dt = _parse_version(version) or datetime.now(UTC)
        try:
            dataset = client.get_dataset(name, version=version_dt)
        except Exception as exc:  # noqa: BLE001
            raise self._translate(exc, "DATASET_FETCH_FAILED") from None

        items: list[dict[str, Any]] = []
        for raw in getattr(dataset, "items", None) or []:
            items.append(
                {
                    "id": str(getattr(raw, "id", "")),
                    "input": getattr(raw, "input", None),
                    "expected_output": getattr(raw, "expected_output", None),
                    "metadata": getattr(raw, "metadata", None),
                }
            )
        items.sort(key=lambda entry: entry["id"])
        return DatasetSnapshot(
            dataset_name=name,
            dataset_id=str(getattr(dataset, "id", "")) or f"lf-{name}",
            dataset_version=version_dt.isoformat(),
            snapshot_digest=_canonical_digest(items),
            items_count=len(items),
            items=[DatasetItem.model_validate(entry) for entry in items],
        )

    def list_scores(
        self,
        *,
        trace_id: str,
        observation_id: str | None,
        name: str | None,
        source: str | None,
        limit: int,
    ) -> ScoreList:
        client = self._lf()
        try:
            page = client.api.scores_v3.get_many_v3(
                trace_id=trace_id,
                observation_id=observation_id,
                name=name,
                source=source,
                fields="details,subject",
                limit=max(1, min(limit, 200)),
                request_options={"max_retries": 0},
            )
        except Exception as exc:  # noqa: BLE001
            raise self._translate(exc, "SCORES_FETCH_FAILED") from None

        rows = [self._normalize_score(row) for row in (page.data or [])]
        return ScoreList(count=len(rows), scores=rows)

    def list_candidates(self, environment: str) -> CandidateList:
        env = (environment or "").strip().lower()
        if not env:
            raise BridgeError("INVALID_ENVIRONMENT", "environment 不能为空", 400)
        credential_fp = hashlib.sha256((self._settings.public_key or "").encode()).hexdigest()[:12]
        cache_key = (self._settings.base_url, self._settings.project_id, env, credential_fp)
        cached = _CANDIDATES_CACHE.get(cache_key)
        now = time.monotonic()
        if cached is not None and (now - cached[0]) < CANDIDATES_CACHE_TTL_SECONDS:
            rows = copy.deepcopy(cached[1])
            return CandidateList(
                environment=env, count=len(rows), candidates=[ScoreCandidate.model_validate(row) for row in rows]
            )

        client = self._lf()
        try:
            rules = [
                rule.model_dump()
                for rule in self._collect(lambda cursor: client.api.evaluation_rules.list(limit=100, cursor=cursor))
            ]
            evaluators = [
                item.model_dump()
                for item in self._collect(lambda cursor: client.api.evaluators.list(limit=100, cursor=cursor))
            ]
            scores = self._collect_scores(client, env)
        except Exception as exc:  # noqa: BLE001
            raise self._translate(exc, "CANDIDATES_FETCH_FAILED") from None

        rows = build_candidates(rules=rules, evaluators=evaluators, scores=scores, environment=env)
        _CANDIDATES_CACHE[cache_key] = (now, copy.deepcopy(rows))
        return CandidateList(
            environment=env, count=len(rows), candidates=[ScoreCandidate.model_validate(row) for row in rows]
        )

    def post_otlp(self, payload: bytes) -> int:
        """把调用方已构造好的 OTLP 载荷转发给 Langfuse（Bridge 是唯一出网口）。

        只做鉴权与状态映射，不解析、不重写、不记录载荷内容。
        """
        if not self._settings.configured:
            raise BridgeError("BRIDGE_NOT_CONFIGURED", "未配置 Langfuse 连接信息", 503)
        if not payload:
            raise BridgeError("EMPTY_OTLP_PAYLOAD", "OTLP 载荷为空", 400)
        if len(payload) > MAX_OTLP_PAYLOAD_BYTES:
            raise BridgeError("OTLP_PAYLOAD_TOO_LARGE", "OTLP 载荷超过 8 MiB 上限", 413)

        base_url = (self._settings.base_url or "").rstrip("/")
        auth = base64.b64encode(f"{self._settings.public_key}:{self._settings.secret_key}".encode()).decode("ascii")
        headers = {
            "content-type": "application/x-protobuf",
            "authorization": f"Basic {auth}",
            "x-langfuse-ingestion-version": OTEL_INGESTION_VERSION,
        }
        try:
            with httpx.Client(
                transport=self._otlp_transport,
                timeout=self._settings.timeout_seconds,
                follow_redirects=False,
            ) as http:
                response = http.post(f"{base_url}{OTEL_ENDPOINT_PATH}", content=payload, headers=headers)
        except httpx.HTTPError:
            raise BridgeError("LANGFUSE_UNAVAILABLE", "无法连接 Langfuse", 503) from None

        if response.status_code in (200, 201, 202, 204):
            return response.status_code
        if response.status_code in (401, 403):
            raise BridgeError("LANGFUSE_AUTH_FAILED", "Langfuse 认证失败，请检查服务端凭据", 502)
        if response.status_code == 429:
            raise BridgeError("LANGFUSE_RATE_LIMITED", "Langfuse 限流，请稍后重试", 503)
        if response.status_code >= 500:
            raise BridgeError("LANGFUSE_UNAVAILABLE", "Langfuse 服务不可用", 503)
        raise BridgeError("OTLP_REJECTED", f"Langfuse 拒绝 OTLP 载荷（HTTP {response.status_code}）", 422)

    def list_observations(self, *, trace_id: str, limit: int = 100) -> ObservationList:
        client = self._lf()
        try:
            page = client.api.observations.get_many(
                trace_id=trace_id,
                limit=max(1, min(limit, 200)),
                fields="core,basic",
                request_options={"max_retries": 0},
            )
        except Exception as exc:  # noqa: BLE001
            raise self._translate(exc, "OBSERVATIONS_FETCH_FAILED") from None
        rows = [self._normalize_observation(item) for item in (page.data or [])]
        return ObservationList(count=len(rows), observations=rows)

    # ---- 内部 ----

    @staticmethod
    def _collect(fetch_page: Any) -> list[Any]:
        """按游标翻页，带上限；游标重复即视为上游异常并停止。"""
        items: list[Any] = []
        cursor: str | None = None
        seen: set[str] = set()
        for _ in range(_MAX_PAGES):
            page = fetch_page(cursor)
            items.extend(getattr(page, "data", None) or [])
            next_cursor = getattr(getattr(page, "meta", None), "cursor", None)
            if not next_cursor:
                return items
            if next_cursor in seen:
                return items
            seen.add(next_cursor)
            cursor = next_cursor
        return items

    def _collect_scores(self, client: Any, environment: str) -> list[dict[str, Any]]:
        def fetch(cursor: str | None):
            return client.api.scores_v3.get_many_v3(
                environment=environment,
                source="EVAL",
                fields="details,subject",
                limit=100,
                cursor=cursor,
                request_options={"max_retries": 0},
            )

        return [row.model_dump() for row in self._collect(fetch)]

    @staticmethod
    def _normalize_observation(item: Any) -> ObservationRow:
        def _text(value: Any) -> str | None:
            if value is None:
                return None
            return value.isoformat() if hasattr(value, "isoformat") else str(value)

        return ObservationRow(
            observation_id=str(getattr(item, "id", "")),
            trace_id=_text(getattr(item, "trace_id", None)),
            name=getattr(item, "name", None),
            type=_text(getattr(item, "type", None)),
            parent_observation_id=getattr(item, "parent_observation_id", None),
            start_time=_text(getattr(item, "start_time", None)),
            end_time=_text(getattr(item, "end_time", None)),
            level=_text(getattr(item, "level", None)),
            environment=getattr(item, "environment", None),
        )

    @staticmethod
    def _normalize_score(row: Any) -> ScoreRow:
        metadata = getattr(row, "metadata", None) or {}
        subject = getattr(row, "subject", None)
        trace_id = observation_id = None
        if subject is not None:
            kind = getattr(subject, "kind", None)
            if kind == "observation":
                observation_id = str(getattr(subject, "id", "")) or None
                trace_id = str(getattr(subject, "trace_id", "") or "") or None
            elif kind == "trace":
                trace_id = str(getattr(subject, "id", "")) or None
        return ScoreRow(
            score_id=str(getattr(row, "id", "")),
            name=str(getattr(row, "name", "")),
            data_type=str(getattr(row, "data_type", "")),
            value=getattr(row, "value", None),
            source=getattr(row, "source", None),
            trace_id=trace_id,
            observation_id=observation_id,
            comment=getattr(row, "comment", None),
            evaluation_rule_id=metadata.get("evaluation_rule_id"),
            evaluator_id=metadata.get("evaluator_id"),
            evaluator_version_id=metadata.get("evaluator_version_id"),
        )

    @staticmethod
    def _translate(exc: Exception, fallback_code: str) -> BridgeError:
        status = getattr(exc, "status_code", None)
        if status in (401, 403):
            return BridgeError("LANGFUSE_AUTH_FAILED", "Langfuse 认证失败，请检查服务端凭据", 502)
        if status == 404:
            return BridgeError("LANGFUSE_NOT_FOUND", "Langfuse 资源不存在", 404)
        if status == 429:
            return BridgeError("LANGFUSE_RATE_LIMITED", "Langfuse 限流，请稍后重试", 503)
        if status is not None and 500 <= int(status) < 600:
            return BridgeError("LANGFUSE_UNAVAILABLE", "Langfuse 服务不可用", 503)
        return BridgeError(fallback_code, "调用 Langfuse 失败", 502)
