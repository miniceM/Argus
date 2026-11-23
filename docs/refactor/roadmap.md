# Argus 重构路线图：Python 侧缩为 Langfuse 桥接，Java 侧承接控制面

> 状态：P0、P1 已落地（2026-11-23）
> 依据：`docs/product-boundaries.md`、`AGENTS.md` §2、`docs/usage-guide.md`

---

## 1. 目标形态

```text
Console / CLI / CI
        │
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

### P2 · B 接管接入与冻结（第一个写阶段）

**范围**

- Agent / AgentVersion / Credential 的注册与查询（含 `spec_digest` 口径）。
- Launch 创建：四维冻结、Idempotency-Key、Manifest 生成。

**关键约束**

- Manifest 结构必须与现有 JSON **逐字节可解释**：字段名、排序、digest 算法（`sort_keys` + 紧凑分隔符）完全一致。
- 数据表结构由 Java 侧 Flyway 接管；首个迁移只做"读取既有表"，不新建并行表。
- **影子期**：同一请求分别打 Python 与 Java，比较 Manifest digest；不一致只告警不切换。

**退出条件**：连续 N 次影子比对 digest 100% 相等，才把写流量切到 Java。

---

### P3 · B 接管执行编排

**范围**

- Redis Streams 消费组、lease/generation、Attempt 记录、取消/恢复/失败重跑。
- 逐条调用业务 Agent（`traceparent` 注入、Request Mapping、超时/重试/限流）。

**难点（要提前验证）**

- Python 用 asyncio 并发；Java 用虚拟线程，需保证**同一 AgentVersion 的并发上限与限流语义不变**。
- 取消与迟到结果的隔离依赖三元 CAS，Java 侧必须用条件更新实现，不能只靠内存标志。
- 检查点（execution_checkpoints）是 P4"只重评不重调"的前提，必须在本阶段写入。

**验收**：故障注入（杀 Worker、断 Redis、超时）后不丢任务、不串尝试；`Agent 调用次数 = 1` 在"仅重试评测"路径上仍可验证。

---

### P4 · B 接管评分采纳与证据

**范围**：类型化结果、QualityPolicy、Snapshot 修订、Baseline、Comparison、ReleaseGate。

**前置**：A 新增 `POST /api/v1/otlp/projections`（受控、有界），用于把已冻结结果投影到 Langfuse；Java 侧不再直接拼 OTLP。

**为什么放后面**：这一层是项目的全部价值所在（冻结、不可变、fail-closed），迁移错误代价最高，必须等执行层稳定后再动。

**验收**：与 `tests/` 中的反例语义等价——缺分 → UNKNOWN、跨环境 → NOT_COMPARABLE、历史契约 → 不复用旧 PASS。

---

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

## 6. 待确认的开放问题

1. **凭证归属**：Agent 认证凭据目前由 Python 侧解析并用于出站调用；迁到 Java 后，是 Java 解密后随请求传给 A，还是 A 独立持有凭据库？（涉及"凭据只在引用处解析"的既有约束）
2. **OTLP 投影**：A 新增写入端点后，是否需要保留 Java 侧的 outbox 重试语义，还是由 A 内部有界重试？
3. **数据库迁移工具**：Java 接管后是否接受 Flyway 与现有手写迁移并存（建议：Flyway 从 P2 起接管新迁移，旧迁移标记为 baseline）。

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
