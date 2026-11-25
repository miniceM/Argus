from __future__ import annotations

import logging
from collections.abc import AsyncIterator, Iterator
from contextlib import asynccontextmanager

from fastapi import Body, Depends, FastAPI, Query, Request
from fastapi.responses import JSONResponse

from .config import Settings, load_settings
from .credentials import CredentialHeaderError, RequestCredentials, from_headers
from .gateway import BRIDGE_VERSION, BridgeError, LangfuseGateway
from .models import (
    CandidateList,
    ConnectionResponse,
    DatasetRunRequest,
    DatasetRunResponse,
    DatasetSnapshot,
    ErrorBody,
    ErrorResponse,
    HealthResponse,
    ObservationList,
    ScoreList,
)

logger = logging.getLogger("langfuse_bridge")


@asynccontextmanager
async def lifespan(app: FastAPI) -> AsyncIterator[None]:
    settings = load_settings()
    app.state.settings = settings
    app.state.gateway = LangfuseGateway(settings)
    logger.info("langfuse bridge started configured=%s base_url=%s", settings.configured, settings.base_url)
    try:
        yield
    finally:
        app.state.gateway.close()


app = FastAPI(
    title="Argus Langfuse Bridge",
    version=BRIDGE_VERSION,
    description="唯一持有 Langfuse SDK 的读取层；不含评测业务逻辑，不落库，不做质量判定。",
    lifespan=lifespan,
)


def request_credentials(request: Request) -> RequestCredentials | None:
    """按请求解析连接凭据；三个头都缺时返回 None，沿用服务端环境配置。"""
    try:
        return from_headers(request.headers.get)
    except CredentialHeaderError as exc:
        raise BridgeError("INVALID_CREDENTIAL_HEADERS", str(exc), 400) from None


def get_gateway(
    request: Request,
    credentials: RequestCredentials | None = Depends(request_credentials),
) -> Iterator[LangfuseGateway]:
    """有请求凭据时按请求构造（用完即关）；否则复用环境配置的共享实例。"""
    if credentials is None:
        yield request.app.state.gateway
        return

    base = request.app.state.settings
    scoped = LangfuseGateway(
        Settings(
            base_url=credentials.base_url,
            public_key=credentials.public_key,
            secret_key=credentials.secret_key,
            project_id=credentials.project_id,
            timeout_seconds=base.timeout_seconds,
        )
    )
    try:
        yield scoped
    finally:
        scoped.close()


@app.exception_handler(BridgeError)
async def bridge_error_handler(_: Request, exc: BridgeError) -> JSONResponse:
    return JSONResponse(
        status_code=exc.status_code,
        content=ErrorResponse(error=ErrorBody(code=exc.code, message=exc.message)).model_dump(),
    )


@app.exception_handler(Exception)
async def unhandled_error_handler(_: Request, exc: Exception) -> JSONResponse:
    # 只记录类型，避免把凭据或上游原文写进日志。
    logger.error("unhandled error type=%s", type(exc).__name__)
    return JSONResponse(
        status_code=500,
        content=ErrorResponse(error=ErrorBody(code="BRIDGE_INTERNAL", message="桥接服务内部错误")).model_dump(),
    )


@app.get("/healthz", response_model=HealthResponse, summary="存活与配置状态（不访问 Langfuse）")
def healthz(gateway: LangfuseGateway = Depends(get_gateway)) -> HealthResponse:
    return HealthResponse(status="ok", bridge_version=BRIDGE_VERSION, configured=gateway.configured)


@app.get("/api/v1/connection", response_model=ConnectionResponse, summary="校验凭据与目标 project")
def connection(gateway: LangfuseGateway = Depends(get_gateway)) -> ConnectionResponse:
    return gateway.verify()


@app.get("/api/v1/datasets/{name}", response_model=DatasetSnapshot, summary="读取并冻结数据集快照")
def dataset(
    name: str,
    version: str | None = Query(default=None, description="ISO-8601 UTC 时间戳；省略则冻结当前时刻"),
    gateway: LangfuseGateway = Depends(get_gateway),
) -> DatasetSnapshot:
    return gateway.get_dataset(name, version)


@app.get("/api/v1/scores", response_model=ScoreList, summary="按 trace/observation 读取 Score")
def scores(
    trace_id: str = Query(..., min_length=1),
    observation_id: str | None = Query(default=None),
    name: str | None = Query(default=None),
    source: str | None = Query(default=None, description="托管采纳固定传 EVAL"),
    limit: int = Query(default=100, ge=1, le=200),
    gateway: LangfuseGateway = Depends(get_gateway),
) -> ScoreList:
    return gateway.list_scores(
        trace_id=trace_id,
        observation_id=observation_id,
        name=name,
        source=source,
        limit=limit,
    )


@app.get(
    "/api/v1/managed-score-candidates",
    response_model=CandidateList,
    summary="发现可用于本次评测的托管 Score 候选",
)
def candidates(
    environment: str = Query(..., min_length=1, max_length=64),
    gateway: LangfuseGateway = Depends(get_gateway),
) -> CandidateList:
    """只读发现，不创建/修改远端配置，也不代表采纳资格。

    verified=false 表示该 Rule 尚未产生过真实 EVAL Score，名称需人工填写。
    """
    return gateway.list_candidates(environment)


@app.get("/api/v1/observations", response_model=ObservationList, summary="按 trace 读取观测摘要")
def observations(
    trace_id: str = Query(..., min_length=1),
    limit: int = Query(default=100, ge=1, le=200),
    gateway: LangfuseGateway = Depends(get_gateway),
) -> ObservationList:
    return gateway.list_observations(trace_id=trace_id, limit=limit)


@app.post("/api/v1/otlp/projections", status_code=202, summary="转发 OTLP 投影（Bridge 是唯一出网口）")
def otlp_projection(
    payload: bytes = Body(..., media_type="application/x-protobuf"),
    gateway: LangfuseGateway = Depends(get_gateway),
) -> dict[str, object]:
    """bridge 只转发，不解析也不重写载荷；鉴权与状态映射由 gateway 完成。"""
    upstream_status = gateway.post_otlp(payload)
    return {"accepted": True, "upstream_status": upstream_status}


@app.post(
    "/api/v1/dataset-runs",
    response_model=DatasetRunResponse,
    status_code=201,
    summary="把一次评测同步为 Langfuse Dataset Run（用于对比详情页）",
)
def create_dataset_run(
    request: DatasetRunRequest,
    gateway: LangfuseGateway = Depends(get_gateway),
) -> DatasetRunResponse:
    """按给定 trace_id 写 trace，再建 dataset run item，最后返回可直接拼接的 run 路径。

    幂等：同一条目重复提交会被上游拒绝并计入 `items_skipped`，重试同步不会产生重复证据。
    """
    return gateway.write_dataset_run(request)
