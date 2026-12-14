package cordis.shell;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 待审请求板：把"等人点头"做成一个<b>可以被外部读取和决议的资源</b>。
 *
 * <p>它本身不认识 HTTP，也不认识任何 UI——等待方在这里挂起，UI 侧用
 * {@link #pending()} 看有哪些请求、用 {@link #decide} 给出结论。网页控制台
 * 那一层只是把它接到 {@code /approvals} 上。
 *
 * <h3>为什么要挂起 worker 线程</h3>
 *
 * <p>{@code Tool.run} 的契约是同步的（见 {@code cordis.agent.Tool}），执行
 * 命令又发生在工具线程池（{@code newCachedThreadPool}）上，所以"等人"必然
 * 表现为一个线程的阻塞等待。这里能保证的是<b>有界</b>：
 *
 * <ul>
 *   <li>总时长封顶（默认 {@value #DEFAULT_TIMEOUT_MS}ms），到点自己抛
 *       {@link ExecDeniedException}，不会永久占住线程；</li>
 *   <li>每 {@value #SLICE_MS}ms 醒一次，于是 {@link #close()} 能立刻放掉所有
 *       等待者（服务关闭时不必等满超时）；</li>
 *   <li>等在<b>拿并发槽之前</b>（见 {@link ShellService}），所以排队等审批的
 *       命令不占子进程名额。</li>
 * </ul>
 *
 * <h3>线程安全</h3>
 *
 * <p>一把锁 + {@code notifyAll}：等待方与决议方天然跨线程（HTTP 线程 / worker
 * 线程），请求量是"人一次点一个"的量级，用不着更细的结构。
 */
public final class ApprovalBoard implements ExecApproval {

    /** 默认等多久：够一个人切回浏览器看完命令再决定，又不至于让人以为卡死 */
    public static final long DEFAULT_TIMEOUT_MS = 120_000L;

    /** 等待时的醒来看一眼的间隔：只是为了让 {@link #close()} 能及时生效 */
    private static final long SLICE_MS = 200L;

    /** 一条待审请求的只读快照（给 UI 用，不暴露内部状态） */
    public static final class Pending {

        public final String id;

        /** argv[0] 的最后一段，UI 一般不需要，排查时有用 */
        public final String program;

        /** 已按空白/引号规则拼好的命令行，<b>仅用于展示</b> */
        public final String command;

        /** 相对工作区根的工作目录，根是空串 */
        public final String cwd;

        public final List<String> argv;

        /** 请求发生的时刻（epoch ms），UI 用它与 now 相减显示"已等待 N 秒" */
        public final long requestedAt;

        private Pending(String id, ExecRequest request, long requestedAt) {
            this.id = id;
            this.program = request.program();
            this.command = request.commandLine();
            this.cwd = request.cwd;
            this.argv = request.argv;
            this.requestedAt = requestedAt;
        }

        @Override
        public String toString() {
            return "Pending(" + id + ": " + command + " @ "
                    + (cwd.isEmpty() ? "." : cwd) + ")";
        }

    }

    private static final class Entry {

        final Pending pending;

        final long deadline;

        /** 有结论了就置位；读写都在锁内 */
        boolean decided;

        boolean allow;

        Entry(Pending pending, long deadline) {
            this.pending = pending;
            this.deadline = deadline;
        }

    }

    private final Object lock = new Object();

    private final Map<String, Entry> entries = new LinkedHashMap<>();

    private final long timeoutMs;

    private boolean closed;

    public ApprovalBoard() {
        this(DEFAULT_TIMEOUT_MS);
    }

    public ApprovalBoard(long timeoutMs) {
        this.timeoutMs = timeoutMs > 0 ? timeoutMs : DEFAULT_TIMEOUT_MS;
    }

    public long timeoutMs() {
        return timeoutMs;
    }

    @Override
    public String describe() {
        // 这句会拼进拒绝理由（"command not approved: … （人工审批）"），所以不点
        // 具体是哪个界面——网页控制台、终端、还是别的客户端，都可能来批
        return "人工审批";
    }

    @Override
    public boolean approve(ExecRequest request) {
        String id = newId();
        Entry entry;
        synchronized (lock) {
            if (closed) {
                throw new ExecDeniedException("approval board is closed, command not approved: "
                        + request.commandLine());
            }
            entry = new Entry(new Pending(id, request, System.currentTimeMillis()),
                    System.currentTimeMillis() + timeoutMs);
            entries.put(id, entry);
        }
        while (true) {
            synchronized (lock) {
                if (entry.decided) {
                    entries.remove(id);
                    return entry.allow;
                }
                if (closed) {
                    entries.remove(id);
                    throw new ExecDeniedException("server is shutting down, command not approved: "
                            + request.commandLine());
                }
                long remaining = entry.deadline - System.currentTimeMillis();
                if (remaining <= 0) {
                    entries.remove(id);
                    throw new ExecDeniedException("approval timed out after " + timeoutMs
                            + "ms（没有人在控制台确认这条命令）: " + request.commandLine());
                }
                try {
                    lock.wait(Math.min(remaining, SLICE_MS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    entries.remove(id);
                    throw new ExecDeniedException("interrupted while waiting for approval: "
                            + request.commandLine());
                }
            }
        }
    }

    /** 当前待审请求（按请求先后）；已决议的不在此列 */
    public List<Pending> pending() {
        synchronized (lock) {
            List<Pending> list = new ArrayList<>(entries.size());
            for (Entry entry : entries.values()) {
                list.add(entry.pending);
            }
            return Collections.unmodifiableList(list);
        }
    }

    public int pendingCount() {
        synchronized (lock) {
            return entries.size();
        }
    }

    /**
     * 给出一个决议。
     *
     * @return false 表示这个 id 不存在或已经有结论了——UI 重复点击、
     *         或者请求已经超时，都会走到这里，不算错误
     */
    public boolean decide(String id, boolean allow) {
        if (id == null) {
            return false;
        }
        synchronized (lock) {
            Entry entry = entries.remove(id);
            if (entry == null || entry.decided) {
                return false;
            }
            entry.decided = true;
            entry.allow = allow;
            lock.notifyAll();
            return true;
        }
    }

    /**
     * 关闭板子：所有等待者立刻以"拒绝"结束。
     *
     * <p>服务关闭时必须先调它——否则 worker 线程还卡在 {@link #approve} 里，
     * 要等满超时才肯退出，关服会平白多等两分钟。
     */
    public void close() {
        synchronized (lock) {
            closed = true;
            entries.clear();
            lock.notifyAll();
        }
    }

    @Override
    public String toString() {
        return "ApprovalBoard(pending=" + pendingCount() + ", timeout=" + timeoutMs + "ms)";
    }

    private static String newId() {
        return UUID.randomUUID().toString().substring(0, 8);
    }

}
