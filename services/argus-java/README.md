# argus-java（B 模块）

Argus 控制面的 Java 实现（JDK 21 + Spring Boot 3.4）。业务逻辑归属方；
与 Langfuse 的所有交互都经由 `services/langfuse-bridge`，**JVM 内不引入 Langfuse SDK**。

阶段规划见 [`docs/refactor/roadmap.md`](../../docs/refactor/roadmap.md)。

## 当前阶段（P2-a）

桥接连通性 + 只读面 + **Registry 与凭据库**。Launch 冻结见 P2-b。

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

### spec_digest 为什么要自己拼 JSON

它是历史证据的可比性锚点。Jackson 默认输出与 Python 有三处差异会改变字节：
非 ASCII 是否转义、键序、浮点写法（`30` vs `30.0`）。任一处不同，同一份配置就会算出
不同指纹，把"没变"误报成"变了"。因此 `PythonJson` 固定了转义与数值规则，并用
`scripts/check_spec_digest_parity.py` 从**真实** Python 函数重算期望值对拍。

## 本地运行

不要求本机有 PostgreSQL：默认使用 H2 文件库（`MODE=PostgreSQL`），SQL 与生产一致。

```bash
export ARGUS_CREDENTIAL_KEY=$(python3 -c "import os,base64;print(base64.b64encode(os.urandom(32)).decode())")

mvn -q test                   # 36 个用例（H2 内存库）
mvn -q spring-boot:run        # 默认 :8090，数据落 ./data/argus-java

# 接生产库：
# ARGUS_DB_URL=jdbc:postgresql://host:5432/argus ARGUS_DB_USER=... ARGUS_DB_PASSWORD=...
```

Bridge 只在需要访问 Langfuse 时才会被调用：**Bridge 没起，注册与凭据接口照常工作**。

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

## 约定

- 只用 `RestClient` 调桥接；**不要**在此模块加 Langfuse/OTel 直连客户端。
- **分工铁律**：所有 Langfuse 交互（SDK、REST、OTLP）都在 A；B 只处理外围业务
  （注册表、凭据、冻结声明、编排与证据）。
- 版本不可变：不提供 update；同版本号不同摘要一律 409，不覆盖。
- 错误一律走 `BridgeException`，`code` 原样透出，`message` 仅人读。
- 新增业务端点时，数据结构用 `record` + `@JsonProperty` 明确线上字段名，避免依赖 Jackson 命名策略。
