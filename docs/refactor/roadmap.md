# Argus 重构路线图：Python 侧缩为 Langfuse 桥接，Java 侧承接控制面

> 状态：P0–P4b1 已落地；真机验证、判定与执行层对拍通过；快照/基准/门禁待续（2026-11-23）
> 依据：`docs/product-boundaries.md`、`AGENTS.md` §2、`docs/usage-guide.md`

---

## 1. 目标形态

```text
argus-web（Vue 3） / CLI / CI
        │  HTTP
        ▼
argus-java（B 模块，JDK 21 + Spring Boot）
  业务逻辑：Registry / Launch 冻结 / 执行编排 / 证据 / 门禁
        │  HTTP（无 Langfuse SDK）
        ▼
langfuse-bridge（A 模块，Python + FastAPI）
  唯一持有 Langfuse SDK：Dataset 读取、Score 读取、OTLP 投影、连接自检
        │  HTTPS
        ▼
Langfuse
```

两条硬边界：

1. **Langfuse SDK 只出现在 A 模块**。Java 侧不得引入任何 Langfuse/OTel 客户端去直连 Langfuse，否则"唯一出口"失效。
2. **业务状态只归 Java**。A 模块不落库、不做判定、不缓存业务事实；它只做协议转换与规范化。

---

## 2. 为什么这样切

| 现状痛点 | 切分后 |
|---|---|
| Langfuse SDK 与评测业务混在同一进程，SDK 升级影响全部逻辑 | SDK 升级只影响 A，接口不变则 B 无感 |
| 状态机驱动的编排更适合强类型与事务语义 | B 用 Java，`@Transactional` + 乐观锁直接表达 CAS |
| 团队长期维护 Java | 业务主干在自己熟悉的技术栈 |
| 迁移风险 | 每次只切一条链路，旧 Python Runner 照常可跑 |

**不采用**：一次性重写（无法保证证据口径不漂移）、在 Java 里手搓 Langfuse REST（等于把 SDK 的兼容性维护搬进业务代码）。

---

## 3. 阶段划分（按优先级）

### P0 · 边界与契约先行 —— ✅ 本次已交付

**交付物**

- `services/langfuse-bridge/`（A）：4 个只读端点 + 统一错误信封 + 9 个测试。
- `services/argus-java/`（B）：`LangfuseBridgeClient` + 错误归一 + 桥接冒烟端点 + 7 个测试。
- 契约文档 `docs/langfuse-bridge-api.md`。

**为什么先做这个**：所有后续阶段都依赖"dataset 快照口径"和"score 行结构"这两份契约。先把它们固定，迁移才不会各自解释。

**验收**：`make bridge-test` 与 `make java-test` 全绿；两端错误码一致（`BRIDGE_NOT_CONFIGURED` / `LANGFUSE_AUTH_FAILED` 等）。

---

### P1 · 读面补全 —— ✅ 已交付（2026-11-23）

**A 侧**

- `GET /api/v1/managed-score-candidates?environment=`：Rules + Evaluators + 最近 EVAL Score 三路合并；
  筛选与 `verified` 判定逐条对齐 `managed_score_candidates.py`，30 秒进程内缓存。
- `GET /api/v1/observations?trace_id=`：返回观测摘要，**刻意不含 input/output**。
- 连接自检的 project 语义已有测试覆盖（配置则强校验 / 未配置要求唯一项目）。

**B 侧**

- `GET /api/v1/bridge/candidates`、`GET /api/v1/bridge/observations`：原样透出，Console 可直接消费。

**验收状态**

- 逻辑对拍以单测固定（21 个 Python 用例 + 11 个 Java 用例），覆盖：禁用 Rule、sampling=0、
  name/environment filter 不匹配、Evaluator 暂停、无历史 Score → `verified=false`、
  多历史 Score 取最新、code evaluator 无 outputDefinition 等分支。
- **尚未完成**：与真实 Langfuse 项目的端到端对拍（需要可用凭据），属下一轮阻塞项。
- "Agent 版本体检 / Dataset 预览"归入 P2（需要业务表访问），不在 P1 交付。

