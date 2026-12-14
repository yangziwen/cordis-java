package cordis.agent.kit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cordis.agent.shell.ShellTools;
import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Fiber;
import cordis.core.Promise;
import cordis.shell.CommandPolicy;
import cordis.shell.ShellPlugin;
import cordis.util.Sets;

/**
 * 命令执行套装：把「{@code shell} 服务 + {@code run_script} 工具」当成一个
 * 整体装，装不装由 config 里的 {@code policy} 决定。
 *
 * <pre>
 *   // 有策略 → 装；没有 → 什么也不装（模型连 function 定义都看不到）
 *   root.registry.use(ShellKitPlugin.INSTANCE, Maps.of(
 *           "root", workspace,
 *           "policy", CommandPolicy.allowlist("python3"),
 *           "interpreter", "python3")).await().join();
 * </pre>
 *
 * <p>与 {@link HttpKitPlugin} 同一个形状，理由也一样：{@code policy} 缺失时
 * 本 kit 立即 ACTIVE 但不装任何东西，于是宿主可以无条件 use 它，"要不要让
 * 模型执行本机进程"这条策略留在 {@code Config} 里，不再写成宿主里的一段 if。
 *
 * <p>不装比"装了但全拒"更划算：没装的工具不会出现在发给模型的 function
 * 列表里，不占 prompt 预算，模型也不会去试一个注定失败的调用。
 *
 * <h3>配置项</h3>
 *
 * <p>同一份 config 交给两个子插件各取所需：
 *
 * <ul>
 *   <li>{@code policy}（必填，缺失即不装）：{@link CommandPolicy}；</li>
 *   <li>{@code root}（必填，缺失则子 fiber 失败）：执行沙箱的边界；</li>
 *   <li>{@code interpreter} —— 工具侧默认解释器；</li>
 *   <li>{@code timeoutMs} / {@code maxOutputBytes} / {@code maxConcurrent} /
 *       {@code scriptsOnly} / {@code env} —— 能力侧，见 {@link ShellPlugin}。</li>
 * </ul>
 */
public final class ShellKitPlugin implements Component {

    public static final ShellKitPlugin INSTANCE = new ShellKitPlugin();

    private ShellKitPlugin() {
    }

    @Override
    public String getName() {
        return "shell.kit";
    }

    /**
     * 工具要挂到 {@code agent.tools} 上，所以宿主必须先有 agent；
     * {@code shell} 由本 kit 自己装，不需要对外声明。
     */
    @Override
    public Set<String> inject() {
        return Sets.of("agent.tools");
    }

    /**
     * 套装只走异步路径：装载要等子 fiber 就绪（{@code ShellPlugin} 还要做
     * {@code toRealPath()}），这是跨越主循环回合的过程。覆写 {@link #applyAsync}
     * 后框架不会调用这里，留着只是为了满足 {@link Component} 的函数式接口形状。
     */
    @Override
    public Disposable apply(Context ctx, Map<String, Object> config) {
        throw new UnsupportedOperationException(getName() + " 只支持 applyAsync 路径");
    }

    @Override
    public Promise<Disposable> applyAsync(Context ctx, Map<String, Object> config) {
        if (!(config.get("policy") instanceof CommandPolicy)) {
            // 没有策略就是不许执行：连 shell 服务本身都不装，别的插件也不会
            // 意外拿到一个没有闸门的执行器
            return ctx.scheduler.resolved((Disposable) () -> {
            });
        }
        List<Fiber> children = new ArrayList<>();
        children.add(ctx.registry.use(ctx, ShellPlugin.INSTANCE, config));
        children.add(ctx.registry.use(ctx, ShellTools.INSTANCE, config));
        return Kits.ready(ctx, getName(), children);
    }

}
