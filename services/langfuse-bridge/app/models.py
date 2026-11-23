from __future__ import annotations

from typing import Any

from pydantic import BaseModel, Field


class HealthResponse(BaseModel):
    status: str
    bridge_version: str
    configured: bool


class ConnectionResponse(BaseModel):
    """Langfuse 连接自检结果。project_id 是标识而非密钥，可安全返回。"""

    verified: bool
    project_id: str | None = None
    base_url: str | None = None
    checked_at: str


class DatasetItem(BaseModel):
    id: str
    input: Any | None = None
    expected_output: Any | None = None
    metadata: Any | None = None


class DatasetSnapshot(BaseModel):
    """与 eval-runner 冻结口径一致：items 按 id 排序后计算 sha256。"""

    dataset_name: str
    dataset_id: str
    dataset_version: str
    snapshot_digest: str
    items_count: int
    items: list[DatasetItem] = Field(default_factory=list)


class ScoreRow(BaseModel):
    score_id: str
    name: str
    data_type: str
    value: Any | None = None
    source: str | None = None
    trace_id: str | None = None
    observation_id: str | None = None
    comment: str | None = None
    # 仅暴露采纳所需的来源字段，避免把整块 metadata 透传出去。
    evaluation_rule_id: str | None = None
    evaluator_id: str | None = None
    evaluator_version_id: str | None = None


class ScoreList(BaseModel):
    count: int
    scores: list[ScoreRow] = Field(default_factory=list)


class ErrorBody(BaseModel):
    code: str
    message: str


class ErrorResponse(BaseModel):
    error: ErrorBody


class ScoreCandidate(BaseModel):
    """一个可被本次评测引用的托管 Score 候选。

    verified=False 表示该 Rule 尚未产生过真实 EVAL Score，score_name 需人工填写。
    """

    rule_id: str
    evaluator_id: str
    evaluator_name: str
    evaluator_type: str
    data_type: str | None = None
    score_name: str | None = None
    verified: bool
    enabled: bool
    sampling: float


class CandidateList(BaseModel):
    environment: str
    count: int
    candidates: list[ScoreCandidate] = Field(default_factory=list)


class ObservationRow(BaseModel):
    """观测摘要。刻意不返回 input/output，避免业务载荷穿过桥接层。"""

    observation_id: str
    trace_id: str | None = None
    name: str | None = None
    type: str | None = None
    parent_observation_id: str | None = None
    start_time: str | None = None
    end_time: str | None = None
    level: str | None = None
    environment: str | None = None


class ObservationList(BaseModel):
    count: int
    observations: list[ObservationRow] = Field(default_factory=list)