---

### P2-a · Registry + 凭据（第一个写阶段）—— ✅ 已交付（2026-11-23）

**范围**

- Agent / AgentVersion 注册与查询，`spec_digest` 与 Python 逐字节一致（含非 ASCII 转义）。
- 凭据库：AES-256-GCM 信封、只进不出、被引用时禁止删除。Java 真正持有凭据，Vue 不再手输 pk/sk。
- Vue 新增「Agent 与版本」「凭据」两页，直接调用 B 的写端点。

**边界（2026-11-23 用户确认）**

- **与 Langfuse 的所有交互只在 A 模块**；B 不引入 Langfuse SDK、不直连、不解析上游响应。
- B 只负责外围业务：注册表、凭据、冻结声明、后续的编排与证据。

**已交付的验收证据**

- `make java-test`：36 passed，其中 5 个用例直接对比 Python 侧真实函数算出的摘要。
- `python3 scripts/check_spec_digest_parity.py` 可随时重算期望值（AST 抽取真实实现，不复制算法）。
- 冒烟：jarvis v1.0 的 `spec_digest` 与 Python 对同一 payload 的结果完全相同
  （`0f77eec5…35cbb`）；Bridge 未启动时注册/凭据接口照常工作，证明无隐性耦合。

**后续（已在 P2-b 完成）**

- Launch 冻结所需的测量语义已通过 `evaluator-catalog.json` 从 Python 导出并在 B 实现，
  启动时重算摘要校验；详见 P2-b。

---

### P2-b · Launch 冻结（四维 Manifest）—— ✅ 已交付（2026-11-23）

**范围**

- `POST /api/v1/experiment-launches`：Dataset 快照（经 A）+ AgentVersion（B）+ Evaluators
  + QualityPolicy + Runner 身份 → 不可变 Manifest；`idempotency_key` 保证重试不产生第二个 Launch。
- `GET /api/v1/experiment-launches[/{id}]`：列表 / 详情（详情返回完整 Manifest 与三维摘要）。
- `GET /api/v1/evaluators`：冻结目录（9 个内置指标，含 `definition_digest`）。
- Vue「评测任务」页：选择 Agent/版本/数据集/指标 → 冻结 → 查看三维摘要与 Manifest。

**测量语义的归属（2026-11-23 决策）**

- 测量语义（Evaluator 定义、QualityPolicy 规则）属于业务，实现在 B，**不进 A**。
  A 只提供"Langfuse 里的数据集/评分是什么"这类只读事实。
- `evaluator-catalog.json` 由 `scripts/export_measurement_fixtures.py` 从真实 Python 模块导出；
  Java 启动时**重算每个 content_digest** 并与目录比对，漂移即启动失败。

**已交付的验收证据**

- `definition_digest` / `policy_digest` 与 Python **逐字节一致**（5 个对拍用例，
  含中文描述的 `ensure_ascii=False` 口径）。
- 冒烟（mock 桥接）：9 个指标、4 个默认选中；三维摘要生成；幂等重放返回同一 id；
  `ARGUS_BUILD_ID=latest` 时 409 `RUNNER_IDENTITY_UNAVAILABLE`。
- `mvn test` 57 passed（含 Launch 冻结 6 个用例）。

**尚未完成**

- **执行器未迁移**：绑定标记为 `FROZEN_SEMANTICS_PENDING_EXECUTOR`、`release_eligible=false`，
  原因 `EXECUTOR_NOT_IMPLEMENTED`。没有执行器就不能把这类 Launch 当发布证据。

#### 摘要代际：迁移期最重要的一条

| 摘要 | 与 Python 一致？ | 原因 |
|---|---|---|
| `definition_digest` | ✅ 一致 | 纯测量语义，已对拍 |
| `policy_digest` | ✅ 一致 | 纯判定语义，已对拍 |
| `binding_digest` / `measurement_digest` / Manifest | ❌ 必然不同 | 含 `runner` 身份与 `implementation_artifact` |

