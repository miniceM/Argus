# 内网部署（Docker，简版）

> 镜像已构建好；这里只讲**改哪些配置、起哪些容器、怎么验收**。
> 镜像怎么构建见 `docker-intranet.md`。一键脚本 `deploy/docker/deploy.sh`。

---

## 1. 端口与拓扑

| 服务 | 宿主机端口 | 容器端口 | 对外 | 说明 |
|---|---|---|---|---|
| `argus-web` | **50015** | 80 | 是 | 唯一入口，`/api` 反代到 B |
| `argus-java` | **50016**（绑 127.0.0.1） | 8090 | 否 | 只给前端与本机排障 |
| `argus-bridge` | **50017**（绑 127.0.0.1） | 8099 | 否 | 唯一出网口 |
| `postgres` | 不映射 | 5432 | 否 | 仅容器网络 |

```
浏览器 → :50015 (Nginx) → /api → argus-java:8090 → argus-bridge:8099 → Langfuse
                                     └→ postgres:5432
```

容器端口不变，只改了宿主机映射——改端口只需要动 `.env` 或 compose，不用重打镜像。

## 2. 导入镜像

```bash
cd /opt/argus
gunzip -c argus-images-0.1.0.tar.gz | docker load
docker images | grep -E 'argus/(java|web)|langfuse-bridge'
```

## 3. `.env` 只配 3 项

```bash
cd /opt/argus/docker
cp .env.example .env
chmod 600 .env
vi .env
```

必填：

| 变量 | 说明 |
|---|---|
| `POSTGRES_PASSWORD` | 数据库密码 |
| `ARGUS_CREDENTIAL_KEY` | base64 的 32 字节，`openssl rand -base64 32`；**有数据后不可更换** |
| `ARGUS_BUILD_ID` | 运行身份，不能是 `dev`/`latest` |

一般不用改：`ARGUS_WEB_PORT=50015`、镜像 tag（`ARGUS_*_IMAGE`）。

> **Langfuse 凭据不写在这里。** 绑定在 **Agent 上**：部署后在前端「Agent 与版本」注册 Agent 时
> 填 `Base URL / Public Key / Secret Key`（之后也可在同一个 Agent 上换绑/解绑）。
> 每次评测直接复用这条绑定，不必逐轮重填；发起评测时 B 会把当时生效的凭据再加密冻结进这一轮，
> 所以 Agent 换绑不会影响历史轮次的可追溯性。A 不读任何 `LANGFUSE_*` 环境变量。

## 4. compose 需要配什么

`docker-compose.intranet.yml` 通常不用改；要改的只有两处：

1. **镜像 tag**：改 `.env` 里的 `ARGUS_JAVA_IMAGE` / `ARGUS_WEB_IMAGE` / `ARGUS_BRIDGE_IMAGE`，
   或启动时 `--tag`。
2. **端口**：`ARGUS_WEB_PORT`（默认 50015）；50016/50017 固定绑 `127.0.0.1`。
   若要换，直接改 compose 里 `"127.0.0.1:50016:8090"` 左边即可。

## 5. 启动

```bash
cd /opt/argus/docker
chmod +x deploy.sh

# 一键：导入镜像 + 生成/补齐 .env + 启动 + 验收
./deploy.sh install --images /opt/argus/argus-images-0.1.0.tar.gz

# 或者已导入镜像后只启动
./deploy.sh start
```

手工等价：

```bash
docker compose --env-file .env -f docker-compose.intranet.yml up -d
```

## 6. 验收

```bash
./deploy.sh verify
```

逐项预期：

| 检查 | 预期 |
|---|---|
| `http://127.0.0.1:50017/healthz` | `{"status":"ok",...}` |
| `http://127.0.0.1:50016/api/v1/bridge/health` | `status=ok` |
| `http://127.0.0.1:50015/` | 200 |
| `http://127.0.0.1:50015/api/v1/bridge/health` | 与 B 一致（反代通） |

页面验收：

1. 打开 `http://<内网IP>:50015`；
2. 进「Agent 与版本」，注册 Agent 时填 Langfuse `Base URL / Public Key / Secret Key`
   （三项齐全才算绑定成功，列表里会显示「已绑定」）；
   也可先去「连接与凭据」点「校验连接」确认凭据可用，那边填过的值会自动带入注册表单；
3. 「数据集快照」填数据集名，能看到 items；
4. 「评测任务」创建并执行一轮，能出质量结论。未绑定 Langfuse 的 Agent 会被前端直接拦下。

## 7. 日常命令

```bash
./deploy.sh status          # 容器状态 + 三项健康
./deploy.sh backup          # pg_dump 到当前目录
./deploy.sh upgrade 0.1.1 --images /opt/argus/argus-images-0.1.1.tar.gz
./deploy.sh upgrade 0.1.0   # 回滚（旧镜像还在本地）
docker compose -f docker-compose.intranet.yml logs -f --tail=200 argus-java
```

## 8. 排障

| 现象 | 处理 |
|---|---|
| 页面提示 `AGENT_LANGFUSE_NOT_BOUND` | 该 Agent 还没绑定 Langfuse：去「Agent 与版本」绑定后再发起评测 |
| 前端 502 | B 未就绪：`logs argus-java` |
| B 启动即退出 | `ARGUS_CREDENTIAL_KEY` 不是 base64 32 字节，或 PG 未 healthy |
| 冻结 Launch 报 `RUNNER_IDENTITY_UNAVAILABLE` | `ARGUS_BUILD_ID` 为空或 `dev/latest` |
| `exec format error` | 镜像架构不符，构建机需 `--platform linux/amd64` |
| 端口被占 | 改 `.env` 的 `ARGUS_WEB_PORT`，或改 compose 里 50016/50017 左边 |

## 9. 安全边界

- 只有 50015 对外；50016/50017 绑 `127.0.0.1`，B/A 无入站鉴权。
- `.env` 权限 600；`ARGUS_CREDENTIAL_KEY` 丢失 = 库内凭据不可恢复，必须与备份分开保存。
- 数据库备份含凭据密文与评测证据，按敏感数据管理。
