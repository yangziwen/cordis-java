# cordis-java 的 CDP-only 运行镜像（不带 node / Playwright driver-bundle）：
# 浏览器能力只走纯 CDP 引擎，按「是否内置 Chrome」拆成两个 target：
#
#   cdp-bundled（默认 target，放最后）— 内置官方 Chrome stable，开箱即用
#     docker build -t cordis-java:cdp-bundled .
#     # 内网 Maven 镜像可加：--build-arg MAVEN_MIRROR_URL=https://maven.example.com/repository/public
#
#   cdp-remote — 不装 Chrome，只做 CDP 客户端，连外部/远程浏览器
#     docker build --target cdp-remote -t cordis-java:cdp-remote .
#
# 两者都带 --enable-cdp（纯 CDP 引擎）；区别只在浏览器是内置还是外连。
#
# ---------- cdp-bundled 运行示例（默认参数已内置） ----------
#   docker run --rm -p 8787:8787 \
#     -e CORDIS_JAVA_APP_ID=<api-key> \
#     -e CORDIS_JAVA_BASE_URL=https://api.openai.com/v1 \
#     -v "$PWD/agent-ws:/data" cordis-java:cdp-bundled
#
#   上面是安全默认（--enable-cdp 但没有 --allow-host → 所有导航都被拒）。
#   要放行主机/出网，在镜像名后完整追加参数（会覆盖默认 CMD）：
#   docker run --rm -p 8787:8787 -e CORDIS_JAVA_APP_ID=... -e CORDIS_JAVA_BASE_URL=... \
#     -v "$PWD/agent-ws:/data" cordis-java:cdp-bundled \
#       server --port 8787 --root /data --bind 0.0.0.0 \
#       --enable-cdp --allow-host '*.example.com' --enable-http
#
# ---------- cdp-remote 运行示例（外置浏览器） ----------
#   先把 Chrome 跑起来（宿主机或另一个容器；跨容器需绑定 0.0.0.0）：
#   docker run --rm --name browser --network cordis \
#     --shm-size=1g cordis-browser \
#       --remote-debugging-address=0.0.0.0 --remote-debugging-port=9222 \
#       --no-sandbox --disable-dev-shm-usage about:blank
#
#   docker run --rm -p 8787:8787 --network cordis \
#     -e CORDIS_JAVA_APP_ID=<api-key> -e CORDIS_JAVA_BASE_URL=https://api.openai.com/v1 \
#     -e CORDIS_JAVA_CDP_REMOTE=http://browser:9222 \
#     -v "$PWD/agent-ws:/data" cordis-java:cdp-remote
#
#   CORDIS_JAVA_CDP_REMOTE 只影响「不给参数」时的默认启动参数（默认 http://browser:9222）；
#   如果自己传完整参数，要自己带上 --cdp-remote <url>。
#
# 说明：
#   - cdp-bundled 里服务启动时自动探测到 /usr/bin/google-chrome，不需要 --cdp-chrome；
#     --headless=new / --no-sandbox / --disable-dev-shm-usage 由 CdpBrowserService 自己加。
#   - 工作区默认挂 /data；进程以非 root（uid 10001 cordis）运行，宿主机目录需要该 uid 可写，
#     或者加 -u "$(id -u):$(id -g)" 以宿主机当前用户运行。
#   - 截图里的中文要字体（只在浏览器侧生效）：cdp-bundled 把 fonts-liberation 换成
#     fonts-noto-cjk（+~100MB）；cdp-remote 不含字体。
#   - CDP 端口等于浏览器完全控制权，只应放在内部网络 / localhost，不要映射到宿主机公网。
#   - 控制台与 HTTP 接口没有鉴权，--bind 0.0.0.0 只适合在本机或可信内网做端口映射。
#   - 改了 --port 记得同步 HEALTHCHECK 里的端口。
#   - 预期体积：cdp-bundled 未压缩约 850MB / 压缩后约 280–310MB；
#     cdp-remote 未压缩约 320MB / 压缩后约 110–130MB（估算，未实测）。

# ---------- 1) 构建 fat jar ----------
FROM maven:3.9-eclipse-temurin-8 AS build
WORKDIR /build

