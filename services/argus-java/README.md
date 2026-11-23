# argus-java（B 模块）

Argus 控制面的 Java 实现（JDK 21 + Spring Boot 3.4）。业务逻辑归属方；
与 Langfuse 的所有交互都经由 `services/langfuse-bridge`，**JVM 内不引入 Langfuse SDK**。

阶段规划见 [`docs/refactor/roadmap.md`](../../docs/refactor/roadmap.md)。

## 当前阶段（P1）

桥接连通性 + 只读面。仍不含评测业务语义（Registry / Launch / 证据在 P2 起逐步接管）：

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

> 按 2026-11-23 决策，正式形态是 Java 持有并解密凭据；当前透传实现用于桥接期联调，
> 凭据库与解密链路随 P2 的 Registry 一起落地。

## 目录

```text
config/BridgeProperties.java   桥接地址与超时（@ConfigurationProperties）
config/BridgeClientConfig.java 专用 RestClient（独立 Bean，便于测试绑定 Mock）
bridge/LangfuseBridgeClient.java  协议转换 + 错误归一
bridge/BridgeException.java       稳定错误码载体
web/BridgeController.java         验证端点
web/ApiExceptionHandler.java      错误信封投影
```

## 本地运行

```bash
# 先起桥接（另一个终端）
#   cd services/langfuse-bridge && .venv/bin/uvicorn app.main:app --port 8099

mvn -q test        # 15 个用例
mvn -q spring-boot:run        # 默认 :8090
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

## 约定

- 只用 `RestClient` 调桥接；**不要**在此模块加 Langfuse/OTel 直连客户端。
- 错误一律走 `BridgeException`，`code` 原样透出，`message` 仅人读。
- 新增业务端点时，数据结构用 `record` + `@JsonProperty` 明确线上字段名，避免依赖 Jackson 命名策略。
