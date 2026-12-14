package cordis.demo;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cordis.agent.LlmClient;
import cordis.agent.LlmMessage;
import cordis.agent.LlmReply;
import cordis.agent.Tool;
import cordis.agent.ToolService;
import cordis.app.AgentServer;
import cordis.http.HttpAccessPolicy;

/**
 * {@code cordis.app.AgentServer} 的回归入口（正式实现在 app 包，本类只负责
 * 断言与测试夹具）。
 *
 * <pre>
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.demo.AgentServerDemo
 *   java -cp target/classes:$(cat /tmp/cp.txt) cordis.demo.AgentServerDemo \
 *        --port 8791 --root /tmp/agent-demo-ws
 * </pre>
 *
 * <p>与正式版的差别只有三处，全部是「让断言可复现」所必需：
 *
 * <ul>
 *   <li>模型换成 {@link OfflineLlm}：不依赖凭证、不花钱、结果可预测；</li>
 *   <li>额外挂一个 {@link SleepTool}：给并发断言造一个可观测的等待点；</li>
 *   <li>工作区初始化钩子播种两个示例技能 + 一份素材，从零目录也能跑。</li>
 * </ul>
 *
 * <p>默认工作区在系统临时目录下，不污染仓库。
 */
public final class AgentServerDemo {

    private static final ObjectMapper JSON = new ObjectMapper();

    private AgentServerDemo() {
    }

