package cordis.agent;

import java.util.Map;
import java.util.Set;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.util.Maps;
import cordis.util.Sets;

/**
 * 会话插件：把已有的 {@code agent} 与 {@code memory} 服务组合成
 * {@link SessionService}（服务名 {@code sessions}）。
 *
 * <p>依赖（{@code agent} + {@code memory}）声明在本组件的 {@link #inject()}
 * 里，装配顺序因此无关紧要——两个前置服务只要最终就位，本插件就会自动挂载；
 * 任一被卸载，本插件跟着停用（fiber 回到 PENDING），不会留下半个可用状态。
 *
 * <pre>
 *   root.registry.use(SessionPlugin.INSTANCE, Maps.of());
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
    public Set<String> inject() {
        return Sets.of("agent", "memory");
    }

    @Override
    public Disposable apply(Context ctx, Map<String, Object> config) {
        // 依赖已由 inject() 保证就位，这里不再自己查空：缺依赖时 fiber 根本不会
        // 走到 apply，多一道检查只会让人以为"不声明 inject 也能用"
        new SessionService(ctx, ctx.get("agent"), ctx.get("memory"));
        return () -> {
        };
    }

}
