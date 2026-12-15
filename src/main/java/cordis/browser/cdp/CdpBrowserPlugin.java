package cordis.browser.cdp;

import java.nio.file.Paths;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.http.HttpAccessPolicy;

/**
 * 纯 CDP 浏览器插件：装载 = 起 {@link CdpBrowserService}（服务名 {@code cdp.browser}）。
 *
 * <p>与 {@code BrowserPlugin} 是两套<b>并列</b>的能力：装载互不影响，可以只开一套，
 * 也可以两套同开（同开时工具名按 {@code browser_*} / {@code cdp_*} 区分，
 * 「默认用哪套」是 agent 侧提示词与 {@code /health} 的事，不再是插件的事）。
 *
 * <h3>配置</h3>
 *
 * <ul>
 *   <li>{@code policy}（默认拒绝一切）：{@link HttpAccessPolicy} 实例，导航闸门；
 *       与 http 工具、Playwright 浏览器共用同一份白名单；</li>
 *   <li>{@code screenshotDir}（默认 {@code screenshots}）：截图落盘目录；</li>
 *   <li>{@code headless}（默认 true）；</li>
 *   <li>{@code chrome}（默认空串 = 自动探测）：Chrome 可执行文件路径或 PATH 里的名字；
 *       探测顺序见 {@link CdpBrowserService#resolveChrome(String)}；</li>
 *   <li>{@code remote}（默认空串 = 本地拉起 Chrome）：外部浏览器的 CDP 地址，
 *       如 {@code http://browser:9222} 或 {@code ws://…}；非空时忽略 {@code chrome} /
 *       {@code headless}，卸载时只断连接、不杀对端浏览器；</li>
 *   <li>{@code maxPages}（默认 8）：超过就关掉最久未用的页面；</li>
 *   <li>{@code timeoutMs}（默认 20000）：导航与元素操作超时；</li>
 *   <li>{@code snapshotChars}（默认 12000）：单次快照回填上限；</li>
 *   <li>{@code userAgent}：默认常见 Chrome UA。</li>
 * </ul>
 *
 * <p>启动 Chrome 只要几百毫秒（不需要 node driver），仍然异步预热，不阻塞主循环；
 * 预热失败只打印一行日志，等真正调用工具时再报错。
 */
public class CdpBrowserPlugin implements Component {

    private static final Logger LOG = LoggerFactory.getLogger(CdpBrowserPlugin.class);

    public static final CdpBrowserPlugin INSTANCE = new CdpBrowserPlugin();

    /** 预热前的宽限期：让「刚装配就关闭」的场景直接跳过预热 */
    private static final long PREWARM_GRACE_MS = 200;

    private CdpBrowserPlugin() {
    }

    @Override
    public String getName() {
        return "cdp.browser";
    }

    @Override
    public Disposable apply(Context ctx, Map<String, Object> config) {
        final HttpAccessPolicy policy = config.get("policy") instanceof HttpAccessPolicy
                ? (HttpAccessPolicy) config.get("policy")
                : HttpAccessPolicy.denyAll();
        final String dir = stringConfig(config, "screenshotDir", "screenshots");
        final CdpBrowserService service = new CdpBrowserService(ctx, policy, Paths.get(dir),
                intConfig(config, "maxPages", CdpBrowserService.DEFAULT_MAX_PAGES),
                intConfig(config, "timeoutMs", CdpBrowserService.DEFAULT_TIMEOUT_MS),
                intConfig(config, "snapshotChars", CdpBrowserService.DEFAULT_SNAPSHOT_CHARS),
                booleanConfig(config, "headless", true),
                stringConfig(config, "chrome", ""),
                config.get("userAgent") == null ? null : String.valueOf(config.get("userAgent")),
                stringConfig(config, "remote", ""));

        ctx.scheduler.<Boolean>offload(() -> {
            try {
                Thread.sleep(PREWARM_GRACE_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return Boolean.TRUE;
            }
            if (service.isClosed()) {
                return Boolean.TRUE;
            }
            try {
                service.prewarmSync();
                LOG.info("prewarmed: {}", service);
            } catch (Throwable t) {
                if (!service.isClosed()) {
                    LOG.warn("cdp prewarm failed (tools will retry on demand): {}", t.getMessage());
                }
            }
            return Boolean.TRUE;
        });

        return () -> ctx.scheduler.<Boolean>offload(() -> {
            service.shutdownSync();
            LOG.debug("cdp chrome closed");
            return Boolean.TRUE;
        });
    }

    private static String stringConfig(Map<String, Object> config, String key, String fallback) {
        Object value = config.get(key);
        return value == null ? fallback : String.valueOf(value).trim();
    }

    private static int intConfig(Map<String, Object> config, String key, int fallback) {
        Object value = config.get(key);
        if (value instanceof Number) {
            return ((Number) value).intValue();
        }
        if (value instanceof String) {
            try {
                return Integer.parseInt(((String) value).trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("config \"" + key + "\" is not a number: "
                        + value);
            }
        }
        return fallback;
    }

    private static boolean booleanConfig(Map<String, Object> config, String key,
                                         boolean fallback) {
        Object value = config.get(key);
        if (value instanceof Boolean) {
            return (Boolean) value;
        }
        if (value instanceof String) {
            return Boolean.parseBoolean(((String) value).trim());
        }
        return fallback;
    }

}
