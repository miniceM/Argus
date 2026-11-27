#!/usr/bin/env bash
#
# Argus 内网 Docker 部署脚本（幂等）
#
# 用法：
#   ./deploy.sh install [--images <images.tar.gz>] [--port 8080] [--tag 0.1.0]
#   ./deploy.sh start | stop | restart | status
#   ./deploy.sh verify
#   ./deploy.sh upgrade <tag> [--images <images.tar.gz>]
#   ./deploy.sh backup [输出文件]
#   ./deploy.sh restore <备份文件>
#
# 设计原则：
# - 幂等：重复执行不会重建数据、不会覆盖已有密码/凭据密钥。
# - 不覆盖密钥：ARGUS_CREDENTIAL_KEY 一旦生成就复用（换了旧凭据解不开）。
# - 离线：镜像从 tar.gz 导入，不依赖外网。
# - 验收：启动后逐项探测 A/B/前端与业务接口，失败会明确报出来。
#
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
COMPOSE_FILE="$SCRIPT_DIR/docker-compose.intranet.yml"
ENV_FILE="$SCRIPT_DIR/.env"
BRIDGE_ENV="$SCRIPT_DIR/argus-bridge.env"
ENV_EXAMPLE="$SCRIPT_DIR/.env.example"
BRIDGE_ENV_EXAMPLE="$SCRIPT_DIR/argus-bridge.env.example"
PREFIX="[argus-deploy]"

log()  { printf '%s %s\n' "$PREFIX" "$*"; }
warn() { printf '%s WARN: %s\n' "$PREFIX" "$*" >&2; }
die()  { printf '%s ERROR: %s\n' "$PREFIX" "$*" >&2; exit 1; }

need_cmd() {
  command -v "$1" >/dev/null 2>&1 || die "缺少命令: $1"
}

compose() {
  if docker compose version >/dev/null 2>&1; then
    docker compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" "$@"
  elif command -v docker-compose >/dev/null 2>&1; then
    docker-compose --env-file "$ENV_FILE" -f "$COMPOSE_FILE" "$@"
  else
    die "缺少 docker compose（Docker Compose v2 插件或 docker-compose）"
  fi
}

rand_b64_32() {
  if command -v openssl >/dev/null 2>&1; then
    openssl rand -base64 32
  else
    head -c 32 /dev/urandom | base64
  fi
}

env_get() {
  grep -E "^$1=" "$ENV_FILE" 2>/dev/null | tail -n1 | cut -d= -f2- || true
}

env_set() {
  local key="$1" value="$2"
  if grep -qE "^${key}=" "$ENV_FILE" 2>/dev/null; then
    awk -v k="$key" -v v="$value" 'index($0, k"=") == 1 { print k"="v; next } { print }' \
      "$ENV_FILE" > "$ENV_FILE.tmp"
    mv "$ENV_FILE.tmp" "$ENV_FILE"
  else
    printf '%s=%s\n' "$key" "$value" >> "$ENV_FILE"
  fi
}

ensure_env() {
  if [[ ! -f "$ENV_FILE" ]]; then
    [[ -f "$ENV_EXAMPLE" ]] || die "缺少 .env.example"
    cp "$ENV_EXAMPLE" "$ENV_FILE"
    chmod 600 "$ENV_FILE"
    log "已生成 .env（权限 600）"
  fi

  # 只补空值：已有配置一律不动（尤其 credential key）。
  if [[ -z "$(env_get POSTGRES_PASSWORD)" ]]; then
    # 去掉 / + =，避免写进 URL/awk 时的转义问题
    env_set POSTGRES_PASSWORD "$(rand_b64_32 | tr -d '/+=' | cut -c1-24)"
    log "已生成 POSTGRES_PASSWORD"
  fi
  if [[ -z "$(env_get ARGUS_CREDENTIAL_KEY)" ]]; then
    env_set ARGUS_CREDENTIAL_KEY "$(rand_b64_32)"
    log "已生成 ARGUS_CREDENTIAL_KEY（有数据后不可更换）"
  fi
  if [[ -z "$(env_get ARGUS_BUILD_ID)" ]]; then
    env_set ARGUS_BUILD_ID "intranet-1"
  fi
  if [[ -n "${WEB_PORT_OVERRIDE:-}" ]]; then
    env_set ARGUS_WEB_PORT "$WEB_PORT_OVERRIDE"
  fi

  local build_id
  build_id="$(env_get ARGUS_BUILD_ID)"
  case "$build_id" in
    dev|latest) die "ARGUS_BUILD_ID 不能是 dev/latest（冻结 Launch 会被拒）" ;;
  esac
}

