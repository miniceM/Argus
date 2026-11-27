# 内网部署 Runbook（Docker）

> 面向运维：从「拿到镜像包」到「验收通过」的完整步骤。
> 镜像怎么构建见 `docker-intranet.md`；本文只讲部署、验收、运维与回滚。
> 一键脚本：`deploy/docker/deploy.sh`（幂等，可反复执行）。

---

## 0. 交付物清单

| 文件 | 说明 |
|---|---|
| `argus-images-<tag>.tar.gz` | 三个业务镜像（+ 可选 postgres 基础镜像）的 `docker save` 包 |
| `argus-images-<tag>.tar.gz.sha256` | 校验用 |
| `deploy/docker/` | compose、`deploy.sh`、`.env.example`、`argus-bridge.env.example` |
| Langfuse 凭据 | `BASE_URL` / `PUBLIC_KEY` / `SECRET_KEY`（内网 Langfuse 或 Cloud） |

## 1. 拓扑

```
浏览器
  └─→ argus-web (Nginx :8080→80)  ──/api──→ argus-java (:8090) ──→ argus-bridge (:8099) ──→ Langfuse
                                              └──→ postgres (:5432, 仅容器网络)
```

| 组件 | 容器名 | 宿主端口 | 是否对外 |
|---|---|---|---|
| 前端 | `argus-web` | `${ARGUS_WEB_PORT:-8080}` | **是**（唯一入口） |
| Java 控制面 | `argus-java` | `127.0.0.1:8090` | 否 |
| Bridge | `argus-bridge` | `127.0.0.1:8099` | 否 |
| PostgreSQL | `postgres` | 不映射 | 否 |

## 2. 前置检查

```bash
docker version                 # 建议 24+
docker compose version         # v2 插件；没有则需 docker-compose v1（脚本兼容）
df -h /var/lib/docker          # ≥ 10 GB 可用
uname -m                       # 与镜像架构一致（x86_64 对应 linux/amd64）
ss -lntp | grep -E ':(8080|8090|8099)\b' || echo "端口空闲"
```

要求：

- 能用 `docker` 的非 root 用户（或 sudo）；
- 宿主机有 `curl` 或 `wget`（脚本验收用）；
- 能访问 Langfuse 地址（A 是唯一出网口）。

## 3. 拷贝产物到内网

```bash
ssh ops@intranet 'mkdir -p /opt/argus'
scp argus-images-0.1.0.tar.gz argus-images-0.1.0.tar.gz.sha256 ops@intranet:/opt/argus/
scp -r deploy/docker ops@intranet:/opt/argus/
```

内网目录结构：

```
/opt/argus/
├── argus-images-0.1.0.tar.gz
├── argus-images-0.1.0.tar.gz.sha256
└── docker/
    ├── deploy.sh
    ├── docker-compose.intranet.yml
    ├── .env.example
    └── argus-bridge.env.example
```

校验（有 sha256 时）：

```bash
cd /opt/argus
sha256sum -c argus-images-0.1.0.tar.gz.sha256
```

## 4. 导入镜像

脚本会自动导入（推荐）；手动等价命令：

```bash
cd /opt/argus
gunzip -c argus-images-0.1.0.tar.gz | docker load
docker images | grep -E 'argus/(java|web)|langfuse-bridge'
```

架构自检（`exec format error` 的根因）：

```bash
docker image inspect argus/argus-java:0.1.0 --format '{{.Architecture}}'
# 必须与 uname -m 匹配：x86_64 ↔ amd64，aarch64 ↔ arm64
```

## 5. 准备配置

### 5.1 `.env`（脚本自动生成，也可手工）

```bash
cd /opt/argus/docker
cp .env.example .env
chmod 600 .env
openssl rand -base64 32        # 填到 ARGUS_CREDENTIAL_KEY
```

必填：

| 变量 | 说明 |
|---|---|
| `POSTGRES_PASSWORD` | 数据库密码 |
| `ARGUS_CREDENTIAL_KEY` | base64 的 32 字节；**一旦有数据不可更换** |
| `ARGUS_BUILD_ID` | 运行身份，不能是 `dev` / `latest` |
| `ARGUS_WEB_PORT` | 对外端口，默认 8080 |

### 5.2 `argus-bridge.env`

```bash
cp argus-bridge.env.example argus-bridge.env
chmod 600 argus-bridge.env
vi argus-bridge.env            # 填 LANGFUSE_BASE_URL / PUBLIC_KEY / SECRET_KEY
```

也可以不建文件，直接用环境变量让脚本生成：

```bash
LANGFUSE_BASE_URL=https://... \
LANGFUSE_PUBLIC_KEY=pk-lf-... \
LANGFUSE_SECRET_KEY=sk-lf-... \
./deploy.sh install --images /opt/argus/argus-images-0.1.0.tar.gz
```

## 6. 一键部署

```bash
cd /opt/argus/docker
./deploy.sh install --images /opt/argus/argus-images-0.1.0.tar.gz --port 8080
```

脚本按顺序做：

1. `docker load` 导入镜像；
2. 生成/补齐 `.env`（只补空值，**不覆盖已有密码与凭据密钥**）；
3. 校验 `argus-bridge.env` 三项已填；
4. 校验三个镜像存在；
5. `docker compose up -d`；
6. 逐项验收（A / B / 业务接口 / 前端 / 前端反代）；
7. 打印访问入口与常用命令。

