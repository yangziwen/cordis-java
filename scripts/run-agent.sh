#!/usr/bin/env bash
#
# cordis-java 的启动包装：把「浏览器依赖」和「主类」这些易错细节收在一处。
#
# fat jar 里没有 Playwright 驱动需要的 node，直接 `java -jar ... --enable-browser`
# 只会报 Failed to create driver。本脚本按以下顺序找一个可用的 node：
#   1. 环境变量 PLAYWRIGHT_NODEJS_PATH（已显式指定就用它）；
#   2. <脚本目录>/lib/node（install-browser-deps.sh 提取出来的那个）；
#   3. 系统 node（PATH、Homebrew、nvm，要求 >= 18）；
#   4. <脚本目录>/lib/driver-bundle-*.jar（退化成 classpath 方式，能跑但每次解压 218MB）；
# 都找不到就报错并提示先跑 install-browser-deps.sh。
#
# 用法（放在 fat jar 旁边即可，也可用 CORDIS_JAR 指到别处）：
#   ./run-agent.sh server --port 8787 --root ~/agent-ws --allow-host '*' --enable-browser
#   ./run-agent.sh cli
#   JAVA_OPTS="-Xmx1g" ./run-agent.sh server --enable-browser
#
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
JAR=${CORDIS_JAR:-$HERE/cordis-java.jar}
MIN_NODE_MAJOR=18

note()
{
    printf '[run-agent] %s\n' "$*" >&2
}

fail()
{
    printf '[run-agent] %s\n' "$*" >&2
    exit 1
}

[ -f "$JAR" ] || fail "找不到 $JAR。先执行 mvn package -DskipTests，或用 CORDIS_JAR 指定路径"

node_major()
{
    "$1" -v 2>/dev/null | sed 's/^v//' | cut -d. -f1
}

usable_node()
{
    [ -n "${1:-}" ] && [ -x "$1" ] || return 1
    local major
    major=$(node_major "$1")
    [ -n "$major" ] && [ "$major" -ge "$MIN_NODE_MAJOR" ]
}

pick_node()
{
    local candidate
    for candidate in "${PLAYWRIGHT_NODEJS_PATH:-}" \
                     "$HERE/lib/node" \
                     "$(command -v node 2>/dev/null || true)" \
                     /opt/homebrew/bin/node \
                     /usr/local/bin/node \
                     ${NVM_DIR:-$HOME/.nvm}/versions/node/*/bin/node
    do
        if usable_node "$candidate"
        then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    return 1
}

if NODE=$(pick_node)
then
    export PLAYWRIGHT_NODEJS_PATH="$NODE"
    if [ -n "${CORDIS_VERBOSE:-}" ]
    then
        note "node: $NODE（$(node_major "$NODE").x）"
    fi
    exec java ${JAVA_OPTS:-} -jar "$JAR" "$@"
fi

# 退路：lib 里放了整个 driver-bundle，用 classpath 方式让 Playwright 自己解压
BUNDLE=$(ls "$HERE"/lib/driver-bundle-*.jar 2>/dev/null | head -1 || true)
if [ -n "$BUNDLE" ]
then
    note "没有可用的 node，改用 classpath 方式（$(basename "$BUNDLE")，每次启动解压约 218MB，慢 9s 左右）"
    exec java ${JAVA_OPTS:-} -cp "$JAR:$BUNDLE" cordis.app.Launcher "$@"
fi

fail "没有找到 Playwright 驱动需要的 node（>= $MIN_NODE_MAJOR）。先执行 scripts/install-browser-deps.sh --dist \"$HERE\" 安装"