ensure_bridge_env() {
  if [[ ! -f "$BRIDGE_ENV" ]]; then
    if [[ -n "${LANGFUSE_BASE_URL:-}" && -n "${LANGFUSE_PUBLIC_KEY:-}" && -n "${LANGFUSE_SECRET_KEY:-}" ]]; then
      {
        printf 'LANGFUSE_BASE_URL=%s\n' "$LANGFUSE_BASE_URL"
        printf 'LANGFUSE_PUBLIC_KEY=%s\n' "$LANGFUSE_PUBLIC_KEY"
        printf 'LANGFUSE_SECRET_KEY=%s\n' "$LANGFUSE_SECRET_KEY"
        printf 'LANGFUSE_PROJECT_ID=%s\n' "${LANGFUSE_PROJECT_ID:-}"
      } > "$BRIDGE_ENV"
      chmod 600 "$BRIDGE_ENV"
      log "已从环境变量生成 argus-bridge.env"
    else
      cp "$BRIDGE_ENV_EXAMPLE" "$BRIDGE_ENV"
      chmod 600 "$BRIDGE_ENV"
      die "已生成 argus-bridge.env，请填写 LANGFUSE_BASE_URL/PUBLIC_KEY/SECRET_KEY 后重跑"
    fi
  fi

  local k v
  for k in LANGFUSE_BASE_URL LANGFUSE_PUBLIC_KEY LANGFUSE_SECRET_KEY; do
    v="$(grep -E "^${k}=" "$BRIDGE_ENV" 2>/dev/null | tail -n1 | cut -d= -f2- || true)"
    if [[ -z "$v" || "$v" == *"xxx"* ]]; then
      die "argus-bridge.env 中 $k 未填写（当前: '${v}'）"
    fi
  done
}

load_images() {
  local tar="${1:-}"
  [[ -n "$tar" ]] || return 0
  [[ -f "$tar" ]] || die "镜像包不存在: $tar"
  log "导入镜像: $tar（大包可能耗时数分钟）"
  case "$tar" in
    *.gz|*.tgz) gunzip -c "$tar" | docker load ;;
    *) docker load -i "$tar" ;;
  esac
}

apply_tag() {
  local tag="${1:-}"
  [[ -n "$tag" ]] || return 0
  env_set ARGUS_JAVA_IMAGE "argus/argus-java:$tag"
  env_set ARGUS_WEB_IMAGE "argus/argus-web:$tag"
  env_set ARGUS_BRIDGE_IMAGE "argus/langfuse-bridge:$tag"
  log "镜像 tag 已切到 $tag"
}

check_images() {
  local img
  for img in "$(env_get ARGUS_BRIDGE_IMAGE)" "$(env_get ARGUS_JAVA_IMAGE)" "$(env_get ARGUS_WEB_IMAGE)"; do
    docker image inspect "$img" >/dev/null 2>&1 \
      || die "镜像不存在: $img（请用 --images 导入，或先 docker load）"
  done
  log "镜像检查通过"
}

http_ok() {
  local url="$1"
  if command -v curl >/dev/null 2>&1; then
    curl -fsS --noproxy '*' --max-time 5 "$url" >/dev/null 2>&1
  elif command -v wget >/dev/null 2>&1; then
    wget -q -O /dev/null --timeout=5 "$url" >/dev/null 2>&1
  else
    return 1
  fi
}

wait_http() {
  local url="$1" seconds="${2:-90}" label="$3"
  local deadline=$(( $(date +%s) + seconds ))
  while (( $(date +%s) < deadline )); do
    if http_ok "$url"; then
      log "OK   $label"
      return 0
    fi
    sleep 2
  done
  warn "FAIL $label（$url 在 ${seconds}s 内不可用）"
  return 1
}

verify() {
  local web_port failures=0
  web_port="$(env_get ARGUS_WEB_PORT)"
  web_port="${web_port:-8080}"

  log "开始验收（首次启动 Java 需要建表，可能要 1-2 分钟）"
  wait_http "http://127.0.0.1:8099/healthz" 120 "A Bridge /healthz" || failures=$((failures+1))
  wait_http "http://127.0.0.1:8090/api/v1/bridge/health" 180 "B Java /api/v1/bridge/health" || failures=$((failures+1))
  wait_http "http://127.0.0.1:8090/api/v1/experiment-launches" 60 "B 业务：Launch 列表" || failures=$((failures+1))
  wait_http "http://127.0.0.1:${web_port}/" 60 "前端首页 :${web_port}" || failures=$((failures+1))

  # 前端 → B 的反代（最容易配错的一环）
  wait_http "http://127.0.0.1:${web_port}/api/v1/bridge/health" 60 "前端 /api 反代到 B" || failures=$((failures+1))

  if (( failures > 0 )); then
    warn "有 ${failures} 项验收未通过，排查："
    warn "  docker compose -f $COMPOSE_FILE ps"
    warn "  docker compose -f $COMPOSE_FILE logs --tail=100 argus-java"
    return 1
  fi
  log "全部验收通过"
}

print_summary() {
  local web_port build_id
  web_port="$(env_get ARGUS_WEB_PORT)"; web_port="${web_port:-8080}"
  build_id="$(env_get ARGUS_BUILD_ID)"
  cat <<EOF

$(printf '%s' "$PREFIX") 部署完成
  访问入口   http://<本机内网IP>:${web_port}
  A/B 端口   127.0.0.1:8099 / 127.0.0.1:8090（仅本机，不对外）
  配置文件   $ENV_FILE
             $BRIDGE_ENV
  运行身份   ARGUS_BUILD_ID=${build_id}

常用命令（在本目录）：
  ./deploy.sh status
  ./deploy.sh verify
  ./deploy.sh backup
  ./deploy.sh upgrade <tag> --images <images.tar.gz>
  docker compose -f docker-compose.intranet.yml logs -f argus-java
EOF
}

