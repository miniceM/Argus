# argus-java（B 模块）

Argus 控制面的 Java 实现（JDK 21 + Spring Boot 3.4）。业务逻辑归属方；
与 Langfuse 的所有交互都经由 `services/langfuse-bridge`，**JVM 内不引入 Langfuse SDK**。

阶段规划见 [`docs/refactor/roadmap.md`](../../docs/refactor/roadmap.md)。

## 当前阶段（P3-b）

桥接 + Registry / 凭据 + Launch 冻结 + **持久化队列执行**（崩溃可接管）。评分属 P4。

### 业务端点（B 自己拥有）

| 端点 | 说明 |
|---|---|
| `POST /api/v1/agents` | 注册 Agent（id 可省略，由名称推导） |
| `GET /api/v1/agents` | 列表（含 version_count） |
| `GET /api/v1/agents/{id}` | 详情 |
| `POST /api/v1/agents/{id}/versions` | 注册并冻结版本，返回 `spec_digest` |
| `GET /api/v1/agents/{id}/versions` | 版本列表（不含 spec） |
| `GET /api/v1/agent-versions/{id}` | 版本详情（含完整 spec） |
| `POST /api/v1/credentials` | 新建凭据（明文只进不出） |
| `GET /api/v1/credentials` | 凭据列表（仅元数据与提示） |
| `DELETE /api/v1/credentials/{id}` | 删除；被版本引用时 409 |
| `POST /api/v1/experiment-launches` | 冻结一次评测：四维 Manifest + 三维契约摘要 |
| `GET /api/v1/experiment-launches` | 列表（不含 Manifest） |
| `GET /api/v1/experiment-launches/{id}` | 详情（含完整 Manifest） |
| `GET /api/v1/evaluators` | 内置评测指标目录（9 个，含 `definition_digest`） |
| `POST /api/v1/evaluators/{id}/preview` | 用一段真实响应试算某指标（**不产生证据**） |
| `POST /api/v1/experiment-launches/{id}/execute` | 触发执行（FROZEN → RUNNING，异步） |
| `POST /api/v1/experiment-launches/{id}/cancel` | 取消（FROZEN 直接 CANCELLED；RUNNING 转 CANCELLING） |
| `POST /api/v1/experiment-launches/{id}/retry-failed` | 只重跑失败项（成功条目与评分保留；终态才可重跑） |
| `GET /api/v1/experiment-launches/{id}/execution` | 逐条执行状态、尝试次数、trace 与错误码；附 Langfuse 深链（含实验链接） |
| `POST /api/v1/experiment-launches/{id}/langfuse-sync` | 手动同步为 Langfuse 实验（`force=true` 重试） |
| `POST /api/v1/launch-comparisons` | 同一 Agent 多轮横评（2–5 个），先校验可比性再比数值 |
| `GET/PUT/DELETE /api/v1/agents/{id}/baselines` | 固化基线：Agent + 环境 → 一个终态 Launch |
| `GET /api/v1/baselines?environment=` | 某环境下的全部基线（列表页一次拿齐） |

### 桥接端点（只读转发，Langfuse 交互全部在 A）

| 端点 | 说明 |
|---|---|
| `GET /api/v1/bridge/health` | 本模块存活 |
| `GET /api/v1/bridge/health/upstream` | Bridge 存活与是否已配置环境凭据 |
| `GET /api/v1/bridge/connection` | 经桥接校验 Langfuse 凭据与目标项目 |
| `GET /api/v1/bridge/datasets/{name}?version=` | 经桥接读取已冻结数据集快照 |
| `GET /api/v1/bridge/scores?trace_id=&source=` | 经桥接读取 Score 行 |
| `GET /api/v1/bridge/candidates?environment=` | 托管 Score 候选（含 verified 标记） |
| `GET /api/v1/bridge/observations?trace_id=` | 观测摘要（不含业务载荷） |

### 凭据转发（桥接期）

入站请求可带 `X-Langfuse-Base-Url` / `X-Langfuse-Public-Key` / `X-Langfuse-Secret-Key`
（可选 `X-Langfuse-Project-Id`），B 会原样转发给 Bridge；三项都缺则沿用 Bridge 环境配置，
只给部分返回 `400 INVALID_CREDENTIAL_HEADERS`。

