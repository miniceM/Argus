from __future__ import annotations

import hashlib
import json
from datetime import UTC, datetime
from typing import Any

from .config import Settings
from .models import ConnectionResponse, DatasetItem, DatasetSnapshot, ScoreList, ScoreRow

BRIDGE_VERSION = "0.1.0"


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

    def __init__(self, settings: Settings):
        self._settings = settings
        self._client: Any | None = None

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

    # ---- 内部 ----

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
