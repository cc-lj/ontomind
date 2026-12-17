# =============================================================
# OntoMind Server - Java Backend Dockerfile
# Multi-stage build: Maven compile -> JRE runtime
# Target: Linux x86_64 + Ubuntu 24.04
# =============================================================

# ---- Stage 1: Maven Build ----
# ontomind/maven-deps:latest 预缓存全部 Maven 依赖到 /root/.m2
# pom.xml 不变时仅需编译（节省 3-8 分钟依赖下载时间）
# pom.xml 变更时 Maven 仅下载新增依赖
FROM ontomind/maven-deps:latest AS builder

WORKDIR /build

# Re-copy pom.xml to pickup changes（pom.xml 未变则与 deps 镜像一致，无额外下载）
COPY pom.xml .

# Copy source and build
# 依赖已预置在 /root/.m2（maven-deps 镜像用 go-offline+resolve+generate-sources 抓全闭包）→ 此处完全离线编译，零下载
# -o: 离线模式，禁止联网补依赖；缺依赖立即报错（暴露 maven-deps 缓存缺口，而非 1kB/s 慢慢磨）
# -Dmaven.repo.local=/root/.m2：maven-deps 用 -Dmaven.repo.local=/root/.m2-cache 下载后 cp 回 /root/.m2，
#   即 /root/.m2 就是仓库根（依赖在 /root/.m2/org/... 而非默认 /root/.m2/repository/org/...），必须显式指定，
#   否则 mvn 去空的默认 /root/.m2/repository 找，离线编译直接报缺 parent POM。
# -T 1C: 并行编译（1 线程/CPU 核心）
# -nsu: 不检查 SNAPSHOT 更新（避免网络开销）
COPY src ./src
# --mount=type=cache,target=/build/target：持久化 target/（target/classes + maven-status），
# 让 Maven 增量编译生效——只重编改动的 .java，而非每次全量 clean compile（400+ 文件）。
# ⚠️ maven-resources-plugin 只把 src/main/resources 拷进 target/classes、不删除已从 src 改名/删除的
#   旧资源；target/ 跨构建持久化会让旧文件残留。故 package 前先 rm 掉 db/migration（唯一会硬失败的
#   资源：残留撞号迁移会让 Flyway 启动报 "Found more than one migration with version N"）。
#   ⚠️ 不能用 mvn clean：clean 会去删 /build/target 这个 cache mount 挂载点本身，报 "Resource busy"。
# 在 builder（一次性）阶段解包 fat jar：最终镜像只 COPY 解包后的目录，
# 避免 jar + exploded 两份 ~200MB 同时留在最终镜像层里。
# ⚠️ 必须与 mvn package 在同一条 RUN 内完成：target/ 是 cache mount，其内容只写回缓存卷、
#   不会进入镜像层；拆成单独 RUN 时该层里 target/ 是空的，unzip target/*.jar 落空报
#   "can't open"。exploded/ 落在 /build（cache mount 之外）→ 会进镜像层，供最终镜像 COPY。
RUN --mount=type=cache,target=/build/target \
    rm -rf target/classes/db/migration && \
    mvn package -o -Dmaven.repo.local=/root/.m2 -DskipTests -Dmaven.test.skip=true -Dfile.encoding=UTF-8 -B -nsu -T 1C && \
    unzip -q target/*.jar -d exploded

# RMLMapper JAR（Java 流水线引擎执行 RML 映射实例生成所需）
# 优先使用命名上下文 rmlmapper（本地暂存，免下载、可离线构建），否则从 GitHub Release 下载 ~191MB。
# 命名上下文由 compose additional_contexts 提供；本地暂存方式：
#   cp ontomind-agent/lib/build-cache/rmlmapper.jar ontomind-server/rmlmapper/rmlmapper.jar
# 放在 builder（一次性）阶段处理，最终镜像只 COPY 一份，消除 /tmp 暂存层的重复拷贝。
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
    echo "RMLMapper JAR size: $(stat -c%s /opt/rmlmapper/rmlmapper.jar) bytes" && \
    unzip -t /opt/rmlmapper/rmlmapper.jar > /dev/null 2>&1 && \
    echo "RMLMapper JAR integrity verified"

# ---- Stage 2: JRE Runtime ----
# 注意：RMLMapper 8.x 需 Java 21（class version 65），故运行时 JRE 用 21；
# 构建阶段仍用 17（应用 target 为 Java 17，17 字节码在 21 JRE 上完全兼容）
FROM eclipse-temurin:21-jre-alpine

LABEL maintainer="OntoMind Team"
LABEL description="OntoMind Platform - Java Backend"
LABEL version="1.0.0"

# Install required packages including su-exec for privilege dropping
# postgresql-client: provides pg_dump and psql for database backup/restore
# redis: provides redis-cli for Redis backup
# docker-cli: provides docker client for online restore (stop/start containers via mounted docker.sock)
# Replace Alpine repos with Aliyun mirror for build reliability in China
# unixodbc：pyodbc 二进制 wheel 动态链接 libodbc.so.2，缺了会 import pyodbc 报 "Error loading shared library libodbc.so.2"
RUN sed -i 's|dl-cdn.alpinelinux.org|mirrors.aliyun.com|g' /etc/apk/repositories && \
    apk add --no-cache curl unzip tzdata su-exec postgresql-client redis docker-cli python3 py3-pip unixodbc fontconfig ttf-dejavu && \
    cp /usr/share/zoneinfo/Asia/Shanghai /etc/localtime && \
    echo "Asia/Shanghai" > /etc/timezone
# ⚠️ 切勿再 `apk del tzdata`：删掉后 /usr/share/zoneinfo/Asia/Shanghai 不存在，
# ENV TZ=Asia/Shanghai 对非 Java 进程（docker-cli、date 等）解析失败回退 UTC，
# 导致 docker logs --since/--until 的裸时间戳被当 UTC 解释，产生 8 小时偏移（拉日志取错时间窗）。

# SDM-RDFizer（Step3 备用实例生成引擎，Python）。rdfizer 模块加载时硬 import pyodbc/psycopg2/mysql.connector/pandas（见其 semantify.py）。
# 本镜像基于 Alpine 的 Python 3.14，pip 受 PEP 668「externally managed」限制 → 必须加 --break-system-packages。
# 依赖（含 pyodbc 5.3.0）现均有 musllinux cp314 轮子，无需源码编译。
# 依赖可本地暂存（类比 rmlmapper/rmlmapper.jar），免每次从 PyPI 下载：
#   bash ontomind-server/stage-rdfizer-wheels.sh   # 双平台离线下载到 rdfizer-wheels/
# 安装策略：先 --no-index 纯离线命中本地 wheel（零网络、快）；失败再回退 index 下载。
# 注意：--find-links 与 --index-url 同给时 pip 仍以 index 为主下载（本地 wheel 被忽略），
#       故离线路径必须 --no-index 禁用 index。安装失败不阻断构建，运行时选 SDM-RDFizer 会得到明确报错。
# 阿里云镜像偶发断流，加 --retries/--timeout 并回退清华镜像兜底。
# ⚠️  SIZE: wheel 目录用 bind mount 挂载而非 COPY 进层——wheel 目录含 amd64+arm64 双份
# （numpy/pandas/psycopg2 等各有 cp314 x86_64 与 cp312 aarch64 两套），只有目标平台那份会被装上；
# COPY 会让 ~70MB 双平台 wheel 永久残留为镜像层（后续 rm 只加白名单，层数据不回收）。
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

# Create non-root user
RUN addgroup -S ontomind && adduser -S ontomind -G ontomind

WORKDIR /app

# 解包后的应用目录（builder 阶段已解包，此处只 COPY 一份）
# 解包 fat jar 消除 Spring Boot LaunchedClassLoader 从嵌套 zip 逐个读类的开销，
# 让类以普通文件加载（OS 页缓存友好），显著缩短启动期类加载时间（实测 ~45s 段）。
# --chown 在 COPY 时直接设定属主，避免事后 chown -R /app 重新拷贝 ~200MB 类文件的额外层。
COPY --from=builder --chown=ontomind:ontomind /build/exploded/ /app/exploded/

# RMLMapper JAR（builder 阶段已完成本地暂存/下载，此处只 COPY 一份 ~191MB 文件）
COPY --from=builder --chown=ontomind:ontomind /opt/rmlmapper/rmlmapper.jar /opt/rmlmapper/rmlmapper.jar

# Create directories for logs, temp, and Fuseki TDB2 storage
# 构建时目录为空，chown 代价可忽略；卷挂载的属主由 docker-entrypoint.sh 在启动时修正
RUN mkdir -p /app/logs /app/tmp /app/tdb2 /app/storage /app/pipeline-instance && \
    chown -R ontomind:ontomind /app/logs /app/tmp /app/tdb2 /app/storage /app/pipeline-instance

# Copy entrypoint script
COPY docker-entrypoint.sh /app/docker-entrypoint.sh
RUN chmod +x /app/docker-entrypoint.sh && test -s /app/docker-entrypoint.sh

# JVM Parameters
ENV JAVA_OPTS="-Xms512m -XX:MaxRAMPercentage=25 -XX:+UseG1GC -XX:MaxMetaspaceSize=256m -XX:MaxDirectMemorySize=1g -Dio.netty.noPreferDirect=true -Dio.netty.allocator.type=unpooled"
ENV TZ=Asia/Shanghai
# ⚠️ 必须显式声明 UTF-8 locale：不设时 JVM 的 native.encoding / sun.jnu.encoding 为 ANSI_X3.4-1968(ASCII)，
# 中文在 JVM 内部（String/DB/日志）正常，但跨越 native 边界时会被逐字替换成 '?'——ProcessBuilder 传参/环境变量、
# 非 ASCII 文件路径都会损坏（如把中文命名图 URI 传子进程时变成 ???，数据写进错误图后按原 URI 查询永远为空）。
ENV LANG=C.UTF-8 \
    LC_ALL=C.UTF-8

# Health Check
HEALTHCHECK --interval=30s --timeout=10s --retries=10 --start-period=300s \
    CMD curl -f http://localhost:17387/actuator/health || exit 1

EXPOSE 17387

ENTRYPOINT ["/app/docker-entrypoint.sh"]
