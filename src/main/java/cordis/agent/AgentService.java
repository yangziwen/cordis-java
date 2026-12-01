package cordis.agent;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import cordis.core.Context;
import cordis.core.Service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * agent loop 本体（服务名 {@code agent}）。
 *
 * <p>循环结构：
 *
 * <pre>
 *   user input
 *     └─ for step in 1..maxSteps:
 *          工具快照 → llm.chat(历史, 快照)
 *            ├─ 无 toolCalls → emit(reply) → AgentResult(ANSWERED)
 *            └─ 并发执行本轮全部工具 → 结果回填历史 → 下一轮
 *     └─ 打满 maxSteps → 无工具清单再问一次（强制收尾）→ AgentResult(MAX_STEPS, 总结)
 * </pre>
 *
 * <h3>线程模型（本类最重要的设计约束）</h3>
 *
 * <p>整个 loop 通过 {@code scheduler.offload} 跑在扩展池 worker 上，模型调用
 * 与工具执行都在那里同步进行；主循环从头到尾不被触碰。对外通知走
 * {@code ctx.events.emit(...)}——emit 内部自带 {@code scheduler.execute}，
 * 从 worker 调用是安全的，监听器照常在主循环上串行执行。
 *
 * <p>工具并发用的是本类<b>自带的</b>小线程池（{@code toolPool}），不是
 * {@code scheduler.offload}：本类自己就占着扩展池的一个 worker，从 worker
 * 再 offload 并等它回来，在整池都在等子任务的情况下会自锁。工具池里的
 * 线程是 daemon，由 {@link AgentPlugin} 在 fiber 卸载时关掉。
 *
 * <h3>事件</h3>
 *
 * <p>两条互不干扰的通道：
 *
 * <ul>
 *   <li><b>全局事件</b>（{@code ctx.events}）适合日志与监控，但<b>不带会话
 *       标识</b>，多会话并发时分不出归属；</li>
 *   <li><b>会话监听器</b>（{@link AgentListener}，{@code run} 的第三个参数）
 *       只发给本次 run 的调用方，多会话可以真并发——HTTP 层按会话推 SSE
 *       靠的就是它。</li>
 * </ul>
 *
 * 全局事件：
 *
 * <ul>
 *   <li>{@code agent/step}：(step, toolCount) 每轮开始；</li>
 *   <li>{@code agent/reply}：(content) 模型终答；</li>
 *   <li>{@code agent/tool}：(toolName, result) 每次工具执行完毕（同一轮的多个
 *       工具是并发的，但事件仍按请求顺序发出）。</li>
 * </ul>
 *
 * <h3>错误策略</h3>
 *
 * <ul>
 *   <li>模型调用失败：整个 run rejected（网络问题重试一轮没意义，交给调用方）；</li>
 *   <li>工具执行失败 / 工具不存在：作为结果文本回填历史，模型可见、可改道，
 *       loop 不中断——“工具坏了”是 agent 的常态而非事故。回填文本由
 *       {@link ToolError} 拼成合法的 {@code {"error":"..."}}，异常消息里的
 *       引号与换行不会污染协议。</li>
 * </ul>
 *
 * <h3>结束方式</h3>
 *
 * <p>返回 {@link AgentResult}，{@code stopReason} 区分"答完了"和"打满轮数"。
 * 早先的实现把后者拼成 {@code "(max steps reached: N)"} 当正常答案返回，
 * 调用方分不清是模型说的还是框架说的。打满轮数时先<b>强制收尾</b>：不带
 * 工具清单再问一次（payload 里没有 tools 字段，模型无工具可调），只能基于
 * 已回填的工具结果给文字总结；stopReason 仍是 MAX_STEPS，answer 即总结文本
 * （收尾调用失败退回空答案）。
 */
public class AgentService extends Service {

    private static final Logger LOG = LoggerFactory.getLogger(AgentService.class);

    public static final String EVT_STEP = "agent/step";

    public static final String EVT_REPLY = "agent/reply";

    public static final String EVT_TOOL = "agent/tool";

    private final LlmClient llm;

    private final ToolService tools;

    private final int maxSteps;

    /** 每轮求值的 system 指令；可空（为 null 的轮次不带 system 消息） */
    private final SystemProvider system;

    /** 同轮多工具的并发池；理由见类注释的线程模型 */
    private final ExecutorService toolPool;

    /** debug 观测：每次 llm.chat 前量历史文本，经 onStats 回调（默认关） */
    private final boolean statsEnabled;

    public AgentService(Context ctx, LlmClient llm, ToolService tools, int maxSteps,
                        SystemProvider system) {
        this(ctx, llm, tools, maxSteps, system, false);
    }

