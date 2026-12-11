package cordis.agent.kit;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cordis.agent.http.HttpTools;
import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Fiber;
import cordis.core.Promise;
import cordis.http.HttpAccessPolicy;
import cordis.http.HttpPlugin;
import cordis.util.Maps;
import cordis.util.Sets;

/**
 * HTTP 能力套装：把「{@code http} 服务 + {@code http_get/http_post} 两个工具」
 * 当成一个整体装，装不装由 config 里的 {@code policy} 决定。
 *
 * <pre>
 *   // 有白名单 → 装；没有 → 什么也不装（模型连 function 定义都看不到）
 *   root.registry.use(HttpKitPlugin.INSTANCE, Maps.of("policy", policy)).await().join();
 * </pre>
 *
 * <p>{@code policy} 缺失或不是 {@link HttpAccessPolicy} 时，本 kit 立即进入
 * ACTIVE 但不装任何东西——宿主于是可以无条件 use 它，而"要不要让模型出网"
 * 这条策略留在 {@code Config} 里，不再写成宿主里的一段 if。
 *
 * <p>不装比"装了但全拒"更划算：没装的工具不会出现在发给模型的 function 列表里，
 * 也就不会占 prompt 预算，模型也不会去试一个注定失败的调用。
 *
 * <h3>配置项</h3>
 *
 * <p>同一份 config 交给两个子插件各取所需：
 *
 * <ul>
 *   <li>{@code policy}（必填，缺失即不装）；</li>
 *   <li>{@code timeoutMs} / {@code maxResponseBytes} / {@code maxRedirects}
 *       —— 工具侧；</li>
 *   <li>{@code connectTimeoutMs} / {@code readTimeoutMs} / {@code maxRequests}
 *       等 —— OkHttp 客户端侧，见 {@link HttpPlugin}。</li>
 * </ul>
 */
public final class HttpKitPlugin implements Component {

    public static final HttpKitPlugin INSTANCE = new HttpKitPlugin();

    private HttpKitPlugin() {
    }

    @Override
    public String getName() {
        return "http.kit";
    }

    /**
     * 工具要挂到 {@code agent.tools} 上，所以宿主必须先有 agent；
     * {@code http} 由本 kit 自己装，不需要对外声明。
     */
    @Override
    public Set<String> inject() {
        return Sets.of("agent.tools");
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
        if (!(config.get("policy") instanceof HttpAccessPolicy)) {
            // 没有策略就是不开放出网：连 http 服务本身都不装，别的插件也不会
            // 意外拿到一个没有闸门的客户端
            return ctx.scheduler.resolved((Disposable) () -> {
            });
        }
        List<Fiber> children = new ArrayList<Fiber>();
        children.add(ctx.registry.use(ctx, HttpPlugin.INSTANCE, config));
        children.add(ctx.registry.use(ctx, HttpTools.INSTANCE, config));
        return Kits.ready(ctx, getName(), children);
    }

}
