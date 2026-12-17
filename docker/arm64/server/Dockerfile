# =============================================================
# OntoMind Server - ARM64 Dockerfile
# 自适应：x86 上用 x86 Maven 编译，ARM 上用 ARM Maven 原生编译
# Java 字节码无架构差异，任何平台上编译的 JAR 都可部署到 ARM64 JRE
#
# Usage:
#   docker buildx build --platform linux/arm64 -f docker/arm64/server/Dockerfile
#     -t ontomind/server:latest-arm64 --load ontomind-server
# =============================================================

# ---- Stage 1: Maven 编译（自适应 BUILDPLATFORM：x86 上 x86 原生、ARM 上 ARM 原生） ----
# Java 字节码无架构差异，编译 JAR 与目标平台无关
FROM --platform=$BUILDPLATFORM maven:3.9-eclipse-temurin-17-alpine AS builder

WORKDIR /build

# Alpine 镜像加速 + gcompat
RUN sed -i 's|dl-cdn.alpinelinux.org|mirrors.aliyun.com|g' /etc/apk/repositories && \
    apk add --no-cache gcompat

# 配置 Maven 镜像
RUN sed -i '/<mirrors>/a\
    <mirror>\
        <id>aliyunmaven</id>\
        <mirrorOf>central</mirrorOf>\
        <name>Aliyun Maven Mirror</name>\
        <url>https://maven.aliyun.com/repository/public</url>\
    </mirror>' /usr/share/maven/conf/settings.xml && \
    sed -i '/<\/profiles>/i\
    <profile>\
        <id>no-update</id>\
        <activation><activeByDefault>true</activeByDefault></activation>\
        <repositories>\
            <repository>\
                <id>central</id>\
                <url>https://repo.maven.apache.org/maven2</url>\
                <releases><updatePolicy>never</updatePolicy></releases>\
                <snapshots><enabled>false</enabled></snapshots>\
            </repository>\
        </repositories>\
    </profile>' /usr/share/maven/conf/settings.xml

# 预下载依赖 + 编译
# --mount=type=cache 持久化 ~/.m2 到 Docker BuildKit 缓存，跳过重复下载（~3-8min 节省）

# 华为 GaussDB JDBC 驱动（不在 Maven Central，jar 已随仓库入库 lib/gaussdbjdbc.jar）。
# install-file 与 go-offline 同处一个 RUN：独立 RUN 层被 Docker 层缓存命中时不会重放对
# 共享 cache mount 的写入（builder prune/清盘后 jar 缺失），resolve 会报 missing artifact。
COPY lib/gaussdbjdbc.jar /tmp/gaussdbjdbc.jar

COPY pom.xml .
RUN --mount=type=cache,target=/root/.m2 \
    find /root/.m2 \( -name "*.jar" -empty -o -name "*.pom" -empty -o -name "*.lastUpdated" \) -delete 2>/dev/null || true; \
    mvn install:install-file \
        -Dfile=/tmp/gaussdbjdbc.jar -DgeneratePom=true \
        -DgroupId=com.huawei.gaussdb -DartifactId=gaussdbjdbc -Dversion=5.0.0-htrunk4.csi.gaussdb_kernel.opengaussjdbc.r19 -Dpackaging=jar -B -nsu; \
    mvn dependency:go-offline -B -U -Dmaven.wagon.http.retryHandler.count=3 \
      || { find /root/.m2 \( -name "*.jar" -empty -o -name "*.pom" -empty -o -name "*.lastUpdated" \) -delete 2>/dev/null || true; \
           mvn dependency:go-offline -B -U; }

COPY src ./src
# install-file 必须与 mvn package 同处一个 RUN：独立 RUN 层被 Docker 层缓存命中时不会
# 重放对共享 cache mount 的写入（builder prune/清盘后 jar 缺失），package 会报 missing artifact。
# 此处每次 package 前必重新 install-file（幂等覆盖），不依赖上方 go-offline 层的 cache 持久化。
RUN --mount=type=cache,target=/root/.m2 \
    find /root/.m2 \( -name "*.jar" -empty -o -name "*.pom" -empty \) -delete 2>/dev/null || true; \
    mvn install:install-file \
        -Dfile=/tmp/gaussdbjdbc.jar -DgeneratePom=true \
        -DgroupId=com.huawei.gaussdb -DartifactId=gaussdbjdbc -Dversion=5.0.0-htrunk4.csi.gaussdb_kernel.opengaussjdbc.r19 -Dpackaging=jar -B -nsu && \
    mvn package -DskipTests -Dmaven.test.skip=true -Dfile.encoding=UTF-8 -B -nsu -T 1C

