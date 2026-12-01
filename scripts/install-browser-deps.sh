#!/usr/bin/env bash
#
# 让 cordis-java 的 fat jar 用上无头浏览器：补上 Playwright 驱动所需的 node。
#
# 背景：fat jar 里只有驱动脚本 driver/package/cli.js（来自 3.2MB 的
# driver-1.65.1.jar），没有 node 可执行文件——218MB 的 driver-bundle 在打包时
# 被排除。Playwright 的启动方式是「用 node 跑 cli.js」，缺 node 时只会报
# Failed to create driver，与机器上装没装 Playwright 无关。
#
# 本脚本只补这一步，并按最小代价二选一：
#   - 机器上已有 node（>= 18）：直接复用，零下载；
#   - 没有 node：从 driver-bundle 里只取出当前平台的那一个 node 可执行文件，
#     落到 <dist>/lib/node，下载的 jar 用完即删（下载 218MB 到临时目录，
#     留下的 node 在 macOS arm64 上约 141MB）。
#
# 浏览器本体不下载：cordis 默认 channel=chrome，用系统装的 Chrome。
#
# 用法：
#   scripts/install-browser-deps.sh                   # 装到脚本所在目录
#   scripts/install-browser-deps.sh --dist ~/cordis   # 指定 fat jar 所在目录
#   scripts/install-browser-deps.sh --force-node      # 忽略系统 node，强制取 bundle 里的
#   MAVEN_REPO=https://maven.example.com/maven2 scripts/install-browser-deps.sh   # 换镜像
#
# 装完用 run-agent.sh 启动（它在运行时自己找 node，路径不写死），例如：
#   ./run-agent.sh server --port 8787 --root ~/agent-ws --allow-host '*' --enable-browser
#
set -euo pipefail

PLAYWRIGHT_VERSION=1.65.1
MIN_NODE_MAJOR=18
REPO=${MAVEN_REPO:-https://repo1.maven.org/maven2}
BUNDLE_URL="$REPO/com/microsoft/playwright/driver-bundle/$PLAYWRIGHT_VERSION/driver-bundle-$PLAYWRIGHT_VERSION.jar"
JAR_NAME=cordis-java.jar

DIST=$(cd "$(dirname "$0")" && pwd)
FORCE_BUNDLE_NODE=0

while [ $# -gt 0 ]
do
    case "$1" in
        --dist)
            [ $# -ge 2 ] || { echo "--dist 需要一个目录参数" >&2; exit 2; }
            DIST=$(cd "$2" && pwd)
            shift 2
            ;;
        --force-node)
            FORCE_BUNDLE_NODE=1
            shift
            ;;
        -h|--help)
            sed -n '2,30p' "$0" | sed 's/^# \{0,1\}//'
            exit 0
            ;;
        *)
            echo "未知参数: $1（--help 看用法）" >&2
            exit 2
            ;;
    esac
done

note()
{
    printf '  %s\n' "$*"
}

fail()
{
    printf '\n[失败] %s\n' "$*" >&2
    exit 1
}

# 平台名必须与 driver-bundle 内的目录一致：mac-arm64 / mac / linux / linux-arm64
detect_platform()
{
    local os arch
    os=$(uname -s)
    arch=$(uname -m)
    case "$os" in
        Darwin)
            case "$arch" in
                arm64) echo mac-arm64 ;;
                *)     echo mac ;;
            esac
            ;;
        Linux)
            case "$arch" in
                aarch64|arm64) echo linux-arm64 ;;
                *)             echo linux ;;
            esac
            ;;
        *)
            fail "本脚本只覆盖 macOS / Linux。Windows 请直接把 driver-bundle jar 放到 lib 下走 classpath：
       java -cp \"cordis-java.jar;lib\\driver-bundle-$PLAYWRIGHT_VERSION.jar\" cordis.app.Launcher server ... --enable-browser"
            ;;
    esac
}

node_major()
{
    "$1" -v 2>/dev/null | sed 's/^v//' | cut -d. -f1
}