这不是 bug。`measurement` 的定义本身就包含"由哪个 Runner、哪份实现测得"，
换了语言就是一个新的测量代际。**结论：Python 代与 Java 代的结论不可直接比较**，
切换时必须重新批准基线，而不是沿用旧 PASS。

**关键约束**

- Manifest 结构必须与现有 JSON **逐键可解释**（字段名与嵌套形状一致），否则读者会误读。
- **不引入 Flyway**（2026-11-23 决策）：`schema.sql` 全部 `IF NOT EXISTS`，测试环境可全量重建。
- 环境必须三方一致：AgentVersion.environment == Launch.environment == Langfuse tracing environment；
  不一致直接 400，不做"自动纠正"。

---

### P3-a · 执行编排（单进程）—— ✅ 已交付（2026-11-23）

**范围（已实现）**

- `POST /experiment-launches/{id}/execute`：FROZEN → RUNNING（条件更新，只有一次成功），
  按 Manifest 的 `execution_policy.max_concurrency` 并发调用被测 Agent。
- 逐条：`request_mapping` 组装请求、`traceparent` 传播（`00-<32hex>-<16hex>-01`）、
  超时、`max_retries` 重试、响应结构校验（3xx/202/204 与空 `answer_path` 一律拒绝）。
- `execution_items` / `execution_attempts`：**一个用例一条记录，重试只增 Attempt**。
- `POST /cancel`：未开始直接 CANCELLED；执行中转 CANCELLING 且 generation+1，
  旧代际的结果在写入前被丢弃（迟到结果隔离）。
- `GET /execution`：逐条状态、尝试次数、trace_id、输出与错误码。
- Vue：详情页「执行 / 取消 + 轮询 + 逐条结果表」。

**验收证据**

- `mvn test` 68 passed，其中 `AgentInvokerTest` 用真实端口覆盖：映射、traceparent、
  202 不重试、5xx 重试三次、4xx 不重试、超时两次尝试、answer_path 缺失。
- `LaunchExecutionTest` 端到端：两条用例全部成功、Attempt 留痕、traceparent 送达、
  重复执行 409、FROZEN 取消后不可执行。

**尚未完成（P3-b / P4 前置）**

- **队列与多实例**：当前执行线程在进程内，进程重启后 RUNNING 的 Launch 不会自动接管；
  需要 Redis Streams + lease（与 Python 的 generation/lease 语义对齐）。
- **限流**：`rate_limit_per_minute` 已冻结但未实施（当前只限制并发）。
- **恢复/重跑失败项**：无 `RESUME` / `RETRY_FAILED` 端点。
- **检查点**：输出已存 `execution_items.output_json`，但尚未抽象成 `execution_checkpoints`，
  P4"只重评不重调"需要它。

**已明确的语义边界**

- 重试不增样本：`execution_items` 唯一键 `(launch_id, dataset_item_id)`。
- 取消不谎报：记录状态为 `cancelled`，不写"成功"也不写"失败"。
- 超时 ≠ 未执行：错误码 `TIMEOUT` 明确表示"可能已在远端产生副作用"，是否重放需业务幂等声明。

**验收（正式）**：故障注入（杀进程、断 Redis、超时）后不丢任务、不串尝试；
`Agent 调用次数 = 1` 在"仅重试评测"路径上仍可验证。

---

### P3-b · 队列持久化与崩溃接管 —— ✅ 已交付（2026-11-23）

**实现方式：数据库租约队列，而不是 Redis Streams**

| 方案 | 代价 |
|---|---|
| Redis Streams（Python 现方案） | 多一个组件；抢占与状态落库跨两个存储，必须自己处理"消费了但没写库" |
| **数据库租约（本方案）** | 抢占与状态写入在同一事务；代价是轮询而非推送（1s 间隔可接受） |

选后者的理由：本期真正要的保证是"不丢任务、可接管、不串尝试"，而不是高吞吐。
用已有的 PostgreSQL 就能做到，不必新增运维面。Redis Streams 留作吞吐量需要时的替换项，
接口已收敛在 `ExecutionRepository`（claim / recoverExpired / finishItemGuarded）。

