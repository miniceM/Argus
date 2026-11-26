# Langfuse Bridge API 契约（v1）

> 服务：`services/langfuse-bridge`（Python + FastAPI）
> 消费方：`services/argus-java`（Java 21）
> 事实来源：运行中的 `/openapi.json`；本文件只做导读与语义约定。

---

## 1. 定位

Bridge 是**唯一**持有 Langfuse SDK 的进程。它只做三件事：

1. 用服务端凭据访问 Langfuse；
2. 把结果规范化成稳定的 JSON；
3. 用统一错误信封屏蔽上游细节。

它**不**落库、**不**判定质量、**不**缓存业务事实、**不**回显凭据。

---

## 2. 通用约定

| 项 | 约定 |
|---|---|
| 基础路径 | `/api/v1` |
| 内容类型 | `application/json; charset=utf-8` |
| 鉴权 | 无入站鉴权（假定处于受控内网/同 Pod 网络）；凭据只在上游使用 |
| 时间 | 一律 ISO-8601 UTC（`2026-11-01T00:00:00+00:00`） |
| 错误信封 | `{"error":{"code":"...","message":"..."}}` |
| 秘密 | 任何响应、日志都不含 pk/sk、上游响应原文 |

### 凭据来源（两种模式）

| 模式 | 触发条件 | 行为 |
|---|---|---|
| 按请求转发（推荐） | 请求头同时带 `X-Langfuse-Base-Url` / `X-Langfuse-Public-Key` / `X-Langfuse-Secret-Key` | 按请求构造 client，请求结束即关闭；不缓存、不落盘 |
| 服务端环境配置（兼容） | 三个头都缺 | 使用进程环境变量里的 `LANGFUSE_*` |

- 只提供部分头 → `400 INVALID_CREDENTIAL_HEADERS`，**不回退**到环境配置。
- 可选 `X-Langfuse-Project-Id`，用于强校验目标项目。
- `X-Langfuse-Base-Url` 必须是 http(s) 纯 origin（无路径/查询/内嵌凭据）。
- Bridge 不记录这些头部；反向代理与访问日志需自行确保不落 header。

### 错误码

| code | HTTP | 含义 |
|---|---|---|
| `BRIDGE_NOT_CONFIGURED` | 503 | 未配置 Langfuse 连接信息 |
| `LANGFUSE_AUTH_FAILED` | 502 | 上游 401/403 |
| `LANGFUSE_NOT_FOUND` | 404 | 上游 404（含数据集不存在） |
| `LANGFUSE_RATE_LIMITED` | 503 | 上游 429 |
| `LANGFUSE_UNAVAILABLE` | 503 | 上游 5xx |
| `LANGFUSE_PROJECT_MISMATCH` | 409 | 配置的 project 与凭据可访问项目不一致 |
| `LANGFUSE_PROJECT_AMBIGUOUS` | 409 | 未配置 project 且凭据可见多个项目 |
| `INVALID_DATASET_VERSION` | 400 | 版本不是 UTC 时间戳 |
| `INVALID_ENVIRONMENT` | 400 | `environment` 为空或仅空白 |
| `DATASET_FETCH_FAILED` / `SCORES_FETCH_FAILED` | 502 | 其他上游失败 |
| `CANDIDATES_FETCH_FAILED` / `OBSERVATIONS_FETCH_FAILED` | 502 | 候选/观测拉取失败 |
| `INVALID_CREDENTIAL_HEADERS` | 400 | 凭据头不完整或 origin 非法 |
| `EMPTY_OTLP_PAYLOAD` / `OTLP_PAYLOAD_TOO_LARGE` | 400 / 413 | OTLP 载荷为空或超过 8 MiB |
| `OTLP_REJECTED` | 422 | Langfuse 以 4xx 拒绝载荷 |
| `BRIDGE_INTERNAL` | 500 | 桥接自身异常（不返回堆栈） |

> Java 侧不得依赖 `message` 文案做分支判断，只看 `code`。

---

## 3. 端点

### 3.1 `GET /healthz`