预期最后几行：

```
[argus-deploy] OK   A Bridge /healthz
[argus-deploy] OK   B Java /api/v1/bridge/health
[argus-deploy] OK   B 业务：Launch 列表
[argus-deploy] OK   前端首页 :8080
[argus-deploy] OK   前端 /api 反代到 B
[argus-deploy] 全部验收通过
```

手工等价（脚本不可用时排障用）：

```bash
docker compose --env-file .env -f docker-compose.intranet.yml up -d
docker compose --env-file .env -f docker-compose.intranet.yml ps
```

## 7. 验收

### 7.1 机器验收

```bash
./deploy.sh verify
```

或手动：

```bash
curl -s http://127.0.0.1:8099/healthz
curl -s http://127.0.0.1:8090/api/v1/bridge/health
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8080/
curl -s http://127.0.0.1:8080/api/v1/bridge/health
```

预期：A 返回 `{"status":"ok",...}`；B 返回 `status=ok`；前端 200；反代返回与 B 相同内容。

### 7.2 页面验收

浏览器打开 `http://<内网IP>:8080`，按顺序：

1. `/connection`：Bridge 健康 + `connection.verified=true`（真机 Langfuse 可达）；
2. `/agents`：新建 Agent 与版本，列表能回显；
3. `/dataset`：填数据集名（如 `argus-smoke`），能看到 items 与 digest；
4. `/launches`：创建并冻结 → 执行 → 结论 `pass`/`fail`；
5. 详情页可点「重评（不重调）」「发布门禁」。

## 8. 日常运维

```bash
cd /opt/argus/docker

./deploy.sh status                  # compose ps + 三项健康探测
./deploy.sh start | stop | restart
docker compose -f docker-compose.intranet.yml logs -f --tail=200 argus-java
docker compose -f docker-compose.intranet.yml logs -f --tail=200 argus-bridge

# 备份（输出到当前目录）
./deploy.sh backup
./deploy.sh backup /data/backup/argus-20261127.sql.gz
```

备份建议加 cron（每天 2 点，保留 14 天）：

```cron
0 2 * * * cd /opt/argus/docker && ./deploy.sh backup /data/backup/argus-$(date +\%Y\%m\%d).sql.gz
```

恢复（会覆盖数据，先停 B）：

```bash
docker compose -f docker-compose.intranet.yml stop argus-java
./deploy.sh restore /data/backup/argus-20261127.sql.gz
./deploy.sh start
```

## 9. 升级与回滚

```bash
# 升级：导入新包 + 切 tag + 滚动重建
./deploy.sh upgrade 0.1.1 --images /opt/argus/argus-images-0.1.1.tar.gz

# 回滚：旧镜像还在本地，直接把 tag 切回去
./deploy.sh upgrade 0.1.0
```

说明：

- 升级只重建有变化的容器，PG 数据卷不动；
- schema 是 `IF NOT EXISTS` 累积式，回滚旧镜像**不会删表**；但新版本新增的列旧版本读不到，
  回滚前确认接口兼容；
- 回滚前建议先 `./deploy.sh backup`。

## 10. 故障排查

| 现象 | 排查 / 处理 |
|---|---|
| `镜像不存在: argus/...` | 没导入或 tag 不一致：`docker images` 核对，`./deploy.sh install --images ...` |
| `exec format error` | 镜像架构不符：构建机加 `--platform linux/amd64` 重打 |
| 脚本停在「argus-bridge.env 未填写」 | 按 §5.2 填三项 Langfuse 凭据 |
| 前端 502 | B 未就绪：`logs argus-java`；确认 `ARGUS_JAVA_HOST=argus-java` |
| B 启动即退出 | `ARGUS_CREDENTIAL_KEY` 格式非法（不是 base64 32 字节）或 PG 未 healthy |
| 数据集/候选接口 503 | A 的 Langfuse 凭据缺失或地址不通；看 `logs argus-bridge` |
| 冻结 Launch 报 `RUNNER_IDENTITY_UNAVAILABLE` | `ARGUS_BUILD_ID` 为空或 `dev/latest` |
| 凭据页 503 | `ARGUS_CREDENTIAL_KEY` 为空 |
| 页面刷新 404 | 用的是 `nginx.conf.template` 吗；`try_files` 是否生效 |
| 端口被占 | 改 `.env` 的 `ARGUS_WEB_PORT`，`./deploy.sh start` |
| 磁盘满 | `docker system df`；清理旧镜像 `docker image prune`（勿删 PG 卷） |
| 时区差 8 小时 | compose 已设 `TZ=Asia/Shanghai`，自定义镜像需保留 |

## 11. 安全边界

- `argus-java` / `argus-bridge` **没有入站鉴权**，compose 已只绑 `127.0.0.1`；
  对外只暴露前端，且必须在网关层补认证（如 Nginx Basic Auth / OAuth2 Proxy）。
- `.env`、`argus-bridge.env` 权限 600，不要进 git、不要写进镜像。
- 数据库备份包含评测证据与凭据密文，按敏感数据管理。
- `ARGUS_CREDENTIAL_KEY` 丢失 = 库内凭据不可恢复；请与备份分开妥善保存。

## 12. 卸载 / 清理

```bash
docker compose -f docker-compose.intranet.yml down        # 停容器，保留数据卷
docker compose -f docker-compose.intranet.yml down -v     # ⚠ 连数据卷一起删，不可恢复
```
