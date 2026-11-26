# Argus 前端（Vue 3 + Vite）
#
# 构建（构建上下文是 services/argus-web）：
#   docker build -t argus/argus-web:0.1.0 services/argus-web
#
# 运行期是 Nginx：静态资源 + 把 /api 反代到 Java 控制面。
# 反代目标由环境变量 ARGUS_JAVA_HOST / ARGUS_JAVA_PORT 控制（见 nginx.conf.template）。

# ---------- build ----------
FROM node:22-alpine AS build

WORKDIR /src

COPY package.json package-lock.json ./
# 有 lock 就用 ci：可复现、不偷偷升级依赖。
RUN npm ci

COPY . .
RUN npm run build

# ---------- runtime ----------
FROM nginx:1.27-alpine

# 只让 envsubst 替换这两个变量，避免把 nginx 自己的 $host 等替换成空。
ENV ARGUS_JAVA_HOST=argus-java \
    ARGUS_JAVA_PORT=8090 \
    NGINX_ENVSUBST_FILTER="^ARGUS_JAVA_"

COPY nginx.conf.template /etc/nginx/templates/default.conf.template
COPY --from=build /src/dist /usr/share/nginx/html

EXPOSE 80

HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=5 \
  CMD wget -qO- http://127.0.0.1/ >/dev/null || exit 1

CMD ["nginx", "-g", "daemon off;"]