不访问 Langfuse，仅反映进程存活与是否已配置凭据。

```json
{"status": "ok", "bridge_version": "0.1.0", "configured": true}
```

### 3.2 `GET /api/v1/connection`

校验凭据可用性与目标项目身份。

**规则**

- 配置了 `LANGFUSE_PROJECT_ID`：必须出现在凭据可访问项目列表中，否则 `LANGFUSE_PROJECT_MISMATCH`。
- 未配置：凭据必须恰好可见 **1** 个项目，否则 `LANGFUSE_PROJECT_AMBIGUOUS`（不猜）。

```json
{"verified": true, "project_id": "p-1", "base_url": "https://cloud.langfuse.com", "checked_at": "2026-11-23T01:00:00+00:00"}
```

### 3.3 `GET /api/v1/datasets/{name}?version=`

读取并冻结数据集快照。语义与 `eval-runner` 的 `DatasetResolver` 一致。

| 参数 | 必填 | 说明 |
|---|---|---|
| `name` | 是 | Langfuse 数据集名称（精确匹配） |
| `version` | 否 | ISO-8601 **UTC** 时间戳；省略则冻结"当前时刻" |

```json
{
  "dataset_name": "ard-jarvis-test",
  "dataset_id": "ds-123",
  "dataset_version": "2026-11-23T01:00:00+00:00",
  "snapshot_digest": "3f2a…",
  "items_count": 6,
  "items": [
    {"id": "i-1", "input": {"q": "…"}, "expected_output": {"a": "…"}, "metadata": null}
  ]
}
```

**`snapshot_digest` 定义（契约，不可单方面修改）**

```text
items' = items 按 id 升序
canonical = json.dumps(items', sort_keys=True, separators=(",", ":"))
snapshot_digest = hex(sha256(canonical.encode("utf-8")))
```

字段名固定为 `id` / `input` / `expected_output` / `metadata`，值为 `null` 的字段也必须参与序列化。

> 该 digest 会进入 Manifest 与 Baseline 比较，任何口径变化都等于让历史证据不可比。

### 3.4 `GET /api/v1/scores`

按 trace/observation 读取 Score 行。

| 参数 | 必填 | 说明 |
|---|---|---|
| `trace_id` | 是 | |
| `observation_id` | 否 | 托管采纳建议传，用于精确定位 |
| `name` | 否 | Score 名称过滤 |
| `source` | 否 | 托管采纳**固定传 `EVAL`**，避免把在线监控分混入 |
| `limit` | 否 | 默认 100，上限 200 |

```json
{
  "count": 1,
  "scores": [
    {
      "score_id": "s-1",
      "name": "answer_ok",
      "data_type": "BOOLEAN",
      "value": true,
      "source": "EVAL",
      "trace_id": "t-1",
      "observation_id": "o-1",
      "comment": null,
      "evaluation_rule_id": "r-1",
      "evaluator_id": "e-1",
      "evaluator_version_id": "v-3"
    }
  ]
}
```

**语义约束**

- `data_type` 保持 Langfuse 原样大写（`BOOLEAN` / `NUMERIC` / `CATEGORICAL` / `TEXT`），**不做隐式转换**。
- `value` 保留原始类型：真实 `false` 就是布尔 `false`，不是 `0`。
- 只透出采纳必需的 provenance 三字段，不透传整块 `metadata`。

### 3.5 `GET /api/v1/managed-score-candidates?environment=`

只读发现可用于本次评测的托管 Score 候选。语义与 `eval-runner` 的
`managed_score_candidates.py` 一致，逐条对拍通过后才允许切换。

| 参数 | 必填 | 说明 |
|---|---|---|
| `environment` | 是 | 本次 Launch 的环境；用于匹配 Rule 的 environment filter |

筛选规则（全部满足才入选）：

1. Rule `enabled=true` 且 `sampling > 0`；
2. Rule 的 `filter` 同时包含 `name = remote-agent-http` 与 `environment = <入参>`；
3. Evaluator 存在、`status=active` 且未 `paused`；
4. 一个 Rule 的每个 `evaluatorAssignment` 产出一条候选。