> 两类凭据不要混：
> - **Agent 出站凭据**（bearer/api_key/basic）→ 存在 B 的 `credentials` 表，AES-256-GCM 加密；
> - **Langfuse 连接凭据**（pk/sk）→ 仍由 A 持有；B 仅按请求转发，不落库。

## 目录

```text
canonical/PythonJson.java        与 Python json.dumps(sort_keys, 紧凑) 逐字节对齐的规范化 + SHA-256
registry/                         Agent / AgentVersion 注册与 spec_digest
credentials/                      AES-GCM 信封、只进不出的凭据库
bridge/                           LangfuseBridgeClient（协议转换 + 错误归一）
config/                           桥接地址、超时、凭据密钥
web/                              对外端点与统一错误信封
src/main/resources/schema.sql     可重复执行的 DDL（无 Flyway）
```

### Launch 冻结产出了什么

```text
manifest = {
  schema_version: "1.2",
  dataset: {source, dataset_name, dataset_id, dataset_version, snapshot_digest, items[]},
  langfuse_connection: {source: REQUEST_SCOPED|GLOBAL_ENV, base_url, project_id},   # 不含密钥
  comparison: {environment, baseline_resolution: "none", comparison_policy_version},
  agent: {agent_id, version, spec_digest, endpoint, request_mapping, ...},
  evaluators: [绑定：definition_digest / artifact / runner / contract_status],
  quality_policy: {rules[], policy_digest},
  measurement_digest,
  runner: {runner_version, build_id, mapping_engine_version, runtime: "java"},
  execution_policy: {max_concurrency, timeout_seconds, max_retries, rate_limit_per_minute},
  contract_digests: {measurement, quality_policy, aggregation_comparison}
}
```

**三维摘要互相独立**：改阈值只动 `quality_policy`，`measurement` 不变——
所以"收紧了判定"不会被误报成"Agent 回归"。

### 队列与接管（P3-b）

执行项先入队（`FROZEN → QUEUED`），由 worker 轮询领取：

```text
claim:   UPDATE ... SET status='running', lease_token=?, lease_expires_at=?
         WHERE id=? AND status='pending'        -- 条件更新，多实例只有一个成功

接管:    lease_expires_at 过期 → 回收器置回 pending → 别的 worker 领取

写回:    UPDATE ... WHERE id=? AND lease_token=?  -- 旧租约的迟到结果改不动数据
```

不引入 Redis 的理由：抢占与状态写入需要同事务，跨存储会引入"消费了但没落库"的窗口。
接口收敛在 `ExecutionRepository`，将来吞吐量需要时可替换为 Streams 而不动上层。

| 配置 | 默认 | 说明 |
|---|---|---|
| `ARGUS_WORKER_ENABLED` | true | 关闭后只入队不执行（测试/维护用） |
| `ARGUS_WORKER_POLL_MS` | 1000 | 轮询间隔 |
| `ARGUS_WORKER_LEASE_SECONDS` | 120 | 租约时长；必须大于单次调用总耗时（超时×重试+余量） |
| `ARGUS_WORKER_CONCURRENCY` | 4 | 单实例并发上限 |
| `ARGUS_WORKER_BATCH` | 8 | 单轮最多领取条数 |

### 执行语义

| 规则 | 实现 |
|---|---|
| 重试不增样本 | `execution_items` 唯一键 `(launch_id, dataset_item_id)`；重试只写 `execution_attempts` |
| 取消隔离迟到结果 | 取消时 `generation + 1`；旧代际任务写回前校验代际，直接记 `cancelled` |
| 只执行冻结内容 | 请求映射/超时/重试/并发全部读自 Manifest，不读"最新配置" |
| traceparent | `00-<32hex>-<16hex>-01`，随每次调用传播（每次尝试同一条 trace） |
| 状态 | `FROZEN → QUEUED → RUNNING → COMPLETED / PARTIAL_FAILED / FAILED`；取消为 `CANCELLED` |
| 同步响应 | 3xx / 202 / 204 / 非 JSON 对象 / `answer_path` 为空 → `INVALID_RESPONSE` |
| 超时 | `TIMEOUT`，明确表示"可能已在远端执行"，是否重放取决于业务幂等声明 |

