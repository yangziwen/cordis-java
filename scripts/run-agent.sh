#!/usr/bin/env bash
#
# cordis-java 的启动包装：把「浏览器依赖」「主类」「配置来源」这些易错细节收在一处。
#
# fat jar 里没有 Playwright 驱动需要的 node，直接 `java -jar ... --enable-browser`
# 只会报 Failed to create driver。本脚本按以下顺序找一个可用的 node：
#   1. 环境变量 PLAYWRIGHT_NODEJS_PATH（已显式指定就用它）；
#   2. <脚本目录>/lib/node（install-browser-deps.sh 提取出来的那个）；
#   3. 系统 node（PATH、Homebrew、nvm，要求 >= 18）；
#   4. <脚本目录>/lib/driver-bundle-*.jar（退化成 classpath 方式，能跑但每次解压 218MB）；
# 都找不到就报错并提示先跑 install-browser-deps.sh。
#
# 配置来源（优先级由高到低，同名的以后者为准）：
#   1. 命令行参数        ./run-agent.sh server --port 9000
#   2. 配置文件          cordis.config（先找脚本同目录，再找当前目录）
#   3. 环境变量          CORDIS_JAVA_APP_ID / CORDIS_JAVA_BASE_URL / CORDIS_JAVA_MODEL
#   4. 程序内默认值      端口 8787、监听 127.0.0.1、工作区 ./agent-workspace 等
#
# 用法：
#   ./run-agent.sh server                      # 读 cordis.config
#   ./run-agent.sh server --port 9000          # 命令行覆盖文件里的 port
#   ./run-agent.sh server --config /tmp/x.cfg  # 指定配置文件（也可用 CORDIS_CONFIG）
#   ./run-agent.sh server --no-config          # 忽略配置文件
#   ./run-agent.sh cli                         # cli 选项集不同，不读配置文件
#   JAVA_OPTS="-Xmx1g" ./run-agent.sh server --enable-browser
#
# cordis.config 格式：一行一个 key=value，# 开头整行注释（不支持行尾注释），
# 键名就是命令行参数去掉 -- 的部分；布尔项写 true/false，false 等同于不传：
#   port = 8787
#   bind = 127.0.0.1
#   root = ~/agent-ws                # 仅 root / skills 会展开开头的 ~
#   model = glm-5.3
#   base-url = http://127.0.0.1:8900/v1
#   allow-host = *.corp.com, api.example.com    # 可逗号分隔，也可写成多行；http 与浏览器共用的白名单
#   enable-http = true                          # 装配 http 工具（不写则不装配；单独写=全拒，配 allow-host 放行）
#   enable-browser = true
#   browser-channel =                # 留空 = 用 Playwright 自带的 chromium
#   enable-cdp = true                # 第二套纯 CDP 引擎（cdp_* 工具），可与 enable-browser 同开
#   cdp-chrome =                     # 留空 = 自动探测本机 Chrome/Chromium/Edge
#   cdp-remote =                     # 连外部已运行的浏览器 CDP（如 http://browser:9222 或 ws://...）；非空时忽略 cdp-chrome
#   allow-write = true
#   debug = true
#
set -euo pipefail

HERE=$(cd "$(dirname "$0")" && pwd)
JAR=${CORDIS_JAR:-$HERE/cordis-java.jar}
MIN_NODE_MAJOR=18

# 在仓库里直接跑（脚本在 scripts/、胖包在 target/）时，不必每次显式导出 CORDIS_JAR
if [ ! -f "$JAR" ] && [ -z "${CORDIS_JAR:-}" ] && [ -f "$HERE/../target/cordis-java.jar" ]
then
    JAR=$HERE/../target/cordis-java.jar
fi

note()
{
    printf '[run-agent] %s\n' "$*" >&2
}

fail()
{
    printf '[run-agent] %s\n' "$*" >&2
    exit 1
}

trim()
{
    printf '%s' "$1" | sed 's/^[[:space:]]*//; s/[[:space:]]*$//'
}

is_true()
{
    case ${1:-} in
        1|true|TRUE|True|yes|YES|on|ON) return 0 ;;
        *) return 1 ;;
    esac
}

is_false()
{
    case ${1:-} in
        0|false|FALSE|False|no|NO|off|OFF) return 0 ;;
        *) return 1 ;;
    esac
}

# 展开开头的 ~：Java 的 Paths.get 不认 ~，配置里写了就得在脚本这层换掉
expand_home()
{
    case $1 in
        "~") printf '%s\n' "$HOME" ;;
        "~/"*) printf '%s\n' "$HOME/${1:2}" ;;
        *) printf '%s\n' "$1" ;;
    esac
}

[ -f "$JAR" ] || fail "找不到 $JAR。先执行 mvn package -DskipTests，或用 CORDIS_JAR 指定路径"

# ---------- 参数分拣：--config / --no-config 由脚本消费，其余原样传给 Java ----------

SUBCOMMAND=""
REST_ARGS=()
CONFIG_FILE=${CORDIS_CONFIG:-}
USE_CONFIG=1
NEED_VALUE=0
SEEN_SUBCOMMAND=0
for arg in ${1+"$@"}
do
    if [ "$NEED_VALUE" -eq 1 ]
    then
        CONFIG_FILE=$arg
        NEED_VALUE=0
        continue
    fi
    case $arg in
        --config|-c) NEED_VALUE=1 ;;
        --config=*) CONFIG_FILE=${arg#--config=} ;;
        --no-config) USE_CONFIG=0 ;;
        *)
            if [ "$SEEN_SUBCOMMAND" -eq 0 ]
            then
                SUBCOMMAND=$arg
                SEEN_SUBCOMMAND=1
            else
                REST_ARGS+=("$arg")
            fi
            ;;
    esac
