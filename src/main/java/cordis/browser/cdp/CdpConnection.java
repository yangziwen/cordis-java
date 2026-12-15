package cordis.browser.cdp;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/**
 * 一条 CDP 连接：Chrome 的调试 WebSocket 上跑的是 JSON-RPC。
 *
 * <p>三条约定：
 * <ul>
 *   <li>请求带自增 {@code id}，响应按 id 配对——{@link #send} 在调用线程上阻塞等结果，
 *       {@link #call} 返回 {@link CompletableFuture}；</li>
 *   <li>没有 id 的帧是事件（{@code method}/{@code params}），交给构造时传入的
 *       {@link Listener}；带 {@code sessionId} 的帧属于某个已 attach 的页面；</li>
 *   <li>OkHttp 的读线程只做「配对 / 分发」，绝不在上面阻塞——事件处理里要发命令
 *       只能用 {@link #call}，不能用 {@link #send}，否则自己等自己。</li>
 * </ul>
 *
 * <p>比 Playwright 省掉的是整个 driver：不需要 node 子进程，也没有首次解压
 * driver-bundle 的 9 秒。
 */
final class CdpConnection {

    /** 事件与断连的接收方；回调跑在 OkHttp 读线程上，必须很快返回 */
    interface Listener {

        void onEvent(String method, ObjectNode params, String sessionId);

        void onClosed(String reason);

    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final OkHttpClient client;

    private final WebSocket socket;

    private final Listener listener;

    private final AtomicInteger ids = new AtomicInteger();

    private final ConcurrentHashMap<Integer, CompletableFuture<ObjectNode>> pending =
            new ConcurrentHashMap<>();

    private volatile boolean closed;

    private volatile String closeReason = "";

    private CdpConnection(OkHttpClient client, WebSocket socket, Listener listener) {
        this.client = client;
        this.socket = socket;
        this.listener = listener;
    }

    /** 连上 {@code ws://.../devtools/browser/<id>}；失败抛 {@link IOException} */
    static CdpConnection connect(String wsUrl, Listener listener) throws IOException {
        final OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(10, TimeUnit.SECONDS)
                // WebSocket 是长连接：不设读超时，否则空闲期间会被误判断线
                .readTimeout(0, TimeUnit.SECONDS)
                .build();
        final CountDownLatch opened = new CountDownLatch(1);
        final CdpConnection[] holder = new CdpConnection[1];
        final String[] failure = new String[1];
        WebSocketListener raw = new WebSocketListener() {

            @Override
            public void onOpen(WebSocket ws, Response response) {
                holder[0] = new CdpConnection(client, ws, listener);
                opened.countDown();
            }

            @Override
            public void onMessage(WebSocket ws, String text) {
                CdpConnection connection = holder[0];
                if (connection != null) {
                    connection.onMessage(text);
                }
            }

            @Override
            public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(code, reason);
            }

            @Override
            public void onClosed(WebSocket ws, int code, String reason) {
                CdpConnection connection = holder[0];
                if (connection != null) {
                    connection.fail("connection closed: " + reason);
                }
            }

            @Override
            public void onFailure(WebSocket ws, Throwable t, Response response) {
                failure[0] = String.valueOf(t);
                opened.countDown();
                CdpConnection connection = holder[0];
                if (connection != null) {
                    connection.fail("connection failed: " + t);
                }
            }

        };
        client.newWebSocket(new Request.Builder().url(wsUrl).build(), raw);
        try {
            if (!opened.await(10, TimeUnit.SECONDS)) {
                throw new IOException("cdp websocket not opened in 10s: " + wsUrl);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted while connecting to " + wsUrl);
        }
        if (holder[0] == null) {
            client.dispatcher().executorService().shutdown();
            throw new IOException("cdp connect failed (" + wsUrl + "): " + failure[0]);
        }
        return holder[0];
    }

    /**
     * 解析远程浏览器的入口地址，得到浏览器级 WebSocket 地址。
     *
     * <p>支持几种写法：
     * <ul>
     *   <li>{@code ws://host:9222/devtools/browser/<id>}：直接用；</li>
     *   <li>{@code host:9222} 或 {@code http://host:9222}：GET {@code /json/version}
     *       从 {@code webSocketDebuggerUrl} 取（Chrome 重启后 UUID 会变，所以不能缓存）；</li>
     *   <li>{@code http://host:9222/json/version}：直接用这个地址查。</li>
     * </ul>
     */
    static String discover(String endpoint) throws IOException {
        String value = endpoint == null ? "" : endpoint.trim();
        if (value.isEmpty()) {
            throw new IOException("empty cdp endpoint");
        }
        if (value.startsWith("ws://") || value.startsWith("wss://")) {
            return value;
        }
        String base = value;
        if (!base.contains("://")) {
            base = "http://" + base;
        }
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String versionUrl = base.endsWith("/json/version") ? base : base + "/json/version";
        OkHttpClient client = new OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .build();
        try {
            Response response = client.newCall(new Request.Builder().url(versionUrl).build())
                    .execute();
            try {
                if (!response.isSuccessful()) {
                    throw new IOException("GET " + versionUrl + " returned HTTP "
                            + response.code());
                }
                ResponseBody body = response.body();
                String text = body == null ? "" : body.string();
                JsonNode json = JSON.readTree(text);
                String ws = json.path("webSocketDebuggerUrl").asText("");
                if (ws.isEmpty()) {
                    throw new IOException("no webSocketDebuggerUrl in " + versionUrl);
                }
                return ws;
            } finally {
                response.close();
            }
        } catch (IOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IOException("invalid cdp endpoint response from " + versionUrl + ": "
                    + e.getMessage(), e);
        } finally {
            try {
                client.dispatcher().executorService().shutdown();
                client.connectionPool().evictAll();
            } catch (RuntimeException ignored) {
                // 清理失败不影响结果
            }
        }
    }