    public static void main(String[] args) throws Exception {
        Path root = Paths.get(System.getProperty("java.io.tmpdir"), "cordis-agent-demo");
        int port = 0;                                          // 0 = 系统分配，避免端口冲突
        for (int i = 0; i < args.length; i++) {
            if ("--port".equals(args[i]) && i + 1 < args.length) {
                port = Integer.parseInt(args[++i]);
            } else if ("--root".equals(args[i]) && i + 1 < args.length) {
                root = Paths.get(args[++i]);
            }
        }

        AgentServer.Config config = new AgentServer.Config()
                .port(port)
                .root(root)
                .llm(new OfflineLlm())
                .approval(request -> true)
                .tool(new SleepTool())
                .initializer(AgentServerDemo::seedWorkspace);
        AgentServer server = new AgentServer(config).start();
        int failures;
        try {
            failures = runSelftest(server.port());
            failures += runHttpSelftest(root);
            failures += runBrowserSelftest(root);
            failures += runExecSelftest(root);
            failures += runExecApproveSelftest(root);
        } finally {
            server.close();
        }
        System.out.println(failures == 0 ? "[agent-server-demo] PASS"
                : "[agent-server-demo] FAIL " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    /**
     * 启完服务后打自己五个端点，全部走真实 HTTP：{@code /health}、{@code /chat}
     * （应触发 list_dir）、流式 {@code /chat}、三会话并发 {@code /chat}、
     * {@code /reset}。
     */
    private static int runSelftest(int port) throws Exception {
        String base = "http://" + AgentServer.DEFAULT_HOST + ":" + port;
        int failures = 0;

        JsonNode health = call(base + "/health", "GET", null);
        boolean healthOk = "ok".equals(health.path("status").asText())
                && health.path("tools").size() >= 7        // 6 个 fs + use_skill + sleep
                && health.path("skills").asInt() >= 2
                && "custom".equals(health.path("write").asText())
                && "custom(OfflineLlm)".equals(health.path("model").asText());
        System.out.println("   " + (healthOk ? "[PASS]" : "[FAIL]") + " /health → "
                + health.path("tools").size() + " tools, "
                + health.path("skills").asInt() + " skills, "
                + health.path("write").asText());
        if (!healthOk) {
            failures++;
        }

        JsonNode chat = call(base + "/chat", "POST",
                "{\"session\":\"selftest\",\"message\":\"看一下工作区有哪些文件\"}");
        boolean usedListDir = false;
        for (JsonNode event : chat.path("events")) {
            if ("tool".equals(event.path("type").asText())
                    && "list_dir".equals(event.path("name").asText())) {
                usedListDir = true;
            }
        }
        boolean chatOk = "ANSWERED".equals(chat.path("stopReason").asText())
                && chat.path("steps").asInt() >= 2
                && usedListDir
                && !chat.path("answer").asText().isEmpty();
        System.out.println("   " + (chatOk ? "[PASS]" : "[FAIL]") + " /chat → "
                + chat.path("stopReason").asText() + ", "
                + chat.path("steps").asInt() + " steps, "
                + chat.path("toolCalls").asInt() + " tools, list_dir=" + usedListDir);
        if (!chatOk) {
            failures++;
        }

        JsonNode reset = call(base + "/reset", "POST", "{\"session\":\"selftest\"}");
        boolean resetOk = reset.path("cleared").asBoolean();
        System.out.println("   " + (resetOk ? "[PASS]" : "[FAIL]")
                + " /reset → cleared=" + resetOk);
        if (!resetOk) {
            failures++;
        }

        // ---- 流式：SSE 帧逐条到位，最后的 final 带答案 ----
        String sse = callRaw(base + "/chat", "POST",
                "{\"session\":\"selftest-sse\",\"message\":\"看一下工作区有哪些文件\","
                        + "\"stream\":true}");
        boolean sseOk = sse.contains("\"type\":\"step\"")
                && sse.contains("\"type\":\"tool_start\"")
                && sse.contains("\"type\":\"tool\"")
                && sse.contains("\"name\":\"list_dir\"")
                && sse.contains("\"type\":\"final\"")
                && sse.contains("\"stopReason\":\"ANSWERED\"")
                && sse.trim().startsWith("data: ");
        System.out.println("   " + (sseOk ? "[PASS]" : "[FAIL]")
                + " /chat stream=true → " + sse.split("\\n\\n").length + " frames");
        if (!sseOk) {
            System.out.println("     raw: " + brief(sse, 400));
            failures++;
        }

        // ---- 并发：两个 sleep 会话 + 一个 list_dir 会话同时跑 ----
        // 串行至少 800ms；并发约 400ms。事件随 run 走（AgentListener），不应串台
        final String[] bodies = {
                "{\"session\":\"selftest-c1\",\"message\":\"先 sleep 400 毫秒\"}",
                "{\"session\":\"selftest-c2\",\"message\":\"先 sleep 400 毫秒\"}",
                "{\"session\":\"selftest-c3\",\"message\":\"看一下工作区有哪些文件\"}"};
        final JsonNode[] replies = new JsonNode[bodies.length];
        final Throwable[] errors = new Throwable[bodies.length];
        Thread[] threads = new Thread[bodies.length];
        long start = System.currentTimeMillis();
        for (int i = 0; i < threads.length; i++) {
            final int index = i;
            threads[i] = new Thread(() -> {
                try {
                    replies[index] = call(base + "/chat", "POST", bodies[index]);
                } catch (Throwable t) {
                    errors[index] = t;
                }
            }, "selftest-client-" + i);
            threads[i].start();
        }
        for (Thread thread : threads) {
            thread.join();
        }
        long elapsed = System.currentTimeMillis() - start;
        boolean concurrentOk = errors[0] == null
                && errors[1] == null
                && errors[2] == null
                && elapsed < 750
                && toolNames(replies[0]).equals(java.util.Arrays.asList("sleep"))
                && toolNames(replies[1]).equals(java.util.Arrays.asList("sleep"))
                && toolNames(replies[2]).equals(java.util.Arrays.asList("list_dir"));
        System.out.println("   " + (concurrentOk ? "[PASS]" : "[FAIL]")
                + " 三会话并发 → " + elapsed + "ms, 事件: "
                + toolNames(replies[0]) + " / " + toolNames(replies[1])
                + " / " + toolNames(replies[2]));
        if (!concurrentOk) {
            System.out.println("     error: " + errors[0] + " " + errors[1] + " " + errors[2]);
            failures++;
        }
        return failures;
    }

    /**
     * HTTP 工具在<b>正式装配</b>（{@code AgentServer.start()}）下的可见性：
     * 不写 {@code --enable-http} 就不挂（哪怕给了白名单），显式开启后两个工具出现，
     * 并且真能打穿一次本地请求。
     */
    private static int runHttpSelftest(Path root) throws Exception {
        int failures = 0;

        AgentServer plain = new AgentServer(selftestConfig(root.resolve("no-http"))).start();
        try {
            JsonNode health = call("http://127.0.0.1:" + plain.port() + "/health", "GET", null);
            boolean disabledOk = "disabled".equals(health.path("http").asText())
                    && !toolList(health).contains("http_get");
            System.out.println("   " + (disabledOk ? "[PASS]" : "[FAIL]")
                    + " 未开启 http → http=" + health.path("http").asText()
                    + ", " + health.path("tools").size() + " tools");
            if (!disabledOk) {
                failures++;
            }
        } finally {
            plain.close();
        }

        // 有白名单但没写 --enable-http：仍不装配 http 工具（白名单留给浏览器用）
        AgentServer hostOnly = new AgentServer(selftestConfig(root.resolve("host-only"))
                .httpAccess(HttpAccessPolicy.hosts("127.0.0.1"))).start();
        try {
            JsonNode health = call("http://127.0.0.1:" + hostOnly.port() + "/health", "GET", null);
            boolean hostOnlyOk = "disabled".equals(health.path("http").asText())
                    && !toolList(health).contains("http_get");
            System.out.println("   " + (hostOnlyOk ? "[PASS]" : "[FAIL]")
                    + " 只有白名单、未开 --enable-http → http=" + health.path("http").asText()
                    + ", " + health.path("tools").size() + " tools");
            if (!hostOnlyOk) {
                failures++;
            }
        } finally {
            hostOnly.close();
        }

        // --enable-http 单独开：工具在，但全拒（deny-all）
        AgentServer denyAll = new AgentServer(selftestConfig(root.resolve("http-deny-all"))
                .httpEnabled(true)).start();
        try {
            JsonNode health = call("http://127.0.0.1:" + denyAll.port() + "/health", "GET", null);
            boolean denyOk = "enabled".equals(health.path("http").asText())
                    && "deny-all".equals(health.path("httpScope").asText())
                    && toolList(health).contains("http_get")
                    && toolList(health).contains("http_post");
            System.out.println("   " + (denyOk ? "[PASS]" : "[FAIL]")
                    + " 只开 --enable-http → http=" + health.path("http").asText()
                    + ", scope=" + health.path("httpScope").asText());
            if (!denyOk) {
                failures++;
            }
        } finally {
            denyAll.close();
        }

        AgentServer server = new AgentServer(selftestConfig(root.resolve("with-http"))
                .httpEnabled(true)
                .httpAccess(HttpAccessPolicy.hosts("127.0.0.1"))).start();
        try {
            String base = "http://127.0.0.1:" + server.port();
            JsonNode health = call(base + "/health", "GET", null);
            boolean enabledOk = "enabled".equals(health.path("http").asText())
                    && "allowlist".equals(health.path("httpScope").asText())
                    && toolList(health).contains("http_get")
                    && toolList(health).contains("http_post");
            System.out.println("   " + (enabledOk ? "[PASS]" : "[FAIL]")
                    + " 配置白名单后 → http=" + health.path("http").asText()
                    + ", " + health.path("tools").size() + " tools");
            if (!enabledOk) {
                failures++;
            }

            // 端到端：拿正式装配出来的工具打自己的 /health（白名单命中）
            Tool get = findTool(server.context().get("agent.tools"), "http_get");
            JsonNode result = JSON.readTree(get.run("{\"url\":\"" + base + "/health\"}"));
            boolean callOk = result.path("status").asInt() == 200
                    && result.path("body").asText().contains("\"status\":\"ok\"");
            System.out.println("   " + (callOk ? "[PASS]" : "[FAIL]")
                    + " http_get 打自己的 /health → HTTP " + result.path("status").asInt()
                    + ", " + result.path("bytes").asInt() + " bytes");
            if (!callOk) {
                failures++;
            }
        } finally {
            server.close();
        }

        // 全开放行：httpScope 必须是 all，不然运维看不出自己在全开模式下
        AgentServer open = new AgentServer(selftestConfig(root.resolve("open-http"))
                .httpEnabled(true)
                .httpHosts("*")).start();
        try {
            JsonNode health = call("http://127.0.0.1:" + open.port() + "/health", "GET", null);
            boolean openOk = "enabled".equals(health.path("http").asText())
                    && "all".equals(health.path("httpScope").asText())
                    && toolList(health).contains("http_get");
            System.out.println("   " + (openOk ? "[PASS]" : "[FAIL]")
                    + " --enable-http + --allow-host '*' → http=" + health.path("http").asText()
                    + ", scope=" + health.path("httpScope").asText());
            if (!openOk) {
                failures++;
            }
        } finally {
            open.close();
        }
        return failures;
    }

    /**
     * 浏览器工具在<b>正式装配</b>（{@code AgentServer.start()}）下的可见性与
     * 可用性：默认不挂；显式开启后八个工具出现，且真能渲染页面（打开自己的
     * {@code /health}，从快照里读到 JSON 文本）——装配层与能力层不是两张皮。
     */
    private static int runBrowserSelftest(Path root) throws Exception {
        int failures = 0;

        AgentServer plain = new AgentServer(selftestConfig(root.resolve("no-browser"))).start();
        try {
            JsonNode health = call("http://127.0.0.1:" + plain.port() + "/health", "GET", null);
            boolean disabledOk = "disabled".equals(health.path("browser").asText())
                    && !toolList(health).contains("browser_open");
            System.out.println("   " + (disabledOk ? "[PASS]" : "[FAIL]")
                    + " 未开启浏览器 → browser=" + health.path("browser").asText()
                    + ", " + health.path("tools").size() + " tools");
            if (!disabledOk) {
                failures++;
            }
        } finally {
            plain.close();
        }

        AgentServer server = new AgentServer(selftestConfig(root.resolve("with-browser"))
                .httpAccess(HttpAccessPolicy.hosts("127.0.0.1"))
                .browser(true)).start();
        try {
            String base = "http://127.0.0.1:" + server.port();
            JsonNode health = call(base + "/health", "GET", null);
            int browserTools = 0;
            for (String name : toolList(health)) {
                if (name.startsWith("browser_")) {
                    browserTools++;
                }
            }
            boolean enabledOk = "enabled".equals(health.path("browser").asText())
                    && "allowlist".equals(health.path("browserScope").asText())
                    && browserTools == 8
                    && health.path("browserPages").asInt() == 0;
            System.out.println("   " + (enabledOk ? "[PASS]" : "[FAIL]")
                    + " --enable-browser → browser=" + health.path("browser").asText()
                    + ", scope=" + health.path("browserScope").asText()
                    + ", " + browserTools + " browser tools");
            if (!enabledOk) {
                failures++;
            }

            // 端到端：拿正式装配出来的工具真的开一次页面（白名单内 = 自己）
            Tool open = findTool(server.context().get("agent.tools"), "browser_open");
            long begin = System.currentTimeMillis();
            JsonNode opened = JSON.readTree(open.run("{\"url\":\"" + base
                    + "/health\",\"waitMs\":300}"));
            long elapsed = System.currentTimeMillis() - begin;
            String content = opened.path("text").asText() + opened.path("snapshot").asText();
            boolean renderOk = content.contains("status") && content.contains("ok");
            System.out.println("   " + (renderOk ? "[PASS]" : "[FAIL]")
                    + " browser_open 渲染自己的 /health → " + elapsed + "ms, "
                    + content.length() + " chars");
            if (!renderOk) {
                failures++;
            }
        } finally {
            server.close();
        }

        // 没有白名单时工具也在，但导航一律被拒：/health 必须能把这件事说出来
        AgentServer deny = new AgentServer(selftestConfig(root.resolve("browser-denied"))
                .browser(true)).start();
        try {
            JsonNode health = call("http://127.0.0.1:" + deny.port() + "/health", "GET", null);
            boolean denyOk = "enabled".equals(health.path("browser").asText())
                    && "deny-all".equals(health.path("browserScope").asText());
            System.out.println("   " + (denyOk ? "[PASS]" : "[FAIL]")
                    + " 无白名单 → browser=" + health.path("browser").asText()
                    + ", scope=" + health.path("browserScope").asText());
            if (!denyOk) {
                failures++;
            }
        } finally {
            deny.close();
        }
        return failures;
    }

    /**
     * 命令执行在<b>正式装配</b>（{@code AgentServer.start()}）下的可见性与
     * 可控性：默认不挂（不装 shell 服务 = 模型连 function 定义都看不到）；
     * 给了 {@code --allow-exec} 之后才出现 {@code run_script}，且真能跑通一个
     * 工作区内的脚本。
     *
     * <p>另外两条断言盖的是"失败也是数据"：白名单外的解释器与内联代码都
     * 不能把 tool_call 变成框架异常——模型得看得见原因才能换条路走。
     */
    private static int runExecSelftest(Path root) throws Exception {
        int failures = 0;

        AgentServer plain = new AgentServer(selftestConfig(root.resolve("no-exec"))).start();
        try {
            JsonNode health = call("http://127.0.0.1:" + plain.port() + "/health", "GET", null);
            boolean disabledOk = "disabled".equals(health.path("exec").asText())
                    && !toolList(health).contains("run_script");
            System.out.println("   " + (disabledOk ? "[PASS]" : "[FAIL]")
                    + " 未配置 --allow-exec → exec=" + health.path("exec").asText()
                    + ", " + health.path("tools").size() + " tools");
            if (!disabledOk) {
                failures++;
            }
        } finally {
            plain.close();
        }

        Path workspace = root.resolve("with-exec");
        AgentServer server = new AgentServer(selftestConfig(workspace).allowExec("sh")).start();
        try {
            JsonNode health = call("http://127.0.0.1:" + server.port() + "/health", "GET", null);
            boolean enabledOk = "enabled".equals(health.path("exec").asText())
                    && "allowlist".equals(health.path("execScope").asText())
                    && "sh".equals(health.path("execAllow").path(0).asText())
                    && health.has("execTree")
                    && toolList(health).contains("run_script");
            System.out.println("   " + (enabledOk ? "[PASS]" : "[FAIL]")
                    + " --allow-exec sh → exec=" + health.path("exec").asText()
                    + ", allow=" + health.path("execAllow")
                    + ", tree=" + health.path("execTree").asBoolean());
            if (!enabledOk) {
                failures++;
            }

            // 端到端：脚本由模型那样"先写进工作区"，再交给 run_script
            Files.write(workspace.resolve("hello.sh"),
                    "echo run-script-ok\n".getBytes(StandardCharsets.UTF_8));
            Tool runScript = findTool(server.context().get("agent.tools"), "run_script");
            JsonNode ran = JSON.readTree(runScript.run("{\"script\":\"hello.sh\"}"));
            boolean runOk = ran.path("succeeded").asBoolean()
                    && ran.path("stdout").asText().contains("run-script-ok");
            System.out.println("   " + (runOk ? "[PASS]" : "[FAIL]")
                    + " run_script hello.sh → exit=" + ran.path("exitCode").asInt()
                    + ", stdout=" + ran.path("stdout").asText().trim());
            if (!runOk) {
                failures++;
            }

            // 白名单外的解释器：策略拒绝，但必须以 JSON 回填而不是抛异常
            JsonNode denied = JSON.readTree(runScript.run(
                    "{\"script\":\"hello.sh\",\"interpreter\":\"python3\"}"));
            boolean deniedOk = denied.path("denied").asBoolean()
                    && denied.path("error").asText().contains("denied by policy");
            System.out.println("   " + (deniedOk ? "[PASS]" : "[FAIL]")
                    + " interpreter=python3 → denied=" + denied.path("denied").asBoolean());
            if (!deniedOk) {
                failures++;
            }

            // 内联代码：能力层的底线，跟策略无关（denied=false，但同样不许跑）
            JsonNode inline = JSON.readTree(runScript.run(
                    "{\"script\":\"-c\",\"args\":[\"echo hi\"]}"));
            boolean inlineOk = !inline.path("denied").asBoolean()
                    && inline.path("error").asText().contains("inline code");
            System.out.println("   " + (inlineOk ? "[PASS]" : "[FAIL]")
                    + " script=-c → error=" + inline.path("error").asText());
            if (!inlineOk) {
                failures++;
            }
        } finally {
            server.close();
        }
        return failures;
    }

    /**
     * 人审关口（{@code --exec-approve}）接到网页控制台：请求真的会停在
     * {@code /approvals} 上等人，允许了才跑、拒了就以 {@code denied} 回给模型，
     * 没人在 {@code execApproveTimeoutMs} 内表态就自动拒绝。
     *
     * <p>三条断言都不能在工具线程上同步做：审批就是"卡住等一个人"，所以工具
     * 放到另一个线程里跑，主线程扮演控制台去轮询和表态。
     */
    private static int runExecApproveSelftest(Path root) throws Exception {
        int failures = 0;

        // 没开审批：/approvals 不该是个能用的端点，health 也要明说 none
        AgentServer plain = new AgentServer(selftestConfig(root.resolve("no-approve"))
                .allowExec("sh")).start();
        try {
            String base = "http://127.0.0.1:" + plain.port();
            JsonNode health = call(base + "/health", "GET", null);
            int status = statusOf(base + "/approvals", "GET", null);
            boolean noneOk = "none".equals(health.path("execApprove").asText())
                    && status == 400;
            System.out.println("   " + (noneOk ? "[PASS]" : "[FAIL]")
                    + " 未开审批 → execApprove=" + health.path("execApprove").asText()
                    + ", GET /approvals → HTTP " + status);
            if (!noneOk) {
                failures++;
            }
        } finally {
            plain.close();
        }

        Path workspace = root.resolve("with-approve");
        Files.createDirectories(workspace);
        AgentServer server = new AgentServer(selftestConfig(workspace)
                .allowExec("sh")
                .execApprove(true)
                .execApproveTimeoutMs(6000)).start();
        try {
            String base = "http://127.0.0.1:" + server.port();
            JsonNode health = call(base + "/health", "GET", null);
            boolean enabledOk = "web".equals(health.path("execApprove").asText())
                    && health.path("execApproveTimeoutMs").asLong() == 6000L
                    && health.path("execPending").asInt() == 0;
            System.out.println("   " + (enabledOk ? "[PASS]" : "[FAIL]")
                    + " --exec-approve → execApprove=" + health.path("execApprove").asText()
                    + ", 超时 " + health.path("execApproveTimeoutMs").asLong() + "ms");
            if (!enabledOk) {
                failures++;
            }

            Files.write(workspace.resolve("hello.sh"),
                    "echo approve-ok\n".getBytes(StandardCharsets.UTF_8));
            Tool runScript = findTool(server.context().get("agent.tools"), "run_script");

            // 1) 允许：工具卡在审批上，控制台点允许后拿到正常结果
            FutureTask<JsonNode> allowed = startRun(runScript, "hello.sh", "approve-allow");
            JsonNode pending = waitPending(base, 5000);
            String id = pending == null ? "" : pending.path("id").asText();
            boolean seenOk = pending != null
                    && "sh".equals(pending.path("program").asText())
                    && pending.path("command").asText().contains("hello.sh");
            System.out.println("   " + (seenOk ? "[PASS]" : "[FAIL]")
                    + " 待审请求 → program=" + pending.path("program").asText()
                    + ", command=" + pending.path("command").asText());
            if (!seenOk) {
                failures++;
            }
            decide(base, id, true);
            JsonNode ran = allowed.get(10, TimeUnit.SECONDS);
            boolean allowOk = ran.path("succeeded").asBoolean()
                    && ran.path("stdout").asText().contains("approve-ok");
            System.out.println("   " + (allowOk ? "[PASS]" : "[FAIL]")
                    + " 点允许 → exit=" + ran.path("exitCode").asInt()
                    + ", stdout=" + ran.path("stdout").asText().trim());
            if (!allowOk) {
                failures++;
            }

            // 2) 拒绝：命令一次都没执行，模型收到的是数据不是异常
            FutureTask<JsonNode> rejected = startRun(runScript, "hello.sh", "approve-deny");
            JsonNode deniedPending = waitPending(base, 5000);
            decide(base, deniedPending == null ? "" : deniedPending.path("id").asText(), false);
            JsonNode denied = rejected.get(10, TimeUnit.SECONDS);
            boolean denyOk = denied.path("denied").asBoolean()
                    && denied.path("error").asText().contains("not approved")
                    && !denied.path("succeeded").asBoolean();
            System.out.println("   " + (denyOk ? "[PASS]" : "[FAIL]")
                    + " 点拒绝 → denied=" + denied.path("denied").asBoolean()
                    + ", error=" + brief(denied.path("error").asText(), 60));
            if (!denyOk) {
                failures++;
            }

            // 3) 没人表态：超时自动拒绝，且不能拖到默认的两分钟
            JsonNode pendingLeft = call(base + "/approvals", "GET", null);
            boolean drainedOk = pendingLeft.path("pending").size() == 0;
            System.out.println("   " + (drainedOk ? "[PASS]" : "[FAIL]")
                    + " 两条都判完 → 剩余待审 " + pendingLeft.path("pending").size());
            if (!drainedOk) {
                failures++;
            }
        } finally {
            server.close();
        }

        AgentServer impatient = new AgentServer(selftestConfig(root.resolve("approve-timeout"))
                .allowExec("sh")
                .execApprove(true)
                .execApproveTimeoutMs(400)).start();
        try {
            Path impatientRoot = root.resolve("approve-timeout");
            Files.write(impatientRoot.resolve("hello.sh"),
                    "echo should-not-run\n".getBytes(StandardCharsets.UTF_8));
            Tool runScript = findTool(impatient.context().get("agent.tools"), "run_script");
            long startedAt = System.currentTimeMillis();
            JsonNode expired = JSON.readTree(runScript.run("{\"script\":\"hello.sh\"}"));
            long elapsed = System.currentTimeMillis() - startedAt;
            boolean timeoutOk = expired.path("denied").asBoolean()
                    && expired.path("error").asText().contains("timed out")
                    && elapsed < 5000;
            System.out.println("   " + (timeoutOk ? "[PASS]" : "[FAIL]")
                    + " 没人表态 → 等 " + elapsed + "ms 后 denied="
                    + expired.path("denied").asBoolean()
                    + ", error=" + brief(expired.path("error").asText(), 60));
            if (!timeoutOk) {
                failures++;
            }
        } finally {
            impatient.close();
        }
        return failures;
    }

    /** 工具跑在独立线程上：审批会阻塞调用线程，主线程得空出来扮演控制台 */
    private static FutureTask<JsonNode> startRun(Tool tool, String script, String name) {
        FutureTask<JsonNode> task = new FutureTask<JsonNode>(
                () -> JSON.readTree(tool.run("{\"script\":\"" + script + "\"}")));
        Thread thread = new Thread(task, name);
        thread.setDaemon(true);
        thread.start();
        return task;
    }

    /** 等到至少有一条待审请求，返回排在最前的那条；超时返回 null */
    private static JsonNode waitPending(String base, long timeoutMs) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            JsonNode data = call(base + "/approvals", "GET", null);
            if (data.path("pending").size() > 0) {
                return data.path("pending").get(0);
            }
            Thread.sleep(50);
        }
        return null;
    }

