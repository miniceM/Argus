# 内网 Docker 构建与部署

> 适用：前端（`argus-web`）、B（`argus-java`）、A（`langfuse-bridge`）三个模块的镜像化部署。
> 所有镜像都支持在**构建机**上构建、`docker save` 后导入内网，不要求内网能访问公网。

---

## 1. 镜像清单

| 镜像 | 构建上下文 | 容器端口 | 宿主机端口 | 说明 |
|---|---|---|---|---|
| `argus/argus-java:0.1.0` | `services/argus-java` | 8090 | 50016（本机） | 多阶段：Maven 打包 → JRE 运行 |
| `argus/argus-web:0.1.0` | `services/argus-web` | 80 | 50015（对外） | 多阶段：Vite 构建 → Nginx；`/api` 反代到 B |
| `argus/langfuse-bridge:0.1.0` | `services/langfuse-bridge` | 8099 | 50017（本机） | Python 3.13 + uvicorn；唯一出网口 |

容器端口不变，宿主端口由 compose 映射；改端口不影响镜像。

配套文件：

- `deploy/docker/docker-compose.intranet.yml`：PostgreSQL + 三服务
- `deploy/docker/.env.example`：数据库密码、凭据密钥、镜像 tag
- `deploy/docker/deploy.sh`：一键部署/验收/备份/升级

## 2. 构建机要求

- Docker **24+**（建议启用 BuildKit；`docker buildx version` 可用）
- 磁盘 ≥ 10 GB（基础镜像 + Maven/npm/pip 缓存）
- 三种网络条件任选其一：
  1. **可访问公网**（Docker Hub / Maven Central / npm / PyPI）——最省事；
  2. **可访问内网镜像源**（Harbor/Nexus/verdaccio/devpi）——见 §4；
  3. **完全离线**——先在有网机器准备基础镜像与依赖，再导入构建机（见 §4）。

> 构建机架构必须与内网服务器一致。Apple Silicon 上构建要显式
> `--platform linux/amd64`，否则产物是 arm64，内网 x86 服务器起不来。

## 3. 在线构建（推荐）

在仓库根目录：

```bash
TAG=0.1.0

docker build -t argus/argus-java:$TAG   --platform linux/amd64 services/argus-java
docker build -t argus/argus-web:$TAG    --platform linux/amd64 services/argus-web
docker build -t argus/langfuse-bridge:$TAG --platform linux/amd64 services/langfuse-bridge
```

构建要点（已写进各 Dockerfile）：

- **依赖单独成层**：先拷 `pom.xml` / `package-lock.json` / `requirements.txt`，改源码不会重拉依赖。
- **多阶段**：Java 运行镜像只有 JRE + jar；前端运行镜像只有 Nginx + `dist`。
- **健康检查**：Java 用 `/dev/tcp` 端口探针（不装 curl）；Bridge 用自带 python 打 `/healthz`；
  前端用 `wget` 打首页。
- **配置外置**：前端反代目标 `ARGUS_JAVA_HOST/PORT`、B 的数据库与密钥、A 的 Langfuse 凭据都用环境变量。

## 4. 离线 / 内网构建

### 4.1 基础镜像

在有网机器：

```bash
docker pull --platform linux/amd64 maven:3.9-eclipse-temurin-21
docker pull --platform linux/amd64 eclipse-temurin:21-jre
docker pull --platform linux/amd64 node:22-alpine
docker pull --platform linux/amd64 nginx:1.27-alpine
docker pull --platform linux/amd64 python:3.13-slim
docker pull --platform linux/amd64 postgres:16-alpine

docker save \
  maven:3.9-eclipse-temurin-21 eclipse-temurin:21-jre \
  node:22-alpine nginx:1.27-alpine python:3.13-slim postgres:16-alpine \
  | gzip > argus-base-images.tar.gz
```

导入构建机 / 内网：

```bash
gunzip -c argus-base-images.tar.gz | docker load
```

### 4.2 Maven 依赖（B）

**方式 A：内网 Nexus 代理 Maven Central（推荐）**

1. 在 `services/argus-java/` 放一份 `settings.xml`（`.dockerignore` 默认不排除它）；
2. 把 Dockerfile 的 Maven 命令改成带 `-s`：

