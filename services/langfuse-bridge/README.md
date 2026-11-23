# langfuse-bridge（A 模块）

唯一持有 Langfuse SDK 的进程。给 Java 控制面（`services/argus-java`）提供稳定的 HTTP 读接口。

完整契约见 [`docs/langfuse-bridge-api.md`](../../docs/langfuse-bridge-api.md)，阶段规划见
[`docs/refactor/roadmap.md`](../../docs/refactor/roadmap.md)。

## 职责边界

做：用服务端凭据访问 Langfuse、规范化返回、统一错误信封。

不做：落库、质量判定、业务编排、缓存业务事实、回显凭据。

## 目录

```text
app/config.py      环境变量解析与 origin 校验
app/gateway.py     Langfuse SDK 的唯一使用点（tracing_enabled=False，不注册 TracerProvider）
app/candidates.py  候选发现的纯函数（与 eval-runner 同语义，便于逐条对拍）
app/models.py      对外响应模型
app/main.py        FastAPI 路由与错误处理
tests/             30 个用例，全部使用假客户端 / MockTransport，不发真实网络请求
```

## 本地运行

```bash
python3 -m venv .venv
.venv/bin/pip install -r requirements-dev.txt

cp .env.example .env            # 填入 BASE_URL / PUBLIC_KEY / SECRET_KEY
set -a && . ./.env && set +a

.venv/bin/uvicorn app.main:app --host 127.0.0.1 --port 8099
```

- 文档：http://127.0.0.1:8099/docs
- 自检：`curl -s localhost:8099/healthz`
- 连接校验：`curl -s localhost:8099/api/v1/connection`
- 候选发现：`curl -s "localhost:8099/api/v1/managed-score-candidates?environment=poc"`
- 观测摘要：`curl -s "localhost:8099/api/v1/observations?trace_id=<trace>"`

## 测试

```bash
.venv/bin/python -m pytest -q
```

## 端点

| 端点 | 说明 |
|---|---|
| `GET /healthz` | 存活与配置状态 |
| `GET /api/v1/connection` | 凭据与目标项目自检 |
| `GET /api/v1/datasets/{name}` | 冻结数据集快照（digest 口径与 Runner 一致） |
| `GET /api/v1/scores` | 按 trace/observation 读 Score |
| `GET /api/v1/managed-score-candidates` | 托管 Score 候选（30s 缓存，verified 语义见契约） |
| `GET /api/v1/observations` | 观测摘要（不含 input/output） |
| `POST /api/v1/otlp/projections` | 转发 OTLP 载荷（Bridge 是唯一出网口，上限 8 MiB） |

## 凭据来源

两种模式，二选一：

1. **按请求转发（推荐）**：请求头 `X-Langfuse-Base-Url` / `X-Langfuse-Public-Key` /
   `X-Langfuse-Secret-Key`（可选 `X-Langfuse-Project-Id`）。按请求构造 client，结束即关。
2. **服务端环境配置（兼容）**：三个头都缺时，读下面这些变量。

只给部分头会返回 `400 INVALID_CREDENTIAL_HEADERS`，不会悄悄回退。

## 连真机 Langfuse

凭据只放本机文件，不进仓库、不进聊天：

```bash
cp .env.langfuse.example .env.langfuse   # 仓库根目录，已被 .gitignore 忽略
# 填 LANGFUSE_BASE_URL / LANGFUSE_PUBLIC_KEY / LANGFUSE_SECRET_KEY
make langfuse-smoke                       # 起本模块并做只读冒烟
```

冒烟只做三件事：校验凭据与目标 project、按名字读一次数据集快照（含 `snapshot_digest`）、
按 environment 列一次托管 Score 候选。全部只读，不创建/修改任何远端资源；输出一律掩码。

还没有数据集时，先建一个（幂等，条目用固定 id）：

```bash
make langfuse-dataset      # 创建数据集 argus-smoke（4 条，覆盖意图/工具/升级/隐私）
```

端到端验证（bridge → java → 本地被测 Agent → 评分 → 结论）：

```bash
make e2e-langfuse          # 正例，期望 quality_conclusion = pass
make e2e-langfuse-fail     # 反例（Agent 故意答错），期望 fail
```

> 反例不是可有可无的：全绿只能证明链路通，反例才能证明评分真的在判。

可选项：`LANGFUSE_DATASET`（数据集名）、`LANGFUSE_DATASET_VERSION`（ISO-8601 UTC）、
`LANGFUSE_ENVIRONMENT`（查候选用，需与 Rule 的 environment 过滤一致）。

## 环境变量

| 变量 | 必填 | 说明 |
|---|---|---|
| `LANGFUSE_BASE_URL`（或 `LANGFUSE_HOST`） | 是 | 纯 origin，不得带路径/查询串 |
| `LANGFUSE_PUBLIC_KEY` | 是 | 服务端凭据，不落日志 |
| `LANGFUSE_SECRET_KEY` | 是 | 同上 |
| `LANGFUSE_PROJECT_ID` | 否 | 配置则强校验；不配置要求凭据仅可见一个项目 |
| `BRIDGE_UPSTREAM_TIMEOUT_SECONDS` | 否 | 上游超时，默认 30 |

## 新增端点时的规矩

1. 只加读取能力；写入（如 OTLP 投影）必须单独评审并带边界（有界重试、限流）。
2. 返回值必须是可直接被 Java 反序列化的纯 JSON，不用 Python 特有类型。
3. 任何上游异常都要经过 `_translate` 归一为稳定 `code`，不得把上游原文塞进 `message`。
4. 新端点必须有假客户端的单测；不要在单测里连真实 Langfuse。
