# 内网部署指南（A 桥接 + B 控制面 + 前端）

本文面向在内网服务器上部署 Argus 重构版的操作者，覆盖：打包、目标机准备、配置、数据库、
systemd/nginx、启动验收、升级回滚与排障。

> 事实来源：`services/argus-java/src/main/resources/application.yml`、
> `services/langfuse-bridge/app/config.py`、`services/argus-web/vite.config.ts`、
> `deploy/intranet/*`。文中的端口、环境变量名与默认值均与代码一致；改动这些配置必须同步本文。

---

## 1. 部署拓扑与网络要求

```text
浏览器 ──HTTP──> nginx :80 ──/api/──> B argus-java :8090 ──HTTP──> A bridge :8099 ──HTTPS──> Langfuse
                     │                      │                              │
                 /opt/argus/web          PostgreSQL                    唯一持有 Langfuse SDK
                 (静态文件)            (schema.sql 自动执行)            与唯一出网口
```

| 组件 | 监听 | 对谁开放 | 说明 |
|---|---|---|---|
| nginx | `:80`（或 `:443`） | 内网用户 | 唯一入口；静态文件 + `/api/` 反代 |
| B `argus-java` | `127.0.0.1:8090` | 仅本机 nginx | 无内置鉴权，**不要**直接暴露 |
| A `langfuse-bridge` | `127.0.0.1:8099` | 仅本机 B | 无内置鉴权；持有 Langfuse pk/sk |
| PostgreSQL | `5432` | 仅 B | 生产必须；H2 只适合单人本地 |

**出网要求**

- A 需要访问 `LANGFUSE_BASE_URL`（通常 443）。内网受限时通过 `HTTPS_PROXY` 出网。
- 设了代理后必须同时设 `NO_PROXY=127.0.0.1,localhost`：B 调 A 走回环，被代理拦会直接失败。
- B 不需要出网（只访问本机 A 与数据库）。

**为什么 B 必须用 `127.0.0.1` 而不是 `localhost`**

某些系统 `localhost` 先解析到 `::1`，而 A 的 uvicorn 只监听 IPv4（`--host 127.0.0.1`），
结果是"服务明明起着但连不上"。`ARGUS_BRIDGE_BASE_URL` 一律写 `http://127.0.0.1:8099`。

---

## 2. 前置条件

**构建机**（可联网，用来产出部署包）

- JDK 21、Maven 3.9+
- Node.js 18+（推荐 22）与 npm
- git（用于取构建标识）

**目标机**

- JRE 21（不需要 JDK，除非要在机上编译）
- Python 3.12+（本地验证用 3.13）
- nginx
- PostgreSQL 14+（或由 DBA 提供实例）

**目录规划**

| 路径 | 用途 |
|---|---|
| `/opt/argus/argus-java.jar` | B 模块可执行 jar |
| `/opt/argus/bridge/` | A 模块源码与 `.venv` |
| `/opt/argus/web/` | 前端静态文件（nginx root） |
| `/etc/argus/bridge.env`、`/etc/argus/java.env` | 配置（含密钥，`0640 root:argus`） |
| `/var/log` 之外的日志 | 走 journald：`journalctl -u argus-java` |

---

## 3. 打包（构建机执行）

```bash
./scripts/package_release.sh
# 或指定输出目录
./scripts/package_release.sh /tmp/argus-release
```

脚本做的事：`npm run build`（含 vue-tsc 类型检查）→ `mvn -DskipTests package` →
组装目录 → 打 tar.gz 并生成 sha256。

产物：

```text
dist/argus-<git-sha>-<UTC时间>.tar.gz
dist/argus-<git-sha>-<UTC时间>.tar.gz.sha256
```

包内结构：

```text
argus-<sha>-<ts>/
├── argus-java.jar          # B 模块
├── bridge/                 # A 模块（源码 + requirements.txt，不预装依赖）
│   ├── app/
│   └── requirements.txt
├── web/                    # 前端构建产物（index.html + assets）
├── deploy/
│   ├── bridge.env.example
│   ├── java.env.example
│   ├── argus-bridge.service
│   ├── argus-java.service
│   └── nginx-argus.conf
├── docs/intranet.md        # 本文副本
└── VERSION
```