    /** 控制台的一次表态：POST /approvals {id, allow} */
    private static void decide(String base, String id, boolean allow) throws Exception {
        ObjectNode body = JSON.createObjectNode();
        body.put("id", id);
        body.put("allow", allow);
        call(base + "/approvals", "POST", body.toString());
    }

    /** 自检用的 server 配置（与主流程同构，只少了 sleep 工具） */
    private static AgentServer.Config selftestConfig(Path root) {
        return new AgentServer.Config()
                .port(0)
                .root(root)
                .llm(new OfflineLlm())
                .approval(request -> true)
                .initializer(AgentServerDemo::seedWorkspace);
    }

    private static List<String> toolList(JsonNode health) {
        List<String> names = new ArrayList<String>();
        for (JsonNode name : health.path("tools")) {
            names.add(name.asText());
        }
        return names;
    }

    private static Tool findTool(ToolService tools, String name) {
        for (Tool tool : tools.snapshot()) {
            if (tool.name().equals(name)) {
                return tool;
            }
        }
        throw new IllegalStateException("tool not registered: " + name);
    }

    /** 一次响应里所有 tool 事件的工具名（用于验证事件不串台） */
    private static List<String> toolNames(JsonNode reply) {
        List<String> names = new ArrayList<String>();
        if (reply == null) {
            return names;
        }
        for (JsonNode event : reply.path("events")) {
            if ("tool".equals(event.path("type").asText())) {
                names.add(event.path("name").asText());
            }
        }
        return names;
    }

