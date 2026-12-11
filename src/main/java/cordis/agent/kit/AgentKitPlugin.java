package cordis.agent.kit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cordis.agent.AgentPlugin;
import cordis.agent.SessionPlugin;
import cordis.agent.fs.FileSystemTools;
import cordis.agent.skill.SkillTools;
import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Fiber;
import cordis.core.Promise;
import cordis.util.Maps;
import cordis.util.Sets;

/**
 * 智能体核心套装：一次性装齐「agent + 会话层 + 文件工具 + 技能工具」。
 *
 * <p>它自己不提供服务，只把四根 fiber 组织成一个整体；kit 进入 ACTIVE 时，
 * 这四个子 fiber 一定也都是 ACTIVE（见 {@link Kits}），卸载时随 kit 级联失效。
 *
 * <pre>
 *   root.registry.use(AgentKitPlugin.INSTANCE,
 *           Maps.of("llm", llm, "maxSteps", 32, "system", system, "statsEnabled", true))
 *           .await().join();
 * </pre>
 *
 * <h3>为什么这东西值得存在</h3>
 *
 * <p>装配"一个能跑起来的智能体"需要四根 fiber，且它们之间有依赖顺序。把这四行
 * 写在宿主里，等于把"什么算一个完整的 agent"这条知识放在每个宿主里重复一遍；
 * 宿主还容易漏装其中一根（漏 skill 工具则技能清单里写着的工具模型根本调不到）。
 * 套装把这条知识收拢成一个可复用单元：装机清单改了，所有宿主自动跟上。
 *
 * <h3>配置项</h3>
 *
 * <p>原样转交 {@link AgentPlugin}：{@code llm}（必填）、{@code maxSteps}、
 * {@code system}、{@code statsEnabled}。它自己的依赖（{@code filesystem} /
 * {@code skills} / {@code memory}）声明在 {@link #inject()} 里；能力插件
 * （{@code FileSystemPlugin} / {@code SkillPlugin} / {@code MemoryPlugin}）仍由宿主
 * 自己装，因为它们各自带宿主策略（根目录、审批闸门、库路径）。
 *
 * <p>只想要其中一部分能力时，别用套装，直接 use 对应的单个插件——套装不提供
 * "关掉其中一个"的开关：依赖是组件定义上的静态契约，能条件开关的装配应该
 * 拆成两个插件，而不是一个插件内部的分支（参见 {@code HttpKitPlugin}
 * 把开关收在 config 里的做法）。
 */
public final class AgentKitPlugin implements Component {

    public static final AgentKitPlugin INSTANCE = new AgentKitPlugin();

    private AgentKitPlugin() {
    }

    @Override
    public String getName() {
        return "agent.kit";
    }

    /**
     * 套装自身的依赖：四个子 fiber 各自服务的外部能力。子 fiber 的依赖由
     * 各自声明，这里只包住"主机必须先提供什么"。
     */
    @Override
    public Set<String> inject() {
        return Sets.of("filesystem", "skills", "memory");
    }

    /**
     * 套装只走异步路径：装载要等子 fiber 就绪，这是个跨主循环回合的过程。
     * 覆写 {@link #applyAsync} 后框架不会调用这里，留着只是为了满足
     * {@link Component} 的函数式接口形状。
     */
    @Override
    public Disposable apply(Context ctx, Map<String, Object> config) {
        throw new UnsupportedOperationException(getName() + " 只支持 applyAsync 路径");
    }

    @Override
    public Promise<Disposable> applyAsync(Context ctx, Map<String, Object> config) {
        List<Fiber> children = new ArrayList<Fiber>();
        // 顺序即依赖顺序的书写顺序；真正的等待由 Kits 逐个 await 完成。
        // 依赖全部声明在各组件自己的 inject() 里，装配处只传配置。
        children.add(ctx.registry.use(ctx, AgentPlugin.INSTANCE, config));
        children.add(ctx.registry.use(ctx, SessionPlugin.INSTANCE, Maps.of()));
        children.add(ctx.registry.use(ctx, FileSystemTools.INSTANCE, Maps.of()));
        children.add(ctx.registry.use(ctx, SkillTools.INSTANCE, Maps.of()));
        return Kits.ready(ctx, getName(), children);
    }

}