# 依次找：PATH、Homebrew、nvm；--force-node 时一律不认
find_system_node()
{
    [ "$FORCE_BUNDLE_NODE" = 1 ] && return 1
    local candidate major
    for candidate in "$(command -v node 2>/dev/null || true)" \
                     /opt/homebrew/bin/node \
                     /usr/local/bin/node \
                     ${NVM_DIR:-$HOME/.nvm}/versions/node/*/bin/node
    do
        [ -n "$candidate" ] || continue
        [ -x "$candidate" ] || continue
        major=$(node_major "$candidate")
        [ -n "$major" ] || continue
        if [ "$major" -ge "$MIN_NODE_MAJOR" ]
        then
            printf '%s\n' "$candidate"
            return 0
        fi
    done
    return 1
}

check_chrome()
{
    local found=0 candidate
    if [ "$(uname -s)" = Darwin ]
    then
        [ -d "/Applications/Google Chrome.app" ] && found=1
        [ -d "$HOME/Applications/Google Chrome.app" ] && found=1
    else
        for candidate in google-chrome google-chrome-stable chromium chromium-browser
        do
            command -v "$candidate" >/dev/null 2>&1 && found=1
        done
    fi
    if [ "$found" = 1 ]
    then
        note "浏览器：已检测到系统 Chrome（走 cordis 默认的 channel=chrome，不下载 Chromium）"
    else
        note "浏览器：未检测到 Chrome。装一个 Chrome 即可；不想装就把 --browser-channel 传空串，"
        note "        改用它自己下载 chromium（约 300MB，首次启动需要联网）"
    fi
}

PLATFORM=$(detect_platform)
NODE_BIN=""

echo "安装浏览器依赖（Playwright $PLAYWRIGHT_VERSION / 平台 $PLATFORM）"
note "目标目录：$DIST"
check_chrome

if NODE_BIN=$(find_system_node)
then
    note "node：复用系统已有的 $NODE_BIN（$(node_major "$NODE_BIN").x，未产生任何下载）"
else
    note "node：系统里没有可用的 node（>= $MIN_NODE_MAJOR），改为从 driver-bundle 提取"
    TMP=$(mktemp -d)
    trap 'rm -rf "$TMP"' EXIT
    note "下载 $BUNDLE_URL"
    curl -fL --progress-bar -o "$TMP/bundle.jar" "$BUNDLE_URL" \
        || fail "下载失败。内网可设 MAVEN_REPO 指向可用镜像后重试"
    note "解包 driver/$PLATFORM/node（只取这一个文件，其余丢弃）"
    unzip -o -q "$TMP/bundle.jar" "driver/$PLATFORM/node" -d "$TMP" \
        || fail "driver-bundle 里没有 driver/$PLATFORM/node，可能是平台判断或版本不匹配"
    mkdir -p "$DIST/lib"
    cp "$TMP/driver/$PLATFORM/node" "$DIST/lib/node"
    chmod +x "$DIST/lib/node"
    NODE_BIN="$DIST/lib/node"
    note "已落到 $NODE_BIN（$("$NODE_BIN" -v 2>/dev/null || echo 版本未知)）"
fi

# 放一份启动包装到目标目录：它运行时自己找 node（lib/node → 系统 node → driver-bundle），
# 所以这里只做拷贝，不把本次探测到的路径写死——换机器、换 node 版本都不用重装
RUNNER="$DIST/run-agent.sh"
SRC="$(cd "$(dirname "$0")" && pwd)/run-agent.sh"
if [ -f "$SRC" ]
then
    cp "$SRC" "$RUNNER"
    chmod +x "$RUNNER"
    note "已放好启动脚本 $RUNNER"
else
    note "提示：脚本同目录下没有 run-agent.sh，跳过启动包装；手动 export PLAYWRIGHT_NODEJS_PATH 亦可"
fi

echo
echo "完成。启动方式："
echo "  $RUNNER server --port 8787 --root ~/agent-ws --allow-host '*' --enable-browser"
echo
echo "不用 run-agent.sh 时，等价的写法："
echo "  export PLAYWRIGHT_NODEJS_PATH=\"$NODE_BIN\""
echo "  java -jar \"$DIST/$JAR_NAME\" server --port 8787 --root ~/agent-ws --allow-host '*' --enable-browser"

if [ ! -f "$DIST/$JAR_NAME" ]
then
    echo
    echo "提示：$DIST 下暂时没有 $JAR_NAME（先执行 mvn package -DskipTests），已装好的依赖不会失效。"
fi