# 可选的内部 Maven 镜像：留空则用 Maven Central
ARG MAVEN_MIRROR_URL=""
RUN if [ -n "$MAVEN_MIRROR_URL" ]; then \
      mkdir -p /root/.m2 && \
      printf '<settings><mirrors><mirror><id>mirror</id><mirrorOf>*</mirrorOf><url>%s</url></mirror></mirrors></settings>' \
        "$MAVEN_MIRROR_URL" > /root/.m2/settings.xml; \
    fi

# 先只拷 pom 预热依赖缓存，再拷源码：改代码不会让依赖层失效
COPY pom.xml .
RUN mvn -B -q dependency:go-offline
COPY src ./src
RUN mvn -B -q -DskipTests package \
 && ls -lh target/cordis-java.jar

# ---------- 2) 公共运行时（两个 target 共用） ----------
FROM eclipse-temurin:8-jre-jammy AS runtime-base

# 健康检查用 curl；--allow-exec python3 需要 python3；不引入 node / Playwright
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl python3 \
 && rm -rf /var/lib/apt/lists/*

# 非 root 运行；/data 是工作区（--root /data），/opt/cordis 放 jar
RUN useradd --create-home --shell /usr/sbin/nologin --uid 10001 cordis \
 && mkdir -p /data /opt/cordis \
 && chown -R cordis:cordis /data /opt/cordis

COPY --from=build /build/target/cordis-java.jar /opt/cordis/cordis-java.jar
RUN chown cordis:cordis /opt/cordis/cordis-java.jar

USER cordis
WORKDIR /data
ENV HOME=/home/cordis \
    JAVA_OPTS="-XX:+UseContainerSupport -XX:MaxRAMPercentage=75.0"

EXPOSE 8787
VOLUME ["/data"]

HEALTHCHECK --interval=30s --timeout=3s --start-period=20s --retries=3 \
  CMD curl -fsS http://127.0.0.1:8787/health >/dev/null || exit 1

# ---------- 3) 无浏览器版：连外部浏览器 ----------
FROM runtime-base AS cdp-remote

# 只影响「不给参数」时的默认启动参数；给了参数就原样转发给 Launcher（此时要自己带 --cdp-remote）
ENV CORDIS_JAVA_CDP_REMOTE=http://browser:9222

ENTRYPOINT ["sh", "-c", "set -e; \
  if [ \"$#\" -eq 0 ]; then \
    set -- server --port 8787 --root /data --bind 0.0.0.0 \
      --enable-cdp --cdp-remote \"${CORDIS_JAVA_CDP_REMOTE:-http://browser:9222}\" \
      --allow-host '*' --enable-http \
      --model deepseek-flash --exec-approve \
      --allow-exec python3 --allow-write; \
  fi; \
  exec java $JAVA_OPTS -jar /opt/cordis/cordis-java.jar \"$@\"", "--"]

# ---------- 4) 内置浏览器版（放最后 = 默认 target，行为与原 :cdp 一致） ----------
FROM runtime-base AS cdp-bundled

# 装官方 Chrome stable（deb 依赖由 apt 自动补齐）；不引入 node / Playwright
ARG CHROME_DEB_URL=https://dl.google.com/linux/direct/google-chrome-stable_current_amd64.deb
RUN apt-get update \
 && apt-get install -y --no-install-recommends fonts-liberation \
 && curl -fsSL -o /tmp/google-chrome.deb "$CHROME_DEB_URL" \
 && apt-get install -y --no-install-recommends /tmp/google-chrome.deb \
 && rm -f /tmp/google-chrome.deb \
 && rm -rf /var/lib/apt/lists/* \
 && google-chrome --version

ENTRYPOINT ["sh", "-c", "set -e; \
  if [ \"$#\" -eq 0 ]; then \
    set -- server --port 8787 --root /data --bind 0.0.0.0 \
      --enable-cdp --allow-host '*' --enable-http \
      --model deepseek-flash --exec-approve \
      --allow-exec python3 --allow-write; \
  fi; \
  exec java $JAVA_OPTS -jar /opt/cordis/cordis-java.jar \"$@\"", "--"]
