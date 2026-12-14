package cordis.shell;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 哪些命令允许执行——「模型可以动用本机进程到什么程度」这一道关口。
 *
 * <p>与 {@link cordis.fs.ApprovalGate}、{@link cordis.http.HttpAccessPolicy}
 * 三者同构，守的是三件不同的事：
 *
 * <ul>
 *   <li>文件写审批：防「改坏用户数据」，看的是目标文件与内容；</li>
 *   <li>HTTP 白名单：防「把数据发出去 / 探内网」，看的是目标地址；</li>
 *   <li>本关口：防「在不该跑东西的地方跑东西」，看的是<b>程序与参数</b>。</li>
 * </ul>
 *
 * <p>默认<b>拒绝一切</b>。文件与网络只是"少一类能力"，执行命令是"多一类
 * 风险"——装错了不会报错，只会在某天以一条 {@code rm} 的形式出现。
 *
 * <h3>它不管什么</h3>
 *
 * <p>沙箱（cwd 必须在工作区内）、禁止内联代码（{@code -c}）、环境变量清洗、
 * 超时与输出截断都在 {@link ShellService} 里，属于能力层自身的底线，装配方
 * 改不动。本接口只回答"这个程序本身准不准跑"，不回答"它跑起来会不会越界"。
 *
 * <h3>按程序名还是按完整命令</h3>
 *
 * <p>{@link #allowlist} 按程序名放行（{@code python3} 放行后，任何脚本都能
 * 用它跑）。要管到参数级别（例如只准 {@code git status}、不准
 * {@code git push}）就自己实现本接口——那是策略，不是框架该猜的事。
 */
@FunctionalInterface
public interface CommandPolicy {

    /**
     * @param request 即将执行的命令（argv + cwd），只读
     * @return true 才允许执行
     */
    boolean allow(ExecRequest request);

    /**
     * 是否"全开"（任何程序都放行）。只给诊断面用：banner / {@code /health}
     * 据此把"白名单"与"全开"区分开，避免有人以为自己在白名单模式下运行。
     */
    default boolean open() {
        return false;
    }

    /** 拒绝一切；也是未配置时的默认值 */
    static CommandPolicy denyAll() {
        return request -> false;
    }

    /** 放行一切（仅建议完全可信的单机环境使用） */
    static CommandPolicy allowAll() {
        return new CommandPolicy() {

            @Override
            public boolean allow(ExecRequest request) {
                return true;
            }

            @Override
            public boolean open() {
                return true;
            }

        };
    }

    /**
     * 按程序名白名单放行，与 {@code PATH} 中的解析结果无关：只比较最后一段
     * 文件名，所以 {@code python3} 会同时放行 {@code /usr/bin/python3}。
     *
     * <p>空参数等价于 {@link #denyAll()}——传空列表就全拒，而不是全放开。
     */
    static CommandPolicy allowlist(String... programs) {
        final Set<String> names = new LinkedHashSet<>();
        if (programs != null) {
            for (String program : programs) {
                if (program == null) {
                    continue;
                }
                String name = program.trim();
                int slash = name.lastIndexOf('/');
                if (slash >= 0) {
                    name = name.substring(slash + 1);
                }
                if (!name.isEmpty()) {
                    names.add(name);
                }
            }
        }
        if (names.isEmpty()) {
            return denyAll();
        }
        return new CommandPolicy() {

            @Override
            public boolean allow(ExecRequest request) {
                String program = request.program();
                int slash = program.lastIndexOf('/');
                String name = slash >= 0 ? program.substring(slash + 1) : program;
                return names.contains(name);
            }

            @Override
            public String toString() {
                return "CommandPolicy(allowlist=" + names + ")";
            }

        };
    }

}