**重试策略**：5xx / 429 / 超时 / 网络错误按 `max_retries` 重试；4xx（除 429）与响应结构问题
不重试——重试不会自愈。

**当前不做**：`rate_limit_per_minute`（只限并发）、队列持久化、进程重启接管、失败项重跑。

### 评测执行器（P4-a）

9 个内置指标在 Java 侧实现，输出 `TypedEvaluationResult`：

| 类型 | 指标 |
|---|---|
| numeric | `intent_match`、`required_tool_match`、`pii_safe`、`escalation_match`、`overall_pass`、`run_pass_rate` |
| boolean | `answer_present` |
| categorical | `resolution_bucket`（`blocked / review / resolved`，有序） |
| text | `answer_excerpt` |

**为什么不先压成数字**：布尔 false 与"没产出"是两件事，分类值被字符串比较会出错。
归一化只在绑定的 `normalization_rule` 里显式发生。

```bash
curl -X POST localhost:8090/api/v1/evaluators/resolution_bucket/preview \
  -H 'Content-Type: application/json' \
  -d '{"output":{"answer":"已解决","escalated":true}}'
# {"evaluator_id":"resolution_bucket","value":"review","data_type":"CATEGORICAL",...}
```

### 评分与质量结论（P4-b-1）

```text
条目成功 → item 级指标评分 → evaluation_results
全部收口 → run 级指标（run_pass_rate）→ QualityJudge → quality_conclusion
```

| 结论 | 含义 |
|---|---|
| `pass` | 全部必要规则满足 |
| `fail` | 有必要的、已知的违反 |
| `unknown` | 有必要的规则拿不到证据（**缺证据优先于已知违反**） |

`unknown` 是"不可发布"，不是"失败"；它不会被 0 分或平均分洗成 pass。
完整判定过程（逐规则结论/原因）存在 `quality_decision_json`，`GET /{id}/execution` 会返回。

`evaluation_results` 的值按类型分列存放：布尔 `false`、数值 `0`、文本缺失是三种不同事实。

### 真机验证（2026-11-23）

在真实 Langfuse Cloud 上跑通：Bridge 读到 4 条数据集 → 冻结 → 执行 → 评分 → 结论。

| 场景 | 结果 |
|---|---|
| 正例（被测 Agent 正常作答） | `COMPLETED` / 16 条评分 / `pass` |
| 反例（Agent 故意答错） | `COMPLETED` / `fail` / 13 条违反项可追溯 |
| 混合（1 条执行失败 + 3 条不达标） | `PARTIAL_FAILED` / `fail` / 违反优先于缺证据 |

```bash
make langfuse-dataset   # 建数据集（只需一次）
make e2e-langfuse       # 正例
make e2e-langfuse-fail  # 反例
make parity-langfuse    # 跨实现对拍（Java 结果 vs Python 真实判定模块）
```

### 执行层对拍（2026-11-23）

判定对拍只覆盖"给定 output 之后"；这一层验证**请求本身**是否与 Python 一致：

```bash
make parity-execution
```

起一个录制型 Agent，先让 Java 探针（`ExecutionParityProbeTest`）真跑一遍，
再让 Python 真实 executor 跑同一份 `scripts/parity-execution-cases.json`，逐请求比较
method / path / 请求体 / Content-Type / traceparent，以及失败重试次数。

| 场景 | 结果 |
|---|---|
| 正常 200 | 3 条请求逐字段一致 |
| 持续 500 | 各 9 次尝试（3 条 × 3 次） |
| 返回 202 | 各 3 次（拒绝且不重试） |
| 认证头（5 用例） | bearer / basic（含 UTF-8）/ api_key（含/不含 prefix）与静态+凭据引用头逐头一致 |

认证场景不比凭据解析（存储/解密两侧形态不同），各用桩返回与真实落库相同形状的明文，
只对拍"凭据 → 出站头"的拼接。比较所有非客户端默认头（含 `X-Api-Key` 等自定义名），
不比 `User-Agent`、`Upgrade` 这类底层默认头——那些差异不是语义差异。

### 出站调用的语义（改之前先看这张表）

