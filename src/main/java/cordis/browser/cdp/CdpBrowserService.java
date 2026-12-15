package cordis.browser.cdp;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.stream.Stream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import cordis.browser.PageSnapshot;
import cordis.core.Context;
import cordis.core.Promise;
import cordis.core.Service;
import cordis.http.HttpAccessPolicy;

/**
 * 第二套浏览器引擎：<b>不走 Playwright，直接说 Chrome DevTools Protocol</b>。
 *
 * <p>对外契约与 {@code BrowserService} 完全一致（同样是 8 个动作、同样的
 * {@link PageSnapshot} 形态、同样的 {@code [ref=eN]} 语义），差别只在实现：
 *
 * <ul>
 *   <li><b>自己起 Chrome</b>：{@code chrome --headless=new --remote-debugging-port=0
 *       --user-data-dir=<temp>}，从 stderr 读 {@code DevTools listening on ws://…}，
 *       用 okhttp 的 WebSocket 连上去；也可以不自己起，配置 {@code remote} 连到
 *       外部已运行的浏览器（{@code http://host:9222} 或现成的 {@code ws://…}），
 *       此时关服务只断开连接，不杀对端浏览器；</li>
 *   <li><b>自己建页面</b>：{@code Target.createTarget} + {@code Target.attachToTarget
 *       flatten}，之后每条命令带 {@code sessionId}；</li>
 *   <li><b>自己拼快照</b>：{@code Accessibility.getFullAXTree} 返回的是<b>扁平</b>
 *       节点表，这里按 {@code childIds} 还原成树、剪掉没有名字的包装层，再按出现
 *       顺序给可定位节点编号 {@code [ref=eN]}，并把 {@code ref → backendDOMNodeId}
 *       记在页面会话上（每次快照重建）；</li>
 *   <li><b>自己点</b>：{@code DOM.resolveNode} 拿到对象 → 页内
 *       {@code scrollIntoView + getBoundingClientRect} 算中心点 →
 *       {@code Input.dispatchMouseEvent} 按下/抬起（不用 {@code el.click()}，
 *       那样不触发 hover 链，受控组件也可能不认）。</li>
 * </ul>
 *
 * <p>已知边界（相对 Playwright 的差距，写在这里免得被当成 bug）：
 * <ul>
 *   <li>只支持 Chromium 内核（Chrome / Edge / Chromium），没有 Firefox/WebKit；</li>
 *   <li>没有自动等待：元素不可见时直接报错让模型重取快照，不做重试；</li>
 *   <li>跨进程 iframe（OOPIF）里的节点属于另一个 target，取不到；同进程 iframe 可以；</li>
 *   <li>弹窗（{@code alert/confirm/prompt}）一律自动「确定」，否则页面会卡住；</li>
 *   <li>点击 {@code target=_blank} 打开的新标签页不会自动登记成新 pageId（与
 *       {@code BrowserService} 行为一致）。</li>
 * </ul>
 *
 * <p>线程模型与 {@code BrowserService} 同构：阻塞方法必须跑在 worker 上
 * （{@link #assertNotMainLoop} 兜底），每页一把 {@link ReentrantLock} 串行化操作，
 * 启动过程用 {@link #startLock} 串行化。
 */
public class CdpBrowserService extends Service {

    private static final Logger LOG = LoggerFactory.getLogger(CdpBrowserService.class);

    private static final ObjectMapper JSON = new ObjectMapper();

    public static final int DEFAULT_MAX_PAGES = 8;

    public static final int DEFAULT_TIMEOUT_MS = 20000;

    public static final int DEFAULT_SNAPSHOT_CHARS = 12000;