    boolean isClosed() {
        return closed;
    }

    String closeReason() {
        return closeReason;
    }

    /**
     * 发一条命令，不阻塞。
     *
     * @param sessionId 页面级 session（{@code Target.attachToTarget} 返回的那个）；
     *                  浏览器级命令传 null
     */
    CompletableFuture<ObjectNode> call(String method, ObjectNode params, String sessionId) {
        CompletableFuture<ObjectNode> future = new CompletableFuture<>();
        if (closed) {
            future.completeExceptionally(new IllegalStateException("cdp connection is closed"
                    + (closeReason.isEmpty() ? "" : ": " + closeReason)));
            return future;
        }
        int id = ids.incrementAndGet();
        ObjectNode request = JSON.createObjectNode();
        request.put("id", id);
        request.put("method", method);
        if (params != null) {
            request.set("params", params);
        }
        if (sessionId != null && !sessionId.isEmpty()) {
            request.put("sessionId", sessionId);
        }
        pending.put(id, future);
        boolean sent;
        try {
            sent = socket.send(JSON.writeValueAsString(request));
        } catch (Exception e) {
            sent = false;
        }
        if (!sent) {
            pending.remove(id);
            future.completeExceptionally(new IllegalStateException("cdp socket is not writable"
                    + (closeReason.isEmpty() ? "" : ": " + closeReason)));
        }
        return future;
    }

    /** 发一条命令并等结果；超时 / 被对端拒绝都抛 {@link IllegalStateException} */
    ObjectNode send(String method, ObjectNode params, String sessionId, long timeoutMs) {
        CompletableFuture<ObjectNode> future = call(method, params, sessionId);
        try {
            return future.get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            pending.values().remove(future);
            throw new IllegalStateException(method + " timed out after " + timeoutMs + "ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(method + " interrupted");
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() == null ? e : e.getCause();
            String message = cause.getMessage();
            throw new IllegalStateException(method + ": " + (message == null
                    || message.trim().isEmpty() ? cause.getClass().getSimpleName() : message));
        }
    }

    void close() {
        closed = true;
        try {
            socket.close(1000, "bye");
        } catch (RuntimeException ignored) {
            // 已经断了也无所谓
        }
        try {
            client.dispatcher().executorService().shutdown();
            client.connectionPool().evictAll();
        } catch (RuntimeException ignored) {
            // 同上
        }
    }

    private void onMessage(String text) {
        JsonNode message;
        try {
            message = JSON.readTree(text);
        } catch (Exception e) {
            return;
        }
        JsonNode idNode = message.get("id");
        if (idNode != null && idNode.isNumber()) {
            CompletableFuture<ObjectNode> future = pending.remove(idNode.asInt());
            if (future == null) {
                return;
            }
            JsonNode error = message.get("error");
            if (error != null && !error.isNull()) {
                future.completeExceptionally(new IllegalStateException(
                        (error.has("code") ? error.get("code").asInt() + " " : "")
                                + error.path("message").asText("cdp error")));
            } else {
                JsonNode result = message.get("result");
                future.complete(result != null && result.isObject()
                        ? (ObjectNode) result : JSON.createObjectNode());
            }
            return;
        }
        String method = message.path("method").asText("");
        if (method.isEmpty()) {
            return;
        }
        JsonNode params = message.get("params");
        ObjectNode paramsObject = params != null && params.isObject()
                ? (ObjectNode) params : JSON.createObjectNode();
        try {
            listener.onEvent(method, paramsObject, message.path("sessionId").asText(""));
        } catch (RuntimeException ignored) {
            // 事件回调里的异常不能把读线程带崩
        }
    }

    private void fail(String reason) {
        if (closed && !closeReason.isEmpty()) {
            return;
        }
        closed = true;
        closeReason = reason == null ? "" : reason;
        for (CompletableFuture<ObjectNode> future : pending.values()) {
            future.completeExceptionally(new IllegalStateException("cdp connection lost: " + closeReason));
        }
        pending.clear();
        try {
            listener.onClosed(closeReason);
        } catch (RuntimeException ignored) {
            // 同上
        }
    }

}
