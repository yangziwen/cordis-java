package cordis.agent;

import java.util.Map;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;

/**
 * 会话插件：把已有的 {@code agent} 与 {@code memory} 服务组合成
 * {@link SessionService}（服务名 {@code sessions}）。
 *
 * <p>依赖通过 inject 声明，装配顺序因此无关紧要——两个前置服务只要最终
 * 就位，本插件就会自动挂载；任一被卸载，本插件跟着停用（fiber 回到
 * PENDING），不会留下半个可用状态。
 *
 * <pre>
 *   root.registry.use(SessionPlugin.INSTANCE, Maps.of(),
 *           Maps.of("agent", true, "memory", true));
 * </pre>
 *
 * <p>之所以做成独立的一层、而不是让 agent 直接依赖 memory：{@code AgentService}
 * 的契约是「history 进 → 事件出」，不做任何持久化；会话怎么存、存不存，是
 * 宿主的选择。需要落库的宿主装本插件，只要内存的宿主（脚本、测试）就不用背
 * SQLite。
 */
public final class SessionPlugin implements Component {

    public static final SessionPlugin INSTANCE = new SessionPlugin();

    private SessionPlugin() {
    }

    @Override
    public String getName() {
        return "sessions";
    }

    @Override
    public Disposable apply(Context ctx, Map<String, Object> config) {
        AgentService agent = ctx.get("agent");
        MemoryService memory = ctx.get("memory");
        if (agent == null || memory == null) {
            throw new IllegalStateException("sessions requires \"agent\" and \"memory\"; "
                    + "declare inject {\"agent\": true, \"memory\": true} when use()ing it");
        }
        new SessionService(ctx, agent, memory);
        return () -> {
        };
    }

}