**手工等价命令**（不用脚本时）：

```bash
(cd services/argus-web && npm run build)
(cd services/argus-java && mvn -q -DskipTests package)
# 然后按上面的结构拷贝：jar、bridge/app + requirements.txt、web/dist、deploy/intranet
```

> 打包不跑测试。发布前的门禁另跑：`make parity-execution`、`mvn test`、`ruff check`、
> `pytest services/langfuse-bridge/tests`。

---

## 4. 目标机安装

### 4.1 用户与目录

```bash
sudo useradd -r -s /sbin/nologin argus
sudo mkdir -p /opt/argus /etc/argus
sudo tar -xzf argus-<sha>-<ts>.tar.gz -C /tmp
sudo cp -R /tmp/argus-<sha>-<ts>/. /opt/argus/
sudo chown -R argus:argus /opt/argus
```

### 4.2 A 模块虚拟环境（联网）

```bash
cd /opt/argus/bridge
sudo -u argus python3 -m venv .venv
sudo -u argus .venv/bin/pip install -U pip
sudo -u argus .venv/bin/pip install -r requirements.txt
```

**内网离线安装**：在联网机（同 Python 大版本、同架构）预下载：

```bash
pip download -d wheels -r requirements.txt
# 把 wheels/ 一起带进内网，然后：
.venv/bin/pip install --no-index --find-links wheels -r requirements.txt
```

### 4.3 前端静态文件

已在 `/opt/argus/web`，nginx 直接以它为 root，无需 Node。

---

## 5. 数据库（PostgreSQL）

```sql
CREATE ROLE argus LOGIN PASSWORD '<强密码>';
CREATE DATABASE argus OWNER argus ENCODING 'UTF8';
-- 会话时区建议 UTC，与 JVM 的 TZ=UTC 对齐
ALTER DATABASE argus SET timezone TO 'UTC';
```

连接串（写进 `java.env`）：

```text
ARGUS_DB_URL=jdbc:postgresql://db.corp:5432/argus
ARGUS_DB_USER=argus
ARGUS_DB_PASSWORD=<强密码>
```

**Schema 如何创建**：应用启动时执行 classpath 里的 `schema.sql`（`spring.sql.init.mode=always`），
7 张表全部 `CREATE TABLE IF NOT EXISTS` / `ADD COLUMN IF NOT EXISTS`，可重复执行。

**这不是迁移框架**，两条纪律：

1. 以后新增列必须自带 `ALTER TABLE ... ADD COLUMN IF NOT EXISTS`，不能改动已发布语句；
2. 若 DBA 要求手工建表，可先导出再执行，然后关闭自动初始化：

```bash
unzip -p argus-java.jar BOOT-INF/classes/schema.sql > /tmp/schema.sql
psql "postgresql://argus@db.corp:5432/argus" -f /tmp/schema.sql
# java.env 里追加：
# SPRING_SQL_INIT_MODE=never
```

**多副本**：B 可起多实例（执行队列基于数据库租约，条件更新抢任务、租约过期接管），
但前提是共享同一个 PostgreSQL。**H2 文件库只能单实例**，不要用于生产。

---

## 6. 配置

```bash
sudo cp /opt/argus/deploy/bridge.env.example /etc/argus/bridge.env
sudo cp /opt/argus/deploy/java.env.example   /etc/argus/java.env
sudo chown root:argus /etc/argus/*.env
sudo chmod 640 /etc/argus/*.env
sudo editor /etc/argus/bridge.env /etc/argus/java.env
```

### 6.1 A 模块（`/etc/argus/bridge.env`）