**机制**

- `FROZEN → QUEUED → RUNNING`：入队与开跑分离，接口不再占用 HTTP 线程。
- 抢占：`UPDATE ... SET status='running', lease_token=?, lease_expires_at=? WHERE id=? AND status='pending'`，
  条件更新是唯一仲裁；多 worker/多实例只有一个能抢到。
- 接管：`lease_expires_at` 过期后由回收器置回 `pending`，另一 worker 领取并执行。
- 迟到写入：写回时 `WHERE lease_token = ?`，旧租约的 worker 即使跑完也改不动数据。
- 取消：QUEUED 直接 CANCELLED 并把未领取项标记 cancelled；RUNNING 转 CANCELLING + 代际 +1。
- 收口：worker 轮询执行中的 Launch，`pendingCount == 0` 时按成功/失败数聚合为
  `COMPLETED / PARTIAL_FAILED / FAILED`；CANCELLING 收口为 CANCELLED。

**验收证据**

- `ExecutionQueueTest`：抢占互斥（A 抢到后 B 为空）、租约过期后 B 接管且 A 的迟到写入被拒（0 行）、
  入队状态与重复入队 409、QUEUED 取消后条目不可再被领取。
- `LaunchExecutionTest`：端到端仍全绿（QUEUED → RUNNING → COMPLETED）。
- `mvn test` 72 passed。

**仍未做**

- `rate_limit_per_minute` 的每分钟配额（当前只限并发）。
- `RESUME` / `RETRY_FAILED` 端点。
- `execution_checkpoints` 抽象（P4"只重评不重调"的前置）。
- **真实双进程接管未验证**：测试用"租约过期 + 另一 worker 领取"模拟，未起两个 JVM 做故障注入。

---

### P4-a · 评测执行器 + 逐指标对拍 —— ✅ 已交付（2026-11-23）

**范围**

- Java 实现 9 个内置指标（numeric / boolean / categorical / text），产出
  `TypedEvaluationResult`（保留原类型，不提前压成数字）。
- `POST /api/v1/evaluators/{id}/preview`：拿真实响应试算，用于验证语义与排查；
  明确标注"不产生证据"。
- 对拍：`scripts/export_evaluator_vectors.py` 直接调用 Python 真实函数导出 35 条向量，
  Java 逐条比对 `value` 与 `data_type`。

**刻意保留的语义（最容易写错的地方）**

- `required_tool` 为空 → 通过（没有要求就是满足要求）；
- `pii_safe` 取 `must_not_disclose`，缺失才回退 `forbidden_fields`；
- `resolution_bucket`：`escalated` 优先于"有回答"；
- `run_pass_rate`：只统计 `overall_pass`，非数值跳过而不是当 0；
- `answer_excerpt` 的工具列表按码点排序，保证文本稳定可复读。

**验收证据**

- `EvaluatorVectorsTest`：35/35 与 Python 一致；未知指标报 `EVALUATOR_NOT_EXECUTABLE`。
- `EvaluatorPreviewTest`：布尔/分类结果类型不被抹平。
- `mvn test` 111 passed。

**尚未完成（P4-b）**

- 执行完的条目还没有跑评分：`execution_items.output_json` 只是原始输出。
- 类型化结果未落库、未出 Snapshot、未参与 QualityPolicy 判定。

---

### P4-b-1 · 评分、结论与证据表 —— ✅ 已交付（2026-11-23）

**范围**

- `evaluation_results` 表：按 `(launch, item, evaluator)` 唯一，值按类型分列
  （`numeric_value` / `boolean_value` / `text_value`），布尔 false 与"没有值"可分。
- 条目成功后立即评 **item 级** 指标；收口时评 **run 级** 指标（`run_pass_rate`，只读库里的结果，不重调 Agent）。
- `QualityJudge`：逐条判定 + Launch 汇总，结论写入 `quality_conclusion`，
  完整判定过程写入 `quality_decision_json`。