```json
{
  "environment": "poc",
  "count": 2,
  "candidates": [
    {
      "rule_id": "r-1", "evaluator_id": "e-1", "evaluator_name": "answer judge",
      "evaluator_type": "llm_as_judge", "data_type": "boolean",
      "score_name": "answer_ok", "verified": true, "enabled": true, "sampling": 1.0
    },
    {
      "rule_id": "r-2", "evaluator_id": "e-2", "evaluator_name": "code check",
      "evaluator_type": "code", "data_type": null,
      "score_name": null, "verified": false, "enabled": true, "sampling": 1.0
    }
  ]
}
```

**`verified` 的含义**：只有在该 Rule 真实产生过 `source=EVAL` 的 Score 时，才能拿到
`score_name` / `data_type`（取最新一条）。`verified=false` 表示该 Rule 尚未跑过，
名称必须人工填写；这种情况不能假装"已确认"。

> 候选列表**不是**采纳资格：执行后的采纳仍需按 Score metadata 逐字校验
> `evaluation_rule_id` / `evaluator_id` / `dataType` / `projectId`。

**缓存**：进程内 30 秒 TTL（键 = base_url + project + environment）。打开页面不会每次打上游。

### 3.6 `GET /api/v1/observations?trace_id=&limit=`

按 trace 读取观测摘要，用于排查"Rule 为什么没命中"。

| 参数 | 必填 | 说明 |
|---|---|---|
| `trace_id` | 是 | |
| `limit` | 否 | 默认 100，上限 200 |

```json
{"count": 1, "observations": [{"observation_id": "o-1", "trace_id": "t-1",
  "name": "remote-agent-http", "type": "TOOL", "parent_observation_id": null,
  "start_time": "2026-11-01T00:00:00+00:00", "end_time": null, "level": null, "environment": "poc"}]}
```

**刻意不返回 `input` / `output`**：业务载荷不穿过桥接层，需要时按需单开端点并评估脱敏。

### 3.7.1 `POST /api/v1/dataset-runs`

把一次评测同步成 Langfuse 的"实验运行"。**按 Langfuse 主版本分流**（同一份代码要同时服务内网 4.x 与旧版 v3）：

| 版本 | 做法 | 链接 |
|---|---|---|
| v4（含内网 4.68） | 只写 trace，带 `langfuse.experiment.*` 属性，由摄入侧合成实验 | `/project/{pid}/experiments/results?c={experiment_id}` |
| v3 | 写 trace + `dataset_run_items`，再反查 `run_id` | `/project/{pid}/datasets/{ds}/runs/{run}` |

版本通过 `GET /api/public/health` 的 `version` 探测（进程内缓存）；探测失败按 v4 处理。

```json
{
  "dataset_name": "argus-java-smoke",
  "run_name": "argus-eef5e804-d08",
  "description": "Argus 评测 · ...",
  "environment": "poc",
  "metadata": {"launch_id": "..."},
  "items": [
    {"dataset_item_id": "item-1", "trace_id": "<32 hex>", "name": "item-1",
     "input": {}, "output": {}, "expected_output": {},
     "scores": [{"name": "intent_match", "value": 1.0},
                {"name": "escalation_match", "value": 0.0, "data_type": "BOOLEAN"}],
     "metadata": {"conclusion": "pass"}}
  ]
}
```

v4 响应：

```json
{"accepted": true, "sync_mode": "EXPERIMENT", "run_name": "...", "run_id": "",
 "experiment_id": "7233493ad30a9243", "experiment_visible": true,
 "dataset_id": "ds-id", "run_url_path": "/project/<pid>/experiments/results?c=7233493ad30a9243",
 "traces": 4, "scores_written": 16, "scores_skipped": 0,
 "items_linked": 4, "items_skipped": 0, "items_failed": 0}
```

- **`experiment_id` 由 run_name 的 sha256 前 16 位导出**（确定性）。同一次 Launch 重复同步落回同一个实验，
  条目是覆盖而非新增——所以"同步失败重试"不会在 Langfuse 里堆出一串重复实验。
