package cordis.demo;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.Executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import cordis.agent.AgentPlugin;
import cordis.agent.LlmClient;
import cordis.agent.LlmReply;
import cordis.agent.Tool;
import cordis.agent.ToolService;
import cordis.agent.browser.cdp.CdpTools;
import cordis.browser.cdp.CdpBrowserPlugin;
import cordis.browser.cdp.CdpBrowserService;
import cordis.core.Context;
import cordis.core.Fiber;
import cordis.http.HttpAccessPolicy;
import cordis.util.Maps;

/**
 * 纯 CDP 浏览器引擎的离线回归：本地起靶子页，走完整的 open → 取 ref → type →
 * click → 读结果 链路，不访问外网、不经过 Playwright / node。
 *
 * <pre>
 *   java -cp target/classes:$(cat target/classpath.txt) cordis.demo.CdpBrowserToolDemo
 * </pre>
 *
 * <p>需要本机装有 Chrome / Chromium / Edge 之一（自动探测）。
 */
public final class CdpBrowserToolDemo {

    private static final ObjectMapper JSON = new ObjectMapper();

    private static final String PAGE_SEARCH = "<!doctype html><html><head><meta charset='utf-8'>"
            + "<title>天气查询</title></head><body>"
            + "<h1>天气查询</h1>"
            + "<label for='city'>城市</label>"
            + "<input id='city' name='city' placeholder='输入城市'>"
            + "<button id='go' onclick=\"document.getElementById('out').textContent = "
            + "document.getElementById('city').value + ' 晴 12~24C'\">查询</button>"
            + "<div id='out'>--</div>"
            + "<ul><li><a href='/next'>下一页</a></li></ul>"
            + "</body></html>";

    private static final String PAGE_NEXT = "<!doctype html><html><head><meta charset='utf-8'>"
            + "<title>第二页</title></head><body><h1>第二页</h1>"
            + "<a href='/search'>返回</a></body></html>";

    private static final String PAGE_SLOW = "<!doctype html><html><head><meta charset='utf-8'>"
            + "<title>慢加载</title></head><body><h1>慢加载</h1>"
            + "<div id='out'>加载中</div>"
            + "<script>setTimeout(function(){document.getElementById('out').textContent"
            + " = '加载完成';}, 1200);</script></body></html>";

    private static final String PAGE_KEYS = "<!doctype html><html><head><meta charset='utf-8'>"
            + "<title>按键</title></head><body><h1>按键</h1>"
            + "<div id='out'>未按键</div>"
            + "<script>document.addEventListener('keydown', function(e){"
            + "document.getElementById('out').textContent = '按了 ' + e.key;});</script>"
            + "</body></html>";

    private static final String PAGE_DIALOG = "<!doctype html><html><head><meta charset='utf-8'>"
            + "<title>弹窗</title></head><body><h1>弹窗</h1>"
            + "<button id='ask' onclick=\"if (confirm('确定吗')) {"
            + "document.getElementById('out').textContent = '已确认'; }\">弹确认框</button>"
            + "<div id='out'>--</div></body></html>";

    private CdpBrowserToolDemo() {
    }

