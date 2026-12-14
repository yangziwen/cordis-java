package cordis.app;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

/**
 * {@link AgentServer} 的控制台客户端：逐行输入，实时看到每一轮与每次工具
 * 调用，然后打印终答。零第三方 HTTP 依赖（{@code HttpURLConnection}）。
 *
 * <pre>
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.app.AgentCli
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.app.AgentCli http://127.0.0.1:9000
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.app.AgentCli --no-stream
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.app.AgentCli --session my-job
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.app.AgentCli --resume
 * </pre>
 *
 * <p>默认走 SSE：服务端每发生一个过程事件就推一帧，客户端立刻打印——长工具
 * 调用时不会盯着一片空白等；{@code --no-stream} 退回一次性 JSON。
 *
 * <p>会话 id 默认由本进程随机生成，并写入当前目录的 {@code .agent-cli-session}；
 * 下次 {@code --resume} 读回同一个 id 接上同一段历史。服务端历史持久化在
 * SQLite（{@code <root>/memory.db}），所以<b>服务端重启后同一 session id
 * 依然能接上上回的对话</b>；{@code --session} 则每次显式指定。
 *
 * <p>内置命令：{@code /help}、{@code /health}、{@code /history}、{@code /reset}、
 * {@code /approve}、{@code /deny}、{@code /exit}。对话中按 Ctrl-C 打断当前一轮（走
 * {@code POST /stop}，与服务端粒度一致：当前这次模型调用/工具执行结束后停下），
 * 空闲时 Ctrl-C 退出；对话中连按两下直接退出。
 *
 * <p><b>执行审批</b>：服务端开了 {@code --exec-approve} 时，模型每次要执行命令都会
 * 挂在 {@code /approvals} 上等人表态。本客户端始终按“支持审批”的方式运行：守护线程
 * 轮询那个端点，有待审就在终端里问一句 {@code 允许执行? [y/N]}，不答则等服务端超时
 * 自动拒绝。服务端没开审批时那个端点回 400，客户端不会因此报错。
 */
public final class AgentCli {

    private static final ObjectMapper JSON = new ObjectMapper();

    /** 服务端没开审批（{@code GET /approvals} 回 400）时的轮询间隔 */
    private static final long DISABLED_POLL_MS = 10_000L;

    /** 有请求在等时的轮询间隔：人正等着，问得勤一点 */
    private static final long PENDING_POLL_MS = 700L;

    /** 空闲时的轮询间隔 */
    private static final long IDLE_POLL_MS = 2_000L;

    private final String baseUrl;

    private final String session;

    /** 是否走 SSE；{@code --no-stream} 时为 false */
    private final boolean stream;

    /**
     * 与 REPL 共用的 stdin。
     *
     * <p>不能另建一个 reader：两个 reader 抢同一个流时，一个会把另一个的输入
     * 预读进自己的缓冲区，输的那一行就消失了。
     */
    private final BufferedReader stdin;

    /**
     * 读一行的锁：空闲时归 REPL，跑一轮时归审批线程，两边不能同时读。
     *
     * <p>用 {@link ReentrantLock} 而不是 {@code synchronized}，是因为 REPL 会在
     * 持锁状态下一直阻塞在 {@code readLine()} 上（那就是它空闲时的样子）。审批
     * 线程必须能 {@code tryLock} 失败后立刻退化成"只提示、等 /approve"，
     * 而不是排在那把锁后面等用户敲下一句话。
     */
    private final ReentrantLock stdinLock = new ReentrantLock();

    /** 是否有一轮正在跑：Ctrl-C 靠它分派“打断”还是“退出” */
    private volatile boolean busy;

    /** 已经发过 /stop 了（第二次 Ctrl-C 不再等） */
    private final AtomicBoolean stopRequested = new AtomicBoolean();

    /** 已经问过或已交给 /approve 的命令 id，同一条不重复追问 */
    private final Set<String> seenApprovals = Collections.synchronizedSet(new LinkedHashSet<String>());

    /**
     * 空闲态下发现待审命令时记下的 id，交给 {@code /approve} 与 {@code /deny}：
     * 那时候主线程正停在 {@code 你>} 上读 stdin，审批线程再去读就是在抢输入。
     */
    private volatile String pendingApproval;

    private AgentCli(String baseUrl, String session, boolean stream, BufferedReader stdin) {
        this.baseUrl = baseUrl;
        this.session = session;
        this.stream = stream;
        this.stdin = stdin;
    }