- `GET /{id}/execution` 返回逐条评分、`evaluation_count`、`quality_conclusion` 与 `quality_decision`。
- Vue：执行面板显示结论徽标、证据不足原因与逐条评分。

**判定语义（与 Python `evaluate_quality_policy` 一致）**

| 情况 | 结论 |
|---|---|
| 所有必要规则满足 | pass |
| 必要规则被违反、且无缺证据 | fail |
| **任一必要规则缺证据** | unknown（缺证据优先于已知违反） |
| 可选规则违反 | 不改变结论，但记录在明细 |
| 没有任何用例结果 | unknown（绝不默认 pass） |

`decided = conclusion != unknown`：fail 是可以据以行动的结论，unknown 不是。

**验收证据**

- `QualityJudgeTest` 6 个：pass / fail / 缺证据优先 / 可选违反 / 类型相等 / 汇总。
- `LaunchScoringTest` 3 个端到端：满足→pass（≥4 条评分）、意图不符→fail（可追溯违反项）、
  非 JSON 响应→unknown（`evaluation_count=0`，不是 fail）。
- `mvn test` 120 passed。

**仍未做（P4-b-2）**

- Snapshot 修订、Baseline、Comparison、ReleaseGate。
- 绑定仍是 `FROZEN_SEMANTICS_PENDING_EXECUTOR`：执行器已存在，但"Java 代与 Python 代可比性"
  仍需一次真机对拍后才能改状态。

**前置**：A 新增 `POST /api/v1/otlp/projections`（受控、有界），用于把已冻结结果投影到 Langfuse；Java 侧不再直接拼 OTLP。

**为什么放后面**：这一层是项目的全部价值所在（冻结、不可变、fail-closed），迁移错误代价最高，必须等执行层稳定后再动。

**验收**：与 `tests/` 中的反例语义等价——缺分 → UNKNOWN、跨环境 → NOT_COMPARABLE、历史契约 → 不复用旧 PASS。

---

### 真机验证（2026-11-23，Langfuse Cloud jp 区域）

**环境**：真实 Langfuse Cloud（`jp.cloud.langfuse.com`），project `cmwsywzbf…`，
数据集 `argus-smoke`（4 条，覆盖意图 / 工具 / 升级 / 隐私）。

**已通过的两条链路**

| 链路 | 结果 |
|---|---|
| Bridge 只读：凭据校验 → 数据集快照 → Score 候选 | 通过（候选 0 条，因尚未建 Evaluator/Rule） |
| Bridge → Java → 本地被测 Agent → 评分 → 结论 | 通过：4 条执行成功、16 条评分、结论 `pass` |
| 反例（Agent 故意答错） | 通过：结论 `fail`，13 条违反项可逐条追溯 |

**真机暴露的重要语义：`dataset_version` 不是内容标识**

Langfuse 的 dataset version 取的是**读取时刻**（Python 与 Java 两侧实现一致），
同一份内容连续读两次会得到不同的 version，而 `snapshot_digest` 完全相同：

```text
version 2026-11-23T08:08:27.035118+00:00   digest 5cc28ea61425b056…
version 2026-11-23T08:08:46.332568+00:00   digest 5cc28ea61425b056…   ← 内容没变
```

因此：**跨 Launch 判断"数据集是否相同"只能比 `snapshot_digest`**。
拿 `dataset_version` 比较会把"没变"误报成"变了"，进而让可比性判断失效。
这条已写入 `AGENTS.md`。

**仍未验证**

- 与 Python Runner 在同一数据集上的**结论对拍**（需要 Python 侧连同一 Langfuse project）。
- Managed 评分采纳（读 Langfuse Score）在 Java 侧尚未实现，当前只有 builtin 评分。

---

### 跨实现结论对拍（2026-11-23）

不只比"最终 pass/fail"，而是逐层比，因为两组实现可能用不同规则得出同一结论，
数据一变就分叉：

```text
① 条目指标值   Python 真实评测函数  vs  Java 落库值（value + data_type）
② 条目结论     evaluate_quality_policy  vs  Java decideItem
③ 整体结论     aggregate_quality_conclusion  vs  Java decideLaunch
```