    /** 默认 UA：有些站点对 HeadlessChrome 直接返 403，换成常规 Chrome 串更稳 */
    public static final String DEFAULT_USER_AGENT = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)"
            + " AppleWebKit/537.36 (KHTML, like Gecko) Chrome/158.0.0.0 Safari/537.36";

    public static final int VIEWPORT_WIDTH = 1440;

    public static final int VIEWPORT_HEIGHT = 900;

    /** 纯文本节点：只输出内容，不给 ref（点一段文字没有意义） */
    private static final Set<String> TEXT_ROLES = new HashSet<>(Arrays.asList(
            "StaticText", "InlineTextBox", "text"));

    /** 这些角色把自己的值当子节点挂出来；直接从 value 属性读，快照更干净也更稳 */
    private static final Set<String> TEXT_VALUE_ROLES = new HashSet<>(Arrays.asList(
            "textbox", "searchbox"));

    /** 纯结构节点：不输出自己这一行，直接把子节点提到当前层级 */
    private static final Set<String> TRANSPARENT_ROLES = new HashSet<>(Arrays.asList(
            "none", "presentation", "Ignored", "RootWebArea", "WebArea"));

    /**
     * 值得让模型看见的角色。不在表里、又没有名字的节点（典型是布局用的
     * {@code <div>} → {@code generic}）只有在「下面还有值得看的东西」时才会作为
     * 包装层输出一行，否则整棵子树都会被剪掉——这是快照不膨胀的关键。
     */
    private static final Set<String> INTERESTING_ROLES = new HashSet<>(Arrays.asList(
            "button", "link", "textbox", "searchbox", "checkbox", "radio", "combobox",
            "listbox", "option", "menuitem", "menuitemcheckbox", "menuitemradio", "tab",
            "switch", "slider", "spinbutton", "treeitem",
            "heading", "img", "image", "paragraph", "list", "listitem", "table", "row",
            "cell", "columnheader", "rowheader", "dialog", "alertdialog", "alert", "status",
            "log", "note", "tooltip", "form", "region", "article", "navigation", "banner",
            "main", "contentinfo", "search", "complementary", "menu", "menubar", "tablist",
            "tabpanel", "tree", "treegrid", "grid", "gridcell", "toolbar", "progressbar",
            "meter", "separator", "group", "figure", "caption", "definition", "term",
            "blockquote"));

    private final HttpAccessPolicy policy;

    private final Path screenshotDir;

    private final int maxPages;

    private final int timeoutMs;

    private final int snapshotChars;

    private final boolean headless;

    /** Chrome 可执行文件；空串 = 自动探测系统 Chrome / Chromium / Edge */
    private final String chrome;

    /** 远程浏览器地址（http://host:9222 或 ws://…）；空串 = 本地拉起 Chrome */
    private final String remote;

    private final String userAgent;

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

    /** CDP sessionId → 页面会话，事件路由用 */
    private final Map<String, Session> cdpSessions = new ConcurrentHashMap<>();

    private final AtomicInteger pageIds = new AtomicInteger();

    private final Object startLock = new Object();

    private CdpConnection conn;

    private Process chromeProcess;

    private Path chromeProfile;

    private volatile String chromeWs;

    private boolean closed;

    public CdpBrowserService(Context ctx, HttpAccessPolicy policy, Path screenshotDir, int maxPages,
                             int timeoutMs, int snapshotChars, boolean headless, String chrome,
                             String userAgent) {
        this(ctx, policy, screenshotDir, maxPages, timeoutMs, snapshotChars, headless, chrome,
                userAgent, "");
    }

    /**
     * @param remote 远程浏览器地址；非空时不再探测/启动本机 Chrome，而是连到这个
     *               CDP 端点（{@code http://host:9222}、{@code host:9222}、
     *               {@code ws://…} 都行）；关服务时只断 WebSocket，不杀对端进程
     */
    public CdpBrowserService(Context ctx, HttpAccessPolicy policy, Path screenshotDir, int maxPages,
                             int timeoutMs, int snapshotChars, boolean headless, String chrome,
                             String userAgent, String remote) {
        super(ctx, "cdp.browser");
        this.policy = policy == null ? HttpAccessPolicy.denyAll() : policy;
        this.screenshotDir = screenshotDir;
        this.maxPages = Math.max(1, maxPages);
        this.timeoutMs = Math.max(1000, timeoutMs);
        this.snapshotChars = Math.max(1000, snapshotChars);
        this.headless = headless;
        this.chrome = chrome == null ? "" : chrome.trim();
        this.userAgent = userAgent == null || userAgent.trim().isEmpty()
                ? DEFAULT_USER_AGENT : userAgent.trim();
        this.remote = remote == null ? "" : remote.trim();
    }

    /** 远程 CDP 地址；空串 = 本地拉起 Chrome */
    public String remoteEndpoint() {
        return remote;
    }

    public boolean isRemote() {
        return !remote.isEmpty();
    }

    // ---------- 页面生命周期 ----------

    /** 打开页面并返回首屏快照；{@code waitMs} 是导航后额外等待（SPA 渲染） */
    public Promise<PageSnapshot> open(final String url, final long waitMs) {
        return ctx.scheduler.offload(() -> openSync(url, waitMs));
    }

    public PageSnapshot openSync(String url, long waitMs) {
        assertNotMainLoop("CdpBrowserService.openSync");
        URI target = parse(url);
        check(target);
        evictIfFull();
        long start = System.currentTimeMillis();

        CdpConnection connection = ensureStarted();
        String pageId = "p" + pageIds.incrementAndGet();
        String targetId;
        String cdpSessionId;
        try {
            ObjectNode create = object();
            create.put("url", "about:blank");
            targetId = connection.send("Target.createTarget", create, null, timeoutMs)
                    .path("targetId").asText("");
            if (targetId.isEmpty()) {
                throw new IllegalStateException("Target.createTarget returned no targetId");
            }
            ObjectNode attach = object();
            attach.put("targetId", targetId);
            attach.put("flatten", true);
            cdpSessionId = connection.send("Target.attachToTarget", attach, null, timeoutMs)
                    .path("sessionId").asText("");
            if (cdpSessionId.isEmpty()) {
                throw new IllegalStateException("Target.attachToTarget returned no sessionId");
            }
        } catch (RuntimeException e) {
            throw new IllegalStateException("open " + url + " failed: " + summary(e), e);
        }

        Session session = new Session(pageId, targetId, cdpSessionId);
        sessions.put(pageId, session);
        cdpSessions.put(cdpSessionId, session);
        session.lock.lock();
        try {
            connection.send("Page.enable", null, cdpSessionId, timeoutMs);
            ObjectNode metrics = object();
            metrics.put("width", VIEWPORT_WIDTH);
            metrics.put("height", VIEWPORT_HEIGHT);
            metrics.put("deviceScaleFactor", 1);
            metrics.put("mobile", false);
            connection.send("Emulation.setDeviceMetricsOverride", metrics, cdpSessionId, timeoutMs);
            navigate(connection, session, target.toString());
            // 重定向之后的最终地址同样要过策略：白名单站点 302 到内网是最常见的绕过
            String finalUrl = evalString(connection, session, "location.href");
            if (finalUrl != null && !finalUrl.isEmpty()) {
                check(parse(finalUrl));
            }
            if (waitMs > 0) {
                sleep(waitMs);
            }
            return snapshot(session, start);
        } catch (RuntimeException e) {
            sessions.remove(pageId);
            cdpSessions.remove(cdpSessionId, session);
            closeTarget(connection, session);
            throw new IllegalStateException("open " + url + " failed: " + summary(e), e);
        } finally {
            session.lock.unlock();
        }
    }

    /** 关闭一个页面；返回是否真的关掉了（重复 close 返回 false） */
    public Promise<Boolean> close(final String pageId) {
        return ctx.scheduler.offload(() -> closeSync(pageId));
    }

    public boolean closeSync(String pageId) {
        assertNotMainLoop("CdpBrowserService.closeSync");
        Session session = sessions.remove(pageId);
        if (session == null) {
            return false;
        }
        cdpSessions.remove(session.cdpSessionId, session);
        session.lock.lock();
        try {
            CdpConnection connection = conn;
            if (connection != null && !connection.isClosed()) {
                closeTarget(connection, session);
            }
        } finally {
            session.lock.unlock();
        }
        return true;
    }

    public int pageCount() {
        return sessions.size();
    }

    /** 已打开的页面句柄（给 /health 与调试用） */
    public Set<String> pageIds() {
        return sessions.keySet();
    }

    // ---------- 读 ----------

    public Promise<PageSnapshot> snapshot(final String pageId) {
        return ctx.scheduler.offload(() -> snapshotSync(pageId));
    }

    public PageSnapshot snapshotSync(String pageId) {
        assertNotMainLoop("CdpBrowserService.snapshotSync");
        ensureStarted();
        Session session = session(pageId);
        session.lock.lock();
        try {
            long start = System.currentTimeMillis();
            return snapshot(session, start);
        } finally {
            session.lock.unlock();
        }
    }

    // ---------- 交互 ----------

    /** 按 ref 点击，返回点击后的快照（通常就是模型最关心的「结果页」） */
    public Promise<PageSnapshot> click(final String pageId, final String ref) {
        return ctx.scheduler.offload(() -> clickSync(pageId, ref));
    }

    public PageSnapshot clickSync(String pageId, String ref) {
        assertNotMainLoop("CdpBrowserService.clickSync");
        CdpConnection connection = ensureStarted();
        Session session = session(pageId);
        session.lock.lock();
        try {
            long start = System.currentTimeMillis();
            int backend = backendOf(session, requireRef(ref));
            String objectId = resolveObject(connection, session, backend);
            double[] point;
            try {
                point = measure(connection, session, objectId);
            } finally {
                release(connection, session, objectId);
            }
            if (point == null) {
                throw new IllegalStateException("element has no layout box (it may be hidden,"
                        + " or the ref is stale — take a fresh snapshot)");
            }
            if (point[0] < 0 || point[1] < 0 || point[0] > point[2] || point[1] > point[3]) {
                throw new IllegalStateException("element is outside the viewport ("
                        + (int) point[0] + "," + (int) point[1] + ") — take a fresh snapshot");
            }
            NavWatch watch = new NavWatch(session);
            try {
                dispatchMouse(connection, session, "mouseMoved", point[0], point[1], "none", 0, 0);
                dispatchMouse(connection, session, "mousePressed", point[0], point[1], "left", 1, 1);
                dispatchMouse(connection, session, "mouseReleased", point[0], point[1], "left", 1, 0);
                watch.await(250);
                awaitReady(connection, session);
            } finally {
                watch.close(session);
            }
            return snapshot(session, start);
        } catch (RuntimeException e) {
            throw new IllegalStateException("click " + ref + " failed: " + summary(e), e);
        } finally {
            session.lock.unlock();
        }
    }

    /** 按 ref 填入文本；{@code submit} 为真时回车提交 */
    public Promise<PageSnapshot> type(final String pageId, final String ref,
                                      final String text, final boolean submit) {
        return ctx.scheduler.offload(() -> typeSync(pageId, ref, text, submit));
    }

    public PageSnapshot typeSync(String pageId, String ref, String text, boolean submit) {
        assertNotMainLoop("CdpBrowserService.typeSync");
        CdpConnection connection = ensureStarted();
        Session session = session(pageId);
        session.lock.lock();
        try {
            long start = System.currentTimeMillis();
            int backend = backendOf(session, requireRef(ref));
            String objectId = resolveObject(connection, session, backend);
            try {
                // focus + 全选（input/textarea 走 select()，contenteditable 用 Range）：
                // 随后一条 Input.insertText 就会替换掉原有内容，与 Playwright fill 同路
                ObjectNode params = object();
                params.put("objectId", objectId);
                params.put("functionDeclaration", "function(){"
                        + "this.focus();"
                        + "if (typeof this.select === 'function') { this.select(); return; }"
                        + "if (this.isContentEditable) {"
                        + "  var range = document.createRange();"
                        + "  range.selectNodeContents(this);"
                        + "  var selection = window.getSelection();"
                        + "  selection.removeAllRanges();"
                        + "  selection.addRange(range);"
                        + "}}");
                params.put("returnByValue", true);
                connection.send("Runtime.callFunctionOn", params, session.cdpSessionId, timeoutMs);
            } finally {
                release(connection, session, objectId);
            }
            NavWatch watch = new NavWatch(session);
            try {
                if (text != null && !text.isEmpty()) {
                    ObjectNode params = object();
                    params.put("text", text);
                    connection.send("Input.insertText", params, session.cdpSessionId, timeoutMs);
                    sleep(80);
                }
                if (submit) {
                    pressKey(connection, session, "Enter");
                }
                watch.await(250);
                awaitReady(connection, session);
            } finally {
                watch.close(session);
            }
            return snapshot(session, start);
        } catch (RuntimeException e) {
            throw new IllegalStateException("type into " + ref + " failed: " + summary(e), e);
        } finally {
            session.lock.unlock();
        }
    }

    /** 发送一个按键（Enter / Tab / Escape / ArrowDown …） */
    public Promise<PageSnapshot> press(final String pageId, final String key) {
        return ctx.scheduler.offload(() -> pressSync(pageId, key));
    }

    public PageSnapshot pressSync(String pageId, String key) {
        assertNotMainLoop("CdpBrowserService.pressSync");
        CdpConnection connection = ensureStarted();
        Session session = session(pageId);
        session.lock.lock();
        try {
            long start = System.currentTimeMillis();
            NavWatch watch = new NavWatch(session);
            try {
                pressKey(connection, session, key == null || key.trim().isEmpty()
                        ? "Enter" : key.trim());
                watch.await(250);
                awaitReady(connection, session);
            } finally {
                watch.close(session);
            }
            return snapshot(session, start);
        } catch (RuntimeException e) {
            throw new IllegalStateException("press " + key + " failed: " + summary(e), e);
        } finally {
            session.lock.unlock();
        }
    }

    /** 干等一会再看快照：懒加载页面没有可等的元素时用它 */
    public Promise<PageSnapshot> waitFor(final String pageId, final long ms) {
        return ctx.scheduler.offload(() -> waitSync(pageId, ms));
    }

    public PageSnapshot waitSync(String pageId, long ms) {
        assertNotMainLoop("CdpBrowserService.waitSync");
        ensureStarted();
        Session session = session(pageId);
        session.lock.lock();
        try {
            long start = System.currentTimeMillis();
            sleep(Math.max(0, Math.min(ms, 60000)));
            return snapshot(session, start);
        } finally {
            session.lock.unlock();
        }
    }

    // ---------- 截图 ----------

    /** 整页截图，返回落盘后的绝对路径（模型看不到图，但人可以在工作区里看） */
    public Promise<String> screenshot(final String pageId) {
        return ctx.scheduler.offload(() -> screenshotSync(pageId));
    }

    public String screenshotSync(String pageId) {
        assertNotMainLoop("CdpBrowserService.screenshotSync");
        CdpConnection connection = ensureStarted();
        Session session = session(pageId);
        session.lock.lock();
        try {
            ObjectNode params = object();
            params.put("format", "png");
            String data = connection.send("Page.captureScreenshot", params, session.cdpSessionId,
                    timeoutMs).path("data").asText("");
            if (data.isEmpty()) {
                throw new IllegalStateException("Page.captureScreenshot returned no data");
            }
            Files.createDirectories(screenshotDir);
            Path file = screenshotDir.resolve("shot-cdp-" + pageId + "-"
                    + System.currentTimeMillis() + ".png");
            Files.write(file, Base64.getDecoder().decode(data));
            return file.toString();
        } catch (IOException e) {
            throw new IllegalStateException("screenshot dir not writable: " + screenshotDir, e);
        } catch (RuntimeException e) {
            throw new IllegalStateException("screenshot failed: " + summary(e), e);
        } finally {
            session.lock.unlock();
        }
    }

    // ---------- 预热与关闭 ----------

    /** 提前把 Chrome 拉起来，避免首个工具调用等进程启动 */
    public void prewarmSync() {
        assertNotMainLoop("CdpBrowserService.prewarmSync");
        if (isClosed()) {
            return;
        }
        ensureStarted();
    }

    /** 已卸载：预热与工具调用据此早退 */
    public boolean isClosed() {
        synchronized (startLock) {
            return closed;
        }
    }

    public boolean isStarted() {
        synchronized (startLock) {
            return conn != null && !conn.isClosed();
        }
    }

    /** 关掉所有页面与 Chrome（插件卸载时调用），可重复调用 */
    public void shutdownSync() {
        assertNotMainLoop("CdpBrowserService.shutdownSync");
        synchronized (startLock) {
            closed = true;
            sessions.clear();
            cdpSessions.clear();
            stopChrome();
        }
    }

    // ---------- 启动与连接 ----------

    private CdpConnection ensureStarted() {
        synchronized (startLock) {
            if (closed) {
                throw new IllegalStateException("cdp browser service is closed");
            }
            if (conn != null && !conn.isClosed()) {
                return conn;
            }
            if (conn != null) {
                // 旧连接已断开（本地 Chrome 崩了 / 远端浏览器重启）：旧页面句柄全部失效
                clearSessions();
            }
            stopChrome();
            long begin = System.currentTimeMillis();
            if (!remote.isEmpty()) {
                return connectRemote(begin);
            }
            String exe = resolveChrome(chrome);
            Path profile;
            try {
                profile = Files.createTempDirectory("cordis-cdp-");
            } catch (IOException e) {
                throw new IllegalStateException("cannot create chrome profile dir: " + e.getMessage(), e);
            }
            List<String> command = new ArrayList<>();
            command.add(exe);
            command.add("--remote-debugging-port=0");
            command.add("--user-data-dir=" + profile);
            command.add("--no-first-run");
            command.add("--no-default-browser-check");
            command.add("--disable-background-networking");
            command.add("--disable-component-update");
            command.add("--disable-sync");
            command.add("--disable-default-apps");
            command.add("--disable-extensions");
            command.add("--mute-audio");
            command.add("--hide-scrollbars");
            // Chrome 自己的 sandbox 在容器 / 嵌套沙箱里起不来（renderer 直接拉不起来，
            // Page.enable 会一直没有响应）。Playwright 默认 chromiumSandbox=false，
            // 同样会传 --no-sandbox，这里保持一致；/dev/shm 在容器里常常只有 64M
            command.add("--no-sandbox");
            command.add("--disable-dev-shm-usage");
            command.add("--window-size=" + VIEWPORT_WIDTH + "," + VIEWPORT_HEIGHT);
            command.add("--user-agent=" + userAgent);
            if (headless) {
                command.add("--headless=new");
            }
            command.add("about:blank");

            Process process;
            try {
                process = new ProcessBuilder(command).redirectErrorStream(true).start();
            } catch (IOException e) {
                throw new IllegalStateException("cannot launch chrome (" + exe + "): "
                        + e.getMessage(), e);
            }
            chromeProcess = process;
            chromeProfile = profile;

            // Chrome 起来后第一件事就是把 DevTools 地址打到 stderr；同时持续排空输出，
            // 否则管道写满会把 Chrome 阻塞住
            final CountDownLatch listening = new CountDownLatch(1);
            final Deque<String> tail = new ArrayDeque<>();
            Thread reader = new Thread(() -> {
                try (BufferedReader in = new BufferedReader(new InputStreamReader(
                        process.getInputStream(), StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = in.readLine()) != null) {
                        if (line.startsWith("DevTools listening on ws://")) {
                            chromeWs = line.substring("DevTools listening on ".length()).trim();
                            listening.countDown();
                        } else {
                            synchronized (tail) {
                                if (tail.size() >= 20) {
                                    tail.removeFirst();
                                }
                                tail.addLast(line);
                            }
                        }
                    }
                } catch (IOException ignored) {
                    // 进程退出时管道关闭，正常
                }
            }, "cdp-chrome-output");
            reader.setDaemon(true);
            reader.start();

            boolean up;
            try {
                up = listening.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                up = false;
            }
            if (!up || chromeWs == null) {
                String tailText;
                synchronized (tail) {
                    tailText = String.join(" | ", tail);
                }
                boolean alive = process.isAlive();
                int code = alive ? 0 : exitCode(process);
                stopChrome();
                throw new IllegalStateException("chrome did not expose a devtools endpoint"
                        + (alive ? " within 20s" : " (exited with code " + code + ")")
                        + (tailText.isEmpty() ? "" : ": " + tailText));
            }
            try {
                conn = openConnection(chromeWs);
            } catch (RuntimeException e) {
                stopChrome();
                throw e;
            }
            LOG.info("cdp browser up: chrome={} headless={} startup={}ms", exe, headless,
                    System.currentTimeMillis() - begin);
            return conn;
        }
    }

    /** 远端模式：查 /json/version 拿当前 ws 地址再连（浏览器重启后 UUID 会变） */
    private CdpConnection connectRemote(long begin) {
        String wsUrl;
        try {
            wsUrl = CdpConnection.discover(remote);
        } catch (IOException e) {
            throw new IllegalStateException("cannot reach remote cdp endpoint (" + remote + "): "
                    + e.getMessage(), e);
        }
        chromeWs = wsUrl;
        conn = openConnection(wsUrl);
        LOG.info("cdp browser up: remote={} ws={} startup={}ms", remote, wsUrl,
                System.currentTimeMillis() - begin);
        return conn;
    }

    private CdpConnection openConnection(String wsUrl) {
        try {
            return CdpConnection.connect(wsUrl, new CdpConnection.Listener() {
                @Override
                public void onEvent(String method, ObjectNode params, String sessionId) {
                    handleEvent(method, params, sessionId);
                }

                @Override
                public void onClosed(String reason) {
                    LOG.info("cdp connection closed: {}", reason);
                }
            });
        } catch (IOException e) {
            throw new IllegalStateException("cannot connect to chrome devtools (" + wsUrl + "): "
                    + e.getMessage(), e);
        }
    }

    private void clearSessions() {
        sessions.clear();
        cdpSessions.clear();
    }

    private void stopChrome() {
        if (conn != null) {
            try {
                conn.close();
            } catch (RuntimeException ignored) {
                // 已经断了也无所谓
            }
            conn = null;
        }
        if (chromeProcess != null) {
            Process process = chromeProcess;
            chromeProcess = null;
            if (process.isAlive()) {
                process.destroy();
                try {
                    if (!process.waitFor(2, TimeUnit.SECONDS)) {
                        process.destroyForcibly();
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    process.destroyForcibly();
                }
            }
        }
        if (chromeProfile != null) {
            deleteRecursively(chromeProfile);
            chromeProfile = null;
        }
        chromeWs = null;
    }

    private static void deleteRecursively(Path root) {
        try (Stream<Path> paths = Files.walk(root)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException ignored) {
                    // 临时 profile 删不掉不影响功能，交给系统清理
                }
            });
        } catch (IOException ignored) {
            // 同上
        }
    }

    private static int exitCode(Process process) {
        try {
            return process.exitValue();
        } catch (IllegalThreadStateException e) {
            return -1;
        }
    }

    /**
     * 找 Chrome 可执行文件。
     *
     * <p>顺序：显式配置（含路径分隔符按路径，否则按 PATH 里的名字）→ 环境变量
     * {@code CORDIS_JAVA_CDP_CHROME} → 各平台常见安装位置 → PATH 上的常见名字。
     * 找不到就明确报错，不去偷偷下载。
     */
    static String resolveChrome(String configured) {
        if (configured != null && !configured.trim().isEmpty()) {
            String wanted = configured.trim();
            if (wanted.contains("/") || wanted.contains("\\")) {
                if (Files.isExecutable(Paths.get(wanted))) {
                    return wanted;
                }
                throw new IllegalStateException("chrome binary not found or not executable: " + wanted);
            }
            String found = findOnPath(wanted);
            if (found != null) {
                return found;
            }
            throw new IllegalStateException("chrome executable \"" + wanted + "\" not found in PATH");
        }
        String fromEnv = System.getenv("CORDIS_JAVA_CDP_CHROME");
        if (fromEnv != null && !fromEnv.trim().isEmpty()) {
            return resolveChrome(fromEnv.trim());
        }
        List<String> candidates = new ArrayList<>();
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("mac")) {
            candidates.add("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome");
            candidates.add("/Applications/Chromium.app/Contents/MacOS/Chromium");
            candidates.add("/Applications/Microsoft Edge.app/Contents/MacOS/Microsoft Edge");
        } else if (os.contains("win")) {
            for (String base : new String[]{System.getenv("ProgramFiles"),
                    System.getenv("ProgramFiles(x86)"), System.getenv("LOCALAPPDATA")}) {
                if (base != null && !base.isEmpty()) {
                    candidates.add(base + "\\Google\\Chrome\\Application\\chrome.exe");
                }
            }
            for (String base : new String[]{System.getenv("ProgramFiles"),
                    System.getenv("ProgramFiles(x86)"), System.getenv("LOCALAPPDATA")}) {
                if (base != null && !base.isEmpty()) {
                    candidates.add(base + "\\Microsoft\\Edge\\Application\\msedge.exe");
                }
            }
        }
        for (String candidate : candidates) {
            try {
                if (Files.isExecutable(Paths.get(candidate))) {
                    return candidate;
                }
            } catch (RuntimeException ignored) {
                // 非法路径直接跳过
            }
        }
        for (String name : new String[]{"google-chrome", "google-chrome-stable", "chromium",
                "chromium-browser", "microsoft-edge", "microsoft-edge-stable"}) {
            String found = findOnPath(name);
            if (found != null) {
                return found;
            }
        }
        throw new IllegalStateException("no Chrome/Chromium executable found: install Chrome,"
                + " pass --cdp-chrome <path>, or set CORDIS_JAVA_CDP_CHROME");
    }

    private static String findOnPath(String name) {
        String path = System.getenv("PATH");
        if (path == null) {
            return null;
        }
        for (String dir : path.split(File.pathSeparator)) {
            if (dir.isEmpty()) {
                continue;
            }
            try {
                Path candidate = Paths.get(dir, name);
                if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                    return candidate.toString();
                }
            } catch (RuntimeException ignored) {
                // 同上
            }
        }
        return null;
    }

    // ---------- 事件 ----------

    private void handleEvent(String method, ObjectNode params, String sessionId) {
        if ("Target.targetDestroyed".equals(method)) {
            String targetId = params.path("targetId").asText("");
            for (Session session : new ArrayList<>(sessions.values())) {
                if (session.targetId.equals(targetId)) {
                    sessions.remove(session.id, session);
                    cdpSessions.remove(session.cdpSessionId, session);
                }
            }
            return;
        }
        Session session = sessionId == null || sessionId.isEmpty()
                ? null : cdpSessions.get(sessionId);
        if (session == null) {
            return;
        }
        if ("Page.frameNavigated".equals(method)
                && params.path("frame").path("parentId").asText("").isEmpty()) {
            // 主文档换了：旧文档的 backendDOMNodeId 不再有意义，ref 从 e1 重新来
            session.clearRefs();
        }
        if ("Page.javascriptDialogOpening".equals(method)) {
            // 弹窗不处理会把页面卡死：一律按「确定」关掉（confirm→true，alert 直接关）
            LOG.debug("cdp dialog on {}: {}", session.id, params.path("message").asText(""));
            CdpConnection connection = conn;
            if (connection != null) {
                connection.call("Page.handleJavaScriptDialog", object().put("accept", true),
                        sessionId);
            }
        }
        for (BiConsumer<String, ObjectNode> listener : session.listeners) {
            try {
                listener.accept(method, params);
            } catch (RuntimeException ignored) {
                // 单个监听器的异常不影响别的监听器
            }
        }
    }

    /** 操作后等可能的导航落地：先等帧导航事件，再等 readyState 到 interactive/complete */
    private final class NavWatch {

        private final CompletableFuture<Boolean> navigated = new CompletableFuture<>();

        private final BiConsumer<String, ObjectNode> listener;

        NavWatch(final Session session) {
            listener = (method, params) -> {
                if ("Page.frameNavigated".equals(method) || "Page.navigatedWithinDocument".equals(method)) {
                    navigated.complete(Boolean.TRUE);
                }
            };
            session.listeners.add(listener);
        }

        void await(long ms) {
            try {
                navigated.get(ms, TimeUnit.MILLISECONDS);
            } catch (TimeoutException ignored) {
                // 没有导航（多数按钮点击就是这样），继续往下走
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception ignored) {
                // 断开等异常交给后续命令报
            }
        }

        void close(Session session) {
            session.listeners.remove(listener);
        }

    }

    // ---------- 导航与等待 ----------

    private void navigate(CdpConnection connection, Session session, String url) {
        NavWatch watch = new NavWatch(session);
        try {
            ObjectNode params = object();
            params.put("url", url);
            ObjectNode result = connection.send("Page.navigate", params, session.cdpSessionId, timeoutMs);
            String errorText = result.path("errorText").asText("");
            if (!errorText.isEmpty()) {
                throw new IllegalStateException("navigation failed: " + errorText);
            }
            if (result.path("isDownload").asBoolean(false)) {
                throw new IllegalStateException("navigation resulted in a download: " + url);
            }
            watch.await(Math.min(timeoutMs, 5000));
            awaitReady(connection, session);
        } finally {
            watch.close(session);
        }
    }

    /** 轮询 {@code document.readyState} 到 interactive/complete；导航中途 evaluate 会失败，重试即可 */
    private void awaitReady(CdpConnection connection, Session session) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            String state = evalString(connection, session, "document.readyState");
            if ("interactive".equals(state) || "complete".equals(state)) {
                return;
            }
            sleep(80);
        }
    }

    private String evalString(CdpConnection connection, Session session, String expression) {
        try {
            ObjectNode params = object();
            params.put("expression", expression);
            params.put("returnByValue", true);
            params.put("awaitPromise", false);
            ObjectNode result = connection.send("Runtime.evaluate", params, session.cdpSessionId,
                    timeoutMs);
            if (result.has("exceptionDetails")) {
                return null;
            }
            JsonNode value = result.path("result").path("value");
            return value.isMissingNode() || value.isNull() ? null : value.asText();
        } catch (RuntimeException e) {
            return null;
        }
    }

    // ---------- 快照 ----------

    private PageSnapshot snapshot(Session session, long start) {
        session.lastUsed = System.currentTimeMillis();
        CdpConnection connection = conn;
        if (connection == null) {
            throw new IllegalStateException("cdp browser service is closed");
        }
        String aria;
        try {
            ObjectNode tree = connection.send("Accessibility.getFullAXTree", null,
                    session.cdpSessionId, timeoutMs);
            aria = renderAxTree(session, connection, tree.path("nodes"));
        } catch (RuntimeException e) {
            aria = "";
        }
        Cut cut = cut(aria);
        String text = "";
        if (cut.text.trim().isEmpty()) {
            String body = evalString(connection, session, "document.body ? document.body.innerText : ''");
            text = body == null ? "" : body;
        }
        Cut textCut = cut(text);
        String url = evalString(connection, session, "location.href");
        String title = evalString(connection, session, "document.title");
        return new PageSnapshot(session.id, url == null ? "" : url, title == null ? "" : title,
                cut.text, textCut.text, cut.truncated || textCut.truncated,
                System.currentTimeMillis() - start);
    }

    /**
     * 把扁平的 AX 节点表还原成树并渲染成 YAML 风格文本。
     *
     * <p>ref 是<b>会话级稳定编号</b>：同一个 backendDOMNodeId 在多次快照之间拿到的永远是
     * 同一个 ref（第一次见到时分配 eN），所以「open → 填输入框 → 点按钮」这类连续操作里，
     * 中间即使多出节点，后面节点的 ref 也不会整体漂移。主文档导航时清空重来——旧文档的
     * 节点已经不存在了。
     */
    private String renderAxTree(Session session, CdpConnection connection, JsonNode nodes) {
        if (session.refs.size() > 4000) {
            session.clearRefs();
        }
        if (nodes == null || !nodes.isArray() || nodes.size() == 0) {
            return "";
        }
        Map<String, JsonNode> byId = new HashMap<>();
        Set<String> hasParent = new HashSet<>();
        for (JsonNode node : nodes) {
            byId.put(node.path("nodeId").asText(), node);
            for (JsonNode child : node.path("childIds")) {
                hasParent.add(child.asText());
            }
        }
        JsonNode root = null;
        for (JsonNode node : nodes) {
            if (!hasParent.contains(node.path("nodeId").asText())) {
                root = node;
                break;
            }
        }
        if (root == null) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        renderNode(session, connection, byId, root, 0, out, new HashMap<>());
        return out.toString().trim();
    }

    /** 这棵子树（含自身）会不会产出至少一行：不产出就整棵剪掉，别输出空壳包装层 */
    private boolean hasContent(Map<String, JsonNode> byId, JsonNode node,
                               Map<String, Boolean> memo) {
        String id = node.path("nodeId").asText();
        Boolean cached = memo.get(id);
        if (cached != null) {
            return cached;
        }
        String role = node.path("role").path("value").asText("");
        boolean result;
        if (node.path("ignored").asBoolean(false) || TRANSPARENT_ROLES.contains(role)) {
            result = hasContentChild(byId, node, memo);
        } else if (TEXT_ROLES.contains(role)) {
            result = !clean(node.path("name").path("value").asText("")).isEmpty();
        } else if (INTERESTING_ROLES.contains(role)
                || !clean(node.path("name").path("value").asText("")).isEmpty()) {
            result = true;
        } else {
            result = hasContentChild(byId, node, memo);
        }
        memo.put(id, result);
        return result;
    }

    private boolean hasContentChild(Map<String, JsonNode> byId, JsonNode node,
                                    Map<String, Boolean> memo) {
        for (JsonNode childId : node.path("childIds")) {
            JsonNode child = byId.get(childId.asText());
            if (child != null && hasContent(byId, child, memo)) {
                return true;
            }
        }
        return false;
    }

    private void renderNode(Session session, CdpConnection connection, Map<String, JsonNode> byId,
                            JsonNode node, int depth, StringBuilder out, Map<String, Boolean> memo) {
        if (!hasContent(byId, node, memo)) {
            return;
        }
        String role = node.path("role").path("value").asText("");
        if (node.path("ignored").asBoolean(false) || TRANSPARENT_ROLES.contains(role)) {
            for (JsonNode childId : node.path("childIds")) {
                JsonNode child = byId.get(childId.asText());
                if (child != null) {
                    renderNode(session, connection, byId, child, depth, out, memo);
                }
            }
            return;
        }
        String name = clean(node.path("name").path("value").asText(""));
        if (TEXT_ROLES.contains(role)) {
            indent(out, depth).append("- text: ").append(name).append('\n');
            return;
        }
        // 先给自己编号再渲染孩子：编号自上而下，跟页面上的阅读顺序一致
        int backend = node.path("backendDOMNodeId").asInt(0);
        String ref = backend > 0 ? session.refFor(backend) : null;
        String href = "link".equals(role) && backend > 0
                ? linkHref(connection, session, node, backend) : null;
        String value = clean(node.path("value").path("value").asText(""));
        boolean valueOnly = TEXT_VALUE_ROLES.contains(role) && !value.isEmpty();
        boolean childRows = !valueOnly && hasContentChild(byId, node, memo);
        indent(out, depth).append("- ").append(role.isEmpty() ? "generic" : role);
        if (!name.isEmpty()) {
            out.append(" \"").append(escape(name)).append('"');
        }
        appendProps(out, node);
        if (ref != null) {
            out.append(" [ref=").append(ref).append(']');
        }
        if (childRows || href != null) {
            out.append(":\n");
            if (!valueOnly) {
                for (JsonNode childId : node.path("childIds")) {
                    JsonNode child = byId.get(childId.asText());
                    if (child != null) {
                        renderNode(session, connection, byId, child, depth + 1, out, memo);
                    }
                }
            }
            if (href != null) {
                indent(out, depth + 1).append("- /url: ").append(clean(href)).append('\n');
            }
        } else if (!value.isEmpty() && !value.equals(name)) {
            out.append(": ").append(value).append('\n');
        } else {
            out.append('\n');
        }
    }

    private void appendProps(StringBuilder out, JsonNode node) {
        for (JsonNode prop : node.path("properties")) {
            String propName = prop.path("name").asText("");
            JsonNode value = prop.path("value").path("value");
            if ("disabled".equals(propName)) {
                if (value.asBoolean(false)) {
                    out.append(" [disabled]");
                }
            } else if ("checked".equals(propName)) {
                String checked = value.asText("");
                if ("true".equals(checked)) {
                    out.append(" [checked]");
                } else if ("mixed".equals(checked)) {
                    out.append(" [checked=mixed]");
                }
            } else if ("expanded".equals(propName)) {
                if (value.asBoolean(false)) {
                    out.append(" [expanded]");
                }
            } else if ("pressed".equals(propName)) {
                if (value.asBoolean(false)) {
                    out.append(" [pressed]");
                }
            } else if ("selected".equals(propName)) {
                if (value.asBoolean(false)) {
                    out.append(" [selected]");
                }
            } else if ("required".equals(propName)) {
                if (value.asBoolean(false)) {
                    out.append(" [required]");
                }
            } else if ("readonly".equals(propName)) {
                if (value.asBoolean(false)) {
                    out.append(" [readonly]");
                }
            } else if ("level".equals(propName)) {
                out.append(" [level=").append(value.asInt(0)).append(']');
            }
        }
    }

    /** 链接地址：AX 属性里有 {@code url} 就用它，没有就回 DOM 取 href 属性 */
    private String linkHref(CdpConnection connection, Session session, JsonNode node, int backend) {
        for (JsonNode prop : node.path("properties")) {
            if ("url".equals(prop.path("name").asText())) {
                String value = prop.path("value").path("value").asText("");
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        try {
            ObjectNode params = object();
            params.put("backendNodeId", backend);
            JsonNode attrs = connection.send("DOM.getAttributes", params, session.cdpSessionId,
                    timeoutMs).path("attributes");
            for (int i = 0; i + 1 < attrs.size(); i += 2) {
                if ("href".equals(attrs.get(i).asText())) {
                    return attrs.get(i + 1).asText();
                }
            }
        } catch (RuntimeException ignored) {
            // 拿不到 href 不影响快照本身
        }
        return null;
    }

    // ---------- 元素操作辅助 ----------

    private int backendOf(Session session, String ref) {
        Integer backend = session.refs.get(ref);
        if (backend == null) {
            throw new IllegalStateException("unknown ref \"" + ref + "\" (refs are rebuilt on every"
                    + " snapshot — take a fresh snapshot first)");
        }
        return backend;
    }

    private String resolveObject(CdpConnection connection, Session session, int backend) {
        ObjectNode params = object();
        params.put("backendNodeId", backend);
        ObjectNode result = connection.send("DOM.resolveNode", params, session.cdpSessionId, timeoutMs);
        String objectId = result.path("object").path("objectId").asText("");
        if (objectId.isEmpty()) {
            throw new IllegalStateException("cannot resolve element (it may be gone — take a fresh"
                    + " snapshot)");
        }
        return objectId;
    }

    private void release(CdpConnection connection, Session session, String objectId) {
        try {
            ObjectNode params = object();
            params.put("objectId", objectId);
            connection.send("Runtime.releaseObject", params, session.cdpSessionId, timeoutMs);
        } catch (RuntimeException ignored) {
            // 上下文可能已经因为导航销毁，释放失败无所谓
        }
    }

    /**
     * 把元素滚进视口并算出中心点（视口坐标系，正好是 {@code Input.dispatchMouseEvent}
     * 要的坐标）。
     *
     * @return {@code {x, y, viewportWidth, viewportHeight}}；元素没有布局盒时返回 null
     */
    private double[] measure(CdpConnection connection, Session session, String objectId) {
        ObjectNode params = object();
        params.put("objectId", objectId);
        params.put("functionDeclaration", "function(){"
                + "if (this.scrollIntoView) { this.scrollIntoView({block:'center', inline:'center'}); }"
                + "var r = this.getBoundingClientRect();"
                + "if (!r || r.width <= 0 || r.height <= 0) { return null; }"
                + "return {x: r.left + r.width / 2, y: r.top + r.height / 2,"
                + " vw: window.innerWidth, vh: window.innerHeight};"
                + "}");
        params.put("returnByValue", true);
        ObjectNode result = connection.send("Runtime.callFunctionOn", params, session.cdpSessionId,
                timeoutMs);
        if (result.has("exceptionDetails")) {
            throw new IllegalStateException("measure failed: "
                    + result.path("exceptionDetails").path("text").asText("JS error")
                    + " / " + result.path("exceptionDetails").path("exception").path("description").asText(""));
        }
        JsonNode value = result.path("result").path("value");
        if (value == null || value.isNull() || !value.has("x")) {
            return null;
        }
        return new double[]{value.path("x").asDouble(), value.path("y").asDouble(),
                value.path("vw").asDouble(VIEWPORT_WIDTH), value.path("vh").asDouble(VIEWPORT_HEIGHT)};
    }

    private void dispatchMouse(CdpConnection connection, Session session, String type, double x,
                               double y, String button, int buttons, int clickCount) {
        ObjectNode params = object();
        params.put("type", type);
        params.put("x", x);
        params.put("y", y);
        params.put("button", button);
        params.put("buttons", buttons);
        if (clickCount > 0) {
            params.put("clickCount", clickCount);
        }
        connection.send("Input.dispatchMouseEvent", params, session.cdpSessionId, timeoutMs);
    }

    private void pressKey(CdpConnection connection, Session session, String key) {
        String code = "";
        String text = null;
        int vk;
        switch (key) {
            case "Enter":
                code = "Enter";
                text = "\r";
                vk = 13;
                break;
            case "Tab":
                code = "Tab";
                vk = 9;
                break;
            case "Escape":
            case "Esc":
                code = "Escape";
                vk = 27;
                break;
            case "Backspace":
                code = "Backspace";
                vk = 8;
                break;
            case "Delete":
                code = "Delete";
                vk = 46;
                break;
            case "ArrowUp":
            case "Up":
                code = "ArrowUp";
                vk = 38;
                break;
            case "ArrowDown":
            case "Down":
                code = "ArrowDown";
                vk = 40;
                break;
            case "ArrowLeft":
            case "Left":
                code = "ArrowLeft";
                vk = 37;
                break;
            case "ArrowRight":
            case "Right":
                code = "ArrowRight";
                vk = 39;
                break;
            case "Home":
                code = "Home";
                vk = 36;
                break;
            case "End":
                code = "End";
                vk = 35;
                break;
            case "PageUp":
                code = "PageUp";
                vk = 33;
                break;
            case "PageDown":
                code = "PageDown";
                vk = 34;
                break;
            case " ":
            case "Space":
                code = "Space";
                text = " ";
                vk = 32;
                break;
            default:
                if (key.length() == 1) {
                    char ch = key.charAt(0);
                    text = String.valueOf(ch);
                    vk = Character.toUpperCase(ch);
                    if (ch >= 'a' && ch <= 'z') {
                        code = "Key" + Character.toUpperCase(ch);
                    } else if (ch >= 'A' && ch <= 'Z') {
                        code = "Key" + ch;
                    } else if (ch >= '0' && ch <= '9') {
                        code = "Digit" + ch;
                    }
                } else {
                    throw new IllegalArgumentException("unsupported key \"" + key + "\" (use"
                            + " Enter/Tab/Escape/Backspace/Delete/ArrowDown/PageDown/Home/End/Space"
                            + " or a single character)");
                }
                break;
        }
        String keyName = ("Space".equals(key)) ? " " : key;
        if ("Esc".equals(key)) {
            keyName = "Escape";
        } else if ("Up".equals(key)) {
            keyName = "ArrowUp";
        } else if ("Down".equals(key)) {
            keyName = "ArrowDown";
        } else if ("Left".equals(key)) {
            keyName = "ArrowLeft";
        } else if ("Right".equals(key)) {
            keyName = "ArrowRight";
        }
        ObjectNode down = object();
        down.put("type", text != null ? "keyDown" : "rawKeyDown");
        down.put("key", keyName);
        down.put("code", code);
        down.put("windowsVirtualKeyCode", vk);
        down.put("nativeVirtualKeyCode", vk);
        if (text != null) {
            down.put("text", text);
        }
        connection.send("Input.dispatchKeyEvent", down, session.cdpSessionId, timeoutMs);

        ObjectNode up = object();
        up.put("type", "keyUp");
        up.put("key", keyName);
        up.put("code", code);
        up.put("windowsVirtualKeyCode", vk);
        up.put("nativeVirtualKeyCode", vk);
        connection.send("Input.dispatchKeyEvent", up, session.cdpSessionId, timeoutMs);
    }

    // ---------- 小工具 ----------

    private static ObjectNode object() {
        return JSON.createObjectNode();
    }

    private static void sleep(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted");
        }
    }

    /** 压成单行 + 截断：模型看的是快照不是排版 */
    private static String clean(String text) {
        if (text == null) {
            return "";
        }
        String oneLine = text.replaceAll("\\s+", " ").trim();
        return oneLine.length() <= 160 ? oneLine : oneLine.substring(0, 160) + "…";
    }

    private static String escape(String text) {
        return text.replace("\"", "\\\"");
    }

    private static StringBuilder indent(StringBuilder out, int depth) {
        for (int i = 0; i < depth; i++) {
            out.append("  ");
        }
        return out;
    }

    private Session session(String pageId) {
        Session session = sessions.get(pageId);
        if (session == null) {
            throw new IllegalArgumentException("unknown page \"" + pageId
                    + "\" (it may have been closed; open it again)");
        }
        return session;
    }

    private void closeTarget(CdpConnection connection, Session session) {
        try {
            ObjectNode params = object();
            params.put("targetId", session.targetId);
            connection.send("Target.closeTarget", params, null, Math.min(timeoutMs, 3000));
        } catch (RuntimeException ignored) {
            // 页面可能自己已经关了
        }
    }

    /** 超长快照头尾都留：正文常在底部，只留头部会把答案切掉 */
    private Cut cut(String text) {
        if (text == null) {
            return new Cut("", false);
        }
        if (text.length() <= snapshotChars) {
            return new Cut(text, false);
        }
        int head = (int) (snapshotChars * 0.7);
        int tail = snapshotChars - head;
        String cut = text.substring(0, head)
                + "\n…(omitted " + (text.length() - snapshotChars) + " chars)…\n"
                + text.substring(text.length() - tail);
        return new Cut(cut, true);
    }

    private void evictIfFull() {
        while (sessions.size() >= maxPages) {
            Session oldest = null;
            for (Session session : sessions.values()) {
                if (oldest == null || session.lastUsed < oldest.lastUsed) {
                    oldest = session;
                }
            }
            if (oldest == null) {
                return;
            }
            sessions.remove(oldest.id);
            cdpSessions.remove(oldest.cdpSessionId, oldest);
            oldest.lock.lock();
            try {
                CdpConnection connection = conn;
                if (connection != null && !connection.isClosed()) {
                    closeTarget(connection, oldest);
                }
            } finally {
                oldest.lock.unlock();
            }
        }
    }

    private void check(URI target) {
        if (!policy.allow(target)) {
            throw new SecurityException("browser navigation denied: " + target
                    + " (host is not in the allowed list)");
        }
    }

    private static String requireRef(String ref) {
        if (ref == null || ref.trim().isEmpty()) {
            throw new IllegalArgumentException("missing \"ref\" (take it from the snapshot,"
                    + " e.g. \"e12\")");
        }
        return ref.trim();
    }

    /** 只接受 http/https：{@code file://} 能直接读本机文件，{@code data:} 能绕开白名单 */
    private static URI parse(String url) {
        if (url == null || url.trim().isEmpty()) {
            throw new IllegalArgumentException("missing \"url\"");
        }
        URI uri;
        try {
            uri = new URI(url.trim());
        } catch (URISyntaxException e) {
            throw new IllegalArgumentException("invalid url: " + url);
        }
        String scheme = uri.getScheme();
        if (scheme == null
                || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))) {
            throw new SecurityException("browser only opens http/https, got: " + url);
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("url has no host: " + url);
        }
        return uri;
    }

    private static String summary(Throwable error) {
        String message = error.getMessage();
        if (message == null || message.trim().isEmpty()) {
            return error.getClass().getSimpleName();
        }
        message = message.replaceAll("\\s+", " ").trim();
        return message.length() <= 300 ? message : message.substring(0, 300) + "…";
    }

    private void assertNotMainLoop(String operation) {
        if (Thread.currentThread() == ctx.scheduler.mainLoopThread()) {
            throw new IllegalStateException(operation + " drives a headless browser and must"
                    + " not run on the main loop; use the Promise-returning variant instead");
        }
    }

    @Override
    public String toString() {
        return "CdpBrowserService(pages=" + sessions.size() + ", started=" + isStarted()
                + ", headless=" + headless
                + ", browser=" + (remote.isEmpty()
                        ? "local:" + (chrome.isEmpty() ? "auto" : chrome) : "remote:" + remote) + ")";
    }

    /** 一个页面 = 一个 CDP target + 一个 flatten session；cookie/存储随临时 profile 隔离 */
    private static final class Session {

        private final String id;

        private final String targetId;

        private final String cdpSessionId;

        private final ReentrantLock lock = new ReentrantLock();

        /** ref → backendDOMNodeId；只在持锁时读写，跨快照稳定，主文档导航时清空 */
        private final Map<String, Integer> refs = new LinkedHashMap<>();

        /** backendDOMNodeId → ref；同一个节点重复渲染复用同一个 ref */
        private final Map<Integer, String> backendRefs = new HashMap<>();

        private int nextRef;

        private String refFor(int backend) {
            String ref = backendRefs.get(backend);
            if (ref == null) {
                ref = "e" + (++nextRef);
                backendRefs.put(backend, ref);
                refs.put(ref, backend);
            }
            return ref;
        }

        private void clearRefs() {
            refs.clear();
            backendRefs.clear();
            nextRef = 0;
        }

        private final List<BiConsumer<String, ObjectNode>> listeners = new CopyOnWriteArrayList<>();

        private volatile long lastUsed = System.currentTimeMillis();

        private Session(String id, String targetId, String cdpSessionId) {
            this.id = id;
            this.targetId = targetId;
            this.cdpSessionId = cdpSessionId;
        }

    }

    private static final class Cut {

        private final String text;

        private final boolean truncated;

        private Cut(String text, boolean truncated) {
            this.text = text;
            this.truncated = truncated;
        }

    }

}