# ---- Stage 2: ARM64 JRE 运行时 ----
# 使用 ubuntu:24.04 替代 eclipse-temurin（后者 ARM 版拉不下来时可用）
FROM ubuntu:24.04

LABEL maintainer="OntoMind Team"
LABEL description="OntoMind Platform - Java Backend (ARM64)"
LABEL version="1.0.0"

RUN sed -i 's|archive.ubuntu.com|mirrors.aliyun.com|g' /etc/apt/sources.list.d/ubuntu.sources && \
    apt-get update && apt-get install -y --no-install-recommends \
    curl unzip tzdata ca-certificates openjdk-21-jre-headless postgresql-client redis-tools python3 python3-pip \
    build-essential unixodbc-dev python3-dev \
    && ln -sf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime \
    && echo "Asia/Shanghai" > /etc/timezone \
    && rm -rf /var/lib/apt/lists/*

# SDM-RDFizer（Step3 备用实例生成引擎，Python）。rdfizer 模块加载时硬 import pyodbc/psycopg2/mysql.connector；
# 若 pyodbc/psycopg2 无 aarch64 manylinux 轮子则需源码编译，上面已补 build-essential/unixodbc-dev/python3-dev。
# 依赖可本地暂存（类比 rmlmapper/rmlmapper.jar），免每次从 PyPI 下载：
#   bash ontomind-server/stage-rdfizer-wheels.sh   # 双平台离线下载到 rdfizer-wheels/
# 安装策略：先 --no-index 纯离线命中本地 wheel（零网络、快）；失败再回退 index 下载。
# 注意：--find-links 与 --index-url 同给时 pip 仍以 index 为主下载（本地 wheel 被忽略），
#       故离线路径必须 --no-index 禁用 index。目录为空(.gitkeep)时等价于纯在线安装。
# 安装失败不阻断构建（离线时），运行时选 SDM-RDFizer 会得到明确报错，RMLMapper 不受影响。
# --break-system-packages 规避 Ubuntu 24.04 PEP 668 外部环境限制。
# ⚠️  SIZE: wheel 目录用 bind mount 挂载而非 COPY 进层——wheel 目录含 amd64+arm64 双份
# （numpy/pandas/psycopg2 等各有 x86_64 与 aarch64 两套），只有目标平台那份会被装上；
# COPY 会让 ~70MB 双平台 wheel 永久残留为镜像层（后续 rm 只加白名单，层数据不回收）。
# from=rdfizer-wheels 是命名上下文，由 build.sh 的 --build-context rdfizer-wheels=ontomind-server/rdfizer-wheels 提供。
RUN --mount=type=bind,from=rdfizer-wheels,target=/tmp/rdfizer-wheels-stage,readonly \
    python3 -m pip install --break-system-packages --no-cache-dir \
        --no-index --find-links=/tmp/rdfizer-wheels-stage/ rdfizer \
    || python3 -m pip install --break-system-packages --no-cache-dir --retries 10 --timeout 120 \
        --index-url https://mirrors.aliyun.com/pypi/simple/ --trusted-host mirrors.aliyun.com rdfizer \
    || python3 -m pip install --break-system-packages --no-cache-dir --retries 10 --timeout 120 \
        --index-url https://mirrors.aliyun.com/pypi/simple/ --trusted-host mirrors.aliyun.com rdfizer \
    || echo "WARN: rdfizer 安装失败，SDM-RDFizer 引擎不可用（RMLMapper 不受影响）"; \
    python3 -c "import rdfizer, pyodbc, psycopg2, pandas; print('SDM-RDFizer installed OK')" \
        || echo "WARN: rdfizer import 校验失败，SDM-RDFizer 引擎不可用（RMLMapper 不受影响）"

RUN groupadd -r ontomind && useradd -r -g ontomind -m -d /home/ontomind ontomind

WORKDIR /app
COPY --from=builder /build/target/*.jar app.jar

# 解包 fat jar 为目录布局：消除 Spring Boot LaunchedClassLoader 从嵌套 zip 逐个读类的开销，
# 让类以普通文件加载（OS 页缓存友好），显著缩短启动期类加载时间。
RUN cd /app && unzip -q app.jar -d exploded && rm app.jar

# RMLMapper JAR（Java 流水线引擎执行 RML 映射实例生成所需）
# 优先使用命名上下文 rmlmapper 中本地暂存的 rmlmapper.jar（免下载、可离线构建），
# 否则从 GitHub Release 下载预编译 uberjar（~191MB）。
# 命名上下文由 docker/arm64/build.sh 的 --build-context rmlmapper=ontomind-server/rmlmapper 提供
# （与 x86 compose additional_contexts 同义；ontomind-server/.dockerignore 已把 rmlmapper/ 移出主上下文）。
# 本地暂存方式：
#   cp ontomind-agent/lib/build-cache/rmlmapper.jar ontomind-server/rmlmapper/rmlmapper.jar
ARG RMLMAPPER_VERSION=8.1.0
ARG RMLMAPPER_BUILD=r380
COPY --from=rmlmapper . /tmp/rmlmapper-stage/
RUN mkdir -p /opt/rmlmapper && \
    if [ -s /tmp/rmlmapper-stage/rmlmapper.jar ]; then \
        echo "==> Using locally staged RMLMapper JAR" && \
        cp /tmp/rmlmapper-stage/rmlmapper.jar /opt/rmlmapper/rmlmapper.jar; \
    else \
        echo "==> Downloading RMLMapper JAR from GitHub Release" && \
        curl -L --fail --retry 3 --retry-delay 10 -o /opt/rmlmapper/rmlmapper.jar \
          "https://github.com/RMLio/rmlmapper-java/releases/download/v${RMLMAPPER_VERSION}/rmlmapper-${RMLMAPPER_VERSION}-${RMLMAPPER_BUILD}-all.jar"; \
    fi && \
    rm -rf /tmp/rmlmapper-stage && \
    chmod 644 /opt/rmlmapper/rmlmapper.jar && \
    chown -R ontomind:ontomind /opt/rmlmapper && \
    echo "RMLMapper JAR size: $(stat -c%s /opt/rmlmapper/rmlmapper.jar) bytes" && \
    unzip -t /opt/rmlmapper/rmlmapper.jar > /dev/null 2>&1 && \
    echo "RMLMapper JAR integrity verified"

RUN mkdir -p /app/logs /app/tmp /app/tdb2 /app/storage /app/pipeline-instance && \
    chown -R ontomind:ontomind /app

COPY docker-entrypoint.sh /app/docker-entrypoint.sh
RUN chmod +x /app/docker-entrypoint.sh && test -s /app/docker-entrypoint.sh

ENV JAVA_OPTS="-Xms256m -XX:MaxRAMPercentage=25 -XX:+UseG1GC -XX:MaxMetaspaceSize=256m -XX:MaxDirectMemorySize=1g -Dio.netty.noPreferDirect=true -Dio.netty.allocator.type=unpooled -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/app/logs/"
ENV TZ=Asia/Shanghai
# ⚠️ 必须显式声明 UTF-8 locale：ubuntu:24.04 基础镜像不带 LANG（与 x86 的 eclipse-temurin-alpine 不同），
# 不设时 JVM 的 native.encoding / sun.jnu.encoding 退化为 ANSI_X3.4-1968(ASCII)，ProcessBuilder 传参/文件名中的
# 中文会被逐字替换成 '?'（曾导致中文命名图 URI 传给 tdbloader 时变成 ???，数据写进错误图）。
# Ubuntu 24.04 glibc 内置 C.UTF-8（locale -a 可见 C.utf8），无需安装 locales 包。
ENV LANG=C.UTF-8 \
    LC_ALL=C.UTF-8

HEALTHCHECK --interval=30s --timeout=10s --retries=10 --start-period=300s \
    CMD curl -f http://localhost:17387/actuator/health || exit 1

EXPOSE 17387

ENTRYPOINT ["/app/docker-entrypoint.sh"]
