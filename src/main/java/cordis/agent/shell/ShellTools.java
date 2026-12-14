package cordis.agent.shell;

import java.util.Map;
import java.util.Set;

import cordis.agent.Tool;
import cordis.agent.ToolService;
import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.shell.ShellService;
import cordis.util.Sets;

/**
 * 命令工具套装：把 {@link ShellService} 适配成 {@code run_script} 这一个
 * {@link Tool}。
 *
 * <p>与 {@code agent.fs} / {@code agent.http} 对称：能力在 {@code cordis.shell}
 * （平级能力包），协议适配在 {@code cordis.agent.shell}。能力层不认识模型，
 * 这里不认识策略——{@code policy} 在能力层就已交给 {@link ShellService}，
 * 工具只负责把参数翻成 {@code ExecRequest}、把结果翻成 JSON。
 *
 * <pre>
 *   root.registry.use(ShellTools.INSTANCE, Maps.of("interpreter", "python3"))
 * </pre>
 *
 * <h3>配置项</h3>
 *
 * <ul>
 *   <li>{@code interpreter}（可选）：模型没写 {@code interpreter} 时用的默认
 *       解释器。缺省时该参数变成必填——不猜一个"大概能跑"的程序，猜错的
 *       表现是模型反复拿到 {@code command denied}，很难自己纠回来。</li>
 * </ul>
 *
 * <p>超时、输出上限、脚本限制、环境变量都不在这里配：它们是能力层的底线，
 * 归 {@code ShellPlugin}。
 */
public final class ShellTools implements Component {

    public static final ShellTools INSTANCE = new ShellTools();

    private ShellTools() {
    }

    @Override
    public String getName() {
        return "agent.shell";
    }

    @Override
    public Set<String> inject() {
        return Sets.of("shell", "agent.tools");
    }

    @Override
    public Disposable apply(Context ctx, Map<String, Object> config) {
        ShellService shell = ctx.get("shell");
        if (shell == null) {
            throw new IllegalStateException("agent.shell tools loaded but \"shell\" is not"
                    + " visible (declared by ShellTools.inject()): load ShellPlugin in this"
                    + " branch");
        }
        ToolService tools = ctx.get("agent.tools");
        if (tools == null) {
            throw new IllegalStateException("agent.shell tools loaded but \"agent.tools\" is"
                    + " not visible (declared by ShellTools.inject()): load AgentPlugin in"
                    + " this branch");
        }
        return tools.add(new RunScriptTool(shell, text(config.get("interpreter"))));
    }

    /** 空串归一成 null：调用方不需要区分"没给"和"给了个空白" */
    private static String text(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

}
