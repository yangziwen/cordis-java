package cordis.agent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.locks.ReentrantLock;

import cordis.core.Context;
import cordis.core.Promise;
import cordis.core.Service;

/**
 * 会话服务（服务名 {@code sessions}）：一轮对话的完整生命周期都在这里——
 * 加载历史（问答主干）→ 跑 agent loop（过程事件实时回调给调用方）→ 把本轮
 * 新增消息落库。对外还提供会话级管理面：历史回放、会话列表、删除、打断。
 *
 * <pre>
 *   AgentCall call = sessions.send("user-42", "我叫小明", listener);   // 流式
 *   AgentResult r = call.completion().join();                        // 或等终态
 *   sessions.send("user-42", "我叫什么？").completion().join();        // 不观察
 * </pre>
 *
 * <h3>为什么流式也要走这里</h3>
 *
 * <p>listener 在跑 loop 的 worker 线程上同步回调（见 {@link AgentListener}
 * 线程契约），所以「边算边往 socket 写」不需要额外线程：调用方把写 SSE 的
 * 监听器传进来即可。读历史 → loop → 落库仍在同一个 offload 里顺序完成，
 * 不会为了流式多占一个 worker。
 *
 * <h3>同一会话串行，不同会话并发</h3>
 *
 * <p>每个 sessionId 一把锁（引用计数归零即回收），一轮从加载历史到落库都在
 * 锁内。不串行的代价不是崩溃，是<b>静默错乱</b>：
 *
 * <ul>
 *   <li>两个轮次各自从库里读到同一份历史，后落库的那轮<b>没看见</b>先跑的那轮，
 *       但提交后库里看起来是正常顺序对话——下一轮模型会基于一段自己没参与过的
 *       历史作答；</li>
 *   <li>两轮的写工具（{@code write_file} / {@code edit_file}）可能同时在改
 *       同一个文件，出现互相覆盖的读-改-写丢失。</li>
 * </ul>
 *
 * <p>落库本身是原子的（{@link MemoryService#appendAllSync} 一个事务、seq 由库
 * 分配），所以最坏情况不是半条消息，而是「顺序违背因果」+「文件被踩」。
 *
 * <h3>取消</h3>
 *
 * <p>{@link AgentCall#dispose()} 立即让 completion 失败，loop 在下一个轮次边界
 * 停下。<b>已经发生的部分照样落库</b>：用户的问题与跑完的步骤是事实，下一轮
 * 该看见它们；落库失败只发 {@link #EVT_PERSIST_ERROR} 事件，不砸掉答案。
 * 排队中（还没拿到锁）就被取消的轮次不落库——用户问题本身也被吞掉，
 * 因为那一轮从未开始。
 */
public class SessionService extends Service {

    /** 落库失败：(Throwable) 写库异常 */
    public static final String EVT_PERSIST_ERROR = "session/persist-error";

    private final AgentService agent;

    private final MemoryService memory;

    /** sessionId → 轮次锁；引用计数归零时移除，避免长跑进程里无限增长 */
    private final Map<String, Gate> gates = new ConcurrentHashMap<String, Gate>();

    /** sessionId → 在排队或运行中的轮次，{@link #cancel} 与 {@link #active} 用 */
    private final Map<String, CopyOnWriteArrayList<AgentCall>> rounds =
            new ConcurrentHashMap<String, CopyOnWriteArrayList<AgentCall>>();

    public SessionService(Context ctx, AgentService agent, MemoryService memory) {
        super(ctx, "sessions");
        this.agent = Objects.requireNonNull(agent, "agent service");
        this.memory = Objects.requireNonNull(memory, "memory service");
    }

    /**
     * 在指定会话上发起一轮对话，过程事件回调给 {@code listener}。
     *
     * <p>同一 session 上先到的轮次跑完（含落库）才轮到下一轮。返回的
     * {@link AgentCall} 可随时 dispose。completion 结算时本轮已落库——紧跟着
     * 读历史/再问一轮都能看到它；{@link AgentCall#finished()} 结算时连收尾
     * （解锁、取消登记）也已完成。
     */
    public AgentCall send(final String sessionId, final String input,
                          final AgentListener listener) {
        final AgentListener observer = listener == null ? AgentListener.NONE : listener;
        final boolean stats = agent.statsEnabled();
        final AgentCall call = new AgentCall(ctx.scheduler.defer(), ctx.scheduler.defer());
        track(sessionId, call);
        final Gate gate = acquireGate(sessionId);
        ctx.scheduler.offload(() -> {
            try {
                gate.lock.lock();
                try {
                    if (call.isCancelled()) {
                        throw new CancellationException("session turn cancelled while queued");
                    }
                    List<LlmMessage> history = memory.loadQaSync(sessionId);
                    int before = history.size();
                    AgentResult result;
                    try {
                        result = agent.runBlocking(history, input, call, observer, stats);
                    } finally {
                        persistQuietly(sessionId, history, before);
                    }
                    // 先落库再结算：completion 一回来，下一轮从库里读到的一定
                    // 包含这一轮——否则"刚答完就问「我叫什么」"会读到旧历史
                    call.complete(result);
                } finally {
                    gate.lock.unlock();
                }
            } catch (Throwable t) {
                call.fail(t);
            } finally {
                releaseGate(sessionId, gate);
                untrack(sessionId, call);
                // worker 已停手：历史不再变化，落库也已结束
                call.markFinished();
            }
            return null;
        });
        return call;
    }