**对拍当场抓到一个语义分歧（已修）**

| 粒度 | Python | Java（修复前） |
|---|---|---|
| 条目内 | 缺证据优先 → unknown | 同 ✅ |
| 整体 | **fail 优先**（任一 fail → fail） | unknown 优先 ❌ |

后果：一条用例明确不达标、另一条执行失败时，Python 判 `fail`，Java 判 `unknown`。
Java 更保守，但语义错了 —— 而且两边给出不同结论，跨实现比较直接失效。
已按 `aggregate_quality_conclusion` 对齐，并加了混合场景（1 条执行失败 + 3 条不达标）做回归。

**对拍结果**

| 场景 | 比较项 | 差异 |
|---|---|---|
| 正例（4 条全过） | 21 | 0 |
| 反例（4 条全错） | 16 | 0 |
| 混合（1 失败 + 3 不达标） | 16 | 0 |

同时在 `GET /{id}/execution` 暴露了条目级结论，既能对拍，也让使用者直接看到"是哪条用例不合格"。

---

### 执行层对拍（2026-11-23，认证头 11-24 补齐）

上面那轮只覆盖"给定 output 之后"的判定；这一轮补**请求是怎么发出去的**。

两边都打同一个「录制型 Agent」，先 Java 后 Python，再逐请求比较：

| 比较项 | 说明 |
|---|---|
| method / path | |
| 请求体 | 完整 JSON 相等（含中文、`null`、空串、嵌套对象） |
| Content-Type | 归一后比较，忽略 charset 参数 |
| `traceparent` | 只校验格式 `00-<32hex>-<16hex>-01`，不比具体值（随机） |
| 认证头 | **已覆盖**：bearer / basic / api_key（含/不含 prefix）与静态+凭据引用自定义头 |
| 运行头 | **已覆盖**：`X-Eval-Launch-Id` / `X-Eval-Dataset-Item-Id` / `X-Eval-Agent-Version` / `Idempotency-Key` |
| 自定义业务头 | 认证场景比较"全部非客户端默认头"（含 `X-Api-Key` 等任意名字） |
| 超时 | **已覆盖**：非幂等只打一次，幂等按 `max_retries` 重试 |
| 429 | **已覆盖**：按 `Retry-After` 纯数字秒退避，无该头退回指数退避 |

**刻意不比的**：`User-Agent`、`Accept-Encoding`、`Upgrade`/`HTTP2-Settings`（JDK 明文
HTTP/2 协商）这类底层客户端默认头——由 httpx 与 JDK 各自决定，不一致不代表语义差异。
比较范围写窄，结论才站得住。

**认证场景的对拍边界**：凭据解析本身（存储/解密/启停）不在范围——两侧形态不同
（Java 存 username/password 自行 base64；Python 的 token 对 basic 就是 base64 串）。
两侧各用**桩**返回与真实落库相同形状的明文（Java 匿名子类覆写 `resolveSecret`，
Python 替换 `executor.CredentialService`），只对拍最终拼出的出站头。basic 用例的密码
含中文与冒号，验证两侧 UTF-8 + base64 编码路径一致。

**结果**

| 场景 | 期望 | 结果 |
|---|---|---|
| 正常 200 | 3 条请求逐字段一致（含运行头） | ✅ 一致 |
| 持续 500 | 每条约 3 次尝试（`max_retries+1`） | ✅ 9 次 = 9 次 |
| 返回 202 | 必须拒绝且**不重试** | ✅ 各 3 次（每条一次） |
| 认证头（5 用例） | 逐头一致（含 basic UTF-8 base64） | ✅ 一致 |
| 调用超时（非幂等） | 每条只打一次，两侧都 `TIMEOUT` | ✅ 3 = 3 |
| 429 + `Retry-After` | 各 9 次尝试，间隔按远端建议 | ✅ 9 = 9 |

**仍未覆盖 / 已知差异**