    public static void main(String[] args) throws Exception {
        String baseUrl = "http://" + AgentServer.DEFAULT_HOST + ":" + AgentServer.DEFAULT_PORT;
        String session = null;
        boolean stream = true;
        boolean resume = false;
        for (int i = 0; i < args.length; i++) {
            String arg = args[i];
            if ("--no-stream".equals(arg)) {
                stream = false;
            } else if ("--session".equals(arg)) {
                if (i + 1 >= args.length) {
                    System.err.println("[agent-cli] --session needs a value");
                    System.exit(2);
                    return;
                }
                session = args[++i];
            } else if ("--resume".equals(arg)) {
                resume = true;
            } else if ("--help".equals(arg) || "-h".equals(arg)) {
                printUsage();
                return;
            } else if (!arg.startsWith("--")) {
                baseUrl = arg;
            } else {
                System.err.println("[agent-cli] unknown option: " + arg);
                System.exit(2);
                return;
            }
        }
        boolean resumed = false;
        if (session == null || session.trim().isEmpty()) {
            if (resume) {
                String saved = readSessionFile();
                if (saved != null && !saved.isEmpty()) {
                    session = saved;
                    resumed = true;
                }
            }
            if (session == null || session.trim().isEmpty()) {
                session = "cli-" + Long.toHexString(System.nanoTime());
            }
        }
        AgentCli cli = new AgentCli(trimSlash(baseUrl), session.trim(), stream,
                new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));
        saveSessionFile(cli.session);

        System.out.println("agent cli → " + cli.baseUrl + "  (session " + cli.session
                + (cli.stream ? ", stream" : ", json")
                + (resumed ? ", 续接上次历史" : "") + ")");
        System.out.println("/help 看命令，/exit 退出，对话中 Ctrl-C 打断当前一轮");
        System.out.println();
        cli.installInterruptHandler();
        // 审批不靠开关：服务端没开就是空转，开了就能用。这也意味着 CLI 与服务端
        // 不需要很“同步地”配置，换一边不会让另一半静默失效
        cli.watchApprovals();