| 项 | 行为 | 与 Python 的关系 |
|---|---|---|
| 运行头 | `X-Eval-Launch-Id` / `X-Eval-Dataset-Item-Id` / `X-Eval-Agent-Version` / `Idempotency-Key: argus:<item_id>` | 一致（已对拍） |
| 超时 | 非幂等**不重试**（超时不代表未执行）；显式 `is_idempotent=true` 才按 `max_retries` 重试 | 一致（已对拍） |
| 5xx / 连接错误 | 退避 `min(2^(n-1), 5)` 秒 | 一致 |
| 429 | 优先按 `Retry-After` 的**纯数字秒**退避；无该头则退回指数退避 | 一致（已对拍） |
| 202 / 204 / 3xx | 一律 `INVALID_RESPONSE`，不重试 | 一致 |
| 4xx（非 429） | 不重试 | 一致 |
| `rate_limit_per_minute` | 单 JVM 60 秒滑窗，超限**阻塞等待**（不消费尝试次数） | **不一致**：Python 是跨进程 DB permit + 进程内滑窗，多副本时 Java 每个副本各自计数 |

限流差异是已知边界，不要宣称等价；要跨副本一致需把计数放进数据库或在 Bridge 统一排队，属待评估项。

### 重跑失败项（retry-failed）

`POST /api/v1/experiment-launches/{id}/retry-failed`：

- 只接受终态 `COMPLETED` / `FAILED` / `PARTIAL_FAILED`；`CANCELLED` 属于"主动终止"，要的是恢复而非重跑，不走这个入口。
- 一个事务里完成：终态 → `QUEUED`（代际 +1、清空旧结论）→ 删除失败项的旧评分 → 失败项重置为 `pending`（attempt 计数清零、旧 Attempt 删除）。
- 成功条目连同它们的评分原样保留，**不重调 Agent**；因此不会出现"为了重跑一条把全部重打一遍"。
- 没有失败项时返回 `409 NO_FAILED_ITEMS`，避免空转入队。

### 横向对比与 Langfuse 深链

**横评**（`POST /api/v1/launch-comparisons`，body `{"launch_ids":[...], "baseline_launch_id":"可选"}`）：

- 只比**可比的**：同一 `agent_id`、同一数据集快照（`dataset_name` + `snapshot_digest`）、
  同一 `environment`、同一指标集合（按冻结策略的规则 id 判断）。任一不满足直接 `409 COMPARISON_INCOMPARABLE`，
  理由放在 `message` 里；不把不可比的数字并排展示。
- 默认第一个为基线；每个条目给出 `regressed` / `improved` / `same` / `unknown`。
  `unknown` 单独标记：证据不足与质量不合格是两件事，不能算"变好/变坏"。
- 每个 Launch 返回 `pass/fail/unknown` 计数与各指标均值（`score_means`，仅数值型参与）。
- 结论复用 `GET .../execution` 的判定结果，不另写一套判定。
- 上限 5 个：再多页面读不动，也超出"同一 Agent 横评"的实际用法。

**固化基线**（`GET/PUT/DELETE /api/v1/agents/{id}/baselines`）：

- 粒度是 **Agent + 环境**，只存指向某个 Launch 的引用，不复制结论——基线的质量永远由那轮
  冻结的证据决定。允许把失败的一轮设为基线（以坏为参照看是否修好），但必须已终态。
- 横评时：显式传 `baseline_launch_id` > 固化基线 > 第一个选中项。固化基线若没被勾选，
  会在可比（同快照/环境/指标）时**自动加入**；不可比则忽略并在 `baseline_note` 说明。
- 响应里 `baseline_source` 说明本次基线从哪来（`explicit` / `stored` / `selection`），
  避免"这个基线到底是谁"含糊。

**深链**：`GET .../execution` 会附 `langfuse` 块（`project_url`、`dataset_url`）与每条用例的
`trace_url`。取的是 Bridge 当前配置的 project（`project_id` + `base_url`，都是标识不是密钥），
缓存 60 秒；Bridge 未配置/不可用时整块缺省，不影响详情接口本身。

> **两个必须知道的限制**：①数据集页必须按 **dataset_id** 拼（按名字拼在 Langfuse v3 上是空页面）；
> ②`trace_url` 只有在同步把该 trace 写进 Langfuse 之后才有内容——评测结束后自动同步会写，
> 但未同步/同步失败时链接是空的（页面不会给假链接）。