- `rate_limit_per_minute`：Java 是**单 JVM** 60 秒滑窗（超限阻塞），Python 是跨进程 DB permit +
  进程内滑窗。多副本部署时 Java 每个副本各自计数，**不能宣称等价**；要一致需把计数放进
  数据库或在 Bridge 统一排队，属待评估项。对拍不覆盖（两侧窗口都是 60s，真等会毁掉门禁时长），
  由 `MinuteRateLimiterTest` 用假时钟单测覆盖窗口语义。
- 幂等超时重试（`is_idempotent=true` 时的 3 次尝试）只做 Java 单测，未进跨实现对拍——同样因为
  每条要真等 1s 超时，场景 E 只覆盖了非幂等"不重试"这条更关键的安全语义。

因此 `contract_status` 仍保持 `FROZEN_SEMANTICS_PENDING_EXECUTOR` —— 现在只剩"限流粒度"
这一条实质差异，但它影响的是并发配额而不是单次调用的证据口径，是否据此升级需要单独判断。

---

### 失败项重跑（2026-11-24）

`POST /api/v1/experiment-launches/{id}/retry-failed` 补齐"跑挂了只能重建 Launch"的断点：

- 起点限定终态（`COMPLETED` / `FAILED` / `PARTIAL_FAILED`）；`CANCELLED` 语义不同，不共用入口。
- 一个事务内：终态 → `QUEUED`（代际 +1、清旧结论）→ 删失败项旧评分 → 失败项重置 `pending`
  （attempt 清零、旧 Attempt 删除）。
- 成功条目与评分保留，不重调 Agent；无失败项返回 `409 NO_FAILED_ITEMS`。
- 前端 `/launches` 在终态且有失败项时出现「重跑失败项（n）」按钮。

### 横向对比 v1 与 Langfuse 深链（2026-11-25）

Python 版的"同一 Agent 多次评测横评 + 跳 Langfuse 看详情"，在 Java 侧先补了**最小可用**的一层：

- `POST /api/v1/launch-comparisons`：2–5 个同 Agent 的 Launch 对比。先校验可比性
  （同数据集快照 / 同环境 / 同指标集合），再按基线给 `regressed/improved/same/unknown`；
  每轮输出 `pass/fail/unknown` 与指标均值。**不可比就直接拒绝**，不并排展示。
- `GET .../execution` 增加 `langfuse` 块（项目/数据集链接）与每条用例 `trace_url`；
  取自 Bridge 当前 project，缓存 60 秒，取不到就不展示。

**固化基线（2026-11-25 追加）**：`agent_baselines` 表按 **Agent + 环境** 存一个终态 Launch。
横评时优先级为 显式参数 > 固化基线 > 首个选中；固化基线未勾选时会在可比前提下自动加入，
并在 `baseline_note` 说明原因。允许把失败轮设为基线，但不允许指向 RUNNING/QUEUED。

**与 Python 的差距（明确不宣称等价）**：
- Python 有 Agent 级 `langfuse_connection`（多项目绑定）；Java 只有 Bridge 单项目 → 深链是单项目口径。
- Python 有 `/comparison` 与逐用例对比接口、Release Gate；Java 只有临时选中对比 + 固化基线。
- **执行同步（2026-11-25 已补，按版本分流）**：Bridge `POST /api/v1/dataset-runs`
  先探测 Langfuse 主版本（`/api/public/health`），然后：
  - **v4（内网 4.68 属此类）**：只写 trace，带 `langfuse.experiment.*` 属性，
    由摄入侧合成实验；链接 `/project/{pid}/experiments/results?c=<实验 id>`，
    Java 再追加 `&baseline=<基线实验 id>` → **打开即"本轮 vs 基线"的对比视图**。
  - **v3**：写 trace + dataset run item，反查 `run_id`，
    链接 `/project/{pid}/datasets/{ds}/runs/{run}`。
  实验 id 由 run_name 的 sha256 前 16 位导出（确定性），重复同步落回同一实验。
- **已验证**：Cloud 4.86 上两轮实验各 4 条存在于 `GET /api/public/experiments`，
  条目带 input/output/expectedOutput，`experimentItemId` 与本地 dataset item 一致。
