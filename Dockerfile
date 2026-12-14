# cordis-java 的 CDP-only 运行镜像：
#   JRE 8（eclipse-temurin 8-jre-jammy）+ 系统 Chrome + 一个 fat jar
# 不带 node、不带 Playwright driver-bundle、不带浏览器二进制下载脚本——
# 浏览器能力只走 --enable-cdp（纯 CDP 引擎，直连 Chrome DevTools Protocol）。
#
# 构建：
#   docker build -t cordis-java:cdp .
#   # 内网 Maven 镜像可加：--build-arg MAVEN_MIRROR_URL=https://maven.example.com/repository/public
#
# 运行（默认参数已内置，直接起）：
#   docker run --rm -p 8787:8787 \
#     -e CORDIS_JAVA_APP_ID=<api-key> \
#     -e CORDIS_JAVA_BASE_URL=https://api.openai.com/v1 \
#     -v "$PWD/agent-ws:/data" \
#     cordis-java:cdp
#
#   上面是安全默认（--enable-cdp 但没有 --allow-host → 所有导航都被拒）。
#   要放行主机/出网，在镜像名后完整追加参数（会覆盖默认 CMD）：
#   docker run --rm -p 8787:8787 -e CORDIS_JAVA_APP_ID=... -e CORDIS_JAVA_BASE_URL=... \
#     -v "$PWD/agent-ws:/data" cordis-java:cdp \
#       server --port 8787 --root /data --bind 0.0.0.0 \
#       --enable-cdp --allow-host '*.example.com' --enable-http
#
# 说明：
#   - 镜像里只有 Chrome（stable deb），服务启动时自动探测到 /usr/bin/google-chrome，
#     不需要 --cdp-chrome；--headless=new / --no-sandbox / --disable-dev-shm-usage
#     这些容器内必需参数由 CdpBrowserService 自己加。
#   - 工作区默认挂 /data；进程以非 root（uid 10001 cordis）运行，宿主机目录需要该 uid 可写，
#     或者加 -u "$(id -u):$(id -g)" 以宿主机当前用户运行。
#   - 截图里的中文要字体：把下面的 fonts-liberation 换成 fonts-noto-cjk（镜像大约 +100MB）。
#   - 控制台与 HTTP 接口没有鉴权，--bind 0.0.0.0 只适合在本机或可信内网做端口映射。
#   - 改了 --port 记得同步 HEALTHCHECK 里的端口。
#   - 预期体积（压缩后）约 280–310 MB：temurin 8-jre-jammy ~85 + Chrome deb ~145 + jar 14 + 系统依赖。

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

# ---------- 2) 运行镜像 ----------
FROM eclipse-temurin:8-jre-jammy

# 装官方 Chrome stable（deb 依赖由 apt 自动补齐）；不引入 node / Playwright
ARG CHROME_DEB_URL=https://dl.google.com/linux/direct/google-chrome-stable_current_amd64.deb
RUN apt-get update \
 && apt-get install -y --no-install-recommends ca-certificates curl fonts-liberation python3 \
 && curl -fsSL -o /tmp/google-chrome.deb "$CHROME_DEB_URL" \
 && apt-get install -y --no-install-recommends /tmp/google-chrome.deb \
 && rm -f /tmp/google-chrome.deb \
 && rm -rf /var/lib/apt/lists/* \
 && google-chrome --version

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

# 不给参数时走默认（服务端模式 + CDP 引擎 + 端口/工作区/监听地址）；
# 给了参数就原样转发给 Launcher（例：docker run img server ... 或 img --help）
ENTRYPOINT ["sh", "-c", "set -e; \
  if [ \"$#\" -eq 0 ]; then \
    set -- server --port 8787 --root /data --bind 0.0.0.0 \
      --enable-cdp --allow-host '*' --enable-http \
      --model deepseek-flash --exec-approve \
      --allow-exec python3 --allow-write; \
  fi; \
  exec java $JAVA_OPTS -jar /opt/cordis/cordis-java.jar \"$@\"", "--"]
