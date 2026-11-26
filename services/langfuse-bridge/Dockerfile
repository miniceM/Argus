# Langfuse Bridge（A 模块，唯一持有 Langfuse SDK / 唯一出网口）
#
# 构建（构建上下文是 services/langfuse-bridge）：
#   docker build -t argus/langfuse-bridge:0.1.0 services/langfuse-bridge
#
# 运行必须提供 LANGFUSE_BASE_URL / LANGFUSE_PUBLIC_KEY / LANGFUSE_SECRET_KEY（可用 env_file）。
# 只监听容器内 8099；对外是否暴露由 compose/网关决定，建议只绑 127.0.0.1。

FROM python:3.13-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PIP_NO_CACHE_DIR=1 \
    TZ=Asia/Shanghai

WORKDIR /app

# 依赖单独成层：改 app/ 不会重装依赖。
COPY requirements.txt ./
RUN pip install --no-cache-dir -r requirements.txt

COPY app ./app

EXPOSE 8099

# 用镜像自带的 python 做探针，避免额外装 curl/wget（离线构建更省事）。
HEALTHCHECK --interval=15s --timeout=5s --start-period=20s --retries=5 \
  CMD python -c "import urllib.request;urllib.request.urlopen('http://127.0.0.1:8099/healthz',timeout=3)" || exit 1

CMD ["uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8099", "--log-level", "info"]
