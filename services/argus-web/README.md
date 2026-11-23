# argus-web（B 模块控制台）

Vue 3 + Vite + TypeScript 的前端，只与 `services/argus-java` 通信。
不直连 Bridge、不直连 Langfuse。

## 页面

| 路由 | 作用 |
|---|---|
| `/connection` | 填 Langfuse 连接信息、验证 Java → Bridge → Langfuse 链路 |
| `/candidates` | 按 environment 发现托管 Score 候选（含"未验证"标记） |
| `/dataset` | 读取数据集快照，查看 digest 与条目 |
| `/observations` | 按 trace 查观测摘要，排查 Rule 未命中的原因 |

## 凭据处理

- 输入框里的 pk/sk **只存在页面内存**，不写 localStorage / sessionStorage，刷新即失效。
- 每次请求通过 `X-Langfuse-*` 头转发给 B，再由 B 转发给 Bridge；Bridge 不持久化。
- 三个字段只填一部分时不会发出请求（避免把请求发到错误项目）。
- 正式形态应由 B 的凭据库提供，当前手工输入仅用于桥接期联调。

## 本地运行

```bash
npm install
npm run dev        # http://localhost:5173，/api 代理到 127.0.0.1:8090
```

后端需先启动：

```bash
# Bridge
cd services/langfuse-bridge && .venv/bin/uvicorn app.main:app --port 8099
# Java
cd services/argus-java && mvn -q spring-boot:run
```

代理目标可用 `ARGUS_JAVA_URL` 覆盖。

## 校验

```bash
npm run typecheck   # vue-tsc
npm run test        # vitest（7 个用例：凭据转发、查询编码、错误信封）
npm run build       # 类型检查 + 生产构建
```

## 约定

- 只用 `fetch` 封装（`src/api/client.ts`），不引入额外 HTTP 库。
- 错误统一走 `ApiError`，`code` 原样展示，便于与后端稳定错误码对齐。
- 不在前端做质量判定或证据推断——那是 B 的职责。