    public static void main(String[] args) throws Exception {
        int failures = 0;
        final HttpServer target = startTarget();
        final int port = target.getAddress().getPort();
        final String base = "http://127.0.0.1:" + port;
        final Path shots = Paths.get("target", "cdp-demo-shots").toAbsolutePath();

        final Context ctx = Context.root();
        final Fiber agentFiber = ctx.registry.use(AgentPlugin.INSTANCE,
                Maps.of("llm", unusedLlm())).await().join();
        final Fiber cdpFiber = ctx.registry.use(CdpBrowserPlugin.INSTANCE,
                Maps.of("policy", HttpAccessPolicy.hosts("127.0.0.1:" + port),
                        "screenshotDir", shots.toString(),
                        "snapshotChars", 8000)).await().join();
        final Fiber toolsFiber = ctx.registry.use(CdpTools.INSTANCE, Maps.of()).await().join();

        try {
            final ToolService tools = ctx.get("agent.tools");
            final CdpBrowserService cdp = ctx.get("cdp.browser");

            failures += ok("装配后能看到 8 个 cdp_* 工具", () -> {
                int count = 0;
                for (Tool tool : tools.snapshot()) {
                    if (tool.name().startsWith("cdp_")) {
                        count++;
                    }
                }
                return count == 8;
            });

            Tool open = tool(tools, "cdp_open");
            Tool snapshot = tool(tools, "cdp_snapshot");
            Tool click = tool(tools, "cdp_click");
            Tool type = tool(tools, "cdp_type");
            Tool press = tool(tools, "cdp_press");
            Tool wait = tool(tools, "cdp_wait");
            Tool screenshot = tool(tools, "cdp_screenshot");
            Tool close = tool(tools, "cdp_close");

            // ---- 打开：拿到带 ref 的无障碍树 ----
            JsonNode opened = call(open, new ObjectNode(JSON.getNodeFactory())
                    .put("url", base + "/search").put("waitMs", 300));
            final String pageId = opened.path("pageId").asText();
            failures += ok("打开页面拿到标题与带 ref 的快照", () ->
                    opened.path("title").asText().contains("天气")
                            && opened.path("url").asText().endsWith("/search")
                            && opened.path("snapshot").asText().contains("[ref=")
                            && !pageId.isEmpty());

            final String textboxRef = ref(opened.path("snapshot").asText(), "textbox");
            final String buttonRef = ref(opened.path("snapshot").asText(), "button");
            final String linkRef = ref(opened.path("snapshot").asText(), "link");
            failures += ok("从快照里解析出输入框、按钮与链接的 ref", () ->
                    textboxRef != null && buttonRef != null && linkRef != null);

            // ---- 输入 + 点击：结果只可能由页面 JS 写出来 ----
            call(type, new ObjectNode(JSON.getNodeFactory())
                    .put("pageId", pageId).put("ref", textboxRef).put("text", "北京"));
            JsonNode afterClick = call(click, new ObjectNode(JSON.getNodeFactory())
                    .put("pageId", pageId).put("ref", buttonRef));
            failures += ok("type + click 之后读到 JS 写出来的结果", () ->
                    afterClick.path("snapshot").asText().contains("北京 晴 12~24C"));

            // ---- 截图 ----
            JsonNode shot = call(screenshot, new ObjectNode(JSON.getNodeFactory())
                    .put("pageId", pageId));
            final Path shotFile = Paths.get(shot.path("path").asText());
            failures += ok("截图落盘且不是空文件", () ->
                    Files.size(shotFile) > 2000);

            // ---- 按键：真实 keydown 事件 ----
            JsonNode keys = call(open, new ObjectNode(JSON.getNodeFactory())
                    .put("url", base + "/keys").put("waitMs", 200));
            final String keysId = keys.path("pageId").asText();
            JsonNode afterKey = call(press, new ObjectNode(JSON.getNodeFactory())
                    .put("pageId", keysId).put("key", "ArrowDown"));
            failures += ok("press ArrowDown 触发页面 keydown 监听", () ->
                    afterKey.path("snapshot").asText().contains("按了 ArrowDown")
                            || afterKey.path("text").asText().contains("按了 ArrowDown"));

            // ---- 慢加载：wait 之后才看得到 ----
            JsonNode slow = call(open, new ObjectNode(JSON.getNodeFactory())
                    .put("url", base + "/slow").put("waitMs", 100));
            final String slowId = slow.path("pageId").asText();
            failures += ok("首次快照里还没有异步内容", () ->
                    !slow.path("snapshot").asText().contains("加载完成")
                            && !slow.path("text").asText().contains("加载完成"));
            JsonNode afterWait = call(wait, new ObjectNode(JSON.getNodeFactory())
                    .put("pageId", slowId).put("ms", 1600));
            failures += ok("cdp_wait 之后拿到异步内容", () ->
                    afterWait.path("snapshot").asText().contains("加载完成")
                            || afterWait.path("text").asText().contains("加载完成"));

            // ---- 弹窗：confirm 自动确定，不能把页面卡死 ----
            JsonNode dialog = call(open, new ObjectNode(JSON.getNodeFactory())
                    .put("url", base + "/dialog").put("waitMs", 200));
            final String dialogId = dialog.path("pageId").asText();
            final String dialogButton = ref(dialog.path("snapshot").asText(), "button");
            JsonNode afterDialog = call(click, new ObjectNode(JSON.getNodeFactory())
                    .put("pageId", dialogId).put("ref", dialogButton));
            failures += ok("confirm 弹窗被自动确定，后续脚本继续执行", () ->
                    afterDialog.path("snapshot").asText().contains("已确认")
                            || afterDialog.path("text").asText().contains("已确认"));

            // ---- 链接点击导航 ----
            JsonNode afterNav = call(click, new ObjectNode(JSON.getNodeFactory())
                    .put("pageId", pageId).put("ref", linkRef));
            failures += ok("点击链接后快照来自新页面", () ->
                    afterNav.path("title").asText().contains("第二页")
                            && afterNav.path("url").asText().endsWith("/next"));

            // ---- 策略 ----
            failures += ok("file:// 被拒绝（能直接读本机文件）", () -> {
                String error = failure(open, new ObjectNode(JSON.getNodeFactory())
                        .put("url", "file:///etc/passwd"));
                return error.contains("only opens http/https");
            });
            failures += ok("白名单外的主机被拒绝", () -> {
                String error = failure(open, new ObjectNode(JSON.getNodeFactory())
                        .put("url", "http://localhost:" + port + "/search"));
                return error.contains("navigation denied") && error.contains("localhost");
            });

            // ---- 多页隔离与关闭 ----
            final int before = cdp.pageCount();
            JsonNode next = call(open, new ObjectNode(JSON.getNodeFactory())
                    .put("url", base + "/next").put("waitMs", 200));
            final String nextId = next.path("pageId").asText();
            failures += ok("新页面单独占一个句柄（不串到旧页面）", () ->
                    !nextId.equals(pageId)
                            && !nextId.equals(slowId)
                            && cdp.pageCount() == before + 1
                            && next.path("title").asText().contains("第二页"));
            failures += ok("旧页面的 JS 状态仍然保留", () ->
                    call(snapshot, new ObjectNode(JSON.getNodeFactory())
                            .put("pageId", keysId)).path("snapshot").asText()
                            .contains("按了 ArrowDown"));

            JsonNode closed = call(close, new ObjectNode(JSON.getNodeFactory())
                    .put("pageId", nextId));
            failures += ok("close 之后页数回落到原值", () ->
                    closed.path("closed").asBoolean()
                            && cdp.pageCount() == before);
            failures += ok("对已关页面再操作报 unknown page", () ->
                    failure(snapshot, new ObjectNode(JSON.getNodeFactory())
                            .put("pageId", nextId)).contains("unknown page"));
            failures += ok("不存在的 ref 报 unknown ref", () -> {
                JsonNode again = call(snapshot, new ObjectNode(JSON.getNodeFactory())
                        .put("pageId", keysId));
                String stale = failure(click, new ObjectNode(JSON.getNodeFactory())
                        .put("pageId", keysId).put("ref", "e999"));
                return stale.contains("unknown ref") && again.path("snapshot").asText().contains("[ref=");
            });
        } finally {
            target.stop(0);
            toolsFiber.dispose();
            cdpFiber.dispose();
            agentFiber.dispose();
            ctx.scheduler.awaitIdle();
            ctx.scheduler.shutdown();
        }

        System.out.println(failures == 0 ? "[cdp-browser-tool-demo] PASS"
                : "[cdp-browser-tool-demo] FAIL " + failures);
        System.exit(failures == 0 ? 0 : 1);
    }

