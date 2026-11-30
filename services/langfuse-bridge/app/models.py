from __future__ import annotations

from typing import Any

from pydantic import BaseModel, Field


class HealthResponse(BaseModel):
    status: str
    bridge_version: str
    # 兼容旧客户端：Bridge 本身已不再持有凭据，"配置"与否改由请求决定。
    configured: bool
    credential_mode: str = "per_request"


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


class ItemScoreInput(BaseModel):
    """条目级分数。Langfuse 只能存数值/布尔/文本三类，数值才进入实验结果表的指标列。"""

    name: str = Field(min_length=1, max_length=200)
    value: float
    data_type: str | None = Field(default=None, pattern=r"^(NUMERIC|BOOLEAN)$")
    comment: str | None = Field(default=None, max_length=1000)
    metadata: dict[str, Any] = Field(default_factory=dict)


class DatasetRunItemInput(BaseModel):
    """一个待写入 Langfuse 的运行条目。trace_id 必须沿用执行时的那一个。"""

    dataset_item_id: str = Field(min_length=1, max_length=200)
    trace_id: str = Field(pattern=r"^[0-9a-f]{32}$")
    name: str = Field(min_length=1, max_length=200)
    input: Any | None = None
    output: Any | None = None
    # 期望输出：写到 `langfuse.experiment.item.expected_output`，实验结果页可直接对照
    expected_output: Any | None = None
    # 条目级评分：不写这些，Langfuse 的实验对比页只会显示 "No scores selected"
    scores: list[ItemScoreInput] = Field(default_factory=list)
    metadata: dict[str, Any] = Field(default_factory=dict)


class DatasetRunRequest(BaseModel):
    """把一次评测同步为 Langfuse Dataset Run。"""

    dataset_name: str = Field(min_length=1, max_length=200)
    run_name: str = Field(min_length=1, max_length=200, pattern=r"^[A-Za-z0-9._:-]+$")
    description: str | None = Field(default=None, max_length=1000)
    environment: str | None = Field(default=None, max_length=64)
    metadata: dict[str, Any] = Field(default_factory=dict)
    items: list[DatasetRunItemInput] = Field(min_length=1, max_length=200)


class DatasetRunResponse(BaseModel):
    accepted: bool
    # EXPERIMENT：v4，实验由 trace 上的 langfuse.experiment.* 属性合成，链接形如
    #             /project/{pid}/experiments/results?c=<experiment_id>；
    # DATASET_RUN：v3，走 dataset run，链接形如 /project/{pid}/datasets/{ds}/runs/{run}；
    # TRACES_ONLY：trace 已写入但没有可跳的详情页。
    sync_mode: str = "DATASET_RUN"
    unsupported_reason: str | None = None
    run_name: str
    run_id: str
    # 实验 id（v4 的实验身份；v3 也回填，便于两代对齐）
    experiment_id: str | None = None
    # 实验是否已被摄入（OTLP 异步，刚写完可能还查不到；链接仍然有效）
    experiment_visible: bool | None = None
    dataset_id: str
    run_url_path: str
    traces: int
    # 条目级分数写入结果（数值/布尔才能写；文本类跳过并在 skipped 里计数）
    scores_written: int = 0
    scores_skipped: int = 0
    items_linked: int
    items_skipped: int
    items_failed: int
