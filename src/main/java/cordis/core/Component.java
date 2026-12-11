package cordis.core;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

import cordis.util.Sets;

/**
 * 对应 packages/core/src/registry.ts 的 Component：
 * 组件/插件的静态定义 —— cordis 的最小复用单元。
 *
 * 接收 (ctx, config)，在 apply 中完成初始化——注册服务、监听事件、创建
 * effect——并可选地返回一个清理函数（对应 TS 中插件返回 Disposable 或
 * AsyncDisposable）。
 *
 * 对应 TS 的 Component.Function / Component.Constructor / Component.Object
 * 三种形态，Java 用单一函数式接口 + 类实现来覆盖。
 *
 * 与 {@link Runtime}（登记档案）和 {@link Fiber}（运行实例）的关系：
 * 一份定义 → 在 registry 中对应一份档案 → 可产生任意多根 fiber。
 */
@FunctionalInterface
public interface Component {

    /**
     * 组件名，对应 TS 中 Component.Base 的 name 属性（JS 函数的固有名字）。
     * 名字属于定义而非实例：同一组件的所有 fiber 共享这个名字，
     * 仅用于日志/调试展示，不参与任何查找（服务名才是 key）。
     *
     * 返回 null 表示匿名组件（对应 TS 中 name === undefined）。
     * lambda 无法携带名字，需要命名的组件可用 {@link #named} 包装，
     * 或用类形态实现并覆写本方法。
     */
    default String getName() {
        return null;
    }

    /**
     * 本人声明的依赖（服务名集合）。这些服务全部可见时 apply 才会被调用，
     * 任一消失即卸载回 PENDING（对应 TS 插件对象上的 inject）。
     *
     * <p>用 Set 而不是 Map/List：fiber 对这份清单只做两件事——遍历判可见性
     * （{@link Fiber}）和成员资格判断（{@link Registry#onServiceChanged}）。
     * 声明不需要附带任何值（TS 里那份 value 是 required/optional 的区分位，
     * Java 这版没实现 optional，留个没人读的 true 只会误导）；也不允许重复，
     * 依赖两次是没意义的声明，Set 让这个非法态根本写不出来。
     *
     * <p>声明属于<b>定义</b>而非实例：同一组件的每根 fiber 继承同一份清单，
     * 装配处没有改写它的入口（{@link Registry#use} 只接收 config）。这样
     * 「我需要什么服务」与「我拿它做什么」待在同一处，且类声明能被多个实例
     * 共享——全仓十个 {@code ToolComponent} 实例（每个包一个 Tool）即靠这一点
     * 共用 {@code agent.tools} 这一条声明。
     *
     * <p>lambda 组件无处覆写本方法（lambda 体只实现 apply），需要依赖时用
     * {@link #requires} 包一层。
     */
    default Set<String> inject() {
        return Collections.emptySet();
    }

    /**
     * 给匿名 lambda 组件起名字的包装辅助（对应 TS 中给函数 defineProperty "name"）。
     * 注意：每次调用产生一个新的组件实例（拥有独立的 Runtime 档案）。
     *
     * <p>包装器必须转发 applyAsync 与 inject：只转发 apply 会把异步组件
     * （如 MemoryPlugin）打成同步失败，并把依赖声明静默丢成空集。
     */
    static Component named(final String name, final Component delegate) {
        return new Component() {

            @Override
            public String getName() {
                return name;
            }

            @Override
            public Set<String> inject() {
                return delegate.inject();
            }

            @Override
            public Disposable apply(Context ctx, Map<String, Object> config) {
                return delegate.apply(ctx, config);
            }

            @Override
            public Promise<Disposable> applyAsync(Context ctx, Map<String, Object> config) {
                return delegate.applyAsync(ctx, config);
            }

        };
    }

    /**
     * 给组件补上依赖声明的包装：lambda 无法覆写 {@link #inject()}，需要依赖时
     * 用它把声明和实现包成一个组件。
     *
     * <pre>
     *   static final Component REPO = Component.requires(
     *           (ctx, config) -&gt; { ... }, "database");
     * </pre>
     *
     * <p>与 {@link #named} 同类的工厂（每次调用产生新实例），被包装组件自带的
     * 声明与本参数按并集合并——包装只能追加依赖，不能削减。
     */
    static Component requires(final Component delegate, final String... names) {
        final Set<String> added = Sets.of(names);
        return new Component() {

            @Override
            public String getName() {
                return delegate.getName();
            }

            @Override
            public Set<String> inject() {
                if (added.isEmpty()) {
                    return delegate.inject();
                }
                Set<String> existing = delegate.inject();
                if (existing.isEmpty()) {
                    return added;
                }
                Set<String> merged = new LinkedHashSet<String>(existing);
                merged.addAll(added);
                return Collections.unmodifiableSet(merged);
            }

            @Override
            public Disposable apply(Context ctx, Map<String, Object> config) {
                return delegate.apply(ctx, config);
            }

            @Override
            public Promise<Disposable> applyAsync(Context ctx, Map<String, Object> config) {
                return delegate.applyAsync(ctx, config);
            }

        };
    }

    /**
     * 插件主体（同步路径，保持 @FunctionalInterface，lambda 直接可用）。
     *
     * 约束：必须轻量——运行在主循环线程上，禁止阻塞（JDBC/HTTP/文件 IO）。
     * 初始化涉及阻塞工作时，覆写 {@link #applyAsync}，把阻塞工作 offload 到
     * ctx.scheduler().offload(...)，此时 apply 不会被调用。
     *
     * @param ctx    本插件实例的专属上下文（fiber 的 ctx）
     * @param config 加载配置
     * @return 可选的清理函数；fiber 卸载时会被逆序调用
     */
    Disposable apply(Context ctx, Map<String, Object> config);

    /**
     * 异步插件主体（对应 TS 中插件返回 asyncDisposable / Promise）。
     * fiber 在返回的 Promise 完成前停留在 LOADING 状态，期间不阻塞主循环、
     * 不阻塞其他插件挂载。
     *
     * 默认实现直接同步调用 {@link #apply}（适用于轻量插件）。
     * apply 抛出的同步异常会被转成 rejected Promise——否则异常会逃逸到
     * 主循环任务里，fiber 永远停在 LOADING、inertia 永不结算、await() 永久悬挂。
     */
    default Promise<Disposable> applyAsync(Context ctx, Map<String, Object> config) {
        try {
            return ctx.scheduler.resolved(apply(ctx, config));
        } catch (Throwable t) {
            return Promise.rejected(ctx.scheduler, t);
        }
    }

}