cmd_install() {
  need_cmd docker
  if ! command -v curl >/dev/null 2>&1 && ! command -v wget >/dev/null 2>&1; then
    warn "宿主机没有 curl/wget，验收会失败；请安装其一或手动验收"
  fi
  load_images "$IMAGES_TAR"
  ensure_env
  ensure_bridge_env
  apply_tag "$TAG"
  check_images
  log "启动服务"
  compose up -d
  verify || exit 1
  print_summary
}

cmd_upgrade() {
  need_cmd docker
  [[ -n "$TAG" ]] || die "用法: ./deploy.sh upgrade <tag> [--images <tar.gz>]"
  load_images "$IMAGES_TAR"
  ensure_env
  apply_tag "$TAG"
  check_images
  log "滚动更新（仅重建有变化的容器）"
  compose up -d
  verify || exit 1
  log "升级完成：$TAG"
}

cmd_status() {
  compose ps
  echo
  log "健康探测："
  http_ok "http://127.0.0.1:8099/healthz" && log "OK   A Bridge" || warn "FAIL A Bridge"
  http_ok "http://127.0.0.1:8090/api/v1/bridge/health" && log "OK   B Java" || warn "FAIL B Java"
  local web_port; web_port="$(env_get ARGUS_WEB_PORT)"; web_port="${web_port:-8080}"
  http_ok "http://127.0.0.1:${web_port}/" && log "OK   前端" || warn "FAIL 前端"
}

cmd_backup() {
  local out="${1:-argus-pg-$(date +%Y%m%d-%H%M%S).sql.gz}"
  local user db
  user="$(env_get POSTGRES_USER)"; user="${user:-argus}"
  db="$(env_get POSTGRES_DB)"; db="${db:-argus}"
  compose exec -T postgres pg_dump -U "$user" -d "$db" | gzip > "$out"
  log "备份完成: $out"
}

cmd_restore() {
  local in="${1:-}"
  [[ -n "$in" && -f "$in" ]] || die "用法: ./deploy.sh restore <备份文件>"
  local user db
  user="$(env_get POSTGRES_USER)"; user="${user:-argus}"
  db="$(env_get POSTGRES_DB)"; db="${db:-argus}"
  warn "恢复会覆盖现有数据；建议先 ./deploy.sh backup，并停止 B："
  warn "  docker compose -f $COMPOSE_FILE stop argus-java"
  printf '%s 继续？输入 yes: ' "$PREFIX"
  read -r answer
  [[ "$answer" == "yes" ]] || die "已取消"
  gunzip -c "$in" | compose exec -T postgres psql -U "$user" -d "$db"
  log "恢复完成，执行 ./deploy.sh start 重新拉起"
}

usage() {
  sed -n '/^# 用法：/,/^# 设计原则：/p' "$0" | sed 's/^# \{0,1\}//' | sed '$d'
}

# ---- 参数解析 ----
if [[ "${1:-}" == "-h" || "${1:-}" == "--help" ]]; then
  usage
  exit 0
fi

CMD="${1:-install}"
[[ $# -gt 0 ]] && shift || true

IMAGES_TAR=""
WEB_PORT_OVERRIDE=""
TAG=""

case "$CMD" in
  install)
    while [[ $# -gt 0 ]]; do
      case "$1" in
        --images) IMAGES_TAR="$2"; shift 2 ;;
        --port)   WEB_PORT_OVERRIDE="$2"; shift 2 ;;
        --tag)    TAG="$2"; shift 2 ;;
        *) die "未知参数: $1" ;;
      esac
    done
    cmd_install
    ;;
  upgrade)
    TAG="${1:-}"; [[ $# -gt 0 ]] && shift || true
    while [[ $# -gt 0 ]]; do
      case "$1" in
        --images) IMAGES_TAR="$2"; shift 2 ;;
        *) die "未知参数: $1" ;;
      esac
    done
    cmd_upgrade
    ;;
  start)   need_cmd docker; ensure_env; compose up -d ;;
  stop)    need_cmd docker; compose stop ;;
  restart) need_cmd docker; compose restart ;;
  status)  need_cmd docker; cmd_status ;;
  verify)
    need_cmd docker
    if ! command -v curl >/dev/null 2>&1 && ! command -v wget >/dev/null 2>&1; then
      die "缺少 curl/wget，无法探测"
    fi
    verify
    ;;
  backup)  need_cmd docker; cmd_backup "${1:-}" ;;
  restore) need_cmd docker; cmd_restore "${1:-}" ;;
  *)       die "未知命令: $CMD（可用: install|start|stop|restart|status|verify|upgrade|backup|restore）" ;;
esac
