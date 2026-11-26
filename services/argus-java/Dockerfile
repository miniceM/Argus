# Argus Java 控制面（B 模块）
#
# 构建（在仓库根目录执行，构建上下文是 services/argus-java）：
#   docker build -t argus/argus-java:0.1.0 services/argus-java
#
# 说明：
# - 多阶段：build 阶段用 Maven + JDK21 打包，运行阶段只留 JRE，镜像更小。
# - 内网/离线构建见 docs/deployment/docker-intranet.md（基础镜像与 Maven 仓库预置）。
# - H2 仅适合单机试跑；compose 里已接 PostgreSQL。

# ---------- build ----------
FROM maven:3.9-eclipse-temurin-21 AS build

WORKDIR /src

# 先只拷 pom，利用层缓存把依赖下载单独固化；改代码不会重新拉依赖。
COPY pom.xml ./
RUN mvn -B -q -DskipTests dependency:go-offline

COPY src ./src
RUN mvn -B -q -DskipTests package

# ---------- runtime ----------
FROM eclipse-temurin:21-jre

WORKDIR /app

# 不用 curl/wget：temurin 镜像不一定带，且离线构建时装不了。
# 端口探针够用；应用级探针请外部打 /api/v1/bridge/health。
COPY --from=build /src/target/argus-java-*.jar /app/app.jar

ENV JAVA_OPTS="-XX:MaxRAMPercentage=75 -Dfile.encoding=UTF-8" \
    TZ=Asia/Shanghai

EXPOSE 8090

HEALTHCHECK --interval=15s --timeout=5s --start-period=45s --retries=5 \
  CMD bash -c 'exec 3<>/dev/tcp/127.0.0.1/8090' || exit 1

ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/app.jar"]
