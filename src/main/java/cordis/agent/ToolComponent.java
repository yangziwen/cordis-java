package cordis.agent;

import java.util.Map;
import java.util.Set;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.util.Maps;
import cordis.util.Sets;

/**
 * 把 {@link Tool} 适配成可热插拔的组件：装载 = 注册，卸载 = 反注册。
 *
 * <p>依赖 {@code agent.tools} 声明在本组件的 {@link #inject()} 里，因此
 * 装配处只需给出工具实例：
 *
 * <pre>
 *   Fiber mathFiber = root.registry.use(new ToolComponent(new MathTool()), Maps.of());
 * </pre>
 *
 * <pre>
 *   // 移除工具（agent 下一轮的快照里它就消失了）：
 *   mathFiber.dispose();
 * </pre>
 *
 * <p>apply 里 {@code ctx.get("agent.tools")} 能拿到服务，靠的正是 inject
 * 声明：依赖未满足时 fiber 不进入 apply；满足时提供者必然 ACTIVE。
 */
public final class ToolComponent implements Component {

    private final Tool tool;

    public ToolComponent(Tool tool) {
        this.tool = tool;
    }

    @Override
    public String getName() {
        return "tool:" + tool.name();
    }

    @Override
    public Set<String> inject() {
        return Sets.of("agent.tools");
    }

    @Override
    public Disposable apply(Context ctx, Map<String, Object> config) {
        ToolService tools = ctx.get("agent.tools");
        if (tools == null) {
            // 正常装配不会走到这里（inject 未满足时 fiber 停在 PENDING）；
            // 出现说明服务在 apply 期间被别的 fiber 摘掉了，给出可定位的提示
            throw new IllegalStateException("tool \"" + tool.name()
                    + "\" loaded but \"agent.tools\" is not visible (declared by"
                    + " ToolComponent.inject()): load AgentPlugin in this branch");
        }
        return tools.add(tool);
    }

}