| 变量 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `LANGFUSE_BASE_URL` | 是 | — | 纯 origin，不能带路径/查询串；自建填 `http://host:3000` |
| `LANGFUSE_PUBLIC_KEY` | 是 | — | `pk-lf-...` |
| `LANGFUSE_SECRET_KEY` | 是 | — | `sk-lf-...`，只存在本文件 |
| `LANGFUSE_PROJECT_ID` | 否 | 空 | 填了会强校验项目归属，防误连 |
| `BRIDGE_UPSTREAM_TIMEOUT_SECONDS` | 否 | `30` | 单次上游调用超时 |
| `HTTPS_PROXY` / `HTTP_PROXY` | 按需 | 空 | 内网出网代理 |
| `NO_PROXY` | 按需 | 空 | 必须含 `127.0.0.1,localhost` |

> 三项 `LANGFUSE_*` 缺任意一项，A 仍能启动，但 `configured=false`，所有依赖 Langfuse 的接口报错。
> 这是对"没配好就以为坏了"的显式区分。

### 6.2 B 模块（`/etc/argus/java.env`）

| 变量 | 必填 | 默认 | 说明 |
|---|---|---|---|
| `ARGUS_DB_URL` | 是 | H2 文件库 | 生产填 `jdbc:postgresql://...` |
| `ARGUS_DB_USER` / `ARGUS_DB_PASSWORD` | 是 | `sa` / 空 | |
| `ARGUS_BRIDGE_BASE_URL` | 是 | `http://localhost:8099` | **改成 `http://127.0.0.1:8099`** |
| `ARGUS_BRIDGE_TIMEOUT` | 否 | `10s` | B→A 超时 |
| `ARGUS_CREDENTIAL_KEY` | **是** | 空 | `openssl rand -base64 32` 生成；AES-256 |
| `ARGUS_BUILD_ID` | **是** | 空 | 真实构建标识（git sha / CI 号） |
| `ARGUS_RUNNER_VERSION` | 否 | `0.1.0-java` | 写入 Manifest 的 runner 版本 |
| `ARGUS_JAVA_PORT` | 否 | `8090` | 只绑回环时保持默认 |
| `ARGUS_WORKER_ENABLED` | 否 | `true` | 只做 API 的实例设 `false` |
| `ARGUS_WORKER_CONCURRENCY` | 否 | `4` | 单实例并发 |
| `ARGUS_WORKER_BATCH` | 否 | `8` | 单轮领取上限 |
| `ARGUS_WORKER_LEASE_SECONDS` | 否 | `120` | 必须 > `timeout_seconds × (max_retries+1)` + 余量 |
| `ARGUS_WORKER_POLL_MS` | 否 | `1000` | 轮询间隔 |

### 6.3 两个"必须知道"的约束

**`ARGUS_CREDENTIAL_KEY`**

- 必须是 **base64 的 32 字节**；格式不对（非 base64 / 长度不对）→ **进程启动失败**，
  日志会明确写"不是合法 base64"或"必须是 32 字节"。
- 留空 → 服务能起，但**凭据相关接口返回 503**，不会明文落库。
- **一旦有凭据入库就不能更换**，换了旧凭据解不开（AES-GCM 无密钥恢复路径）。
  升级/迁移前必须备份它，和数据库备份放在一起。

**`ARGUS_BUILD_ID`**

- 冻结 Launch 时写入 Manifest，是"这批证据由哪个构建产生"的唯一凭据。
- 空值或 `dev` / `development` / `latest` / `unknown` / `none` / `null` →
  创建 Launch 直接 `409 RUNNER_IDENTITY_UNAVAILABLE`。
- 推荐：`ARGUS_BUILD_ID=$(git rev-parse --short HEAD)`，或 CI 的构建号。

### 6.4 不要设置的环境变量

`SERVER_PORT` / `PORT`：Spring 会用它们覆盖端口，与 `ARGUS_JAVA_PORT` 冲突时前者优先，
典型症状是"改了端口没生效"。systemd 单元里已刻意不设。

---

## 7. 启动（systemd + nginx）

```bash
sudo cp /opt/argus/deploy/argus-bridge.service /opt/argus/deploy/argus-java.service /etc/systemd/system/
sudo systemctl daemon-reload
sudo systemctl enable --now argus-bridge argus-java
sudo systemctl status argus-bridge argus-java --no-pager
```