```dockerfile
COPY pom.xml settings.xml ./
RUN mvn -B -q -s settings.xml -DskipTests dependency:go-offline
```

`settings.xml` 里把 `mirrorOf` 指向内网 Nexus 即可。

**方式 B：完全离线，复用构建机本地仓库**

在有网机器预热依赖（与 Dockerfile 同一版本）：

```bash
cd services/argus-java
mvn -B -DskipTests -Dmaven.repo.local=./.m2-repo dependency:go-offline
```

构建时用 BuildKit 把本地仓库挂进 build 阶段（不改 Dockerfile）：

```bash
DOCKER_BUILDKIT=1 docker build \
  --build-arg BUILDKIT_INLINE_CACHE=1 \
  -t argus/argus-java:0.1.0 services/argus-java
# 若需显式挂载，在 Dockerfile 的 RUN 前加：
# RUN --mount=type=bind,source=.m2-repo,target=/root/.m2,ro true
```

> 更省事的做法：构建机保留一份 `~/.m2`，把 `mvn` 改成
> `RUN --mount=type=cache,target=/root/.m2 mvn ...`（BuildKit 缓存跨构建复用）。

### 4.3 npm 依赖（前端）

- 内网有 npm 私服：在 `services/argus-web/.npmrc` 写 `registry=http://<nexus>/repository/npm/`，
  Dockerfile 的 `npm ci` 会自动使用。
- 完全离线：在有网机器 `npm ci` 后打包 `node_modules` 不推荐（不可复现）；
  推荐内网 verdaccio 或 `npm pack` 全量依赖 + `npm ci --offline --cache ./npm-cache`。

### 4.4 pip 依赖（A）

在有网机器下载 wheel（注意平台与 Python 版本）：

```bash
pip download -r services/langfuse-bridge/requirements.txt \
  -d services/langfuse-bridge/wheels \
  --platform manylinux2014_x86_64 --python-version 3.13 --only-binary=:all:
```

把 `wheels/` 一起带进构建上下文，Dockerfile 改为：

```dockerfile
COPY requirements.txt ./
COPY wheels ./wheels
RUN pip install --no-index --find-links=./wheels -r requirements.txt
```

> `uvicorn[standard]` 含可选加速依赖；若 `--only-binary` 下不全，内网 devpi 更稳。

## 5. 运行

> **完整部署（导入镜像 → 配置 → 启动 → 验收 → 运维）见
> [`intranet-deploy.md`](./intranet-deploy.md)**。一键：

```bash
cd deploy/docker
./deploy.sh install --images /opt/argus/argus-images-0.1.0.tar.gz
```

手工方式（脚本不可用时排障）：

```bash
cd deploy/docker
cp .env.example .env
# 只填三项：POSTGRES_PASSWORD / ARGUS_CREDENTIAL_KEY / ARGUS_BUILD_ID
docker compose up -d
```

访问 `http://<内网主机>:50015`。

> **Langfuse 凭据不在 env 里**：绑定在 Agent 上——注册 Agent 时（或之后）在前端填，评测复用。
> A 不再读任何 `LANGFUSE_*` 环境变量；后台同步由 B 从该轮 Launch 解密后透传。

拓扑（宿主机端口）：

```
浏览器 → argus-web(:50015) ──/api──→ argus-java(:50016) ──→ argus-bridge(:50017) ──→ Langfuse
                                        └──→ postgres(5432)
```

端口暴露策略（compose 已按此配置）：

- `argus-web`：对外（`0.0.0.0:50015`）
- `argus-java` / `argus-bridge`：只绑 `127.0.0.1`（50016 / 50017）。两者都**没有入站鉴权**，不要直接对外。

## 6. 关键配置