    /** 等价于 {@code send(sessionId, input, AgentListener.NONE)} */
    public AgentCall send(String sessionId, String input) {
        return send(sessionId, input, AgentListener.NONE);
    }

    // ---------- 管理面：成对的 Promise / Sync ----------

    /*
     * 读会话元数据都要碰库（可能阻塞），所以与 FileSystemService 保持同一形制：
     * Promise 版可以在任何线程上调用（含主循环），Sync 版要求调用方已经在
     * worker / HTTP 线程上（MemoryService 的 *Sync 会自己检查主循环）。
     */

    /** 问答主干（qa=1）：用户问题与模型终答；工具过程只存档不返回 */
    public Promise<List<LlmMessage>> history(String sessionId) {
        return ctx.scheduler.offload(() -> historySync(sessionId));
    }

    /** 会话列表：id、首问标题、消息数、更新时间，最近活跃的在前 */
    public Promise<List<SessionInfo>> list() {
        return ctx.scheduler.offload(this::listSync);
    }

    /** 库里的会话总数（含没有在跑的会话） */
    public Promise<Integer> count() {
        return ctx.scheduler.offload(this::countSync);
    }

    /** 删除一个会话的历史，返回删除前是否有内容 */
    public Promise<Boolean> reset(String sessionId) {
        return ctx.scheduler.offload(() -> resetSync(sessionId));
    }

    /** {@link #history} 的阻塞版：只能在工作线程 / HTTP 线程上调用 */
    public List<LlmMessage> historySync(String sessionId) {
        return memory.loadQaSync(sessionId);
    }

    /** {@link #list} 的阻塞版 */
    public List<SessionInfo> listSync() {
        return memory.sessionsSync();
    }

    /** {@link #count} 的阻塞版 */
    public int countSync() {
        return memory.sessionsSync().size();
    }

    /**
     * {@link #reset} 的阻塞版：删除一个会话的历史，返回删除前是否有内容。
     *
     * <p>等当前轮次跑完并落库后才删——否则那一轮的追加会在删除之后重新写回，
     * 会话"复活"。这是唯一会等一整轮的地方，换来的是删除的确定性。
     */
    public boolean resetSync(String sessionId) {
        Gate gate = acquireGate(sessionId);
        try {
            gate.lock.lock();
            try {
                boolean had = !memory.loadSync(sessionId).isEmpty();
                memory.deleteSync(sessionId);
                return had;
            } finally {
                gate.lock.unlock();
            }
        } finally {
            releaseGate(sessionId, gate);
        }
    }

    /** 打断该会话全部在排队/运行中的轮次，返回被叫停的轮次数量（纯内存态，不阻塞） */
    public int cancel(String sessionId) {
        List<AgentCall> calls = rounds.get(sessionId);
        if (calls == null) {
            return 0;
        }
        int cancelled = 0;
        for (AgentCall call : calls) {
            call.dispose();
            cancelled++;
        }
        return cancelled;
    }

    /** 有轮次正在排队或运行中的会话数（纯内存态，不阻塞） */
    public int active() {
        return rounds.size();
    }

    @Override
    public String toString() {
        return "SessionService(" + agent + ", " + memory + ")";
    }

    // ---------- 内部 ----------

    /**
     * 把本轮新增的消息全文落库（含工具过程，MemoryService 据消息形态打 qa 标）。
     *
     * <p>失败只发事件、不抛出：答案已经在 completion 上了，用户等的是它，
     * 存储故障不该把一次成功的对话打成失败。
     */
    private void persistQuietly(String sessionId, List<LlmMessage> history, int before) {
        List<LlmMessage> produced = new ArrayList<LlmMessage>(history.subList(before, history.size()));
        if (produced.isEmpty()) {
            return;
        }
        try {
            memory.appendAllSync(sessionId, produced);
        } catch (RuntimeException e) {
            ctx.events.emit(EVT_PERSIST_ERROR, e);
        }
    }

    private void track(String sessionId, AgentCall call) {
        rounds.computeIfAbsent(sessionId,
                key -> new CopyOnWriteArrayList<AgentCall>()).add(call);
    }

    private void untrack(String sessionId, AgentCall call) {
        rounds.computeIfPresent(sessionId, (key, calls) -> {
            calls.remove(call);
            return calls.isEmpty() ? null : calls;
        });
    }

    private Gate acquireGate(String sessionId) {
        return gates.compute(sessionId, (key, current) -> {
            Gate gate = current == null ? new Gate() : current;
            gate.refs++;
            return gate;
        });
    }

    private void releaseGate(String sessionId, Gate gate) {
        gates.computeIfPresent(sessionId, (key, current) -> {
            if (current != gate) {
                return current;
            }
            gate.refs--;
            return gate.refs > 0 ? gate : null;
        });
    }

    /** 每个会话一把锁 + 使用者计数（归零即可从 gates 摘掉） */
    private static final class Gate {

        final ReentrantLock lock = new ReentrantLock();

        int refs;

    }

}
