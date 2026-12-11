package cordis.agent.kit;

import java.util.ArrayList;
import java.util.List;

import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Fiber;
import cordis.core.FiberState;
import cordis.core.Promise;

/**
 * kit（成套装配）的公共部分：等子 fiber 逐个就绪，然后把清理交给上下文级联。
 *
 * <h3>为什么逐个 await，而不是一次 {@code Promise.all}</h3>
 *
 * <p>子 fiber 之间是有依赖的（{@code session} 等 {@code agent}、
 * {@code agent.fs} 等 {@code agent.tools}）。每次 {@code await()} 都会把检查
 * 任务排到主循环队尾，于是"等 B"一定发生在"B 因 A 就绪而被唤醒"之后——
 * 顺序 await 天然串起这条因果链。一次 all() 则不行：B 此刻可能还没开始加载
 * （静止在 PENDING），而 {@code await()} 对静止的 fiber 是立即结算的，
 * all() 会因为 B 的"立即成功"提前返回。
 *
 * <h3>为什么最后还查一遍状态</h3>
 *
 * <p>依赖缺失时 fiber 会一直停在 PENDING 且没有在飞事务，{@code await()}
 * 立刻返回"成功"。kit 的语义是"我 ACTIVE 时这套能力就真的在线上"，所以最后
 * 逐个核对 ACTIVE，否则 kit 会假装装好了、宿主到用的时候才发现服务是 null。
 */
final class Kits {

    private Kits() {
    }

    static Promise<Disposable> ready(Context ctx, String kit, List<Fiber> children) {
        return awaitActive(ctx, kit, children, 0);
    }

    private static Promise<Disposable> awaitActive(final Context ctx, final String kit,
                                                   final List<Fiber> children, final int index) {
        if (index >= children.size()) {
            return ctx.scheduler.resolved(verify(kit, children));
        }
        return children.get(index).await()
                .thenAsync(fiber -> awaitActive(ctx, kit, children, index + 1));
    }

    private static Disposable verify(String kit, List<Fiber> children) {
        List<String> stuck = new ArrayList<String>();
        for (Fiber child : children) {
            if (child.state != FiberState.ACTIVE) {
                Throwable error = child.getError();
                stuck.add(child.name + "=" + child.state
                        + (error == null ? "" : "(" + error + ")"));
            }
        }
        if (!stuck.isEmpty()) {
            throw new IllegalStateException(kit + " 未能装齐: " + stuck
                    + "——多半是宿主少装了能力插件（子 fiber 的依赖由各自 inject() 声明）");
        }
        // 子 fiber 的整条生命周期已注册为本 kit fiber 的 effect：卸载时级联失效，
        // 这里不需要再持有一份清理句柄
        return () -> {
        };
    }

}