    // ---------- 靶子服务 ----------

    private static HttpServer startTarget() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/search", exchange -> html(exchange, PAGE_SEARCH));
        server.createContext("/next", exchange -> html(exchange, PAGE_NEXT));
        server.createContext("/slow", exchange -> html(exchange, PAGE_SLOW));
        server.createContext("/keys", exchange -> html(exchange, PAGE_KEYS));
        server.createContext("/dialog", exchange -> html(exchange, PAGE_DIALOG));
        server.setExecutor(Executors.newFixedThreadPool(4, r -> {
            Thread thread = new Thread(r, "cdp-tool-demo");
            thread.setDaemon(true);
            return thread;
        }));
        server.start();
        return server;
    }

    private static void html(HttpExchange exchange, String body) throws java.io.IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    /** 只为满足 AgentPlugin 的装配要求：本 demo 直接调工具，不跑 loop */
    private static LlmClient unusedLlm() {
        return (history, available, system) -> LlmReply.answer("unused");
    }

    // ---------- 断言辅助 ----------

    private interface Call {

        String run() throws Exception;

    }

    private static int ok(String name, Check check) {
        try {
            boolean passed = check.run();
            System.out.println("   " + (passed ? "[PASS]" : "[FAIL]") + " " + name);
            return passed ? 0 : 1;
        } catch (Throwable t) {
            System.out.println("   [FAIL] " + name + " → " + t);
            return 1;
        }
    }

    private interface Check {

        boolean run() throws Exception;

    }

    private static JsonNode call(Tool tool, ObjectNode args) throws Exception {
        return JSON.readTree(tool.run(JSON.writeValueAsString(args)));
    }

    /** 跑一次并拿到异常消息链：期望失败的用例用它 */
    private static String failure(Tool tool, ObjectNode args) {
        try {
            return "expected failure but got: "
                    + JSON.readTree(tool.run(JSON.writeValueAsString(args)));
        } catch (Throwable t) {
            StringBuilder messages = new StringBuilder();
            for (Throwable current = t; current != null; current = current.getCause()) {
                if (messages.length() > 0) {
                    messages.append(" <- ");
                }
                messages.append(current.getMessage());
            }
            return messages.toString();
        }
    }

    private static Tool tool(ToolService tools, String name) {
        for (Tool tool : tools.snapshot()) {
            if (tool.name().equals(name)) {
                return tool;
            }
        }
        throw new IllegalStateException("tool not registered: " + name);
    }

    /** 从无障碍树里取某一类节点的 ref（形如 {@code - textbox "城市" [ref=e4]}） */
    private static String ref(String snapshot, String role) {
        for (String line : snapshot.split("\n")) {
            if (line.contains(" " + role) || line.contains(": " + role)) {
                int at = line.indexOf("[ref=");
                if (at >= 0) {
                    int end = line.indexOf(']', at);
                    if (end > at) {
                        return line.substring(at + 5, end);
                    }
                }
            }
        }
        return null;
    }

}