```bash
sudo cp /opt/argus/deploy/nginx-argus.conf /etc/nginx/conf.d/argus.conf
sudo editor /etc/nginx/conf.d/argus.conf      # 改 server_name / 证书 / 按需开 basic auth
sudo nginx -t && sudo systemctl reload nginx
```

单元文件里已经处理好的几件事：

- 只绑 `127.0.0.1`，A/B 都不直接对内网开放；
- `ProtectSystem=strict` + `PYTHONDONTWRITEBYTECODE=1`，A 不需要写盘；
- `TZ=UTC`（Java），配合数据库 `timezone=UTC`，避免"执行时间差 8 小时"这类口径问题；
- `Restart=always`，崩溃自动拉起；日志进 journald。

---

## 8. 验收

### 8.1 三层探针（在目标机执行）

```bash
curl -s http://127.0.0.1:8099/healthz
# {"status":"ok","bridge_version":"0.1.0","configured":true}

curl -s http://127.0.0.1:8090/api/v1/bridge/health
# {"status":"ok","module":"argus-java"}

curl -s http://127.0.0.1:8090/api/v1/bridge/health/upstream
# {"status":"ok","bridge_version":"0.1.0","configured":true}
```

`configured=false` 说明 A 的 Langfuse 三项没配全，不是网络问题。

### 8.2 经 nginx 的端到端

```bash
curl -s -o /dev/null -w '%{http_code}\n' http://argus.corp/                    # 200（HTML）
curl -s http://argus.corp/api/v1/bridge/health                                  # 透传到 B
```

### 8.3 业务冒烟（浏览器）

1. `/connection` — Bridge 健康 + Langfuse `verified=true`
2. `/agents` — 新建 Agent 与版本，列表回显（校验 `spec_digest`）
3. `/credentials` — 新增一条凭据（需要 `ARGUS_CREDENTIAL_KEY`，否则 503）
4. `/dataset` — 填数据集名，看 `items` 与 `snapshot_digest`
5. `/launches` — 冻结 → 执行 → 看逐条明细与质量结论；故意让被测 Agent 失败后点
   **「重跑失败项」**，确认成功条目的 attempts 保留、失败条目从 1 重新计

### 8.4 一次完整 API 冒烟（可选）

```bash
# 冻结一次评测（需要先有 agent/version；dataset 需在 Langfuse 已存在）
curl -s -X POST http://argus.corp/api/v1/experiment-launches \
  -H 'Content-Type: application/json' \
  -d '{"agent_id":"<id>","agent_version":"<ver>","dataset_name":"<ds>","environment":"poc"}'
# 期望 201，返回的 manifest 里 runner.build_id 应等于 ARGUS_BUILD_ID
```

---

## 9. 升级与回滚

**升级前**

```bash
sudo -u postgres pg_dump -Fc argus > /backup/argus-$(date +%F).dump
sudo tar -czf /backup/argus-etc-$(date +%F).tar.gz /etc/argus      # 含凭据密钥，注意权限
```

**升级 B（最常见）**

```bash
sudo systemctl stop argus-java
sudo cp /opt/argus/argus-java.jar /opt/argus/argus-java.jar.prev
sudo cp <新包>/argus-java.jar /opt/argus/argus-java.jar
sudo chown argus:argus /opt/argus/argus-java.jar
sudo systemctl start argus-java
sudo journalctl -u argus-java -n 50 --no-pager
```

**升级 A**：替换 `/opt/argus/bridge/app`，必要时重装依赖，`systemctl restart argus-bridge`。
A/B 可独立升级，接口是 HTTP 契约，不要求同版本。

**升级前端**：替换 `/opt/argus/web` 内容（`index.html` 已设 `no-store`，不会拿到旧壳子）。

**回滚**：把 `argus-java.jar.prev` 换回来即可。schema 只做增量（`ADD COLUMN IF NOT EXISTS`），
旧版本 jar 不认识新列也不受影响；若要回滚到很早的版本，先用备份库验证一遍。

---

## 10. 排障