    // ---------- 夹具 ----------

    /**
     * 工作区初始化：skills 非空就跳过（使用者改过的技能不能被覆盖），
     * 否则写两个示例技能和一份素材，保证「从零目录启动」也有东西可玩。
     */
    private static void seedWorkspace(Path root, Path skillsDir) throws Exception {
        if (Files.isDirectory(skillsDir)) {
            try (Stream<Path> entries = Files.list(skillsDir)) {
                if (entries.findAny().isPresent()) {
                    return;
                }
            }
        }
        Files.createDirectories(skillsDir.resolve("markdown-writer"));
        Files.write(skillsDir.resolve("markdown-writer/skill.json"),
                "{\"description\":\"团队 Markdown 报告的格式与分段规范（写报告/周报时使用）\"}"
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(skillsDir.resolve("markdown-writer/SKILL.md"),
                ("# Markdown 报告规范\n"
                        + "1. 先用 list_dir 看一下工作区，再用 read_file 读素材；\n"
                        + "2. 输出固定三段：## 摘要 / ## 详情 / ## 风险；\n"
                        + "3. 不要编造素材里没有的内容。\n")
                        .getBytes(StandardCharsets.UTF_8));
        Files.createDirectories(skillsDir.resolve("release-notes"));
        Files.write(skillsDir.resolve("release-notes/skill.json"),
                "{\"description\":\"发布说明的格式与口径（本周变更对外发布时使用）\"}"
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(skillsDir.resolve("release-notes/SKILL.md"),
                ("# 发布说明规范\n"
                        + "1. 先读 CHANGES.md；\n"
                        + "2. 按「新增 / 修复 / 风险」三段输出，每条一行；\n"
                        + "3. 不编造条目。\n")
                        .getBytes(StandardCharsets.UTF_8));
        Files.write(root.resolve("CHANGES.md"),
                ("- 新增：计费规则支持按门店维度配置\n"
                        + "- 修复：重复提交导致凭证重复生成\n"
                        + "- 风险：历史数据未回刷，报表口径可能不一致\n")
                        .getBytes(StandardCharsets.UTF_8));
    }

    // ---------- 测试用模型 ----------

    /**
     * 离线脚本模型：按消息关键词选一个工具走一轮，再给固定终答。作用是把
     * 「装配 → loop → 工具 → 事件 → 响应」整条链跑通，与模型智能无关。
     */
    private static final class OfflineLlm implements LlmClient {

        @Override
        public LlmReply chat(List<LlmMessage> history, List<Tool> tools, String systemPrompt) {
            LlmMessage last = history.get(history.size() - 1);
            if ("tool".equals(last.role)) {
                return LlmReply.answer("（离线模式）工具已返回：" + brief(last.content, 120));
            }
            String message = last.content == null ? "" : last.content;
            if (message.contains("技能") && hasTool(tools, "use_skill")) {
                return LlmReply.toolCall("call_skill", "use_skill",
                        "{\"name\":\"markdown-writer\"}");
            }
            if ((message.contains("文件") || message.contains("目录"))
                    && hasTool(tools, "list_dir")) {
                return LlmReply.toolCall("call_ls", "list_dir", "{\"path\":\".\"}");
            }
            if (message.contains("sleep") && hasTool(tools, "sleep")) {
                return LlmReply.toolCall("call_sleep", "sleep", "{\"ms\":400}");
            }
            return LlmReply.answer("（离线模式）我收到了：" + message
                    + "。设置 " + AgentServer.ENV_APP_ID + " / " + AgentServer.ENV_BASE_URL
                    + " 后可接入真实模型。");
        }

        private static boolean hasTool(List<Tool> tools, String name) {
            for (Tool tool : tools) {
                if (tool.name().equals(name)) {
                    return true;
                }
            }
            return false;
        }

    }

    /**
     * 必定阻塞指定毫秒的工具，只在回归里装配。
     *
     * <p>唯一用途是给并发断言造一个可观测的等待点：两个会话同时发它，总耗时
     * 接近单次等待就说明两个 run 真的并行（去掉会话锁之前必定是两次相加）。
     * 等待期间占的是本次 run 自己 offload 出来的 worker，不碰主循环。
     */
    private static final class SleepTool implements Tool {

        @Override
        public String name() {
            return "sleep";
        }

        @Override
        public String description() {
            return "阻塞指定毫秒后返回（仅回归用）";
        }

        @Override
        public String parametersSchema() {
            return "{\"type\":\"object\",\"properties\":{\"ms\":{\"type\":\"number\"}}}";
        }

        @Override
        public String run(String arguments) throws Exception {
            JsonNode node = JSON.readTree(arguments == null || arguments.trim().isEmpty()
                    ? "{}" : arguments);
            int ms = node.path("ms").asInt(400);
            Thread.sleep(ms);
            return "{\"slept\":" + ms + "}";
        }

    }

    // ---------- HTTP 客户端 ----------

    private static JsonNode call(String url, String method, String body) throws Exception {
        return JSON.readTree(callRaw(url, method, body));
    }

    /**
     * 只要状态码：断言"关掉审批时这个端点不该能用"，拿到 400 本身就是期望结果，
     * 走 {@link #call} 会直接抛异常，读起来比状态码费劲。
     */
    private static int statusOf(String url, String method, String body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(10000);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = connection.getResponseCode();
        InputStream in = status >= 400 ? connection.getErrorStream() : connection.getInputStream();
        if (in != null) {
            readAll(in);                     // 读完再关：不读完连接不会复用
        }
        connection.disconnect();
        return status;
    }

    /** 返回原始响应文本（SSE 不是 JSON，parse 不适用） */
    private static String callRaw(String url, String method, String body) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        connection.setRequestMethod(method);
        connection.setConnectTimeout(5000);
        connection.setReadTimeout(60000);
        if (body != null) {
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body.getBytes(StandardCharsets.UTF_8));
            }
        }
        int status = connection.getResponseCode();
        InputStream in = status >= 400 ? connection.getErrorStream()
                : connection.getInputStream();
        String text = in == null ? "{}" : new String(readAll(in), StandardCharsets.UTF_8);
        if (status >= 400) {
            throw new IllegalStateException("HTTP " + status + ": " + text);
        }
        return text;
    }

    private static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
        in.close();
        return out.toByteArray();
    }

    private static String brief(String text, int max) {
        if (text == null) {
            return "";
        }
        String flat = text.replace('\n', ' ').trim();
        return flat.length() > max ? flat.substring(0, max) + "..." : flat;
    }

}
