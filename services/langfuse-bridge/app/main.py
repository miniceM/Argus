from __future__ import annotations

import logging
from collections.abc import AsyncIterator
from contextlib import asynccontextmanager

from fastapi import Depends, FastAPI, Query, Request
from fastapi.responses import JSONResponse

from .config import load_settings
from .gateway import BRIDGE_VERSION, BridgeError, LangfuseGateway
from .models import (
    CandidateList,
    ConnectionResponse,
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


def get_gateway(request: Request) -> LangfuseGateway:
    return request.app.state.gateway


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
