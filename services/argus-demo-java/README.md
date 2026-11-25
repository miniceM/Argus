# argus-demo-java

最小可运行 Demo：**Java 服务调 LLM，把整次调用用 OTel 报到 Langfuse**，并暴露两个测试端点。

它刻意很小，只证明一条链路：

```text
POST /demo/chat ──> LLM（OpenAI 兼容）
                └──> OTel span ──> Bridge :8099/api/v1/otlp/projections ──> Langfuse
```

**不引 Langfuse SDK**：业务侧只依赖 OpenTelemetry，与仓库硬边界一致（业务 Agent 零评估 SDK，
Langfuse 只经 OTel 报文到达）。由 Bridge 补 Langfuse 凭据并转发，所以 demo 所在机器不需要出网。

---

## 1. 快速开始（离线模式，不需要模型 key）

```bash
# 终端 A：起 Bridge + B + 前端（Bridge 必须有 Langfuse 凭据）
make dev-all

# 终端 B：起 demo（默认 DEMO_LLM_FAKE=true，返回固定话术，trace 真实上报）
make demo-java-build
make demo-java-run

# 终端 C：闭环验证（对话 → 上报 → 经 Bridge 回读观测）
make demo-java-check
```

期望输出：

```text
== 3. 回读观测（经 Bridge）==
  - llm.completion | GENERATION | poc
  - chat | SPAN | poc
结论：闭环通过。trace_id=... 在 Langfuse 可见（2 个观测）。
```

## 2. 接真实 LLM

任何 OpenAI 兼容端点都行（OpenAI / DeepSeek / vLLM / Ollama）：

```bash
export DEMO_LLM_FAKE=false
export DEMO_LLM_BASE_URL=https://api.deepseek.com/v1
export DEMO_LLM_API_KEY=sk-...
export DEMO_LLM_MODEL=deepseek-chat
java -jar services/argus-demo-java/target/argus-demo-java-0.1.0.jar
```

`DEMO_LLM_API_KEY` 为空时自动进入离线模式（health 里 `llm.fake=true`），不会因为没 key 就 500。

## 3. 端点

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/demo/health` | 配置快照：`llm.configured/fake/model`、`otel.endpoint`、环境与 release |
| POST | `/demo/chat` | 一次对话，返回 `reply / model / input_tokens / output_tokens / trace_id / latency_ms` |

```bash
curl -s http://127.0.0.1:8081/demo/health | jq
curl -s -X POST http://127.0.0.1:8081/demo/chat \
  -H 'Content-Type: application/json' \
  -d '{"message":"你好","session_id":"s-1","user_id":"tester"}' | jq
```

失败（LLM 报错/超时）也返回 `trace_id`，并在 span 上标 `ERROR` + `status_message`：
调用方拿 `trace_id` 就能去 Langfuse 看"这次失败长什么样"，而不是只收到一个 502。

## 4. 配置

| 变量 | 默认 | 说明 |
|---|---|---|
| `DEMO_PORT` | `8081` | HTTP 端口 |
| `DEMO_OTEL_ENDPOINT` | `http://127.0.0.1:8099/api/v1/otlp/projections` | trace 出口，默认走本地 Bridge |
| `DEMO_OTEL_TIMEOUT_MS` | `10000` | 导出超时 |
| `DEMO_LLM_BASE_URL` | `https://api.openai.com/v1` | OpenAI 兼容基址 |
| `DEMO_LLM_API_KEY` | 空 | 为空即离线模式 |
| `DEMO_LLM_MODEL` | `gpt-4o-mini` | 模型名（同时写进 trace） |
| `DEMO_LLM_TEMPERATURE` / `DEMO_LLM_MAX_TOKENS` | `0.2` / `256` | 采样参数 |
| `DEMO_LLM_TIMEOUT_SECONDS` | `60` | LLM 调用超时 |
| `DEMO_LLM_FAKE` | `false` | 强制离线模式 |
| `DEMO_ENV` | `poc` | 写入 `langfuse.environment` |
| `DEMO_RELEASE` | `demo-java-0.1.0` | 写入 `langfuse.release` |

## 5. 上报的属性（实测有效的组合）

| 位置 | 属性 | 用途 |
|---|---|---|
| 根 span `chat` | `langfuse.trace.name` / `langfuse.trace.input` / `langfuse.trace.output` | trace 名称与输入输出 |
| 根 span | `langfuse.observation.input` / `output` | v2 observations 的 input/output 取的是 observation 级 |
| 根 span | `session.id` / `user.id` | Langfuse 的会话与用户过滤 |
| generation | `langfuse.observation.type=generation` | 标记为 Generation（否则只是普通 span） |
| generation | `gen_ai.request.model` / `gen_ai.response.model` | **model 必须用 `gen_ai.*`**；只写 `langfuse.observation.model.name` 时 modelId 为空（实测） |
| generation | `gen_ai.usage.input_tokens` / `output_tokens` | **usage 同理**；只写 `usage_details` 时 usageDetails 为空（实测） |
| generation | `langfuse.observation.input/output` | 提示词与回复 |

非字符串值统一序列化成 JSON 串（Langfuse SDK 也是这么做的）。

## 6. 排障

| 症状 | 原因 | 处理 |
|---|---|---|
| demo 日志 `Failed to export spans ... 503` | Bridge 上游 Langfuse 不可达（Bridge 长跑后连接失效也见过） | 重启 Bridge 再试；先 `curl :8099/healthz` 确认 `configured=true` |
| `observations` 查询 502 | 同上，是 Bridge 读上游失败，不是 trace 没进去 | 重启 Bridge；用不存在的 trace 试，正常应返回 `count=0` |
| Langfuse 里 model 为空 | 只写了 `langfuse.observation.model.name` | 补 `gen_ai.request.model` / `gen_ai.response.model` |
| Langfuse 里 usage 为空 | 只写了 `usage_details` | 补 `gen_ai.usage.input_tokens` / `output_tokens` |
| 调 Langfuse 老 traces 接口返回 410 | Langfuse Cloud 已下线 v3 traces API | 改用 `GET /api/public/v2/observations`（Bridge 的 `/api/v1/observations` 已适配） |

## 7. 边界

- 这是**示例**，不随 `scripts/package_release.sh` 发布；生产接入请按 `docs/deployment/intranet.md`。
- 只有单轮对话、不保存会话历史、没做重试与限流；这些是 Argus 控制面的职责，不在 demo 里堆。
- trace 里会带用户输入与模型输出，生产接入需按数据分级做脱敏（本 demo 没有做）。