    public AgentService(Context ctx, LlmClient llm, ToolService tools, int maxSteps,
                        SystemProvider system, boolean statsEnabled) {
        super(ctx, "agent");
        this.llm = llm;
        this.tools = tools;
        this.maxSteps = maxSteps;
        this.system = system;
        this.statsEnabled = statsEnabled;
        this.toolPool = Executors.newCachedThreadPool(r -> {
            Thread thread = new Thread(r, "agent-tool");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 跑一次对话。{@code history} 是调用方持有的会话记忆：本方法会向其中
     * 追加 user / assistant / tool 消息，run 结束后列表即完整对话——
     * 多轮对话 = 对同一个列表连续 run。
     *
     * <p>等价于 {@code run(history, input, AgentListener.NONE)}。
     */
    public AgentCall run(final List<LlmMessage> history, final String input) {
        return run(history, input, AgentListener.NONE);
    }

    /**
     * 跑一次对话，并把本次 run 的过程事件回调给 {@code listener}。
     *
     * <p>与全局 {@code ctx.events} 的分工见类注释：监听器是<b>会话级</b>的，
     * 事件只属于这次 run，多会话可并发。回调线程与顺序见
     * {@link AgentListener} 的线程契约。{@code history} 不是线程安全的，
     * 同一个列表上的并发 run 由调用方负责加锁。
     */
    public AgentCall run(final List<LlmMessage> history, final String input,
                         final AgentListener listener) {
        final AgentCall call = new AgentCall(ctx.scheduler.defer(), ctx.scheduler.defer());
        final boolean stats = statsEnabled;
        ctx.scheduler.offload(() -> {
            try {
                call.complete(runBlocking(history, input, call, listener, stats));
            } catch (Throwable t) {
                call.fail(t);
            } finally {
                // worker 退出才表示 history 不再被改写；取消路径下 join 已提前失败
                call.markFinished();
            }
            return null;
        });
        return call;
    }

    /**
     * loop 主体（同步，允许阻塞）。
     *
     * <p>包级私有：供 {@link ConversationService} 在自己的 offload 里
     * 把"读历史 → 跑 loop → 写历史"串成一个任务，避免在 worker 上再
     * offload 一次白占一个线程。调用方必须保证自己不在主循环上。
     */
    AgentResult runBlocking(List<LlmMessage> history, String input, AgentCall call)
            throws Exception {
        return runBlocking(history, input, call, AgentListener.NONE, false);
    }

    /**
     * loop 主体的完整版：多一个会话级监听器与 debug 观测开关。
     *
     * <p>监听器回调与全局事件在同一位置发出（顺序一致），区别只是前者同步
     * 直调、后者经 {@code emit} 投回主循环。回调异常在此降级为 stderr。
     * stats 打开时每次 {@code llm.chat} 前量一次历史文本（见 {@link HistoryStats}）
     * 并回调 {@code onStats}。
     */
    AgentResult runBlocking(List<LlmMessage> history, String input, AgentCall call,
                            AgentListener listener, boolean stats) throws Exception {
        final AgentListener observer = listener == null ? AgentListener.NONE : listener;
        history.add(LlmMessage.user(input));
        int toolCallCount = 0;
        for (int step = 1; step <= maxSteps; step++) {
            if (call.isCancelled()) {
                throw new CancellationException("agent run cancelled");
            }
            List<Tool> available = tools.snapshot();
            ctx.events.emit(EVT_STEP, step, available.size());
            notifyStep(observer, step, available.size());
            // system 每轮重新求值：skill 清单等动态段可能在上一轮之后被 reload 刷过
            String systemPrompt = system == null ? null : system.provide();
            if (stats) {
                notifyStats(observer, step, measure(history, systemPrompt));
            }
            LlmReply reply = llm.chat(history, available, systemPrompt);
            history.add(LlmMessage.assistant(reply));
            if (!reply.hasToolCalls()) {
                ctx.events.emit(EVT_REPLY, reply.content);
                notifyReply(observer, reply.content);
                return new AgentResult(reply.content, AgentResult.StopReason.ANSWERED,
                        step, toolCallCount);
            }
            for (ToolCall request : reply.toolCalls) {
                notifyToolStart(observer, request.name, request.arguments);
            }
            // 模型一轮请求多个工具时并发执行；结果仍按请求顺序回填，
            // 保证历史里 tool 消息的顺序与 assistant.tool_calls 一致
            List<String> results = dispatchAll(available, reply.toolCalls);
            for (int i = 0; i < reply.toolCalls.size(); i++) {
                ToolCall request = reply.toolCalls.get(i);
                String result = results.get(i);
                history.add(LlmMessage.toolResult(request.id, result));
                toolCallCount++;
                ctx.events.emit(EVT_TOOL, request.name, result);
                notifyToolResult(observer, request.name, result);
            }
        }
        // 打满轮数：强制收尾——不带工具清单再问一次，模型没有工具可调，
        // 只能基于已回填的工具结果给文字总结（各家 agent 框架的通行做法）。
        // 收尾调用不计入 steps：工具循环本身只跑了 maxSteps 轮。
        if (call.isCancelled()) {
            throw new CancellationException("agent run cancelled");
        }
        try {
            String systemPrompt = system == null ? null : system.provide();
            if (stats) {
                notifyStats(observer, maxSteps + 1, measure(history, systemPrompt));
            }
            LlmReply forced = llm.chat(history, Collections.<Tool>emptyList(), systemPrompt);
            // 不给工具时个别模型仍可能回 tool_calls：忽略调用只取文本，
            // 否则 dangling tool_calls 会把历史弄成非法的配对
            String content = forced.content == null ? "" : forced.content;
            history.add(LlmMessage.assistant(LlmReply.answer(content)));
            ctx.events.emit(EVT_REPLY, content);
            notifyReply(observer, content);
            return new AgentResult(content, AgentResult.StopReason.MAX_STEPS,
                    maxSteps, toolCallCount);
        } catch (CancellationException e) {
            throw e;
        } catch (Exception e) {
            // 收尾失败不推翻整次 run——工具结果都已在历史里，退回空答案
            LOG.warn("forced summary failed after max steps, returning empty answer", e);
            return new AgentResult("", AgentResult.StopReason.MAX_STEPS,
                    maxSteps, toolCallCount);
        }
    }

    // ---------- 监听器回调（异常不外泄） ----------

    private static void notifyStep(AgentListener listener, int step, int visibleTools) {
        try {
            listener.onStep(step, visibleTools);
        } catch (Throwable t) {
            AgentListener.guard("onStep", t);
        }
    }

    private static void notifyToolStart(AgentListener listener, String name, String arguments) {
        try {
            listener.onToolStart(name, arguments);
        } catch (Throwable t) {
            AgentListener.guard("onToolStart", t);
        }
    }

    private static void notifyToolResult(AgentListener listener, String name, String result) {
        try {
            listener.onToolResult(name, result);
        } catch (Throwable t) {
            AgentListener.guard("onToolResult", t);
        }
    }

    private static void notifyReply(AgentListener listener, String content) {
        try {
            listener.onReply(content);
        } catch (Throwable t) {
            AgentListener.guard("onReply", t);
        }
    }

    private static void notifyStats(AgentListener listener, int step, HistoryStats stats) {
        try {
            listener.onStats(step, stats);
        } catch (Throwable t) {
            AgentListener.guard("onStats", t);
        }
    }

    /**
     * 量一次历史文本：按 role 分桶累加 content 长度，system 单独报——
     * 原文口径，不含 JSON 转义与工具声明（见 {@link HistoryStats}）。
     */
    private static HistoryStats measure(List<LlmMessage> history, String systemPrompt) {
        int user = 0;
        int assistant = 0;
        int tool = 0;
        for (LlmMessage message : history) {
            int length = message.content.length();
            if ("user".equals(message.role)) {
                user += length;
            } else if ("assistant".equals(message.role)) {
                assistant += length;
            } else {
                tool += length;
            }
        }
        int systemChars = systemPrompt == null ? 0 : systemPrompt.length();
        return new HistoryStats(systemChars, user, assistant, tool,
                user + assistant + tool, history.size());
    }

    /** 并发执行本轮全部工具，返回与入参同序的结果 */
    private List<String> dispatchAll(List<Tool> available, List<ToolCall> requests)
            throws Exception {
        List<Future<String>> futures = new ArrayList<>(requests.size());
        for (final ToolCall request : requests) {
            futures.add(toolPool.submit(() -> dispatch(available, request)));
        }
        List<String> results = new ArrayList<>(requests.size());
        for (int i = 0; i < futures.size(); i++) {
            try {
                results.add(futures.get(i).get());
            } catch (ExecutionException e) {
                // dispatch 已把 Exception 转成回填文本，能到这里的是 Error 级别
                results.add(ToolError.of("tool " + requests.get(i).name
                        + " crashed: " + e.getCause()));
            }
        }
        return results;
    }

    /** 执行一次工具调用；失败回填错误文本而不是抛出，让模型自行改道 */
    private String dispatch(List<Tool> available, ToolCall request) {
        for (Tool tool : available) {
            if (tool.name().equals(request.name)) {
                try {
                    return tool.run(request.arguments);
                } catch (Exception e) {
                    return ToolError.of("tool " + request.name + " failed: " + e);
                }
            }
        }
        // 工具在模型请求与执行之间被热卸载：同样作为可恢复信息回填
        return ToolError.of("unknown tool: " + request.name);
    }

    /** 由 {@link AgentPlugin} 的清理函数调用：停掉工具并发池 */
    void shutdown() {
        toolPool.shutdownNow();
    }

    @Override
    public String toString() {
        return "AgentService(maxSteps=" + maxSteps + ")";
    }

}