done
[ "$NEED_VALUE" -eq 0 ] || fail "--config 后面要给一个文件路径"

# ---------- 配置文件 → 命令行参数 ----------

CONFIG_ARGS=()
CONFIG_USED=""

load_config()
{
    local file=$1
    local line key value hosts host number=0

    while IFS= read -r line || [ -n "$line" ]
    do
        number=$((number + 1))
        line=${line%$'\r'}
        line=$(trim "$line")
        case $line in
            ""|\#*) continue ;;
        esac
        case $line in
            *=*) ;;
            *) note "配置第 $number 行不是 key=value，已跳过：$line"; continue ;;
        esac
        key=$(trim "${line%%=*}")
        value=$(trim "${line#*=}")
        case $key in
            port|bind|model|base-url|max-steps|max-sessions)
                CONFIG_ARGS+=("--$key" "$value")
                ;;
            root|skills)
                CONFIG_ARGS+=("--$key" "$(expand_home "$value")")
                ;;
            browser-channel)
                # 空值是合法配置：表示用 Playwright 自带的 chromium
                CONFIG_ARGS+=("--browser-channel" "$value")
                ;;
            cdp-chrome)
                # 空值是合法配置：表示自动探测本机 Chrome/Chromium/Edge
                CONFIG_ARGS+=("--cdp-chrome" "$value")
                ;;
            cdp-remote)
                # 空值是合法配置：表示本地拉起 Chrome
                CONFIG_ARGS+=("--cdp-remote" "$value")
                ;;
            allow-host)
                hosts=${value//,/ }
                # 关掉通配符展开：* 是「放行全部主机」的写法，不能被当前目录的文件名替换掉
                set -f
                for host in $hosts
                do
                    CONFIG_ARGS+=("--allow-host" "$host")
                done
                set +f
                ;;
            allow-write|debug|enable-http|enable-browser|browser-headful|enable-cdp|cdp-headful)
                if is_true "$value"
                then
                    CONFIG_ARGS+=("--$key")
                elif ! is_false "$value"
                then
                    note "配置第 $number 行 $key 的值「$value」不是布尔量，已按 false 处理"
                fi
                ;;
            *)
                note "配置第 $number 行是未知配置项「$key」，已忽略"
                ;;
        esac
    done < "$file"
}

if [ "$SUBCOMMAND" = "server" ] && [ "$USE_CONFIG" -eq 1 ]
then
    if [ -z "$CONFIG_FILE" ]
    then
        for candidate in "$HERE/cordis.config" "./cordis.config"
        do
            if [ -f "$candidate" ]
            then
                CONFIG_FILE=$candidate
                break
            fi
        done
    fi
    if [ -n "$CONFIG_FILE" ]
    then
        [ -f "$CONFIG_FILE" ] || fail "配置文件不存在：$CONFIG_FILE"
        load_config "$CONFIG_FILE"
        CONFIG_USED=$CONFIG_FILE
    fi
elif [ -n "$CONFIG_FILE" ] && [ "$SUBCOMMAND" != "server" ]
then
    note "配置文件只作用于 server 子命令，本次（${SUBCOMMAND:-无子命令}）忽略 $CONFIG_FILE"
fi

# 顺序即优先级：子命令在最前（Launcher 按第一个参数分发），然后配置文件派生的参数，
# 最后是命令行剩下的参数——同名参数后者生效
RUN_ARGS=()
append_args()
{
    local item
    for item in "$@"
    do
        RUN_ARGS+=("$item")
    done
}

if [ -n "$SUBCOMMAND" ]
then
    RUN_ARGS+=("$SUBCOMMAND")
fi
if [ ${#CONFIG_ARGS[@]} -gt 0 ]
then
    append_args "${CONFIG_ARGS[@]}"
fi
if [ ${#REST_ARGS[@]} -gt 0 ]
then
    append_args "${REST_ARGS[@]}"
fi

if [ -n "$CONFIG_USED" ] && [ -n "${CORDIS_VERBOSE:-}" ]
then
    note "配置：$CONFIG_USED（${#CONFIG_ARGS[@]} 个参数，命令行参数优先）"
fi

# ---------- node 探测 ----------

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
    exec java ${JAVA_OPTS:-} -jar "$JAR" ${RUN_ARGS[@]+"${RUN_ARGS[@]}"}
fi

# 退路：lib 里放了整个 driver-bundle，用 classpath 方式让 Playwright 自己解压
BUNDLE=$(ls "$HERE"/lib/driver-bundle-*.jar 2>/dev/null | head -1 || true)
if [ -n "$BUNDLE" ]
then
    note "没有可用的 node，改用 classpath 方式（$(basename "$BUNDLE")，每次启动解压约 218MB，慢 9s 左右）"
    exec java ${JAVA_OPTS:-} -cp "$JAR:$BUNDLE" cordis.app.Launcher ${RUN_ARGS[@]+"${RUN_ARGS[@]}"}
fi

fail "没有找到 Playwright 驱动需要的 node（>= $MIN_NODE_MAJOR）。先执行 scripts/install-browser-deps.sh --dist \"$HERE\" 安装"