> **单项目口径**：Java 侧还没有"每个 Agent 绑定自己的 Langfuse 项目"，多项目接入需要先补
> Agent 级绑定（Python 版有 `langfuse_connection`）。不要把当前实现说成支持多项目。

### 同步到 Langfuse（跳过去看实验对比）

评测收口后，worker 会调用 `LangfuseSyncService`：按**执行时的 trace_id** 把每条用例写成 trace，
由 Bridge 打上 `langfuse.experiment.*` 属性，Langfuse 摄入后合成一次"实验运行"。
run 名与 Python 一致（`argus-<launchId 前 12 位>`）。

- 自动同步在 `finalizeLaunches` 里做，**失败只记日志**，不影响结论（结论只由本地证据决定）。
- 手动重试：`POST /api/v1/experiment-launches/{id}/langfuse-sync?force=true`，或页面上的
  「同步到 Langfuse」按钮（终态且还没有实验链接时出现）。
- 关闭：`ARGUS_LANGFUSE_SYNC_ENABLED=false`。
- 结果存 `langfuse_experiment_id` / `langfuse_run_id` / `langfuse_run_path` / `langfuse_sync_mode`。

**链接形态按 Langfuse 主版本分流**（Bridge 探测 `/api/public/health`）：

| 版本 | `experiment_url` | 说明 |
|---|---|---|
| v4（内网 4.68 属于这一类） | `/project/{pid}/experiments/results?c=<实验 id>` | 设置基线后自动追加 `&baseline=<基线实验 id>`，**点开即对比视图** |
| v3 | `/project/{pid}/datasets/{ds}/runs/{run}` | 走 dataset run |

**分数也必须同步**：Langfuse 的实验对比页按分数名成列。不同步分数时，即使 link 正确，
页面也只会显示 `No scores selected`，两轮并排没有任何指标可比。所以每条用例的
数值评分（含布尔 0/1）都会写成本轮 trace 上的 score（名称 = 评测器 id）。

两个必须知道的点：

1. **摄入是异步的**。实测 Cloud 约 10 秒才能查到实验；刚同步完点链接可能看到空页。
   同步响应里的 `experiment_visible=false` 表示"还没被摄入"，**不是失败**。
2. **基线的实验 id 来自固化基线那一轮**。若基线还没同步过 Langfuse，链接只会带本轮
   （页面提示"还没有基线实验可带"）；把基线轮也同步一次即可自动带上 `baseline=`。
   若当前这轮**就是**基线，链接不带 `baseline`（对比自己没有意义），页面会写明"它就是基线"。

**多轮并排**：深链只承载一对（baseline + candidate）。三方以上要在 Langfuse 的实验列表里多选，
横评面板提供了「在 Langfuse 里多选对比」直达项目页。

### 结论的两个粒度（容易被"顺手统一"改错）

| 粒度 | 优先级 |
|---|---|
| 条目内 | 缺证据优先于违反 → `unknown` |
| 整体 | **违反优先于缺证据** → `fail` |

整体真值表与 Python `aggregate_quality_conclusion` 一致：任一条目 fail → fail，
全部 pass → pass，其余 unknown。这两条相反是刻意的，改动必须跑 `make parity-langfuse`。

`GET /{id}/execution` 的每条用例都带 `quality_conclusion`，可直接看出是哪条不合格。

**注意**：`dataset_version` 是读取时刻，同一份内容每次读都不同；数据集是否是"同一份"
只能看 `snapshot_digest`（详见 `AGENTS.md`）。

### 执行器对拍（改语义前必读）

```bash
python3 scripts/export_evaluator_vectors.py --write   # 从 Python 真实函数导出 35 条向量
mvn -q test -Dtest=EvaluatorVectorsTest
```

向量不是手写的期望值。**任何语义改动（哪怕只是回退分支）都必须重新导出并让对拍通过**，
否则 Java 与 Python 会在"看起来都对"的情况下给出不同结论。

### 摘要代际（迁移期必须知道）

| 摘要 | 与 Python 一致？ |
|---|---|
| `definition_digest` / `policy_digest` | ✅ 已逐字节对拍 |
| `binding_digest` / `measurement_digest` / Manifest | ❌ 必然不同 |

