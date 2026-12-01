package cordis.agent;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import cordis.core.Deferred;
import cordis.core.Disposable;
import cordis.core.Promise;

/**
 * 一次 agent run 的句柄：结构仿照 {@code cordis.http.SseCall}——事件走推送
 * 通道（events），结束走 completion，中途可取消。
 *
 * <pre>
 *   AgentCall call = agent.run(history, "现在几点了？");
 *   call.completion().then(result -&gt; ...).catchError(e -&gt; ...);
 *   call.dispose();                     // 不等了
 * </pre>
 *
 * <p><b>取消粒度是"轮"不是"毫秒"</b>：dispose 后，loop 会在当前 LLM 调用 /
 * 工具执行结束后停止，不再开始下一轮。正在阻塞中的模型调用不会被中断——
 * 那需要流式读循环配合检查（接入真实 SSE 客户端时在 readUtf8Line 循环里
 * 判 {@link #isCancelled} 即可，当前同步抽象做不到）。
 *
 * <p>dispose 幂等，任意线程可调；取消后 completion 以
 * {@link CancellationException} 失败，与网络故障在类型上可区分。
 *
 * <p><b>dispose 立刻失败，loop 却还没停</b>——所以另有一个 {@link #finished()}：
 * 它在 loop 的 worker 真正退出时结算（取消与正常结束都算）。要在 run 之后
 * 接着动 {@code history} 的调用方（落库、裁剪）必须先等它，否则会与 worker
 * 的追加并发写同一个列表。
 */
public final class AgentCall implements Disposable {

    private final Deferred<AgentResult> completion;

    private final Deferred<Void> finished;

    private final AtomicBoolean cancelled = new AtomicBoolean();

    AgentCall(Deferred<AgentResult> completion, Deferred<Void> finished) {
        this.completion = completion;
        this.finished = finished;
    }

    /** run 结束（终答 / 失败 / 被取消）时结算；结果里的 stopReason 说明怎么结束的 */
    public Promise<AgentResult> completion() {
        return completion.promise();
    }

    /**
     * loop 的 worker 真正退出时结算。被取消时会早于（也可能晚于）
     * {@link #completion()} 的失败——completion 说的是“还要不要结果”，
     * 这个说的是“历史列表停止变化”。
     */
    public Promise<Void> finished() {
        return finished.promise();
    }

    public boolean isCancelled() {
        return cancelled.get();
    }

    @Override
    public void dispose() {
        if (!cancelled.compareAndSet(false, true)) {
            return;
        }
        completion.reject(new CancellationException("agent run cancelled"));
    }

    /** 终答；已取消时忽略 */
    void complete(AgentResult result) {
        if (!cancelled.get()) {
            completion.resolve(result);
        }
    }

    /** 失败；已取消时忽略 */
    void fail(Throwable error) {
        if (!cancelled.get()) {
            completion.reject(error);
        }
    }

    /** 由持有 worker 的一方在 finally 里调（包内可见）：worker 已停手，历史不会再变 */
    void markFinished() {
        finished.resolve(null);
    }

}
