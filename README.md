<div align="center">
    <img src="https://yangziwen.github.io/cordis-java/logo.png" alt="描述" width="250" style="margin: 0 auto">
</div>

# Cordis-Java

[Cordis](https://github.com/cordiverse/cordis) 架构的Java实现，并在此基础上构建一套可运行的 agent 基础设施：文件系统、SQLite、HTTP、SSE、Skill、无头浏览器、模型工具调用循环，以及可直接启动服务的 `AgentServer`。

📘 **教程：[从 0 构建一个 Agent](https://yangziwen.github.io/cordis-java/course/)** —— 13 章内容，从一次模型调用讲到服务化，每章聚焦一个方面（循环 / 工具 / 记忆 / 预算 / 权限），原理配示意图、代码只作锚点。

---

## 目录

- [教程：从 0 构建一个 Agent](https://yangziwen.github.io/cordis-java/course/)
- [特性一览](#特性一览)
- [环境与构建](#环境与构建)
- [快速开始](#快速开始)
- [架构](#架构)
- [内核：cordis.core](#内核cordiscore)
- [能力层](#能力层)
- [Agent 层](#agent-层)
- [适配层与工具清单](#适配层与工具清单)
- [应用：AgentServer / AgentCli](#应用agentserver--agentcli)
- [线程模型与编码约定](#线程模型与编码约定)
- [日志](#日志)
- [安全模型](#安全模型)
- [验证与回归](#验证与回归)
- [已知限制](#已知限制)
- [目录结构与阅读顺序](#目录结构与阅读顺序)
- [依赖与版本选择](#依赖与版本选择)

---

## 特性一览

| 能力 | 实现要点 |
|---|---|
| 依赖注入 / 插件生命周期 | `Component` → `Fiber`（6 态状态机）→ `Registry`；依赖由组件 `inject()` 声明，服务出现/消失自动挂载/卸载 |
| 异步调度 | 单线程主循环 + 扩展阻塞池（对应 JS 主线程 + libuv 线程池）；框架内部状态无锁 |
| 一等 Promise | 状态迁移与回调全在主循环，`fulfill/reject` 允许任意线程；`Deferred` 分离生产/消费 |
| 事件系统 | `emit / serial / bail / waterfall / parallel` 五种派发；监听器返回 Promise 自动进入异步链路；随 fiber 自动解绑 |
| 多租户隔离 | `ctx.isolate(name)` 生成隔离标签，同名服务在分支间互不可见 |
| 文件系统 | 沙箱（词法 + 真实路径双校验）、写前审批、大小上限、原子写、grep |
| SQLite | 两段式异步初始化（建连 offload → 主循环登记）、事务、参数化查询 |
| HTTP / SSE | OkHttp `enqueue` 桥接 Promise；增量 SSE 解析；重定向逐跳白名单校验 |
| 技能 | 目录扫描 → 清单注入 system prompt、正文按窗口续读（控制 token 占用） |
| 无头浏览器 | Playwright 1.65 + 无障碍树 `[ref=eN]` + `getByRef`，模型无需编写 CSS 选择器 |
| 纯 CDP 引擎 | 第二套浏览器实现：OkHttp WebSocket 直连 Chrome DevTools Protocol，不依赖 Playwright / node；与上面那套并列可同开 |
| 命令执行 | argv 数组不经 shell、只跑工作区内脚本、环境变量清洗、超时递归杀进程树、输出硬截断 |
| Agent loop | 多轮工具调用、工具并发池、工具热插拔、可取消、事件流 |
| 记忆 | SQLite 持久化、`seq` 数据库侧原子分配、轮次事务、残缺配对自修复 |
| 服务化 | `AgentServer`（HTTP + SSE）+ `AgentCli`（控制台客户端）；默认只读、不开放网络、不启用浏览器、不执行命令 |

---

## 环境与构建

- **JDK 8+**（`maven.compiler.source/target = 1.8`，全部代码可在 JDK 8 编译）
- **Maven 3.6+**

```bash
mvn package -DskipTests
# → target/cordis-java.jar（约 14MB，可执行；文件名不含版本，升级不用改命令）
#   同目录的 cordis-java-<version>.jar 是未合并依赖的瘦 jar，仅供引用，不可直接运行
#   mvn install / deploy 时胖包以 classifier=fat 上传：cordis-java-<version>-fat.jar
```

后文的启动命令一律基于这个`target/cordis-java.jar`。

> 依赖已存在于本地仓库时，可追加 `-o` 使用离线解析以缩短构建时间；首次拉取（尤其 218MB 的 Playwright 驱动）需要联网。

> Playwright 引入 **218MB** 的 `driver-bundle` jar（229 MB 十进制），首次依赖解析耗时明显增加；该依赖仅服务于 `cordis.browser.playwright`，内核不参与。

> fat jar 有意排除了 driver-bundle：包里只有 Playwright 的 JS 驱动、没有 node，直接 `--enable-browser` 会报 `Failed to create driver`。补 node 只需跑一次脚本，见「快速开始」。`--enable-cdp`（纯 CDP 引擎）不需要 node 也不需要 Playwright 驱动，有本机 Chrome 即可。

---

## 快速开始

两步：起服务，起客户端。两者都走 `run-agent.sh` —— 它挑好 node 再把参数原样转给 jar，不用手写 classpath。仓库里直接用 `./scripts/` 那份，它自己会找到 `target/cordis-java.jar`。

### 1. 启动 agent 服务

凭证仅从环境变量读取（OpenAI 兼容；换成 vLLM / Ollama / DeepSeek 等兼容端点时只改 base 地址）：

```bash
export CORDIS_JAVA_APP_ID=<你的 OpenAI API Key>              # 必填（作为 Bearer Token 发送）
export CORDIS_JAVA_BASE_URL=https://api.openai.com/v1   # 必填（填到 /v1 这一级即可）
export CORDIS_JAVA_MODEL=gpt-4o                         # 可选，不设用默认模型
export CORDIS_JAVA_MAX_TOKENS=8192                      # 可选，单次输出上限；不设则不下发，由网关决定
```

补一次浏览器运行期依赖（有系统 node 就复用，没有则从 driver-bundle 抽出当前平台那一个；不启用浏览器可跳过）。它顺手把 `run-agent.sh` 也拷一份到 jar 旁边——那是给「只带一个 jar + 一个脚本出去」的发布场景；仓库里不用拷，直接用 `./scripts/` 那份。`mvn clean` 会把 `target/lib` 一并清掉，需要重跑一次这个脚本。

```bash
./scripts/install-browser-deps.sh --dist target
```

启动：

```bash
./scripts/run-agent.sh server --port 8787 --root ~/agent-ws --enable-http --allow-host '*'

# 只启用无头浏览器：白名单可复用 --allow-host，但不会装配 http 工具
./scripts/run-agent.sh server --port 8787 --root ~/agent-ws --allow-host '*' --enable-browser
```

- `--allow-host '*'` 放行全部域名，仅建议本地调试；**引号不能省**——不加会被 shell 当通配符展开。只访问固定域名时写成 `--allow-host '*.corp.com'`，可重复指定。
- `http_get`/`http_post` 由 `--enable-http` 独立开关控制：**不写就不装配**；`--allow-host` 只是 http 与浏览器共用的白名单，单独写它不会把 http 工具装上。只写 `--enable-http` 不给白名单时工具在但全拒（`/health` 的 `httpScope` 为 `deny-all`），再配 `--allow-host` 才放行。
- 默认**只读**：写与删除全被拒，需要时加 `--allow-write`。
- `run-agent.sh` 找 jar 的顺序是 `CORDIS_JAR` → 脚本同目录 → 仓库布局的 `../target/cordis-java.jar`，所以 `./scripts/run-agent.sh` 与 `target/run-agent.sh` 在仓库里都能直接用；`JAVA_OPTS` 传 JVM 参数、`CORDIS_VERBOSE=1` 打印最终选中的 node。参数不想每次敲就写进 `cordis.config`，见[应用：AgentServer / AgentCli](#应用agentserver--agentcli)。
- 没装 Chrome 就加 `--browser-channel ""`，改用 Playwright 自带的 chromium（首次约 300MB 下载）；默认 `channel=chrome` 用系统 Chrome，省掉整套下载。

### 2. 启动客户端

```bash
./scripts/run-agent.sh cli        # 默认读 SSE 逐轮输出；选项见「AgentCli」
```

客户端也可以不启动——服务起来后直接用浏览器打开 `http://127.0.0.1:8787/`，就是同一个 agent 的网页控制台
（页面由服务自身提供，无前端构建、无 CORS；详见「网页控制台」）。

### 3. Docker 镜像（CDP-only，不带 node / Playwright）

仓库根目录的 [Dockerfile](Dockerfile) 只基于 `eclipse-temurin:8-jre-jammy` + fat jar，
浏览器只走 `--enable-cdp`（纯 CDP 引擎），不装 node、不带 `driver-bundle`、不跑 `install-browser-deps.sh`。
镜像按「是否内置 Chrome」拆成两个 target（参数和代码完全一致，只是浏览器来源不同）：

| target / tag | 是否内置 Chrome | 用途 | 预估体积（压缩后 / 未压缩） |
| --- | --- | --- | --- |
| `cdp-bundled`（默认）→ `cordis-java:cdp-bundled` | 是（Chrome stable deb） | 单容器开箱即用 | 280–310 MB / ~850 MB |
| `cdp-remote` → `cordis-java:cdp-remote` | 否 | 连外部/远程浏览器，主镜像轻 | 110–130 MB / ~320 MB |

```bash
# 内置 Chrome（默认 target）
docker build -t cordis-java:cdp-bundled .

# 不内置 Chrome（连外部 CDP）
docker build --target cdp-remote -t cordis-java:cdp-remote .

# 默认参数已内置：server --port 8787 --root /data --bind 0.0.0.0 --enable-cdp（未给 --allow-host → 导航全拒）
docker run --rm -p 8787:8787 \
  -e CORDIS_JAVA_APP_ID=<api-key> -e CORDIS_JAVA_BASE_URL=https://api.openai.com/v1 \
  -v "$PWD/agent-ws:/data" cordis-java:cdp-bundled

# 要放行主机/出网就完整追加参数（覆盖默认 CMD）
docker run --rm -p 8787:8787 -e CORDIS_JAVA_APP_ID=... -e CORDIS_JAVA_BASE_URL=... \
  -v "$PWD/agent-ws:/data" cordis-java:cdp-bundled \
    server --port 8787 --root /data --bind 0.0.0.0 --enable-cdp --allow-host '*.example.com' --enable-http

# 外置浏览器版：默认参数会自动加 --cdp-remote ${CORDIS_JAVA_CDP_REMOTE:-http://browser:9222}
docker run --rm -p 8787:8787 --network cordis \
  -e CORDIS_JAVA_APP_ID=... -e CORDIS_JAVA_BASE_URL=... \
  -e CORDIS_JAVA_CDP_REMOTE=http://browser:9222 \
  -v "$PWD/agent-ws:/data" cordis-java:cdp-remote
```

注意事项：进程以非 root（uid 10001）运行，挂载目录需该 uid 可写或加 `-u "$(id -u):$(id -g)"`；
中文页面截图需把 `cdp-bundled` 里的 `fonts-liberation` 换成 `fonts-noto-cjk`（体积 +~100 MB）；
控制台无鉴权，`--bind 0.0.0.0` 只适合本机或可信内网映射端口。`.dockerignore` 已把 `target/`、`docs/`、`skills/`、`agent-workspace/` 等排除在构建上下文外。

**外置浏览器**：用 `cdp-remote` 或直接在宿主机/另一个容器里跑 Chrome（跨容器需
`--remote-debugging-address=0.0.0.0 --remote-debugging-port=9222 --no-sandbox --disable-dev-shm-usage`），
Agent 侧加 `--cdp-remote http://browser:9222`（`cdp-remote` 镜像默认已带，可用 `CORDIS_JAVA_CDP_REMOTE` 覆盖）；
关服务只断连接，不杀对端浏览器。CDP 端口等于浏览器完全控制权，只应放在内部网络 / localhost。
<img width="2728" height="1796" alt="image" src="https://github.com/user-attachments/assets/9a6cb5f9-9571-4a9c-a559-6f48878aab65" />

---

## 架构

三层结构，依赖方向单一，下层不感知上层：

```mermaid
graph TD
  App["cordis.app<br/>AgentServer · AgentCli · WorkspaceInitializer"]
  Adapter["cordis.agent.*（适配层）<br/>fs / http / browser / cdp / skill 工具 · llm wire"]
  Agent["cordis.agent（编排层）<br/>loop · ToolService · Memory · Conversation"]
  Cap["cordis.sqlite · http · fs · skill · browser · cdp（能力层）<br/>只提供能力，不认识 agent，不返回给模型看的 JSON"]
  Core["cordis.core（内核）<br/>Context · Fiber · Registry · Scheduler · Promise · Events"]

  App --> Adapter
  App --> Agent
  Adapter --> Agent
  Adapter --> Cap
  Agent --> Cap
  Agent --> Core
  Cap --> Core
```

层次边界：

- **能力层不感知 agent**：`FileSystemService` 返回 `FileEntry` / `FileSlice`，不是 JSON；`BrowserService` 返回 `PageSnapshot`，不是 tool result。面向模型的 schema、参数解析、结果塑形全部位于适配层。
- **wire 协议不进入框架**：Jackson 仅出现在 `cordis.agent.llm`（OpenAI 兼容协议）与适配层的 `JsonCodec`，内核与 `cordis.agent` 不依赖 JSON 库。
- **能力层可独立使用**：无需 agent 即可直接调用 `ctx.get("filesystem").readSync(...)`、`ctx.get("browser").openSync(...)`，以及第二套引擎 `ctx.get("cdp.browser").openSync(...)`。

### 包结构

| 包 | 角色 | 主要类 |
|---|---|---|
| `cordis.core` | 内核 | `Context` `Fiber` `Registry` `Scheduler` `Promise` `Deferred` `EventsService` `Service` `Component` |
| `cordis.sqlite` | 能力 | `SqliteService` `SqlitePlugin` |
| `cordis.http` | 能力 | `HttpService` `HttpPlugin` `SseParser` `SseCall` `HttpAccessPolicy` |
| `cordis.fs` | 能力 | `FileSystemService` `FileSystemPlugin` `PathScope` `ApprovalGate` |
| `cordis.skill` | 能力 | `SkillService` `SkillPlugin` `Skill` |
| `cordis.browser` | 能力 | `PageSnapshot`（两套引擎共享的快照结果类型） |
| `cordis.browser.playwright` | 能力 | `BrowserService` `BrowserPlugin`（Playwright 引擎，默认） |
| `cordis.browser.cdp` | 能力 | `CdpBrowserService` `CdpBrowserPlugin` `CdpConnection`（纯 CDP 引擎，不依赖 Playwright / node） |
| `cordis.shell` | 能力 | `ShellService` `ShellPlugin` `ExecRequest` `ExecResult` `CommandPolicy` |
| `cordis.agent` | 编排 | `AgentService` `ToolService` `SessionService` `MemoryService` + 插件与套装（`kit`） |
| `cordis.agent.llm` | wire | `OpenAiLlmClient` |
| `cordis.agent.fs / http / skill / shell` | 适配 | 各工具类 + `*Tools` 组件 |
| `cordis.agent.browser` | 适配 | `Json` `SnapshotJson`（两套浏览器工具共享的结果编码） |
| `cordis.agent.browser.playwright` | 适配 | `BrowserTools` + `browser_*` 工具（Playwright 引擎） |
| `cordis.agent.browser.cdp` | 适配 | `CdpTools` + `cdp_*` 工具（纯 CDP 引擎） |
| `cordis.app` | 应用 | `AgentServer` `AgentCli` `WorkspaceInitializer` |
| `cordis.demo` | 验证 | 16 个可执行 demo，见 [验证与回归](#验证与回归) |

---

## 内核：cordis.core

### Context：extend 树 + 隔离标签

```java
Context root = Context.root();
Context child = root.extend();          // 子上下文（对应 Object.create 原型链）
Context t1 = root.isolate("database"); // 为 "database" 生成新标签，遮蔽父链
root.get("sqlite");                    // 显式解析（Java 无 Proxy 机制）
```

- 服务仓库挂载在根上下文，**以隔离标签为主键**：默认所有分支共享同一标签，兄弟插件间可相互解析。
- `isolate(name)` 之后，该分支内 `provide` / `get` 均指向新标签，与外界同名服务互不可见 —— 这是 `TenantDemo` 验证的多租户基础。
- 内部表使用 `ConcurrentHashMap`：写入仅发生在主循环，但 `get` 允许任意线程调用（实测 `HashMap` 在扩容窗口存在漏读，表现为服务间歇性不可见）。

### Fiber：6 态状态机 + effect

```mermaid
stateDiagram-v2
  [*] --> PENDING
  PENDING --> LOADING: 依赖就绪
  LOADING --> ACTIVE: apply/applyAsync 结算
  LOADING --> FAILED: 抛异常
  ACTIVE --> UNLOADING: 依赖消失 / dispose
  UNLOADING --> DISPOSED: effect 逆序回收完成
  UNLOADING --> PENDING: 依赖恢复（reload）
  FAILED --> DISPOSED
```

- **依赖驱动**：组件 `inject()` 声明的服务全部就绪后才进入 `apply`；任一服务消失则回到 `PENDING`。装配顺序无关，且依赖声明只有组件一处。
- **effect**：插件运行期注册的一切资源（事件监听、服务注册、工具注册、连接）均挂在 fiber 上，卸载时**逆序**执行清理。`ctx.on(...)`、`tools.add(...)` 均返回 `Disposable`，由 fiber 持有。
- **异步初始化**：插件可实现 `applyAsync` 返回 `Promise<Disposable>`，期间 fiber 停留在 `LOADING`，主循环不被阻塞。`SqlitePlugin` / `FileSystemPlugin` / `SkillPlugin` / `MemoryPlugin` 均采用此模式。

### Scheduler：主循环 + 扩展池

| 线程 | 数量 | 职责 |
|---|---|---|
| `cordis-main-loop` | 1 | 所有状态迁移、事件派发、Promise 回调、`provide`/`get` 的写侧 |
| `cordis-worker` | `max(4, cores)` | JDBC、文件、HTTP、浏览器、重计算等一切阻塞工作 |

```java
scheduler.execute(task);        // 投递到主循环（已在主循环则内联执行）
scheduler.executeLater(task);   // 延后一拍执行（避免字段尚未赋值完成时广播）
scheduler.offload(callable);    // 投递到扩展池，返回 Promise
scheduler.defer();              // 拿 Deferred（生产方）
scheduler.awaitIdle();          // 主循环屏障，测试/编排用
scheduler.shutdown();           // 优雅关闭：扩展池 5s、主循环 1s 后再中断
```

**核心约束**：主循环上仅允许微秒级决策。任何可能阻塞的操作必须 `offload`。`*Sync` 方法（`readSync`、`openSync`、`listSync`…）内部会调用 `assertNotMainLoop`，在主循环上调用直接抛错 —— 该约束的目的是让「在事件监听器中读文件」这类错误立即暴露，而不是静默阻塞整个框架。

### Promise / Deferred

```java
Deferred<String> d = scheduler.defer();
Promise<String> p = d.promise();   // 消费方只读视图
p.then(s -> ...).catchError(e -> ...);
d.resolve("ok");                   // 任意线程可调，内部投递回主循环
```

- 单线程完成语义：回调之间不存在并发。
- `join()` 是唯一阻塞入口，仅用于编排层与测试；框架内部从不调用（主循环上调用 `join` 会自死锁，已有 fail-fast 保护）。
- 组合子：`then` / `thenAsync` / `catchError` / `handle` / `all` / `allSettled`。

### EventsService

```java
ctx.on("agent/tool", args -> { ... });          // 随 fiber 自动解绑
ctx.events.emit("agent/reply", reply);           // 任意线程可调
ctx.events.waterfall("system/prompt", base, ...);// 监听器可改写值
ctx.events.parallel("cleanup", ...);             // 收集所有异常
```

五种模式：`emit`（同步广播）、`serial`（依次等待）、`bail`（首个非 undefined 即停）、`waterfall`（管道改写）、`parallel`（并发收集异常）。监听器返回 `Promise` 时自动进入异步链路。

### Service / Component

```java
// 服务：构造即注册（对应 TS 构造函数里的 reflect.provide）
public class MyService extends Service {
    public MyService(Context ctx) { super(ctx, "my.service"); }
}

// 组件：定义（一份定义 → 档案 Runtime → 任意多 fiber）
public class MyPlugin implements Component {
    public String getName() { return "my-plugin"; }
    public Disposable apply(Context ctx, Map<String, Object> config) {
        ctx.on("some/event", args -> { ... });
        return () -> { /* 清理，卸载时执行 */ };
    }
}
```

`Component.named(name, lambda)` 可为匿名组件指定名称；`ToolComponent` 演示「每个工具对应一个组件」。

---

## 能力层

### SQLite：两段式异步初始化范例

```java
root.registry.use(SqlitePlugin.INSTANCE, Maps.of("url", "jdbc:sqlite:/tmp/app.db"));
SqliteService db = root.get("sqlite");

db.execute("INSERT INTO t(a) VALUES(?)", 42);       // 阻塞方法，须在 worker 上调用
List<Map<String, Object>> rows = db.query("SELECT * FROM t");
db.transaction(() -> { ... });                      // 失败自动回滚 + 复原 auto-commit
```

插件实现 `applyAsync`：`DriverManager.getConnection` offload 到扩展池 → 回主循环 `new SqliteService(...)`（`provide` 必须在主循环执行）→ ping 自检后再次 offload。慢初始化期间主循环无阻塞。

### HTTP / SSE

```java
HttpService http = root.get("http");
http.get("https://example.com").then(res -> res.body);
http.postJson(url, json).then(res -> res.status);

// SSE：逐事件回调，零阻塞
SseCall call = http.stream(request, event -> { ... });
call.dispose();     // 或等 call.completion()
```

- 采用 OkHttp `enqueue` 原生异步，不占用扩展池（与 JDBC 的 offload 路径形成对照）。
- `SseParser` 是逐行增量状态机：空行派发、`:` 注释忽略、多行 `data` 拼接、无 `data` 不派发。
- `HttpAccessPolicy` 用于限定模型可访问的地址范围，默认 deny-all；`HttpCaller` 对**每一跳重定向**重新校验，防止白名单地址通过 302 跳转绕过策略访问内网。

### 文件系统

```java
FileSystemService fs = root.get("filesystem");
fs.readSync("src/Main.java", 1, 200);
fs.writeSync("notes.md", "# hi");        // 过 ApprovalGate 才落盘
fs.grepSync("TODO", "*.java");
```

安全模型四层：

1. **沙箱**：`PathScope` 先做词法校验（`normalize` 后必须仍位于 root 内，绝对路径与 `../` 直接拒绝），再对已存在部分做 `toRealPath()` 比对（防止符号链接逃逸）。
2. **审批**：写入/修改前经过 `ApprovalGate`，默认拒绝一切。
3. **上限**：`maxReadBytes`（2MB）/ `maxWriteBytes`（1MB），先校验再执行。
4. **原子写**：先写同目录临时文件再 `ATOMIC_MOVE`，进程中途终止不会留下不完整的目标文件。

二进制文件（前 8KB 含 NUL）直接拒绝，避免将字节流按 UTF-8 解码后回写。

### 技能（skill）

```
<skills>/
  markdown-writer/
    skill.json     ← {"description": "..."}，可缺省
    SKILL.md       ← 正文（按需加载）
    references/    ← 二级资源
```

- **清单**（名称 + 一句话描述）注入 system prompt，常驻但体量很小；**正文**按窗口续读（`bodySync(name, offset)`），避免一次性占满上下文。
- skill 目录的增删改不会自动生效，需重装 `SkillPlugin`（fiber reload 触发重扫描）；此处复用框架的热插拔机制，不额外实现文件监听。

### 无头浏览器

```java
BrowserService browser = root.get("browser");
PageSnapshot snap = browser.openSync("https://www.sogou.com/", 800);
// snap.snapshot 为带 [ref=e12] 标记的无障碍树
browser.typeSync(snap.pageId, "e4", "北京天气", true);
PageSnapshot after = browser.snapshotSync(snap.pageId);   // 每次操作后重新取快照，旧 ref 可能失效
browser.screenshotSync(snap.pageId);
browser.closeSync(snap.pageId);
```

设计要点：

| 决策 | 依据 |
|---|---|
| `ariaSnapshot(mode=AI)` + `getByRef("e5")` | 快照体积为数百字符（`innerHTML` 通常为数万字符），模型无需编写 CSS 选择器；1.64+ 提供官方 agent 能力 |
| 一个页面 = 一个 `BrowserContext` | cookie / storage 天然隔离 |
| 每页一把 `ReentrantLock` | Playwright `Page` 非线程安全 |
| 仅校验 main frame 导航与重定向后的 final URL | 浏览器自身会发起 XHR 等子请求，无法逐条白名单校验 |
| 拒绝 `file://` / `data:` | `file://` 可读取本机任意文件 |
| 懒启动 + 插件异步预热 | 首次 `create` 8.9s + `launch` 3.7~4.3s，预热后首次工具调用无需等待 |
| `channel=chrome` + 自动注入 `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1` | 使用系统 Chrome，可省去整套 chromium + headless_shell 的 583MB 下载（实测）；未安装 Chrome 时显式报错，而非隐式下载 |

运行期 node 的来源由 `run-agent.sh` 按 `PLAYWRIGHT_NODEJS_PATH` → `lib/node` → 系统 node（PATH / Homebrew / nvm）→ `lib/driver-bundle-*.jar`（退化成 classpath）依次挑选，都没有就报错并提示先跑 install 脚本。实测四种情形，差别只在 driver 启动耗时：

| 情形 | driver 启动 |
|---|---|
| `lib/node`（从 bundle 提取，26.x） | 406ms |
| 系统 node（24.x） | 414ms |
| 只剩 `lib/driver-bundle-*.jar`（classpath 退路） | 9.3s（每次解压 218MB） |
| 什么都没有 | 报错退出（exit=1），提示先跑 install 脚本 |

---

### 纯 CDP 浏览器引擎（第二套）

第二套引擎不经过 Playwright / node，自己用 OkHttp WebSocket 直连 Chrome DevTools Protocol：

```java
CdpBrowserService cdp = root.get("cdp.browser");
PageSnapshot snap = cdp.openSync("https://www.sogou.com/", 800);
cdp.typeSync(snap.pageId, "e4", "北京天气", true);
cdp.clickSync(snap.pageId, buttonRef);   // ref 跨快照稳定，主文档导航后从 e1 重新编号
cdp.closeSync(snap.pageId);
```

它与 `BrowserService` 契约完全一致（同样 8 个动作、同样的 `PageSnapshot`、同样的 `[ref=eN]`），
所以工具层只是换了个前缀：`cdp_open` / `cdp_snapshot` / `cdp_click` / `cdp_type` / `cdp_press` /
`cdp_wait` / `cdp_screenshot` / `cdp_close`。

| 决策 | 依据 |
|---|---|
| 自己起 Chrome：`--remote-debugging-port=0 --headless=new --no-sandbox`，从 stderr 读 `DevTools listening on ws://…` | 端口交给系统分配、不抢固定端口；`--no-sandbox` 与 Playwright 默认（`chromiumSandbox=false`）一致，容器 / 嵌套沙箱里 Chrome 自己的沙箱起不来 |
| 临时 `--user-data-dir`，关闭时递归删掉 | 每次启动都是干净 profile，cookie / 存储不落盘、不串站点 |
| 一个页面 = 一个 `Target.createTarget` + `attachToTarget(flatten)` 的 session | 事件与命令都带 `sessionId` 路由，多页互不干扰 |
| 快照自己拼：`Accessibility.getFullAXTree` 的扁平节点表按 `childIds` 还原成树，剪掉无名包装层 | 协议只给扁平数组；包装层不剪，快照会被布局用的 `div` 撑爆 |
| ref 会话级稳定：`backendDOMNodeId → eN` 首次见到即分配，主文档导航才清空 | 「open → 填输入框 → 点按钮」中间多出节点（输入框值文本）时，后面节点的 ref 不会整体漂移 |
| 点击 = `DOM.resolveNode` → 页内 `scrollIntoView + getBoundingClientRect` → `Input.dispatchMouseEvent` 按下/抬起 | 真实鼠标事件（带 hover 链），不是 `el.click()`；取中心点并校验落在视口内 |
| 输入 = `focus + select()` → `Input.insertText`；按键 = `Input.dispatchKeyEvent`（keyDown/rawKeyDown + keyUp） | 与 Playwright `fill` / `press` 同语义：先全选再写入即替换 |
| `Page.javascriptDialogOpening` 在事件回调里异步 `handleJavaScriptDialog(accept)` | 不处理页面会卡死；回调跑在 OkHttp 读线程上，只能用非阻塞的 `call` |
| 已知边界 | 只有 Chromium 内核；元素不可见直接报错不重试；跨进程 iframe（OOPIF）取不到；`target=_blank` 新标签页不登记 |

**外置 / 远程浏览器**：CDP 引擎默认在本机拉起 Chrome，也可以是纯客户端连别人提供的浏览器：

- `--cdp-remote http://host:9222`（也支持简写 `host:9222` 或直接给 `ws://...`）→ 不再探测 / 启动本机 Chrome；
- 连接前先 `GET /json/version` 解析当前的 `webSocketDebuggerUrl`（Chrome 重启后 UUID 会变，不能缓存），
  远端浏览器重启后下一次操作会自动重连，旧 `pageId` 失效并报 `unknown page`；
- 服务关闭时只断 WebSocket，**不杀对端浏览器**；`--cdp-remote` 与 `--cdp-chrome`、`--cdp-headful` 互斥；
- 典型用法是 Docker 里单开一个 Chrome / `chrome-headless-shell` 容器（内部网络暴露 9222），
  Agent 镜像不装浏览器、只带运行时与 jar；`/health` 会给出 `cdpMode`（`local`|`remote`）、`cdpRemote`、`cdpConnected`。

两套开关互相独立，同时开启时**默认用 Playwright 那套**：`browser_*` 与 `cdp_*` 名字不冲突，
AgentServer 会在 system prompt 里追加一句「默认一律用 `browser_*`，除非明确要求用 `cdp_*`」，
`/health` 的 `browserDefault` 也写 `playwright`；`run-agent.sh` 的配置键是 `enable-cdp` / `cdp-chrome` /
`cdp-remote` / `cdp-headful`。

---

### 命令执行（shell）

```java
ShellService shell = root.get("shell");
ExecResult r = shell.runSync(ExecRequest.of("python3", "tools/check.py").cwd("tools"));
// r.exitCode / r.stdout / r.stderr / r.timedOut / r.truncated / r.elapsedMs
```

形状由一个判断定下来：**argv 数组，不是命令行字符串**。给字符串，执行时要么交给 shell 解释（`;`、`|`、`$()` 全部生效），要么自己拼（拼错就是注入）；数组让「程序」与「参数」在类型层面就分开，中间没有 shell 可以解释任何字符。

| 决策 | 依据 |
|---|---|
| 只跑脚本文件（`scriptsOnly` 默认开），`-c/--eval/--exec` 一律拒 | 脚本是可读、可 diff、可重跑、可回滚的工件；把代码塞进命令行的调用，人审时看不见 |
| cwd 与脚本都必须落在工作区内 | 词法 + `toRealPath` 两步校验，与 `PathScope` 同一套；`/tmp → /private/tmp` 这类系统软链不会被误判成逃逸 |
| 清空环境变量后只回填白名单 | 默认继承会把 `CORDIS_JAVA_APP_ID` 与网关地址交给模型，一句 `env` 就能读走 |
| 超时按 ppid 递归杀整棵树，先叶子后根 | 只杀直接子进程时，`sh` 拉起的 `python3` 会活下来继续写文件；先杀父则孙进程被 init 接管，ppid 一变再也找不到 |
| 两路输出各自封顶、并发读 | 只读一路会让子进程卡死在 write 上；不封顶则一次 `cat` 打爆上下文预算 |
| 并发闸门用 `Semaphore` | 子进程是重资源，超限应排队，而不是无限起进程 |

杀整棵树依赖 `ProcessHandle`（JDK 9+）或可执行的 `/bin/ps`（JDK 8）。两者都没有时降级为只杀直接子进程，并在日志与 `/health` 的 `execTree` 里写明——**宁可不撒谎**：某些沙箱（例如 macOS 上 setuid 的 `/bin/ps`）会直接拒绝执行，这件事必须能被运维看到。

---

## Agent 层

### AgentService：loop 本体

```
user input
  └─ for step in 1..maxSteps:
       工具快照 → llm.chat(历史, 快照)
         ├─ 无 toolCalls → emit(reply) → AgentResult(ANSWERED)
         └─ 并发执行本轮全部工具 → 结果回填历史 → 下一轮
```

- 整个 loop 运行在**扩展池的单个 worker** 上：模型调用与工具执行均在该 worker 同步进行，主循环全程不参与。
- 工具并发使用 `AgentService` **自带的**小线程池，而非 `scheduler.offload`：loop 已占用一个 worker，若再从该 worker offload 并等待结果，扩展池在等待子任务时可能自锁。
- 事件：`agent/step`、`agent/reply`、`agent/tool`，监听器可获取本次 run 的 `AgentListener`。
- 取消粒度为轮：调用 `AgentCall.dispose()` 后不再开始下一轮，已产生的消息仍会落库。

### ToolService 与工具热插拔

```java
ToolService tools = root.get("agent.tools");
Disposable reg = tools.add(new MyTool());   // 注册
reg.dispose();                              // 下线；下一轮快照中不再出现
```

`add` 返回的 `Disposable` 通常由 `ToolComponent` 作为 effect 交给 fiber 持有，从而使每个工具对应一个 fiber：热卸载与重装完全复用生命周期模型。

### MemoryService

```sql
sessions(id TEXT PK, created_at INTEGER, updated_at INTEGER)
messages(id INTEGER PK AUTOINCREMENT, session_id TEXT, seq INTEGER,
         role TEXT, content TEXT, tool_calls TEXT, tool_call_id TEXT, created_at INTEGER,
         UNIQUE(session_id, seq))
```

- `seq` 由单条 `INSERT ... SELECT COALESCE(MAX(seq),0)+1` 在数据库侧原子分配，并发追加不会重号。
- 一轮对话的多条消息用事务包起来；`loadSync` 发现尾部残缺配对（有 `tool_calls` 没有 `tool` 结果）会截断并 emit `memory/repaired`。

### SessionService：一轮对话的完整生命周期

```java
SessionService sessions = root.get("sessions");
sessions.send("user-42", "我叫小明", listener).completion().join();   // listen 了就是流式
```

`load → loop → save` 在同一个 worker 上顺序执行（节省一个 worker，并避免同一会话的读写分散到两个 worker 上交错执行）。同一 `sessionId` 的轮次在会话锁内串行，不同会话真并发；被打断的轮次只要已经跑出消息就照样落库。落库失败不影响返回结果，仅 emit `session/persist-error`。

### OpenAiLlmClient：流式聚合

SSE 的 `delta.tool_calls` 分片先经 `ToolCallAggregator` 归并为完整 `ToolCall`，再返回给 loop，loop 无需感知是否流式。同时保留「先输出文本再调用工具」的文本内容至历史。

---

## 适配层与工具清单

所有工具均为能力层的薄封装：解析参数 → 调用 `*Sync` 方法 → 输出 JSON。`Tool.run` 本身运行在 worker / toolPool 上，无需再次 offload。

| 工具 | 所属组件 | 需要能力 | 作用 |
|---|---|---|---|
| `list_dir` `read_file` `write_file` `edit_file` `delete_file` `grep` | `agent.fs` | `filesystem` | 沙箱内读写、按行读、精确替换、删除（不递归）、正则搜索 |
| `http_get` `http_post` | `agent.http` | `http` | 过白名单的 HTTP 调用，重定向逐跳校验 |
| `browser_open` `browser_snapshot` `browser_click` `browser_type` `browser_press` `browser_wait` `browser_screenshot` `browser_close` | `agent.browser` | `browser` | 打开页面、取快照、按 `ref` 点击/输入/按键、等待、截图、关页（Playwright 引擎，默认） |
| `cdp_open` `cdp_snapshot` `cdp_click` `cdp_type` `cdp_press` `cdp_wait` `cdp_screenshot` `cdp_close` | `agent.cdp` | `cdp.browser` | 同上 8 个动作，走纯 CDP 引擎（`--enable-cdp`；两套同开时默认仍用 `browser_*`） |
| `run_script` | `agent.shell` | `shell` | 在工作区内执行已落盘的脚本（argv 逐个传递、不经过 shell；`-c` 类内联代码直接拒；超时清理整棵进程树；输出截断） |
| `use_skill` | `agent.skill` | `skills` | 按名字加载技能正文（清单由 `SystemProvider` 拼进 system） |

装配模式统一：

```java
root.registry.use(FileSystemTools.INSTANCE, Maps.of());
root.registry.use(HttpTools.INSTANCE, Maps.of("policy", policy));
root.registry.use(BrowserTools.INSTANCE, Maps.of());
root.registry.use(CdpTools.INSTANCE, Maps.of());
root.registry.use(SkillTools.INSTANCE, Maps.of());
```

依赖（`filesystem` / `http` / `browser` / `cdp.browser` / `skills` 加 `agent.tools`）全部由各自的 `inject()` 声明。`inject()` 决定两点：依赖未就绪时 fiber 停留在 `PENDING`；`apply` 中 `ctx.get(...)` 必然可用（提供者已处于 ACTIVE）。声明在组件上意味着装配处漏写不了，`ToolComponent` 的多个实例也只写一次。

---

## 应用：AgentServer / AgentCli

### 启动

```bash
export CORDIS_JAVA_APP_ID=<你的 OpenAI API Key>
export CORDIS_JAVA_BASE_URL=https://api.openai.com/v1
./scripts/run-agent.sh server [选项]        # 等价于 java -jar target/cordis-java.jar server [选项]
```

脚本只做两件事：挑一个 node 给 Playwright 驱动，然后把剩下的参数原样交给 jar。参数语义全在
`AgentServer` 的解析器里，脚本不复制一份默认值。

| 参数 | 默认 | 说明 |
|---|---|---|
| `--port` | 8787 | `0` = 系统分配 |
| `--bind` | 127.0.0.1 | 绑定地址 |
| `--root` | `./agent-workspace` | 工作区（文件系统沙箱边界） |
| `--skills` | `<root>/skills` | 技能目录 |
| `--allow-write` | 关闭 | 未指定时写与删除全部被拒 |
| `--allow-host <h>` | 无 | 主机白名单，可重复指定；`*` 表示全部放行（仅建议本地调试）。http 与浏览器共用，**本身不装配 http 工具** |
| `--enable-http` | 关闭 | 装配 `http_get`/`http_post`；**不写就不装配**。单独写时策略为 deny-all（工具在但所有请求都被拒，`/health` 的 `httpScope=deny-all`），再配 `--allow-host` 才放行 |
| `--enable-browser` | 关闭 | 装配 8 个 `browser_*` 工具；导航策略复用 `--allow-host` |
| `--browser-channel` | `chrome` | 使用系统 Chrome；置空则使用 Playwright 自带二进制 |
| `--browser-headful` | 无头模式 | 以有界面模式启动，便于观察 |
| `--enable-cdp` | 关闭 | 再装配 8 个 `cdp_*` 工具（纯 CDP 引擎，不依赖 Playwright / node）；导航策略同样复用 `--allow-host`；与 `--enable-browser` 同开时默认用 `browser_*` |
| `--cdp-chrome <path>` | 自动探测 | CDP 引擎用的 Chrome / Chromium / Edge 可执行文件（也可用环境变量 `CORDIS_JAVA_CDP_CHROME`） |
| `--cdp-remote <url>` | 无 | CDP 引擎不启动本地 Chrome，连到外部已运行的浏览器（`http://host:9222`、`host:9222` 或 `ws://...`）；给出后忽略 `--cdp-chrome` / `--cdp-headful` 且与之互斥；关服务只断连接、不杀对端浏览器 |
| `--cdp-headful` | 无头模式 | CDP 引擎以有界面模式启动 Chrome，便于观察 |
| `--allow-exec <prog>` | 无 | 允许模型执行的本机程序名，可重复（`/usr/bin/python3` 会被归一成 `python3`；不接受 `*`）。未配置时不装配 `run_script` |
| `--exec-timeout` | 60000 | 单次执行超时；到点先 TERM 再 KILL，按 ppid 从叶子到根清理整棵树 |
| `--exec-approve` | 关闭 | 命令执行前挂在网页控制台上等人确认（默认 120s 无回应即拒绝）。只在白名单内部生效，必须搭配至少一个 `--allow-exec`；绑非回环地址时 banner 会告警 |
| `--max-steps` | 32 | 单次对话的模型轮数上限；打满后**强制收尾**——不带工具清单再问一次出总结，`stopReason` 仍为 `MAX_STEPS` |
| `--debug` | 关闭 | 观测模式：SSE 推 `stats` 帧（每次模型调用的历史文本量，按 system/user/assistant/tool 分桶，字符口径），`final` 帧与一次性 JSON 附 `requestCharsByStep`（逐次增长曲线）与 `finalRequestChars`（末次请求 = 历史 + system） |
| `--max-steps` `--model` `--base-url` | — | 见 `--help` |

### 把参数放进 cordis.config

启动参数不必每次都敲在命令行上，`run-agent.sh` 会先读配置文件（先找脚本同目录，再找当前目录）：

```bash
# cordis.config —— 键名就是命令行参数去掉 -- 的部分，# 开头整行注释
port = 8787
bind = 127.0.0.1
root = ~/agent-ws                # root / skills 会展开开头的 ~
model = glm-5.3
base-url = http://127.0.0.1:8900/v1
allow-host = *.corp.com, api.example.com   # 逗号分隔，也可分多行写；http 与浏览器共用的白名单
enable-http = true               # 装配 http 工具（不写则不装配；单独写=全拒，配 allow-host 才放行）
enable-browser = true
browser-channel = chrome
enable-cdp = true                # 第二套纯 CDP 引擎；与 enable-browser 同开时默认用 browser_*
# cdp-remote = http://browser:9222   # 连外部已运行的浏览器（给出后忽略 cdp-chrome）
allow-write = true
debug = false
```

```bash
./scripts/run-agent.sh server                      # 全部按文件来
./scripts/run-agent.sh server --port 9000          # 命令行覆盖文件里的 port
./scripts/run-agent.sh server --config /tmp/x.cfg  # 或用环境变量 CORDIS_CONFIG
./scripts/run-agent.sh server --no-config          # 临时忽略配置文件
```

优先级从高到低：**命令行 → cordis.config → 环境变量 → 程序默认值**。实现上只是把文件里的配置
翻译成参数排在命令行参数之前，所以语义完全由 `AgentServer` 的解析器决定，脚本不复制一份默认值。

三个边界行为：

1. **只有 `server` 子命令读配置**。`cli` 的选项集不同（`--session` / `--resume` 等），注入会直接报 unknown option。
2. **布尔项只能靠文件关掉**。`--enable-browser` 这类开关在解析器里是「出现即置 true」，命令行无法取消文件里的 `true`；要关就改文件或加 `--no-config`。
3. **`--allow-host` 是累加的**。文件里的主机列表与命令行给的会合并，不是覆盖——这是解析器的多值语义，不是脚本的取舍。

### 会话记忆（SQLite 持久化）

会话历史落在 **`<root>/memory.db`**（SQLite 文件），重启进程不丢。**会话由客户端传的
`session` 字符串识别**：`/chat` 传同一个 session id 就接上同一段历史，与是否重启无关；
不传 session 则新开随机会话。服务端不设常驻内存缓存：每轮都从库里读问答主干，
所以历史永远与库一致。`/reset` 删除库内历史（等当前轮次跑完再删，避免被落库写回）。配套的
`AgentCli --resume` 会读回上次保存的 session id（存在当前目录 `.agent-cli-session`），
服务端重启后也能续上上回的对话。

**发给模型的历史只含问答主干**：`messages` 表的 `qa` 列标记每行身份——`1` =
用户问题与模型终答，`0` = 工具调用过程（带 `tool_calls` 的 assistant、tool 结果）。
所有消息都**全文**落库（`content` 列存原始信息，含网页/文件原文），但每轮重发给
模型的只有 `qa=1` 的问答主干——工具返回的大段原文不再反复计 token，长会话负担不随
轮次滚雪球；过程原文仍留在库里，需要回溯时可查（`MemoryService.load` 读全量档案视图）。

### 接口

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/` | 网页控制台（单文件 HTML，与 API 同源；classpath 资源 `web/index.html`） |
| GET | `/health` | 模型、记忆文件（`memory` 字段）、可见工具、技能数、写入策略、会话数、`http`/`httpScope`（`all`|`allowlist`|`deny-all`）、`browser`/`browserScope`/`browserPages`、`cdpBrowser`/`cdpScope`/`cdpPages`/`cdpMode`（`local`|`remote`）/`cdpRemote`（仅 remote）/`cdpConnected`、`browserDefault`（`playwright`|`cdp`）、`exec`/`execScope`/`execAllow`/`execTree`/`execApprove`（人审开着时另有 `execApproveTimeoutMs`、`execPending`） |
| POST | `/chat` | `{"session":"可选","message":"...","stream":false}` → `{"session","answer","stopReason","steps","toolCalls","elapsedMs","events"}` |
| POST | `/chat` | 加 `"stream":true` 或 `Accept: text/event-stream` → 逐帧 `data: {"type":...}` |
| POST | `/reset` | `{"session":"..."}` 删除该会话的库内历史与内存缓存 |
| POST | `/stop` | `{"session":"..."}` → `{"session","stopping":true|false}` 打断该会话正在跑的一轮；被打断的那次请求以 `stopReason:CANCELLED` 收尾 |
| POST | `/history` | `{"session":"..."}` → `{"session","count","messages":[{"role","content"}]}` 回放问答主干（qa=1，工具过程不返回） |
| GET | `/sessions` | → `{"count","sessions":[{"id","title","createdAt","updatedAt","messages"}]}` 会话列表，最近活跃在前；`title` 取首条用户消息（压成一行、超 40 字截断） |
| GET | `/vendor/marked.umd.js` | 页面依赖的第三方静态资源；白名单（不参与拼 classpath 路径），`Content-Type` 与一天缓存由服务端给 |
| GET | `/files?path=素材` | → `{"path","entries":[{"name","type":"dir|file","sizeBytes"}]}` 列一层目录（不递归），`path` 省略即工作区根；走同一套沙箱，越界与不存在都回 400 |
| POST | `/reveal` | `{"path":"素材/产品说明.md"}` → `{"path","target","opened":true}` 让系统文件管理器打开它所在的目录（访达 `open -R` 选中）；越界 400、不存在 404、没有图形界面 500 |
| GET/HEAD | `/media?path=素材/架构图.png` | 按白名单 MIME 供出工作区图片（png/jpg/jpeg/gif/webp/svg/bmp/ico/avif，≤ 32 MB）：固定 `Content-Type` + `X-Content-Type-Options: nosniff`、`Cache-Control: no-store`；SVG 另加 `Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; sandbox`；HEAD 回 `X-Media-Size`。路径走同一套沙箱，越界 400、类型不在白名单 415、超过 32 MB 413 |
| GET | `/approvals` | 待审命令：`{"timeoutMs","pending":[{"id","program","command","cwd","requestedAt","waitedMs","argv"}]}`；未开 `--exec-approve` 时回 400（端点存在但明确告诉你没人会批） |
| POST | `/approvals` | `{"id":"...","allow":true}`（`allow` 为 false 即拒绝） → `{"ok","id","allow"}`；id 未知或已判过回 404 |

SSE 帧类型：`step`（进入第 n 轮，带当前工具快照）、`stats`（仅 `--debug`，每次模型调用前的历史文本量）、`tool_start`、`tool`（工具结果）、`final`、`error`。`final` 的 `stopReason` 有三个值：`ANSWERED`、`MAX_STEPS`、`CANCELLED`（被 `/stop` 打断，`answer` 为空）。

### 打断

`POST /stop` 只置取消标记，立刻返回，收尾由那条正在跑的 `/chat` 连接自己完成。**粒度是轮不是毫秒**：正在进行的模型调用与工具执行不会被打断，loop 在当前这次调用返回后的下一个轮次边界退出——历史因此总是停在 `tool_calls` 与 tool 结果配对完整的位置。

取消路径比正常结束时多做两件事：等 `AgentCall.finished()`（`completion` 被 `dispose` 立刻打失败，但 worker 还在收尾，此时碰 `history` 就是与它并发写）、自己拼一个 `CANCELLED` 结果（loop 抛的是异常，轮次与工具次数只能从监听器里数）。被打断的轮次照样落库并收敛为问答主干：用户的问题与已跑完的步骤是真实发生的，下一轮看得见它们，工具过程依旧不重发。

### 并发模型

锁仅保护单个会话的 `history`：同一会话串行，不同会话可真正并发。过程事件通过每次 run 独立的 `AgentListener` 传递，天然按次隔离，无需全局串行。另有一张 `running` 表记着「会话 → 当前 run 的句柄」，只给 `/stop` 用；会话内串行保证一个会话至多一条。

### AgentCli

```bash
./scripts/run-agent.sh cli [url] [--no-stream] [--session id] [--resume]
```

默认读取 SSE 并逐帧输出；`--no-stream` 回退为一次性 JSON；`--session` 显式指定会话；
`--resume` 续用上次保存的会话 id；内置 `/help` `/health` `/history` `/reset` `/approve`
`/deny` `/exit`。

**执行审批不用开关**：客户端始终按「支持审批」的方式运行——守护线程轮询 `GET /approvals`
（有待审 700ms、空闲 2s，服务端没开 `--exec-approve` 时该端点回 400，降频到 10s 并保持沉默）。
模型每次要执行命令时，终端停下来问 `允许执行? [y/N]`，只有明确的 `y`/`yes` 才放行，回车即拒；
服务端超时（默认 120s）自动拒绝。这样 CLI 与服务端的配置不需要对齐，任一侧换了配置都不会让
另一半静默失效。

能不能当场问，只看两件事：**这一轮正跑着**（主线程阻塞在读 SSE，stdin 空着）**且 stdin 锁现在
没被 REPL 攥着**（`tryLock`）。判据里没有 `System.console()`——IDE 的运行窗口、桌面客户端里的
shell 都让它返回 `null`，可 stdin 照样能读，用它当判据会把「人明明坐在终端前」误判成管道，只剩
一句 `/approve` 提示。真正的判据是「读得到一行吗」：`readLine()` 返回 `null`（管道读完、被重定向到
`/dev/null`）时才退回 `/approve`、`/deny`，绝不让人对着一个不会再响应的提示等超时。

已验证的路径：内联 `y` → `✓ 已允许执行` 且命令真跑出 stdout；内联 `n` → 模型收到 `denied` 与
hint；`/approve`、`/deny` → 同样生效，且提示先于口令打印（这一条在加 `tryLock` 之前是坏的：
`REPL` 空转时持锁阻塞在 `readLine` 上，审批线程永远拿不到锁，30 秒一声不响）；服务端未开审批 →
CLI 完全静默、命令直接执行。

**Ctrl-C 也能打断**，且两种模式都行：跑着的时候按下 → 客户端自己发 `POST /stop`，然后**继续读完**这条流
（所以要看到终答那段才回到提示符），打印 `⏹ 已停止` 与 `CANCELLED，n 轮`；空闲时按下 → 退出；
对话中连按两下 → 不等了，直接 `exit 130`。

为什么不用默认的“杀进程”：默认 SIGINT 会直接砸掉客户端，服务端**感知不到**断连，会抱着这一轮跑到
`maxSteps` 才停——白烧 token，而且照样落库。握手改成了显式 `/stop`，两边看到的是同一个收尾点。
信号接管用 `sun.misc.Signal`（JDK 没有公开的 SIGINT 拦截 API）；Windows 等拿不到的环境下装不上就
退回默认行为，启动时会提示一句。

### 网页控制台
<img width="2728" height="1796" alt="image" src="https://github.com/user-attachments/assets/9a6cb5f9-9571-4a9c-a559-6f48878aab65" />

命令行交互不适合演示与长文阅读，而服务端已经把 `/chat`（SSE）、`/health`、`/reset`、
`/history`、`/sessions` 都备好了——**再加一个前端工程是浪费**。这里只做了一页：
`src/main/resources/web/index.html`，单文件、零依赖、零构建，由 `AgentServer` 在根路径直接吐出。

它带来三个结构性好处：

1. **同源**。页面用相对路径打 `/chat`，不需要 CORS、不需要反向代理，也不用额外进程。
2. **无构建链路**。没有 npm、没有打包产物；改一行样式重新编译即生效，`jar` 里就是最终产物。
3. **零协议转换**。浏览器手写 SSE 解析（`ReadableStream` 按 `\n\n` 切帧），与服务端帧格式一一对应；
   换成任何 HTTP 客户端都能复用同一套接口。

功能分成三栏：

- **左栏**是历史会话列表（`GET /sessions`），每项显示标题、消息数与相对时间，最近活跃的在前。
  标题不是另存的字段，而是**该会话第一条用户消息**——SQL 里用相关子查询取 `seq` 最小的 user 行，
  再在 Java 侧压成一行、超过 40 字截断。这样不必新增表结构，也不必在写入路径上维护「标题」这一列，
  代价是列表查询多做一次索引命中。列表在每轮对话结束（收到 `final`）和重置后自动刷新。
- **中间栏**是对话本身：头部摘要（模型与工具数）、对话流、输入框。工具调用折叠在 `<details>` 里，
  默认只显示工具名；一轮结束的页脚给出停止原因、轮数、工具次数与耗时。
  终答按 markdown 渲染（`marked`，只对「原始 HTML」这一类 token 转义，所以模型输出里的裸 `<script>` /
  `<img onerror>` 只会显示成字面量；不能改成先转义整段源码——那样代码块和行内 `code` 里的 `& <` 会被
  二次转义，页面上就会看到 `&lt;svg` 而不是 `<svg`。`javascript:` 链接降级成 `#`，外链加
  `target=_blank rel=noopener`）。工具结果保持纯文本，那是排查用的原文。
- **右栏**是工作区文件树（`GET /files`，一次一层、不递归），默认只展开根目录，点目录才去读它的下一层，
  读过的层折叠再展开不再请求；「刷新」折回只展开根并重读。列目录复用 `FileSystemService.listSync`，
  所以树里的路径与 agent 能读到的范围一致——不会出现「树里有、模型读不到」。
  **每轮收尾自动同步一次**（`final` 与 `error` 都算）：agent 刚建/删的文件不用手点刷新就能看到；
  重建前先记下摊开的目录路径，读完按原样铺回去，所以刷新不会把用户展开的层级收掉，折叠着的仍折叠。
  悬停任一行会现出「前往」：`POST /reveal` 交给系统文件管理器打开它所在的目录（访达里选中该项）。
  服务端先用同一套沙箱解析路径再 `open -R`，参数逐个传给 `ProcessBuilder`，所以这个按钮
  既不会变成「用 HTTP 打开任意本地路径」的后门，也不会被文件名里的空格/引号注入。
- **停止**：跑的时候「发送」旁边才出现红色的「停止」（平时不占位，避免一个永远点不动的按钮），
  点击即 `POST /stop`，按钮转「停止中…」等 `final` 帧收尾——界面不自己把这一轮收掉，因为
  服务端要等手上这次模型调用/工具执行跑完才停，自说自话地关掉会掩盖真实状态。
- **字数观测**只有服务端开了 `--debug` 才出现：每次模型调用前的一行 `↳ 请求 1,234 字符历史 + system 320：
  user 18 · assistant 900 · tool 133 · 4 条`，页脚额外给出「单次请求峰值」。没开 `--debug` 时服务端不发
  `stats` 帧，这些行连同峰值自然消失——页面不额外做开关，跟着服务端走。
- **命令审批**只有服务端开了 `--exec-approve` 才出现：输入框上方弹出一条卡片，给出**解析后**的完整命令行、
  程序名、cwd、已等秒数与超时倒计时，两个按钮「允许执行 / 拒绝」。它不挂在对话流里，而是一个独立资源
  （`GET /approvals` 轮询，有待审时 900ms、空闲 2s），因为一笔审批不属于某一条 SSE 流：同一轮里连发两条命令、
  或者命令压根不是这个页面发起的，都得看得见。点完按钮立刻重新拉一次，不等下一个轮次；只改文本不抢焦点——
  面板出现时用户可能正在输入框里打字。`/health` 的 `execApprove` 不是 `web` 时页面根本不轮询。

顶部「＋ 新会话」生成一个新的 `web-xxxxxx` id 并清屏；点列表里的任一会话切换过去；每项右侧的 `×`
（悬停或键盘聚焦时出现，触屏下常显）删掉该会话的全部历史，删的若是当前会话会自动换成一个新 id；
底部的「重置」等价于删除当前会话但保留 id。两者都走 `POST /reset`，确认框在前端拦一道。
标题栏的「批量」进入批量模式：每行前面出现勾选框，点整行即选中/取消（不切会话），顶部批量栏给出
「已选 n / 总数」、全选/取消全选、删除所选与「完成」；删除前弹一次确认框，逐条串行 `POST /reset`
后以 `/sessions` 回读为准，失败的会话留在列表并保持选中；当前会话被删掉时自动换一个全新会话，
全部成功后自动退出批量模式。
会话 id 存 `localStorage`（`cordis.session`），与命令行共用同一个 id 时打开页面会自动回放问答主干。
窄屏（≤960px）文件树收成右侧抽屉，由头部「文件」按钮唤起、抽屉内 `×` 收起；≤720px 左栏退化成可横向滚动的条，不占高度。

已知取舍：终答渲染 markdown，但不做语法高亮——多一份静态资源只为代码块的颜色，不值；工具结果与用户消息仍是纯文本，那是排查时的原文。

**图片呈现**：终答里 Markdown 引用工作区图片（`![说明](素材/架构图.png)`）会被改写成同源 `/media?path=...` 直接渲染，模型生成的 SVG/PNG 与浏览器截图都适用；截图/写图工具的结果卡片自动出缩略图；文件树里的图片文件点行直接预览。点任意图片开大图查看器：适应/1:1 切换、←/→ 翻同轮图库、Esc 或点空白关闭，顶栏给出文件名、路径、像素尺寸与大小，另有「复制路径」「下载」。`BASE_SYSTEM` 里也写了图片引用约定，模型生成图片后知道怎么用 Markdown 指给它。

### 在自有代码中装配

不起 `AgentServer`、直接把框架当库用时的最小装配：

```java
Context root = Context.root();   // 内置 Scheduler：cordis-main-loop + cordis-worker

// 能力：SQLite + 文件系统（写操作默认拒绝，须显式提供 ApprovalGate）
root.registry.use(SqlitePlugin.INSTANCE, Maps.of("url", "jdbc:sqlite::memory:"));
root.registry.use(FileSystemPlugin.INSTANCE, Maps.of(
        "root", "/tmp/agent-ws",
        "approval", (ApprovalGate) request -> true));         // 生产环境应替换为真实审批实现

// agent：需要一个 LlmClient 实现
root.registry.use(AgentPlugin.INSTANCE, Maps.of(
        "llm", new OpenAiLlmClient(...),
        "maxSteps", 32,
        "system", "你是一个谨慎的助手"));

// 工具：每个工具对应一个 fiber，dispose 即下线
root.registry.use(FileSystemTools.INSTANCE, Maps.of(),
        Maps.of("filesystem", true, "agent.tools", true));
root.registry.use(new ToolComponent(new MyTool()), Maps.of(),
        Maps.of("agent.tools", true));                        // 自定义工具采用相同方式

// 全部就绪后直接运行 loop
AgentService agent = root.get("agent");
AgentResult result = agent.run(Collections.emptyList(), "读一下 README.md").completion().join();
```

> `cordis.agent.fs` 中的具体工具类（`ReadFileTool` 等）为包私有，统一由
> `FileSystemTools` 注册；新增自定义工具时，实现 `Tool` 并由 `ToolComponent` 包装。
>
> 想一次装齐 agent + 会话层 + 文件/技能工具，用 `AgentKitPlugin`；出网能力用
> `HttpKitPlugin`（`policy` 为空时它自己不装任何东西）。

---

## 线程模型与编码约定

编写插件时需遵循四条约定：

1. **主循环只做决策**。可能阻塞的操作一律调用 `scheduler.offload(...)`，或采用 `HttpService` 的原生异步回调。
2. **`Service` 构造必须在主循环**（`ctx.provide` 会断言）。因此 `applyAsync` 的模式始终为「扩展池准备 → `then` 回主循环构造」。
3. **`*Sync` 只能在 worker 上调用**。在主循环调用会 fail-fast；该规则使「在监听器中读取文件」这类操作立即成为显式错误。
4. **清理逻辑交给 effect**。`apply` 返回的 `Disposable` 与 `ctx.on(...)` 的返回值均由 fiber 逆序回收，无需在插件内另行管理生命周期。

---

## 日志

划分原则：**程序输出走命令行，运行期事件走 slf4j**。

| 输出者 | 通道 | 理由 |
|---|---|---|
| `cordis.demo.*` 的断言与演示 | `System.out` / `System.err` | 输出格式即为契约：`java -cp ... Demo && echo ok`，`[PASS]` / `[FAIL]` 由脚本 grep 校验 |
| `AgentCli` | `System.out` | 其本身即交互式 UI |
| `AgentServer` 的 `--help`、启动 banner | `System.out` | 一次性、面向人工阅读的控制台输出 |
| `AgentServer` 参数错误 / 启动失败 | `System.err` + 非 0 退出码 | 使参数错误在 shell 中体现为执行失败 |
| 框架运行期（`core` / 能力层 / `agent` / `app` 请求处理） | slf4j | 输出目标、级别与格式应由装配方决定，库不应硬编码 stdout |

框架代码仅依赖 `slf4j-api`（编译期），`slf4j-simple` 仅为 `runtime` 便捷 binding；替换 logback / log4j2 / jul 只需更换该依赖，业务代码无需改动。

`slf4j-simple` 默认级别为 INFO 且不输出时间戳，生产环境建议配置：

```bash
java -Dorg.slf4j.simpleLogger.showDateTime=true \
     -Dorg.slf4j.simpleLogger.dateTimeFormat='yyyy-MM-dd HH:mm:ss.SSS' \
     -jar target/cordis-java.jar server
```

级别约定：

| 级别 | 用在 |
|---|---|
| ERROR | 框架内部不可恢复：主循环任务抛出、fiber 挂载/卸载失败、`handle` 之外必须留痕的异常 |
| WARN | 降级但继续：监听器抛错、事务回滚/复原失败、HTTP 500、浏览器预热失败 |
| INFO | 一次性生命周期事实：workspace 就绪、技能数、driver 启动与耗时、浏览器预热完成（CDP 引擎另打 `cdp browser up: chrome=… headless=… startup=…ms` 或 `remote=… ws=… startup=…ms`） |
| DEBUG | 高频或纯诊断：连接建立、临时文件清理失败、driver 关闭 |

---

## 安全模型

所有默认值均为关闭，需显式启用：

| 关口 | 默认 | 启用方式 |
|---|---|---|
| 文件写入/删除 | 拒绝一切 | `--allow-write`，或装配时传 `(ApprovalGate) request -> true` |
| 文件读取范围 | 工作区沙箱 | `FileSystemPlugin` 的 `root` |
| HTTP 出网 | 不装配工具；装配后仍为 deny-all（`--enable-http` 单独用时） | `--enable-http` + `--allow-host` / `HttpTools` 的 `policy` |
| 浏览器导航 | 不装配工具；装配后仍为 deny-all | `--enable-browser` / `--enable-cdp` + `--allow-host`（两套引擎共用同一份白名单） |
| 执行本机进程 | 不装配工具 | `--allow-exec <program>` / `ShellTools` 的 `policy` |
| 命令人审 | 不审（只看白名单） | `--exec-approve`：每条命令执行前挂在网页控制台（或 AgentCli 终端）等人表态 |
| 浏览本机文件 | 始终拒绝 | `file://` / `data:` 直接拒绝 |

设计取舍：**允许模型自行构造 URL 等同于授予内网访问能力**，因此网络能力默认不存在，而非存在但受限。四道关口（fs / http / browser / shell）相互独立，可按需单独启用；`--enable-cdp` 只是把浏览器关口换成另一套引擎，白名单与 `file://` 拒绝规则完全一样。

命令执行是唯一能写到工作区**之外**的关口，所以它的默认值最严：不装配即不存在；装配后仍只准跑白名单里的程序、只准跑工作区内的脚本文件，并清空环境变量（只继承 `PATH`/`HOME`/`LANG` 等）——默认继承会把网关地址与 appId 一并交给模型。

白名单管的是“哪些程序可能被跑”，它答不了“这一次该不该跑”——脚本内容每次不同，同一句 `python3 tools/x.py` 昨天无害、今天可能在扫凭证。所以还有第二道：`--exec-approve` 把每一条命令先挂在网页控制台上，等人点“允许执行”。审的是**解析后**的命令（绝对脚本路径 + 相对工作区的 cwd），而且这道卡在沙箱判定之后、取并发槽之前——等人不能占着子进程名额。没人表态超时即拒（默认 120s，`ApprovalBoard.DEFAULT_TIMEOUT_MS`），`close()` 会立刻叫醒等待中的请求。绑非回环地址时启动 banner 会告警：人审一旦能远程点，等于把执行权交给网内所有人。

---

## 验证与回归

全部 demo 均由 `main` 方法与断言构成，不依赖测试框架：

```bash
for d in LifecycleDemo TenantDemo HttpDemo SqliteDemo SseDemo AgentDemo MemoryDemo \
         AgentHardeningDemo FsAgentDemo SkillAgentDemo ShellDemo AgentServerDemo HttpToolDemo \
         BrowserToolDemo CdpBrowserToolDemo; do
  java -cp target/cordis-java.jar cordis.demo.$d > /dev/null 2>&1 && echo "$d ok" || echo "$d FAILED"
done
```

`BrowserToolDemo` 依赖 node，而 fat jar 里没有它；先跑一次 `./scripts/install-browser-deps.sh --dist target`，否则这一条会 FAILED。`CdpBrowserToolDemo` 不需要 node / Playwright 驱动，只要本机有 Chrome / Chromium / Edge。

| Demo | 验证内容 |
|---|---|
| `LifecycleDemo` | 14 步装配全过程：依赖驱动挂载、撤销服务后的级联卸载、重新装配自动恢复 |
| `TenantDemo` | `isolate` 分支隔离、同名服务互不可见、分支卸载不污染其他租户 |
| `SqliteDemo` | 两段式初始化、依赖顺序无关、参数化查询、事务 |
| `HttpDemo` | OkHttp 并发（10×200ms 总耗时接近单次）、超时、错误码 |
| `SseDemo` | SSE 逐事件、主循环零阻塞、主动取消、错误路径 |
| `AgentDemo` | 脚本 LLM 打通 loop、工具热插拔、取消、流式分片聚合 |
| `MemoryDemo` | 对话落库、业务插件重装后历史仍在、`tool_calls` 往返无损 |
| `AgentHardeningDemo` | 工具异常回填合法 JSON、轮次事务、残缺配对自修复 |
| `FsAgentDemo` | 沙箱/审批/大小上限 + 真实模型「读取 → 修改 → 再读取」（section 3 在缺少 `CORDIS_JAVA_APP_ID` 时自动跳过） |
| `SkillAgentDemo` | 扫描、清单、窗口续读 + 「清单 → 选择 → 加载正文 → 读资源」（section 3 同样自动跳过） |
| `ShellDemo` | 命令执行的底线：argv 不经 shell、禁内联代码、只跑工作区脚本、cwd 沙箱、环境变量清洗、超时杀树、输出截断、主循环 fail-fast（31 条） |
| `AgentServerDemo` | `/health` 三态、流式与双会话并发的事件隔离、浏览器工具装配四态（5+3+4 条）、命令执行四态（默认不装 / 白名单装 / 策略拒绝 / 禁内联代码）、人审四态（未开 / 待审可见 / 允许后真跑 / 拒绝与超时都回 `denied`） |
| `HttpToolDemo` | 13 条断言，覆盖白名单、`*` 全开、重定向逐跳、截断、二进制、POST 回显、热插拔 |
| `BrowserToolDemo` | 13 条断言，覆盖本地表单页 open→ref→type→click→读取 JS 执行结果、异步等待、截图、`file://` 与白名单拒绝、多页隔离 |
| `CdpBrowserToolDemo` | 16 条断言，纯 CDP 引擎同一条链路：open/ref 解析、type+click 读 JS 结果、真实 keydown、异步等待、confirm 弹窗自动确定、链接点击导航、截图、`file://` 与白名单拒绝、多页隔离与关闭 |
| `OpenAiAgentDemo` | 真实模型（需 `CORDIS_JAVA_APP_ID`）：多步 loop、流式与非流式结果一致性校验 |

实测数据：Playwright 首次 `create` 8875ms、`launch` 3674~4302ms、`navigate` 913~4095ms；`PLAYWRIGHT_BROWSERS_PATH` 为空时 `channel=chrome` 仍可正常使用（Chrome 158）。

---

## 已知限制

- **未移植 `symbols.intercept`**：TS 用它在本分支覆盖服务配置；本范例无消费方，故不提供表面生效、实际无消费方的 API。
- **同一 session 的并发 `send` 未串行化**：`seq` 不会重复（数据库侧原子分配），但对话语义可能交错。需要严格串行时由调用方按 `sessionId` 加锁。
- **skill 变更需重装插件**：未实现文件监听，重扫依靠 fiber reload。
- **浏览器反爬为客观限制**：百度 `/s?wd=` 会返回安全验证页或导航超时，搜狗可正常使用。结构化数据（如天气）应使用官方 API，浏览器仅用于必须执行 JS 的页面。
- **Playwright 体积**：`driver-bundle` 218MB，不应打包进 fat jar；生产镜像建议预装浏览器并设置 `PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD=1`。不想带 node / Playwright 时改用 `--enable-cdp`：只需要镜像里有一个 Chrome / Chromium。
- **CDP 引擎的边界**：仅 Chromium 内核、无自动等待重试、跨进程 iframe 取不到；两套同开默认走 Playwright，需要「少一个 node 运行时」时才切到 `cdp_*`。
- **未集成 JUnit**：验证依赖 demo 内断言，无 CI 集成；如需可在 pom 中引入 surefire 与 JUnit 4。

---

## 目录结构与阅读顺序

```
src/main/java/cordis/
  core/      ← 优先阅读：Context → Fiber → Scheduler → Promise → EventsService
  sqlite/    ← 两段式 `applyAsync` 的最简范例
  http/      ← 原生异步桥接 + SSE + 白名单
  fs/        ← 沙箱与审批
  skill/     ← 清单/正文分离
  browser/   ← 共享 PageSnapshot；browser/playwright/ ← Playwright 引擎；browser/cdp/ ← 纯 CDP 引擎
  agent/     ← loop、工具、记忆、会话
  agent/*/   ← 工具适配层（薄封装）
  app/       ← AgentServer / AgentCli
  demo/      ← 各能力均配有可执行断言
```

推荐顺序：`LifecycleDemo` → `core` 五个类 → `SqliteDemo` + `SqlitePlugin` → `HttpDemo` → `AgentDemo` → `AgentServer`。

---

## 依赖与版本选择

| 依赖 | 版本 | 选型依据 |
|---|---|---|
| JDK | 8 | 目标基线；`maven.compiler.source/target = 1.8` |
| `sqlite-jdbc` | 3.21.0.1 | 纯 Java 实现、无本地库依赖，支持内存库与文件库 |
| `okhttp` | 3.14.9 | 4.x 起改用 Kotlin 实现并引入 `kotlin-stdlib`；本项目仅需 `enqueue` 异步回调 |
| `jackson-databind` | 2.17.2 | 仅用于 wire 层（OpenAI 兼容协议）；2.17 为 Java 8 基线，3.x 要求 JDK 17 |
| `playwright` | 1.65.1 | 官方主 pom 仍为 source/target 8；1.64+ 提供 `ariaSnapshot(AI)` 与 `getByRef` |
| `slf4j-api` | 2.0.17 | 日志门面，2.x 基线 Java 8；框架仅依赖 API，不绑定实现 |
| `slf4j-simple` | 2.0.17 | `runtime` scope 的便捷 binding（输出至 stderr），供 demo 与 AgentServer 直接运行；作为库引入时应替换为自有实现 |
| `marked` | 18.0.5（前端，vendored） | 网页控制台的 markdown 渲染；UMD 单文件 42KB，进 `src/main/resources/web/vendor/`、由 `/vendor/` 路由供出，不走 CDN（本地/离线可用） |

内核除了 `slf4j-api` 不依赖任何第三方库：`cordis.core` 其余只用 JDK 的 `java.util.concurrent` 与函数式接口。