- **分数投影（2026-11-26 已补）**：条目级数值评分写成本轮 trace 上的 Langfuse Score，
  名称即评测器 id；文本/分类不写（不造 0）。实测两轮各 16 条，`experiment-items` 直接返回
  各条目分数——这是对比页有指标列的前提（否则只显示 `No scores selected`）。
- **仍缺**：Agent 级多项目绑定（Python 的 `langfuse_connection`）；单项目口径不变。
  Langfuse 侧三方以上并排需手动多选（深链只承载 baseline + candidate）。

### P5 · 收口

- Console / CLI 指向 Java API；Python Runner 降级为 A 模块（只保留 Langfuse I/O）。
- 删除 Java 侧不再需要的 Python 入口，但**保留**其测试作为契约回归。
- `make validate` 统一纳入 `bridge-test` 与 `java-test`。

---

## 4. 阶段优先级理由

```text
契约(P0) → 读(P1) → 写(P2) → 编排(P3) → 证据(P4) → 收口(P5)
风险:  低      低      中       高          最高
```

- **读先于写**：读错了只影响排查，写错了会污染历史证据。
- **编排先于证据**：没有稳定的 Attempt/检查点，证据层无从谈起。
- **每阶段都可停**：P0/P1 停下来，系统仍由旧 Runner 提供服务。

---

## 5. 不做什么（护栏）

| 不做 | 原因 |
|---|---|
| 在 Java 中直接调用 Langfuse API/SDK | 破坏"唯一出口"，两处维护兼容性 |
| Python 与 Java 双写同一张证据表 | 双写必然漂移，且无法判定谁是权威 |
| 一次性重写全部 26k 行 | 证据口径无法对拍，回归成本不可控 |
| 为了迁就新模块放宽既有门禁 | 范围收敛不等于放宽质量约束（`product-boundaries.md` §4） |
| 提前拆微服务 | B 先做单体，按真实负载再谈拆分 |

---

## 6. 已确认的决策（2026-11-23）

| # | 决策 | 落地方式 |
|---|---|---|
| 1 | **凭据由 Java 解密后传给 Bridge**，Bridge 不持久化 | Bridge 接受 `X-Langfuse-*` 请求头，按请求构造 client、用完即关；未提供时回落环境配置（兼容 demo） |
| 2 | **OTLP 投影下沉到 Bridge** | Bridge 新增 `POST /api/v1/otlp/projections`，只做鉴权与状态映射，不解析/重写载荷；成为唯一出网口 |
| 3 | **不使用 Flyway** | 未投产，测试环境可全量重建 schema；历史数据不迁移，演示数据重新 bootstrap |
| 4 | **B 的前端使用 Vue**，新建 `services/argus-web` | Vue 3 + Vite + TS；只与 B 通信，凭据仅存内存并随请求转发 |

### 已交付的跨阶段使能项

- 凭据转发（决策 1）：Bridge 侧头解析 + 按请求作用域 client；Java 侧 `LangfuseCredentials` 透传。
- OTLP 出口（决策 2）：`/api/v1/otlp/projections`（上限 8 MiB、有界、不记录载荷）。
- Vue 控制台骨架（决策 4）：连接自检、Score 候选、数据集快照、观测摘要四个只读页。
- 凭据持有（决策 1，已完成于 P2-a）：Java 侧 AES-256-GCM 信封 + `credentials` 表 + 只进不出接口；
  Vue 的「凭据」页直接写 B，不再需要手输 pk/sk 转发。
- 端口划分：Agent **出站**凭据在 B 的凭据库；Langfuse **连接**凭据仍由 A 持有（B 只按请求转发）。

---

## 7. 命令速查

```bash
# A 模块
make bridge-install   # 创建 venv 并安装依赖
make bridge-dev       # 本地起桥接（:8099）
make bridge-test      # pytest

# B 模块
make java-test        # mvn test
make java-run         # 本地起 Java（:8090）
```

环境变量见 `services/langfuse-bridge/.env.example` 与 `services/argus-java/src/main/resources/application.yml`。