| 症状 | 原因 | 处理 |
|---|---|---|
| B 日志 `Connection refused` 连 8099 | `ARGUS_BRIDGE_BASE_URL` 用了 `localhost`，解析到 `::1` | 改成 `http://127.0.0.1:8099` |
| 所有 Langfuse 接口超时，但 `curl` 外网正常 | 进程没继承代理变量 | 在 `bridge.env` 配 `HTTPS_PROXY`，并设 `NO_PROXY=127.0.0.1,localhost` |
| 启动即失败，日志提到 `ARGUS_CREDENTIAL_KEY` | 不是 base64 或不是 32 字节 | `openssl rand -base64 32` 重新生成；**已有数据时不能换** |
| 凭据页 503 | 没配 `ARGUS_CREDENTIAL_KEY` | 补上并重启（此时还没有数据，可以安全生成新值） |
| 建 Launch 返回 `409 RUNNER_IDENTITY_UNAVAILABLE` | `ARGUS_BUILD_ID` 为空或 `dev/latest` | 注入真实构建标识 |
| 页面能开但接口 404 | nginx 只配了静态，没有 `/api/` 反代 | 按 `nginx-argus.conf` 补 `location /api/` |
| 刷新子路由 404 | 缺 SPA 回落 | `try_files $uri $uri/ /index.html` |
| 改了端口没生效 | 环境里有 `SERVER_PORT` | 删掉它，用 `ARGUS_JAVA_PORT` |
| 执行项一直 `running` 不结束 | 租约小于实际耗时，被别的 worker 接管后又写回失败 | 提高 `ARGUS_WORKER_LEASE_SECONDS`，保证 > `timeout×(retries+1)` |
| 多实例时有条目跑两次 | 用了 H2 文件库或共享了同一份本地库 | 换 PostgreSQL |
| 前端接口 502 | B 没起或 nginx 指向错端口 | `systemctl status argus-java`；核对 `proxy_pass` 端口 |

日志：

```bash
journalctl -u argus-bridge -f
journalctl -u argus-java -f
sudo tail -f /var/log/nginx/error.log
```

---

## 11. 安全边界与已知限制

**必须知道的边界**

1. **A/B 都没有入站鉴权**。它们只能绑回环、由 nginx 或网关统一鉴权；直接暴露 8090/8099
   等于把注册表、凭据管理、执行入口交给整个内网。
2. **A 的 `/docs` 默认开启**（FastAPI 自带）。nginx 只反代 `/api/`，不要把 8099 暴露出去；
   需要彻底关闭时在网关层拦截 `/docs`、`/openapi.json`。
3. **凭据密钥与数据库备份同等重要**：丢了密钥，库里的密文凭据不可恢复。
4. **限流是单 JVM 滑窗**：多副本时每个副本各自计数（总配额 = 副本数 × 配置值）。
   与 Python 的跨进程 DB permit **不等价**，不要按"精确每分钟 N 次"做容量承诺。
5. **Bridge 的候选缓存是进程内字典**：多副本各自持有，属可接受但需知悉。
6. **H2 仅限本地单人**：文件库不支持多实例共享；生产一律 PostgreSQL。
7. **不承诺远端 exactly-once**：超时会被判为失败，但远端可能已执行。被测 Agent 有副作用时，
   必须在业务侧提供幂等键处理（Argus 会带 `Idempotency-Key: argus:<item_id>`）。

**能力边界**

- 内置评测指标 9 个；另支持**托管评分采纳**（`managed_scores`）：从 Langfuse 读 EVAL Score、
  按 `rule_id` 校验后落库参与判定，Argus 不执行托管评分。真机尚未建 Rule，端到端待验证。
- 内置指标的 `contract_status = FROZEN_VERIFIED`、`release_eligible = true`（执行器已实现并经
  向量对拍）；目录若声明 `builtin_python` 却无实现，进程会直接启动失败。
  与 Python 侧剩下的实质差异只有限流粒度（单 JVM 滑窗 vs 跨进程 DB permit）。
- 证据链已提供：不可变快照修订（`/api/v1/dataset-snapshots/{digest}`）、
  持久化基线、同 Agent 横评、fail-closed 发布门禁（`/api/v1/release-gates`）。
