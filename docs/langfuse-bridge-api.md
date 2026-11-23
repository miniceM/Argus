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
| `DATASET_FETCH_FAILED` / `SCORES_FETCH_FAILED` | 502 | 其他上游失败 |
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

---

## 4. 兼容性策略

- 新增字段：向后兼容，消费方必须容忍未知字段（Jackson 默认忽略）。
- 删除/改名/改语义：只允许在 `/api/v2` 中进行，v1 保持。
- `snapshot_digest` 与 `data_type` 的口径变更视为**破坏性变更**，需同时更新 `docs/refactor/roadmap.md` 的迁移说明与对拍测试。