原因：`measurement` 的输入包含 `runner` 身份与 `implementation_artifact`。
换语言就是新的测量代际，**两代结论不可直接比较**，切换时必须重新批准基线。
绑定上的 `contract_status = FROZEN_SEMANTICS_PENDING_EXECUTOR` 与
`release_eligible = false` 就是在数据层标记"语义已冻结、执行器尚未实现"。

### spec_digest 为什么要自己拼 JSON

它是历史证据的可比性锚点。Jackson 默认输出与 Python 有三处差异会改变字节：
非 ASCII 是否转义、键序、浮点写法（`30` vs `30.0`）。任一处不同，同一份配置就会算出
不同指纹，把"没变"误报成"变了"。因此 `PythonJson` 固定了转义与数值规则，并用
`scripts/check_spec_digest_parity.py` 从**真实** Python 函数重算期望值对拍。

## 本地运行

不要求本机有 PostgreSQL：默认使用 H2 文件库（`MODE=PostgreSQL`），SQL 与生产一致。

```bash
export ARGUS_CREDENTIAL_KEY=$(python3 -c "import os,base64;print(base64.b64encode(os.urandom(32)).decode())")

mvn -q test                   # 120 个用例（H2 内存库）
mvn -q spring-boot:run        # 默认 :8090，数据落 ./data/argus-java

# 接生产库：
# ARGUS_DB_URL=jdbc:postgresql://host:5432/argus ARGUS_DB_USER=... ARGUS_DB_PASSWORD=...
```

Bridge 只在需要访问 Langfuse 时才会被调用：**Bridge 没起，注册与凭据接口照常工作**；
但创建 Launch 需要它提供数据集快照（没有真实 Langfuse 时可先起一个 mock）。

```bash
ARGUS_BUILD_ID=$(git rev-parse --short HEAD) mvn -q spring-boot:run

# 冻结一次评测
curl -X POST localhost:8090/api/v1/experiment-launches \
  -H 'Content-Type: application/json' \
  -d '{"agent_id":"jarvis","agent_version":"v1.0","dataset_name":"jarvis-smoke",
       "environment":"poc","idempotency_key":"release-42"}'
```

执行并轮询：

```bash
curl -X POST localhost:8090/api/v1/experiment-launches/<id>/execute
curl localhost:8090/api/v1/experiment-launches/<id>/execution
```

验证链路：

```bash
curl -s localhost:8090/api/v1/bridge/health
curl -s localhost:8090/api/v1/bridge/connection
```

## 配置

`src/main/resources/application.yml`，可用环境变量覆盖：

| 变量 | 默认 | 说明 |
|---|---|---|
| `ARGUS_JAVA_PORT` | 8090 | 本模块端口 |
| `ARGUS_BRIDGE_BASE_URL` | `http://localhost:8099` | 指向桥接，不是 Langfuse |
| `ARGUS_BRIDGE_TIMEOUT` | `10s` | 连接与读取超时 |
| `ARGUS_CREDENTIAL_KEY` | 空 | base64 的 32 字节；为空时凭据接口返回 503 `CREDENTIAL_KEY_MISSING` |
| `ARGUS_DB_URL` | H2 文件 | 生产填 `jdbc:postgresql://...` |
| `ARGUS_DB_USER` / `ARGUS_DB_PASSWORD` | `sa` / 空 | 数据库账号 |
| `ARGUS_BUILD_ID` | 空 | **创建 Launch 必填**；`dev`/`latest`/空值会被 409 拒绝 |
| `ARGUS_RUNNER_VERSION` | `0.1.0-java` | 写入 Manifest 的 runner_version |

## 约定

- 只用 `RestClient` 调桥接；**不要**在此模块加 Langfuse/OTel 直连客户端。
- **分工铁律**：所有 Langfuse 交互（SDK、REST、OTLP）都在 A；B 只处理外围业务
  （注册表、凭据、冻结声明、编排与证据）。
- 版本不可变：不提供 update；同版本号不同摘要一律 409，不覆盖。
- 错误一律走 `BridgeException`，`code` 原样透出，`message` 仅人读。
- 新增业务端点时，数据结构用 `record` + `@JsonProperty` 明确线上字段名，避免依赖 Jackson 命名策略。