| 变量 | 服务 | 必填 | 说明 |
|---|---|---|---|
| `POSTGRES_PASSWORD` | PG/B | 是 | 数据库密码 |
| `ARGUS_CREDENTIAL_KEY` | B | 是 | base64 的 32 字节；**有数据后不可更换** |
| `ARGUS_BUILD_ID` | B | 是 | 运行身份；`dev`/`latest` 会被拒 |
| `ARGUS_BRIDGE_BASE_URL` | B | 是 | compose 内为 `http://argus-bridge:8099` |
| `ARGUS_LANGFUSE_SYNC_ENABLED` | B | 否 | 默认 true；关掉则需手动同步 |
| Langfuse 凭据 | 前端 | 是 | 在「Agent 与版本」绑到 Agent；Launch 冻结快照，**A 不读 env** |
| `ARGUS_JAVA_HOST/PORT` | Web | 否 | Nginx 反代目标，默认 `argus-java:8090` |

`ARGUS_CREDENTIAL_KEY` 生成：

```bash
openssl rand -base64 32
```

## 7. 健康检查与排障

```bash
docker compose ps                     # 看 (healthy)
docker compose logs -f argus-java
docker compose exec argus-bridge python -c \
  "import urllib.request;print(urllib.request.urlopen('http://127.0.0.1:8099/healthz').read().decode())"
curl -s http://127.0.0.1:50016/api/v1/bridge/health
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:50015/
```

常见问题：

| 现象 | 原因 / 处理 |
|---|---|
| 前端 502 | `argus-java` 未就绪或 `ARGUS_JAVA_HOST` 写错；先看 B 健康 |
| B 启动即退出 | `ARGUS_CREDENTIAL_KEY` 格式非法；或 PG 未 healthy |
| 冻结 Launch 报 `RUNNER_IDENTITY_UNAVAILABLE` | `ARGUS_BUILD_ID` 为空或 `dev/latest` |
| 页面提示 `AGENT_LANGFUSE_NOT_BOUND` | 该 Agent 未绑定 Langfuse（A 不读环境变量，需在 Agent 上绑定） |
| 页面提示 `CREDENTIAL_KEY_UNAVAILABLE` | B 的 `ARGUS_CREDENTIAL_KEY` 为空，无法加密保存凭据 |
| 凭据页 503 | `ARGUS_CREDENTIAL_KEY` 为空 |
| 页面刷新 404 | Nginx 未走 `try_files`（确认用的是 `nginx.conf.template`） |
| Apple Silicon 构建后内网起不来 | 缺 `--platform linux/amd64`，产物架构不符 |
| 时区差 8 小时 | 已设 `TZ=Asia/Shanghai`；若自定义镜像请保留 |

## 8. 升级与回滚

镜像用不可变 tag（版本号或 git sha），不要用 `latest`：

```bash
# 构建机
docker build -t argus/argus-java:0.1.1 services/argus-java
docker save argus/argus-java:0.1.1 | gzip > argus-java-0.1.1.tar.gz

# 内网
gunzip -c argus-java-0.1.1.tar.gz | docker load
sed -i 's/ARGUS_JAVA_IMAGE=.*/ARGUS_JAVA_IMAGE=argus\/argus-java:0.1.1/' deploy/docker/.env
docker compose up -d argus-java
```

回滚 = 把 `.env` 的 tag 改回旧值再 `up -d`。数据库 schema 是 `IF NOT EXISTS` 累积式，
回滚旧镜像不会删表；但**新版本写入的新列**旧版本读不到，回滚前确认兼容性。

## 9. 导出整套镜像到内网

```bash
docker save \
  argus/argus-java:0.1.0 argus/argus-web:0.1.0 argus/langfuse-bridge:0.1.0 \
  postgres:16-alpine \
  | gzip > argus-images-0.1.0.tar.gz
sha256sum argus-images-0.1.0.tar.gz > argus-images-0.1.0.tar.gz.sha256
```

内网导入后校验：

```bash
sha256sum -c argus-images-0.1.0.tar.gz.sha256
gunzip -c argus-images-0.1.0.tar.gz | docker load
docker images | grep argus
```

## 10. 与原生 systemd 部署的关系

`docs/deployment/intranet.md` 描述的是 systemd + Nginx 的原生部署；本文是容器化替代方案。
两者配置语义一致（同一套环境变量、同一个 Bridge 唯一出网边界），区别只在交付形态：

- 原生：机器上装 JDK/Python/Node，升级靠替换 jar/源码；
- 容器：镜像自带运行时，升级靠换 tag，回滚更快，但需要维护镜像仓库/离线包。