        while (true) {
            System.out.print("你> ");
            System.out.flush();
            String line = cli.readLine();
            if (line == null) {
                System.out.println();
                return;                                        // Ctrl-D
            }
            String message = line.trim();
            if (message.isEmpty()) {
                continue;
            }
            if ("/exit".equals(message) || "/quit".equals(message)) {
                return;
            }
            if ("/help".equals(message)) {
                System.out.println("  /health  查看服务状态（模型、工具、技能数）");
                System.out.println("  /history 回放本会话的问答历史（用户问题与模型终答）");
                System.out.println("  /reset   清空本会话历史");
                System.out.println("  /approve 允许执行已挂起的命令（空闲时才需要手敲）");
                System.out.println("  /deny    拒绝执行已挂起的命令");
                System.out.println("  /exit    退出");
                System.out.println("  Ctrl-C   对话中：打断当前一轮（停在轮次边界）；空闲时：退出");
                System.out.println("  当前模式：" + (cli.stream
                        ? "SSE 流式（启动时加 --no-stream 可关闭）"
                        : "一次性 JSON（--no-stream）"));
                System.out.println("  执行审批：服务端开了 --exec-approve 时，命令会停下来等你回 y/N");
                continue;
            }
            if ("/approve".equals(message) || "/deny".equals(message)) {
                cli.decidePending("/approve".equals(message));
                continue;
            }
            if ("/health".equals(message)) {
                System.out.println(pretty(cli.get("/health")));
                System.out.println();
                continue;
            }
            if ("/reset".equals(message)) {
                ObjectNode body = JSON.createObjectNode();
                body.put("session", cli.session);
                System.out.println(pretty(cli.post("/reset", body.toString())));
                System.out.println();
                continue;
            }
            if ("/history".equals(message)) {
                cli.history();
                continue;
            }
            cli.chat(message);
        }
    }

    private static void printUsage() {
        System.out.println("用法: cordis.app.AgentCli [服务地址] [选项]");
        System.out.println();
        System.out.println("  服务地址                 默认 http://" + AgentServer.DEFAULT_HOST
                + ":" + AgentServer.DEFAULT_PORT);
        System.out.println("  --session <id>           固定会话 id，默认本进程随机生成");
        System.out.println("  --resume                  续用上次保存的会话 id（服务端历史在"
                + " <root>/memory.db，服务端重启也能接上）");
        System.out.println("  --no-stream              一次性 JSON（默认走 SSE 流式）");
        System.out.println("  --help                   显示本帮助");
        System.out.println();
        System.out.println("执行审批不用开关：服务端开了 --exec-approve，模型要执行命令时");
        System.out.println("终端会停下来问 `允许执行? [y/N]`；不答就等服务端超时自动拒绝。");
    }

    /** 当前目录的 .agent-cli-session 记着上次会话 id；读不到返回 null */
    private static String readSessionFile() {
        try {
            Path file = Paths.get(".agent-cli-session");
            if (Files.exists(file)) {
                return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
            }
        } catch (Exception ignored) {
            // 读不到就当没有
        }
        return null;
    }

    private static void saveSessionFile(String session) {
        try {
            Files.write(Paths.get(".agent-cli-session"),
                    session.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            // 只是个便利文件，写不进也不影响对话
        }
    }

    /** 一轮对话：默认走 SSE，过程事件逐帧打印；对话中 Ctrl-C 可打断 */
    private void chat(String message) {
        ObjectNode body = JSON.createObjectNode();
        body.put("session", session);
        body.put("message", message);
        busy = true;
        try {
            if (stream) {
                body.put("stream", true);
                chatStream(body);
            } else {
                chatOnce(body);
            }
        } finally {
            busy = false;
            stopRequested.set(false);
        }
    }

    /** SSE 一轮：过程事件逐帧打印，流自然结束（含被 /stop 打断）才返回 */
    private void chatStream(ObjectNode body) {
        long start = System.currentTimeMillis();
        try {
            HttpURLConnection connection = open("/chat", "POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            connection.setRequestProperty("Accept", "text/event-stream");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.toString().getBytes(StandardCharsets.UTF_8));
            }
            int status = connection.getResponseCode();
            if (status >= 400) {
                System.out.println("[错误] HTTP " + status + " "
                        + new String(readAll(connection.getErrorStream()), StandardCharsets.UTF_8));
                System.out.println();
                return;
            }
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(connection.getInputStream(), StandardCharsets.UTF_8));
            String line;
            boolean sawFrame = false;
            while ((line = reader.readLine()) != null) {
                if (!line.startsWith("data: ")) {
                    continue;                              // 空行只是帧分隔
                }
                sawFrame = true;
                printEvent(JSON.readTree(line.substring(6)), start);
            }
            if (!sawFrame) {
                System.out.println("[协议不符] server 没有返回 SSE 帧；"
                        + " server 版本过旧时用 --no-stream，或升级 server");
                System.out.println();
            }
        } catch (Exception e) {
            System.out.println("[连接失败] " + e.getMessage() + "（server 起了吗？）");
            System.out.println();
        }
    }

    /**
     * 接管 SIGINT（Ctrl-C）。JDK 没有公开的拦截 API，而默认行为是直接杀进程
     * ——那会留下服务端把这一轮跑到 maxSteps，白烧 token 且照样落库。
     *
     * <p>用 {@code sun.misc.Signal}：Windows 与非 POSIX 环境下拿不到，装不上
     * 就退回默认行为（提示一句，不假装支持）。
     */
    private void installInterruptHandler() {
        try {
            sun.misc.Signal.handle(new sun.misc.Signal("INT"), sig -> onInterrupt());
        } catch (Throwable t) {
            System.err.println("[agent-cli] 接管 Ctrl-C 失败（" + t + "），将使用默认行为");
        }
    }

    /** Ctrl-C：跑着就打断这一轮，空闲就退出；再按一次不再等，直接走 */
    private void onInterrupt() {
        if (!busy) {
            System.out.println();
            System.out.println("[退出]");
            System.exit(0);
        }
        if (!stopRequested.compareAndSet(false, true)) {
            System.exit(130);
            return;
        }
        System.out.println();
        System.out.println("   ⏹ 正在停止：当前这次模型调用/工具执行结束后停下"
                + "（再按一次 Ctrl-C 直接退出）");
        // 信号处理器里不能做网络调用（会卡住信号线程），丢给独立线程
        Thread stopper = new Thread(this::requestStop, "agent-cli-stop");
        stopper.setDaemon(true);
        stopper.start();
    }

    /** POST /stop：服务端只置标记就返回，收尾归那条正在读的 /chat 流 */
    private void requestStop() {
        ObjectNode body = JSON.createObjectNode();
        body.put("session", session);
        try {
            JsonNode reply = post("/stop", body.toString());
            if (!reply.path("stopping").asBoolean(false)) {
                System.out.println("   （服务端说这一轮已经结束了）");
            }
        } catch (Exception e) {
            System.out.println("   [停止请求失败] " + e.getMessage()
                    + "（旧版 server 没有 /stop）");
        }
    }

    // ---------- 执行审批 ----------

    /**
     * 起一个守护线程轮询 {@code /approvals}。
     *
     * <p>为什么是轮询而不是从 {@code /chat} 的 SSE 里读：一笔审批不属于某一条流
     * ——同一轮里连发两条命令、或者命令压根不是这个客户端触发的，都得看得见。
     * 服务端把它做成了独立资源，客户端就只能自己问。
     */
    private void watchApprovals() {
        Thread thread = new Thread(this::approvalLoop, "agent-cli-approvals");
        thread.setDaemon(true);
        thread.start();
    }

    private void approvalLoop() {
        while (true) {
            long next = IDLE_POLL_MS;
            try {
                JsonNode data = get("/approvals");
                JsonNode pending = data.path("pending");
                if (pending.size() > 0) {
                    handleApproval(pending.get(0), data.path("timeoutMs").asLong(0));
                    next = PENDING_POLL_MS;            // 队列里可能还排着下一条
                }
            } catch (IllegalStateException e) {
                // 400 = 服务端没开 --exec-approve。这不是错误，只是没这条链路；
                // 降频继续问，服务端换了配置重启也能自己接上
                next = DISABLED_POLL_MS;
            } catch (Exception e) {
                // 网络抖动、服务端重启：静默重试，别拿重试信息刷满一轮对话
            }
            try {
                Thread.sleep(next);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /**
     * 问一句 y/N，然后把答案交回去。
     *
     * <p>边界：
     * <ul>
     *   <li>只在 {@link #busy} 且抢到 stdin 锁时读——空闲时主线程正停在
     *       {@code 你>} 上，抢读会把用户的下一条消息吃掉，那种情况留给
     *       {@code /approve}；</li>
     *   <li>读不到一行（stdin 结束、被重定向）就退回提示，不在那里干等；</li>
     *   <li>默认不答即拒（回车也算拒），只有明确的 y/yes 才放行——管道里万一
     *       读到的是别的东西，方向也是安全的。</li>
     * </ul>
     */
    private void handleApproval(JsonNode item, long timeoutMs) {
        String id = item.path("id").asText("");
        if (id.isEmpty() || seenApprovals.contains(id)) {
            return;
        }
        seenApprovals.add(id);
        String command = item.path("command").asText("");
        String cwd = item.path("cwd").asText("");
        // 服务端用 "." 表示工作区根，别把那个点直接摆给人看
        if (cwd.isEmpty() || ".".equals(cwd)) {
            cwd = "工作区根";
        }
        long timeoutSec = timeoutMs / 1000;

        // 能不能当场问，只看两件事：这一轮正跑着（主线程阻塞在读 SSE，stdin 空着），
        // 且这把锁现在确实没被 REPL 攥着。
        //
        // 特意不看 System.console()：IDE 的运行窗口、桌面客户端里的 shell 都让它
        // 返回 null，可 stdin 照样能读。用 console() 当判据的后果就是"明明在终端里
        // 坐着，却被当成管道"，只能拿到 /approve 提示。真正的判据是"读得到一行吗"。
        boolean askNow = busy && stdinLock.tryLock();
        if (!askNow) {
            printPending(item, cwd, command, timeoutSec);
            pendingApproval = id;
            return;
        }
        String answer;
        try {
            System.out.println();
            System.out.println("   ⏸ 模型请求执行命令");
            System.out.println("      程序 " + item.path("program").asText()
                    + " · 目录 " + cwd);
            System.out.println("      " + command);
            System.out.print("      允许执行? [y/N]  不答则 " + timeoutSec + "s 后自动拒绝：");
            System.out.flush();
            try {
                answer = stdin.readLine();
            } catch (Exception e) {
                answer = null;
            }
        } finally {
            stdinLock.unlock();
        }
        // stdin 已经结束（管道读完、被重定向到 /dev/null）：这里问不出话，退回
        // /approve 路径，别让人对着一个不会再响应的提示干等超时
        if (answer == null) {
            printPending(item, cwd, command, timeoutSec);
            pendingApproval = id;
            return;
        }
        // 网络请求放在锁外：持锁发 HTTP 会把 REPL 的 readLine 也一起卡住
        boolean allow = isYes(answer);
        if (!allow && !isNo(answer)) {
            // 提问期间读到别的行：既不当消息（会丢）也不当批准（危险），
            // 按拒绝处理并把话说明白，让人知道刚才那句没发出去
            System.out.println();
            System.out.println("      只认 y/N：刚才那行既没当成消息、也没当成批准；"
                    + "这条命令按拒绝处理");
        }
        decide(id, allow);
    }

    private static boolean isYes(String line) {
        String word = line == null ? "" : line.trim().toLowerCase();
        // /approve 与 /deny 在任何状态下都该有效：提问分支读到它们时，说明人更愿意
        // 敲命令而不是单字母，没理由把它当成"不是 y"的否定
        return "y".equals(word) || "yes".equals(word) || "/approve".equals(word);
    }

    private static boolean isNo(String line) {
        String word = line == null ? "" : line.trim().toLowerCase();
        return word.isEmpty() || "n".equals(word) || "no".equals(word)
                || "/deny".equals(word);
    }

    /** 问不了的时候至少把命令行摆清楚，并告诉人用什么批 */
    private void printPending(JsonNode item, String cwd, String command, long timeoutSec) {
        System.out.println();
        System.out.println("   ⏸ 模型请求执行命令（" + cwd + "，超时 "
                + timeoutSec + "s 后自动拒绝）");
        System.out.println("      " + command);
        System.out.println("      输入 /approve 允许，/deny 拒绝"
                + "（页面上的审批面板也能批）");
    }

    /** 空闲态下手敲的 /approve 与 /deny：作用在 {@link #pendingApproval} 上 */
    private void decidePending(boolean allow) {
        String id = pendingApproval;
        if (id == null) {
            System.out.println("  当前没有待审命令");
            return;
        }
        decide(id, allow);
    }

    /** 交回一个决定；服务端说这条已经判过（404）也只是一句话，不是错误 */
    private void decide(String id, boolean allow) {
        ObjectNode body = JSON.createObjectNode();
        body.put("id", id);
        body.put("allow", allow);
        try {
            post("/approvals", body.toString());
            System.out.println("      " + (allow ? "✓ 已允许执行" : "✗ 已拒绝"));
        } catch (Exception e) {
            System.out.println("      （审批没递交成功：" + e.getMessage() + "）");
        }
        pendingApproval = null;
    }

    /**
     * REPL 读一行。
     *
     * <p>必须与 {@link #handleApproval} 共用同一把锁、同一个 reader：两个 reader
     * 抢同一个流时，一个会把另一个的行预读进自己的缓冲区，输的那一行就消失了。
     */
    private String readLine() throws Exception {
        stdinLock.lock();
        try {
            return stdin.readLine();
        } finally {
            stdinLock.unlock();
        }
    }

    /** SSE 帧：工具调用用 →/← 成对，终答单独一段 */
    private void printEvent(JsonNode event, long start) {
        String type = event.path("type").asText();
        if ("tool_start".equals(type)) {
            System.out.println("   → " + event.path("name").asText()
                    + " " + event.path("arguments").asText());
        } else if ("tool".equals(type)) {
            System.out.println("   ← " + event.path("name").asText()
                    + " " + event.path("result").asText());
        } else if ("stats".equals(type)) {
            System.out.println("   ⇅ " + event.path("step").asInt()
                    + " 轮历史 " + event.path("historyChars").asLong() + " 字"
                    + "（system " + event.path("systemChars").asLong()
                    + " / user " + event.path("userChars").asLong()
                    + " / assistant " + event.path("assistantChars").asLong()
                    + " / tool " + event.path("toolChars").asLong()
                    + "，" + event.path("messages").asInt() + " 条）");
        } else if ("final".equals(type)) {
            String stopReason = event.path("stopReason").asText();
            System.out.println();
            if ("CANCELLED".equals(stopReason)) {
                // 取消发生在轮次边界，没有终答可给
                System.out.println("⏹ 已停止（停在轮次边界，已跑完的步骤留在历史里）");
            } else {
                System.out.println(event.path("answer").asText());
            }
            System.out.println();
            StringBuilder summary = new StringBuilder();
            summary.append("   ").append(event.path("stopReason").asText())
                    .append("，").append(event.path("steps").asInt()).append(" 轮，")
                    .append(event.path("toolCalls").asInt()).append(" 次工具，")
                    .append((System.currentTimeMillis() - start)).append("ms");
            if (event.has("finalRequestChars")) {
                summary.append("；末次请求 ").append(event.path("finalRequestChars").asLong())
                        .append(" 字，逐轮 ").append(event.path("requestCharsByStep").toString());
            }
            System.out.println(summary);
            System.out.println();
        } else if ("error".equals(type)) {
            System.out.println("[错误] " + event.path("message").asText());
            System.out.println();
        }
    }

    /**
     * /history：拉取服务端库里的问答主干（qa=1）逐条回放——
     * 也就是每轮发给模型的那份历史，工具过程不在其中。
     */
    private void history() {
        ObjectNode body = JSON.createObjectNode();
        body.put("session", session);
        try {
            JsonNode reply = post("/history", body.toString());
            int count = reply.path("count").asInt(0);
            System.out.println("会话 " + session + " 的问答历史，共 " + count + " 条：");
            int index = 0;
            for (JsonNode item : reply.path("messages")) {
                String prefix = "user".equals(item.path("role").asText()) ? ". 你: " : ". 答: ";
                System.out.println("  " + (++index) + prefix + item.path("content").asText());
            }
            System.out.println();
        } catch (Exception e) {
            System.out.println("[错误] " + e.getMessage()
                    + "（server 起了吗？旧版本没有 /history）");
            System.out.println();
        }
    }

    /** {@code --no-stream}：先打印过程事件，再打印终答 */
    private void chatOnce(ObjectNode body) {
        long start = System.currentTimeMillis();
        try {
            JsonNode reply = post("/chat", body.toString());
            if (reply.has("error")) {
                System.out.println("[错误] " + reply.get("error").asText());
                System.out.println();
                return;
            }
            JsonNode events = reply.get("events");
            if (events != null) {
                for (JsonNode event : events) {
                    String type = event.path("type").asText();
                    if ("tool".equals(type)) {
                        System.out.println("   [tool] " + event.path("name").asText()
                                + " -> " + event.path("result").asText());
                    } else if ("stats".equals(type)) {
                        System.out.println("   ⇅ " + event.path("step").asInt()
                                + " 轮历史 " + event.path("historyChars").asLong() + " 字"
                                + "（system " + event.path("systemChars").asLong()
                                + " / user " + event.path("userChars").asLong()
                                + " / assistant " + event.path("assistantChars").asLong()
                                + " / tool " + event.path("toolChars").asLong()
                                + "，" + event.path("messages").asInt() + " 条）");
                    }
                }
            }
            System.out.println();
            if ("CANCELLED".equals(reply.path("stopReason").asText())) {
                System.out.println("⏹ 已停止（停在轮次边界，已跑完的步骤留在历史里）");
            } else {
                System.out.println(reply.path("answer").asText());
            }
            System.out.println();
            System.out.println("   " + reply.path("stopReason").asText()
                    + "，" + reply.path("steps").asInt() + " 轮，"
                    + reply.path("toolCalls").asInt() + " 次工具，"
                    + (System.currentTimeMillis() - start) + "ms");
            System.out.println();
        } catch (Exception e) {
            System.out.println("[连接失败] " + e.getMessage() + "（server 起了吗？）");
            System.out.println();
        }
    }

    // ---------- HTTP ----------

    private JsonNode get(String path) throws Exception {
        return readResponse(open(path, "GET"));
    }

    private JsonNode post(String path, String json) throws Exception {
        HttpURLConnection connection = open(path, "POST");
        connection.setDoOutput(true);
        connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
        try (OutputStream out = connection.getOutputStream()) {
            out.write(json.getBytes(StandardCharsets.UTF_8));
        }
        return readResponse(connection);
    }

    private HttpURLConnection open(String path, String method) throws Exception {
        HttpURLConnection connection = (HttpURLConnection)
                new URL(baseUrl + path).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(300000);                     // 模型思考可能很久
        return connection;
    }

    private static JsonNode readResponse(HttpURLConnection connection) throws Exception {
        int status = connection.getResponseCode();
        InputStream in = status >= 400 ? connection.getErrorStream()
                : connection.getInputStream();
        String text = new String(readAll(in), StandardCharsets.UTF_8);
        if (status >= 400) {
            throw new IllegalStateException("HTTP " + status + ": " + text);
        }
        return JSON.readTree(text);
    }

    private static byte[] readAll(InputStream in) throws Exception {
        if (in == null) {
            return new byte[0];
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
        in.close();
        return out.toByteArray();
    }

    private static String pretty(JsonNode node) {
        try {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(node);
        } catch (Exception e) {
            return String.valueOf(node);
        }
    }

    private static String trimSlash(String url) {
        String result = url.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }

}
