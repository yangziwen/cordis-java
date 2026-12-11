package cordis.demo;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Fiber;
import cordis.core.Service;
import cordis.util.Maps;

/**
 * 《插件装配全过程》动画的可运行版本：一根根上下文、两个插件、14 次状态迁移。
 *
 * 步号与 02-kernel-why.md 的表格一一对应；fiber / ctx 的编号沿用动画里的那份：
 *   fiber #1 = database 的第一个实例，ctx #1 是它 derive 出来的专属上下文；
 *   fiber #2 = server，ctx #2 同上；
 *   fiber #3 = database 撤销之后重新装配出来的实例。
 *
 * 其中 4（登记 effect）、5（refresh -> reload）、9（依赖判定）是纯内部动作，
 * 没有对外可观测的 API，只在注释里标注；其余各步都打印现场。
 *
 * 运行方式（与 README 里的 demo 回归一致）：
 *   mvn package
 *   java -cp target/cordis-java.jar cordis.demo.LifecycleDemo
 */
public class LifecycleDemo {

    /** 具名服务：super(ctx, "database") 内部就调用了 ctx.provide("database", this) */
    static class DatabaseService extends Service {

        final String url;

        DatabaseService(Context ctx, String url) {
            super(ctx, "database");
            this.url = url;
        }

        @Override
        public String toString() {
            return "DatabaseService(" + url + ")";
        }
    }

    /**
     * database 插件：同步 apply，不注册监听器、不返回清理函数，
     * 因此 fiber #1 的 disposables 从头到尾都是空的。
     */
    static final Component DATABASE = Component.named("database", (ctx, config) -> {
        String url = (String) config.getOrDefault("url", "mysql://prod:3306/app");
        System.out.println("    [database] apply on " + Thread.currentThread().getName()
                + " -> new DatabaseService(ctx, " + url + ")");
        new DatabaseService(ctx, url);   // 构造器完成 provide
        return null;
    });

    /**
     * server 插件：依赖 database（lambda 挂不上 inject()，用 requires 一起包住），
     * apply 里注册一个监听器——它记进 fiber #2 的 disposables，卸载时自动解绑。
     */
    static final Component SERVER = Component.requires(
            Component.named("server", (ctx, config) -> {
                DatabaseService db = ctx.get("database");
                System.out.println("    [server] apply -> database = " + db);
                ctx.on("request", args -> {
                    System.out.println("    [server] " + db + " <- " + args[0]);
                    return null;
                });
                return null;
            }), "database");

    static void step(int n, String text) {
        System.out.printf("第 %2d 步  %s%n", n, text);
    }

    public static void main(String[] argv) throws Exception {
        // 1. Context.root()：建根上下文，同时自带一根 ACTIVE 的 root fiber
        //    （runtime == null，dispose() 对它无效）
        Context root = Context.root();
        step(1, "root fiber = " + root.fiber()
                + "   registry.size() = " + root.registry.size());

        // 2-4. use(DATABASE) 立即返回：档案登记、ctx #1 = root.extend()、
        //      fiber #1 构造为 PENDING，整根生命周期登记成 root fiber 的一项
        //      effect（label 为 registry.use(database)），挂载投递到主循环
        Fiber fiber1 = root.registry.use(DATABASE, Maps.of("url", "mysql://prod:3306/app"));
        step(2, "registry.use(DATABASE) -> " + fiber1
                + "（返回时档案与挂载都还在主循环队列上）");
        step(3, "ctx #1 = root.extend(), ctx #1.parent == root -> "
                + (fiber1.ctx.parent == root));

        // 5-7. 主循环上 refresh()：inject 为空 -> reload() -> LOADING -> apply
        //      -> 构造器 provide("database") -> 转 ACTIVE 后广播
        root.scheduler.awaitIdle();
        step(6, "provide(\"database\") -> root.get = " + root.get("database"));
        step(7, "fiber #1 " + fiber1 + "   registry.size() = " + root.registry.size());

        // 8. use(SERVER)：依赖 database 由 SERVER 自己声明，fiber #2 与 ctx #2 就位，
        //    此刻还没轮到主循环执行，所以是 PENDING
        Fiber fiber2 = root.registry.use(SERVER, Maps.of());
        step(8, "registry.use(SERVER) -> " + fiber2
                + ", ctx #2.parent == root -> " + (fiber2.ctx.parent == root));

        // 9-10. 主循环执行挂载：refresh() 判定依赖就绪 -> reload() -> apply，
        //       ctx.on 注册的监听器记进 fiber #2 的 disposables，apply 返回后转 ACTIVE
        root.scheduler.awaitIdle();
        step(10, "fiber #2 " + fiber2 + "   registry.size() = " + root.registry.size());

        // 11. dispose fiber #1：markDisposed -> unload -> 逆序跑完 effect
        //     -> releaseProvisions 撤销服务
        fiber1.dispose();
        root.scheduler.awaitIdle();
        step(11, "fiber #1 " + fiber1 + "   root.get(\"database\") = " + root.get("database"));

        // 12-13. 撤销服务触发 onServiceChanged：fiber #2 判否、卸载回 PENDING
        //        （监听器随之撤销，但它没被 DISPOSED，所以还能自己回来）；
        //        档案里最后一根 fiber 消失 -> registry.retire(fiber) 摘掉 Runtime
        step(12, "fiber #2 " + fiber2);
        step(13, "registry.size() = " + root.registry.size()
                + "（database 的档案已摘掉，server 的还在）");

        // 14. 重新 use(DATABASE)：fiber #3、新服务实例，广播再次唤醒 fiber #2
        Fiber fiber3 = root.registry.use(DATABASE, Maps.of("url", "sqlite://backup.db"));
        root.scheduler.awaitIdle();
        step(14, "fiber #3 " + fiber3 + "   fiber #2 " + fiber2
                + "   root.get(\"database\") = " + root.get("database"));

        root.scheduler.shutdown();
    }

}