- **`experiment_visible=false` 不是失败**：OTLP 摄入是异步的（实测 Cloud 约 10 秒可查），
  Bridge 只做约 4 秒的有界等待就返回；链接依然有效，稍后打开即可。
- 「与基线对比」不靠 Bridge：Java 侧在链接上追加 `&baseline=<基线实验 id>`。
- 每个条目的 trace 上会写：`experiment.id` / `experiment.name` / `experiment.dataset.id` /
  `experiment.item.id` / `experiment.item.expected_output` / `experiment.item.root_observation_id`
  （后者必须等于根 span 自己的 spanId）。属性缺一项，结果页就会缺列或找不到条目根。
- 数据集在 Langfuse 不存在时不阻断同步，`dataset_id` 返回空串（实验仍按 id 归组）。
- **`scores` 决定对比页有没有指标列**：不写分数时 Langfuse 只显示 `No scores selected`，
  两轮实验并排也是空的。只接受数值（布尔用 1/0，`data_type=BOOLEAN`）；
  文本/分类**不写**，宁可缺列也不凭空造 0。
- 分数 id = `score:<run_name>:<dataset_item_id>:<指标名>`，重复同步是 upsert，不会堆重复分数。
- 坑：SDK 会把显式传入的 `None` 原样发出去，`data_type: null` 会被 Langfuse 判 400。
  Bridge 只在有值时才带可选参数。

v3 响应（兼容旧版）：

```json
{"accepted": true, "sync_mode": "DATASET_RUN", "run_name": "...", "run_id": "run-1",
 "experiment_id": "7233493ad30a9243",
 "dataset_id": "ds-id", "run_url_path": "/project/<pid>/datasets/<ds>/runs/<run>",
 "traces": 4, "items_linked": 4, "items_skipped": 0, "items_failed": 0}
```

- 重复条目被上游拒绝时计入 `items_skipped`，不当作失败。
- `sync_mode=TRACES_ONLY`：trace 已写入但没有可跳的详情页（老版本缺接口时的兜底）。
- `trace_id` 必须沿用执行时的那一个（Java 侧 `traceparent`），否则实验条目与执行明细对不上。

### 3.7 `POST /api/v1/otlp/projections`

Bridge 是**唯一**向 Langfuse 发 OTLP 的出口。此端点只做鉴权与状态映射，不解析、不重写、不记录载荷内容。

| 项 | 约定 |
|---|---|
| Content-Type | `application/x-protobuf` |
| Body | 调用方已构造好的 `ExportTraceServiceRequest` 字节 |
| 大小上限 | 8 MiB |
| 成功 | `202 {"accepted": true, "upstream_status": 202}` |
| 鉴权 | 使用与其它端点相同的凭据来源（请求头或环境配置） |

```bash
curl -X POST "$BRIDGE/api/v1/otlp/projections" \
  -H "Content-Type: application/x-protobuf" \
  -H "X-Langfuse-Base-Url: https://cloud.langfuse.com" \
  -H "X-Langfuse-Public-Key: $PK" \
  -H "X-Langfuse-Secret-Key: $SK" \
  --data-binary @payload.pb
```

上游映射：401/403 → `LANGFUSE_AUTH_FAILED`(502)；429 → `LANGFUSE_RATE_LIMITED`(503)；
5xx → `LANGFUSE_UNAVAILABLE`(503)；其它 4xx → `OTLP_REJECTED`(422)。

> 载荷构造仍在调用方（当前为 Python Runner）。是否把构造逻辑也搬进 Bridge 属 P4，届时需单独评审脱敏与体积边界。

---

## 4. 兼容性策略

- 新增字段：向后兼容，消费方必须容忍未知字段（Jackson 默认忽略）。
- 删除/改名/改语义：只允许在 `/api/v2` 中进行，v1 保持。
- `snapshot_digest` 与 `data_type` 的口径变更视为**破坏性变更**，需同时更新 `docs/refactor/roadmap.md` 的迁移说明与对拍测试。
