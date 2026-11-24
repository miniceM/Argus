#!/usr/bin/env bash
# 打包内网部署包：Java jar + Bridge 源码 + 前端静态文件 + systemd/nginx/env 模板 + 文档。
#
# 用法：
#   ./scripts/package_release.sh              # 产物落在 dist/
#   ./scripts/package_release.sh /tmp/rel     # 指定输出目录
#   SKIP_BUILD=1 ./scripts/package_release.sh  # 复用已有 target/ 与 dist/，只重新打包
#
# 说明：Bridge 不预装依赖，目标机用 requirements.txt 建 venv —— 这样能适配内网
# 自建 PyPI 镜像；需要完全离线时先在联网机 `pip download -d wheels -r requirements.txt`。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
OUT_DIR="${1:-$ROOT/dist}"
VERSION="${VERSION:-$(git -C "$ROOT" rev-parse --short HEAD 2>/dev/null || echo manual)}"
STAMP="$(date -u +%Y%m%dT%H%M%SZ)"
NAME="argus-${VERSION}-${STAMP}"
STAGE="$OUT_DIR/$NAME"

JAR="$ROOT/services/argus-java/target/argus-java-0.1.0-SNAPSHOT.jar"
WEB_DIST="$ROOT/services/argus-web/dist"
BRIDGE="$ROOT/services/langfuse-bridge"
DEPLOY="$ROOT/deploy/intranet"
DOC="$ROOT/docs/deployment/intranet.md"

die() { echo "错误：$*" >&2; exit 1; }

if [ "${SKIP_BUILD:-0}" != "1" ]; then
  command -v npm >/dev/null || die "缺少 npm（构建前端需要 Node）"
  command -v mvn >/dev/null || die "缺少 mvn（构建 Java 需要 Maven + JDK 21）"

  echo "== 1/5 构建前端（vue-tsc 类型检查 + vite build）=="
  (cd "$ROOT/services/argus-web" && npm run -s build)

  echo "== 2/5 构建 Java（跳过测试；测试在门禁里单独跑）=="
  (cd "$ROOT/services/argus-java" && mvn -q -DskipTests package)
else
  echo "== 跳过构建（SKIP_BUILD=1）=="
fi

[ -f "$JAR" ] || die "找不到 jar：$JAR（先构建，或去掉 SKIP_BUILD=1）"
[ -f "$WEB_DIST/index.html" ] || die "找不到前端产物：$WEB_DIST/index.html"
[ -f "$DOC" ] || die "找不到部署文档：$DOC"

echo "== 3/5 组装目录 =="
rm -rf "$STAGE"
mkdir -p "$STAGE"/{bridge,web,deploy,docs}

cp "$JAR" "$STAGE/argus-java.jar"
cp -R "$BRIDGE/app" "$STAGE/bridge/app"
cp "$BRIDGE/requirements.txt" "$STAGE/bridge/requirements.txt"
find "$STAGE/bridge" -name "__pycache__" -type d -prune -exec rm -rf {} + 2>/dev/null || true
find "$STAGE/bridge" -name "*.pyc" -delete 2>/dev/null || true

cp -R "$WEB_DIST/." "$STAGE/web/"
find "$STAGE/web" -name ".DS_Store" -delete 2>/dev/null || true

cp -R "$DEPLOY/." "$STAGE/deploy/"
cp "$DOC" "$STAGE/docs/intranet.md"

cat > "$STAGE/VERSION" <<EOF
version=${VERSION}
built_at=${STAMP}
java_jar=argus-java.jar
web=web/
bridge=bridge/
EOF

echo "== 4/5 打包 =="
tar -C "$OUT_DIR" -czf "$OUT_DIR/$NAME.tar.gz" "$NAME"
( cd "$OUT_DIR" && { command -v sha256sum >/dev/null && sha256sum "$NAME.tar.gz" || shasum -a 256 "$NAME.tar.gz"; } > "$NAME.tar.gz.sha256" )

echo "== 5/5 完成 =="
du -h "$OUT_DIR/$NAME.tar.gz" | awk '{print "  包大小: "$1}'
echo "  产物:   $OUT_DIR/$NAME.tar.gz"
echo "  校验:   $OUT_DIR/$NAME.tar.gz.sha256"
echo ""
echo "目标机摘要（详见包内 docs/intranet.md）："
echo "  1) 解包到 /opt/argus，Python 建 venv 并 pip install -r bridge/requirements.txt"
echo "  2) 复制 deploy/*.example 到 /etc/argus/{bridge,java}.env 并填值"
echo "  3) deploy/*.service → /etc/systemd/system/，deploy/nginx-argus.conf → /etc/nginx/conf.d/"
echo "  4) systemctl enable --now argus-bridge argus-java && nginx -t && systemctl reload nginx"
