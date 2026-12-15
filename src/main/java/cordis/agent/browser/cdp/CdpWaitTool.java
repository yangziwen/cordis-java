package cordis.agent.browser.cdp;

import com.fasterxml.jackson.databind.JsonNode;

import cordis.agent.Tool;
import cordis.agent.browser.Json;
import cordis.agent.browser.SnapshotJson;
import cordis.browser.cdp.CdpBrowserService;

/** {@code cdp_wait}：干等一段时间后再读快照（懒加载 / 动画 / 异步请求） */
final class CdpWaitTool implements Tool {

    private final CdpBrowserService cdp;

    CdpWaitTool(CdpBrowserService cdp) {
        this.cdp = cdp;
    }

    @Override
    public String name() {
        return "cdp_wait";
    }

    @Override
    public String description() {
        return "用 CDP 引擎等待一段时间后重新获取快照。页面内容异步加载、点完按钮结果还没出现时用；"
                + "单次上限 60 秒。若同时提供 browser_* 工具，默认优先用 browser_wait。";
    }

    @Override
    public String parametersSchema() {
        return "{\"type\":\"object\",\"properties\":{"
                + "\"pageId\":{\"type\":\"string\",\"description\":\"cdp_open 返回的 pageId\"},"
                + "\"ms\":{\"type\":\"integer\",\"description\":\"等待毫秒数，默认 1500\"}},"
                + "\"required\":[\"pageId\"]}";
    }

    @Override
    public String run(String arguments) throws Exception {
        JsonNode args = Json.MAPPER.readTree(arguments);
        return Json.MAPPER.writeValueAsString(SnapshotJson.encode(cdp.waitSync(
                Json.required(args, "pageId"), args.path("ms").asLong(1500))));
    }

}
