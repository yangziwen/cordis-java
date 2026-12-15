package cordis.agent.browser.cdp;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import cordis.agent.Tool;
import cordis.agent.browser.Json;
import cordis.agent.browser.SnapshotJson;
import cordis.agent.ToolService;
import cordis.browser.cdp.CdpBrowserService;
import cordis.core.Component;
import cordis.core.Context;
import cordis.core.Disposable;
import cordis.util.Maps;
import cordis.util.Sets;

/**
 * 纯 CDP 浏览器工具套装：把 {@link CdpBrowserService} 适配成 8 个 {@link Tool}
 * （{@code cdp_open / cdp_snapshot / cdp_click / cdp_type / cdp_press / cdp_wait /
 * cdp_screenshot / cdp_close}）。组件名 {@code agent.cdp}。
 *
 * <p>与 {@link BrowserTools}（Playwright 引擎，工具名 {@code browser_*}）是两套并列
 * 工具，注册表允许同开；工具名不同所以不会撞。AgentServer 在两者都装配时会在
 * system prompt 里交代「默认用 browser_*」，模型自行区分。
 *
 * <p>依赖（{@code cdp.browser} + {@code agent.tools}）声明在本组件的 {@link #inject()} 里：
 *
 * <pre>
 *   root.registry.use(CdpTools.INSTANCE, Maps.of())
 * </pre>
 */
public final class CdpTools implements Component {

    public static final CdpTools INSTANCE = new CdpTools();

    private CdpTools() {
    }

    @Override
    public String getName() {
        return "agent.cdp";
    }

    @Override
    public Set<String> inject() {
        return Sets.of("cdp.browser", "agent.tools");
    }

    @Override
    public Disposable apply(Context ctx, Map<String, Object> config) {
        CdpBrowserService cdp = ctx.get("cdp.browser");
        if (cdp == null) {
            throw new IllegalStateException("agent.cdp tools loaded but \"cdp.browser\" is not"
                    + " visible (declared by CdpTools.inject()): load CdpBrowserPlugin in"
                    + " this branch");
        }
        ToolService tools = ctx.get("agent.tools");
        if (tools == null) {
            throw new IllegalStateException("agent.cdp tools loaded but \"agent.tools\" is not"
                    + " visible (declared by CdpTools.inject()): load AgentPlugin in"
                    + " this branch");
        }
        List<Disposable> registrations = new ArrayList<>();
        for (Tool tool : Arrays.asList(
                new CdpOpenTool(cdp), new CdpSnapshotTool(cdp),
                new CdpClickTool(cdp), new CdpTypeTool(cdp),
                new CdpPressTool(cdp), new CdpWaitTool(cdp),
                new CdpScreenshotTool(cdp), new CdpCloseTool(cdp))) {
            registrations.add(tools.add(tool));
        }
        return () -> {
            for (Disposable registration : registrations) {
                registration.dispose();
            }
        };
    }

}
