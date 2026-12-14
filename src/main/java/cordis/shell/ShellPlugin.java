package cordis.shell;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.core.Promise;

/**
 * 命令执行插件：注册一个 {@link ShellService}，供其他插件通过
 * {@code inject} 声明依赖。
 *
 * <pre>
 *   root.registry.use(ShellPlugin.INSTANCE, Maps.of(
 *           "root", workspace,
 *           "policy", CommandPolicy.allowlist("python3", "sh"),
 *           "timeoutMs", 30000)).await().join();
 * </pre>
 *
 * <h3>默认装进去等于关闭</h3>
 *
 * <p>{@code policy} 缺省是 {@link CommandPolicy#denyAll()}：服务装上了，但一条
 * 命令也跑不了。这与 {@code ApprovalGate} 的默认值同一个道理——执行本机进程
 * 是这条能力里唯一可以写到工作区<b>之外</b>的操作，默认必须是否决而不是放行。
 *
 * <h3>为什么走 applyAsync</h3>
 *
 * <p>与 {@code FileSystemPlugin} 同构：工作区根要做 {@code toRealPath()}，
 * 这是阻塞磁盘操作，不能在主循环上做。归一化后的真实路径同时作为沙箱基准，
 * 于是 macOS 上 {@code /tmp → /private/tmp} 这类系统软链不会被误判为逃逸。
 *
 * <h3>配置项</h3>
 *
 * <ul>
 *   <li>{@code root}（必填）：工作区根；命令的 cwd 与脚本文件都必须落在它下面</li>
 *   <li>{@code policy}：{@link CommandPolicy}，缺省 deny-all</li>
 *   <li>{@code approval}（可选）：{@link ExecApproval}，把“这一次准不准跑”
 *       交给外部（例如网页控制台的允许/拒绝）；缺省不装人审</li>
 *   <li>{@code timeoutMs}（默认 60000，单次上限 10 分钟）</li>
 *   <li>{@code maxOutputBytes}（默认 32768，stdout / stderr 各自封顶）</li>
 *   <li>{@code maxConcurrent}（默认 4，同时进行的子进程数）</li>
 *   <li>{@code scriptsOnly}（默认 true）：必须跑工作区内的脚本文件，
 *       不接受 {@code -c} 这类内联代码；只有明确知道自己要做什么时才关掉</li>
 *   <li>{@code env}（默认空）：额外允许继承的环境变量名，逗号分隔或
 *       {@code List}。只能加"名字"，值仍然取自父进程——所以请不要把密钥
 *       写进这里</li>
 * </ul>
 */
public class ShellPlugin implements Component {

    private static final Logger LOG = LoggerFactory.getLogger(ShellPlugin.class);

    public static final ShellPlugin INSTANCE = new ShellPlugin();

    private ShellPlugin() {
    }

    @Override
    public String getName() {
        return "shell";
    }

    @Override
    public Disposable apply(Context ctx, Map<String, Object> config) {
        throw new UnsupportedOperationException("本插件只走 applyAsync（异步准备 root）");
    }

    @Override
    public Promise<Disposable> applyAsync(Context ctx, Map<String, Object> config) {
        Object rootConfig = config.get("root");
        if (rootConfig == null || String.valueOf(rootConfig).trim().isEmpty()) {
            return Promise.rejected(ctx.scheduler,
                    new IllegalArgumentException("shell plugin requires config \"root\""
                            + " (the sandbox boundary)"));
        }
        final CommandPolicy policy = config.get("policy") instanceof CommandPolicy
                ? (CommandPolicy) config.get("policy")
                : CommandPolicy.denyAll();
        final ExecApproval approval = config.get("approval") instanceof ExecApproval
                ? (ExecApproval) config.get("approval") : null;
        final long timeoutMs = longConfig(config, "timeoutMs", ShellService.DEFAULT_TIMEOUT_MS);
        final int maxOutputBytes =
                (int) longConfig(config, "maxOutputBytes", ShellService.DEFAULT_MAX_OUTPUT_BYTES);
        final int maxConcurrent =
                (int) longConfig(config, "maxConcurrent", ShellService.DEFAULT_MAX_CONCURRENT);
        final boolean scriptsOnly = booleanConfig(config, "scriptsOnly", true);
        final Set<String> extraEnv = envNames(config.get("env"));

        return ctx.scheduler.<Path>offload(() -> {
            Path raw = Paths.get(String.valueOf(rootConfig).trim());
            if (!Files.isDirectory(raw)) {
                throw new IllegalStateException("shell root is not a directory: " + raw);
            }
            Path realRoot = raw.toRealPath();
            LOG.info("shell root ready: {} (policy={}, scriptsOnly={}, approval={})", realRoot,
                    policy, scriptsOnly, approval == null ? "none" : approval.describe());
            return realRoot;
        }).then(realRoot -> new ShellService(ctx, realRoot, policy, approval, timeoutMs,
                maxOutputBytes, maxConcurrent, scriptsOnly, extraEnv)
        ).then(service -> (Disposable) () -> {
            // 无句柄可关：子进程的生命周期由每次调用自己管（超时清理见 ShellService）
        });
    }

    private static Set<String> envNames(Object config) {
        Set<String> names = new LinkedHashSet<>();
        if (config instanceof List) {
            for (Object item : (List<?>) config) {
                addEnvName(names, item);
            }
        } else if (config != null) {
            for (String item : String.valueOf(config).split(",")) {
                addEnvName(names, item);
            }
        }
        return names;
    }

    private static void addEnvName(Set<String> names, Object item) {
        if (item == null) {
            return;
        }
        String name = String.valueOf(item).trim();
        if (!name.isEmpty()) {
            names.add(name);
        }
    }

    private static long longConfig(Map<String, Object> config, String key, long def) {
        Object value = config.get(key);
        if (value instanceof Number) {
            return ((Number) value).longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(String.valueOf(value).trim());
            } catch (NumberFormatException ignore) {
                return def;
            }
        }
        return def;
    }

    private static boolean booleanConfig(Map<String, Object> config, String key, boolean def) {
        Object value = config.get(key);
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value != null) {
            return Boolean.parseBoolean(String.valueOf(value).trim());
        }
        return def;
    }

}
